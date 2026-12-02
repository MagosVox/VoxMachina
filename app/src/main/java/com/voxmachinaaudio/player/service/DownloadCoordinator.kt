/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.service

import android.content.Context
import android.net.Uri
import android.util.Log
import com.voxmachinaaudio.player.audio.source.network.DownloadSink
import com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason
import com.voxmachinaaudio.player.audio.source.network.NetworkDownloadStream
import com.voxmachinaaudio.player.data.CacheDirectoryManager
import com.voxmachinaaudio.player.data.DownloadThroughputTracker
import com.voxmachinaaudio.player.data.MediaStoreDownloadSink
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.network.VoxNetworkModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "DownloadCoordinator"

/** Maximum number of completed/failed download results retained in the history ring. */
private const val HISTORY_CAPACITY = 16

/**
 * Priority level for a [DownloadRequest] in the coordinator queue.
 *
 * - [PAIRED]: Currently-playing or next-in-queue track. Promoted to head of queue on
 *   [DownloadCoordinator.enqueue], ahead of any [QUEUED] entries.
 * - [QUEUED]: User-initiated (e.g. Add to playlist) or background background downloads.
 *   Appended to the tail of the queue in FIFO order.
 */
enum class DownloadPriority {
    PAIRED,
    QUEUED,
}

/**
 * A request to download a single network track.
 *
 * @param request The originating [OneFilePlaybackRequest], providing `sourceServerId`,
 *   `sourceFriendlyName`, `uriString`, `displayName`, and `mimeType`.
 * @param priority Queue-insertion priority. [DownloadPriority.PAIRED] requests jump
 *   to the head of the queue ahead of [DownloadPriority.QUEUED] entries.
 */
data class DownloadRequest(
    val request: OneFilePlaybackRequest,
    val priority: DownloadPriority = DownloadPriority.QUEUED,
)

/**
 * Status of a single download request within [DownloadCoordinatorState].
 */
sealed class DownloadStatus {
    data object Idle : DownloadStatus()
    data class Active(
        val request: DownloadRequest,
        val bytesDownloaded: Long,
        val totalBytes: Long?,
        val bytesPerSecond: Long,
    ) : DownloadStatus()
    data class Failed(
        val request: DownloadRequest,
        val reason: DownloadFailureReason,
    ) : DownloadStatus()
    data class Completed(
        val request: DownloadRequest,
        val cachedUri: Uri?,
    ) : DownloadStatus()
}

/**
 * Snapshot of the [DownloadCoordinator]'s observable state.
 *
 * @param activeDownload The currently-running download, or [DownloadStatus.Idle] if
 *   nothing is in flight.
 * @param queueDepth Number of pending requests behind the active download.
 * @param recentHistory Bounded ring of completed/failed downloads (last [HISTORY_CAPACITY]).
 *   Ordered most-recent-first. Useful for future Archive UI.
 */
data class DownloadCoordinatorState(
    val activeDownload: DownloadStatus,
    val queueDepth: Int,
    val recentHistory: List<DownloadStatus>,
) {
    companion object {
        fun empty() = DownloadCoordinatorState(
            activeDownload = DownloadStatus.Idle,
            queueDepth = 0,
            recentHistory = emptyList(),
        )
    }
}

/**
 * One-shot event emitted by [DownloadCoordinator.events] for each lifecycle transition.
 *
 * Unlike [DownloadCoordinatorState], events are not replayed to new collectors.
 * Use [DownloadCoordinator.state] for display / polling; use [events] for
 * one-time side effects (e.g. triggering Source Migration on [Completed]).
 */
sealed class DownloadEvent {
    data class Started(val request: DownloadRequest) : DownloadEvent()
    data class Completed(val request: DownloadRequest, val cachedUri: Uri?) : DownloadEvent()
    data class Failed(val request: DownloadRequest, val reason: DownloadFailureReason) : DownloadEvent()
}

/**
 * Sequential download queue coordinator. Lives on [PlaybackService.serviceScope].
 *
 * **One download at a time :** The [VoxNetworkModule.downloadClient] dispatcher
 * enforces `maxRequestsPerHost=1`; this Coordinator enforces sequential logical-queue
 * processing on top. At most one [NetworkDownloadStream] is open at any time.
 *
 * **PAIRED priority:** [DownloadPriority.PAIRED] requests jump to head of queue
 * (inserted before any [DownloadPriority.QUEUED] entries). This gives the
 * currently-playing or next-in-queue track's download the earliest slot.
 *
 * **Pre-download hook:** [evaluatePreDownloadGates] is an open `suspend fun`
 * for a storage-budget check to override.
 * Currently a no-op that always returns null (no rejection). The download loop calls
 * this hook after [NetworkDownloadStream.open] succeeds and the `Content-Length` is
 * known — matching the intended evaluation point.
 *
 * **Resume extensibility:** The download loop opens the stream with
 * `rangeStart = sink.currentByteCount()`. Today the sink is always freshly
 * created, so `currentByteCount() == 0`. Resume logic is inserted logic by providing
 * a pre-existing sink (or calling `currentByteCount()` on a partially-written
 * MediaStore entry). The loop contract is unchanged.
 *
 * **Cancellation:** [cancel] cancels the in-flight [NetworkDownloadStream] (via
 * [NetworkDownloadStream.close]) if the target request is currently active, and
 * calls [DownloadSink.abandon] on the partial sink. Queued requests are simply
 * removed from the queue. [cancelAll] applies to every active and queued request.
 *
 * **Lifecycle:** Bound to [PlaybackService.serviceScope]. When the service scope is
 * cancelled (service destroyed), the download loop's coroutine is cancelled naturally.
 * The partial file on disk survives — it is the resume artifact. No explicit
 * [onDestroy] wiring is needed.
 */
open class DownloadCoordinator(
    private val context: Context?,
    private val scope: CoroutineScope,
    private val cacheDirectoryManager: CacheDirectoryManager,
    /** Factory for creating [DownloadSink] instances per download. Overridden in tests. */
    internal val sinkFactory: SinkFactory = if (context != null) MediaStoreSinkFactory(context) else error("sinkFactory required when context is null"),
) {

    /**
     * Creates a [DownloadSink] for a given [DownloadRequest] and resolved destination.
     *
     * The default [MediaStoreSinkFactory] creates a [MediaStoreDownloadSink].
     * Tests inject a [FileDownloadSinkFactory] that creates a [com.voxmachinaaudio.player.audio.source.network.FileDownloadSink].
     */
    interface SinkFactory {
        suspend fun createSink(request: DownloadRequest, destination: com.voxmachinaaudio.player.data.CacheDestination): DownloadSink
    }

    /** Guards [_queue] mutations. */
    private val queueMutex = Mutex()

    /** FIFO queue; [DownloadPriority.PAIRED] requests are inserted at position 0. */
    private val _queue = mutableListOf<DownloadRequest>()

    /** Channel used to signal the download loop that new work is available. */
    private val workSignal = Channel<Unit>(capacity = Channel.CONFLATED)

    /**
     * Admission channel — the FIFO front door for [enqueue].
     *
     * [enqueue] must not do `scope.launch { queueMutex.withLock { ... } }` per call:
     * two rapid calls would race for the lock on a multi-threaded dispatcher, so admission
     * order would be nondeterministic and the class's own FIFO contract could be violated
     * (pinned by the test `two QUEUED enqueues execute in FIFO
     * order`). `trySend` on an UNLIMITED channel is synchronous at the
     * call site and a single consumer admits serially, so call order IS queue order.
     */
    private val admissionChannel = Channel<DownloadRequest>(capacity = Channel.UNLIMITED)

    /** The currently-running [NetworkDownloadStream]. Guarded by [queueMutex]. */
    @Volatile
    private var activeStream: NetworkDownloadStream? = null

    /** The [DownloadRequest] currently being downloaded. Guarded by [queueMutex]. */
    @Volatile
    private var activeRequest: DownloadRequest? = null

    /** The [DownloadSink] currently being written to. Guarded by [queueMutex]. */
    @Volatile
    private var activeSink: DownloadSink? = null

    /** Throughput tracker — reset on each new download. */
    private val throughputTracker = DownloadThroughputTracker()

    private val _state = MutableStateFlow(DownloadCoordinatorState.empty())

    /** Observable coordinator state: active download + queue depth + history. */
    val state: StateFlow<DownloadCoordinatorState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<DownloadEvent>(replay = 0, extraBufferCapacity = 8)

    /** One-shot download lifecycle events. Use [state] for display; use this for reactions. */
    val events: SharedFlow<DownloadEvent> = _events.asSharedFlow()

    init {
        scope.launch { runActiveDownloadLoop() }
        scope.launch {
            for (request in admissionChannel) {
                // Failure isolation : this single consumer
                // is the only drain — if admit() ever threw, the loop would die and
                // every later enqueue would vanish into an undrained channel while
                // trySend kept reporting success. Nothing in admit() is expected to
                // throw; this guard exists so that if something ever does, ONE
                // request is lost loudly instead of all future requests silently.
                try {
                    admit(request)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.e(TAG, "admit failed — request dropped: ${request.request.uriString}", e)
                }
            }
        }
    }

    /**
     * Enqueues [request] for download.
     *
     * - [DownloadPriority.PAIRED] requests are inserted at position 0 (head of queue),
     *   ahead of any existing [DownloadPriority.QUEUED] entries but behind an already-active
     *   download (the active download is not pre-empted).
     * - [DownloadPriority.QUEUED] requests are appended at the tail.
     *
     * Duplicate detection: if a request with the same `uriString` is already in the queue
     * (or active), the new enqueue is silently ignored — re-enqueueing the same track does
     * not create duplicate downloads.
     *
     * Thread-safe: may be called from any coroutine.
     */
    fun enqueue(request: DownloadRequest) {
        // Synchronous FIFO admission — see [admissionChannel]. trySend on an
        // UNLIMITED channel cannot fail while the channel is open.
        admissionChannel.trySend(request)
    }

    /** Serial admission body — runs only on the single admission consumer. */
    private suspend fun admit(request: DownloadRequest) {
        queueMutex.withLock {
            val uriKey = request.request.uriString

            // Ignore if already active or already in queue.
            if (activeRequest?.request?.uriString == uriKey) {
                Log.d(TAG, "enqueue: already active — ignoring duplicate: $uriKey")
                return@withLock
            }
            if (_queue.any { it.request.uriString == uriKey }) {
                Log.d(TAG, "enqueue: already queued — ignoring duplicate: $uriKey")
                return@withLock
            }

            when (request.priority) {
                DownloadPriority.PAIRED -> {
                    // Insert at head — before any QUEUED entries, but position 0 is fine
                    // even if there are other PAIREDs (last PAIRED in wins).
                    _queue.add(0, request)
                    Log.d(TAG, "enqueue PAIRED at head: ${request.request.displayName}")
                }
                DownloadPriority.QUEUED -> {
                    _queue.add(request)
                    Log.d(TAG, "enqueue QUEUED at tail: ${request.request.displayName}")
                }
            }
            publishState()
        }
        workSignal.trySend(Unit)
    }

    /**
     * Cancels the download identified by [sourceServerId] and [uriString].
     *
     * If the target is currently active: calls [NetworkDownloadStream.close] (which
     * interrupts the blocking read and causes [copyToSink] to throw [java.io.IOException]).
     * The download loop's [CancellationException] catch path fires; [DownloadSink.abandon]
     * is NOT called on the partial sink — the partial bytes are preserved on disk as a
     * resume artifact for next-session Range-resume. The active stream reference
     * is cleared in the finally block.
     *
     * If the target is in the queue: removes it without side effects.
     *
     * Thread-safe: may be called from any coroutine or the main thread.
     *
     * @param sourceServerId The server UUID used for deduplication.
     * @param uriString Full URI string of the track — the same key used by [enqueue] for
     *   deduplication. Two distinct URIs from the same server with the same last-path-segment
     *   are correctly distinguished here because the full URI is unique.
     */
    fun cancel(sourceServerId: String, uriString: String) {
        scope.launch {
            queueMutex.withLock {
                val active = activeRequest
                if (active != null &&
                    active.request.sourceServerId == sourceServerId &&
                    active.request.uriString == uriString
                ) {
                    Log.d(TAG, "cancel: cancelling active download of $uriString")
                    activeStream?.close()
                    // Partial file preserved as resume artifact. sink.abandon() is NOT
                    // called on the cancellation path. The download loop's IOException surfaces
                    // as a genuine network error; the catch (CancellationException) path
                    // re-throws to preserve the partial bytes.
                } else {
                    val removed = _queue.removeAll { req ->
                        req.request.sourceServerId == sourceServerId &&
                            req.request.uriString == uriString
                    }
                    if (removed) {
                        Log.d(TAG, "cancel: removed $uriString from queue")
                        publishState()
                    } else {
                        Log.d(TAG, "cancel: $uriString not found in queue or active")
                    }
                }
            }
        }
    }

    /**
     * Cancels the active download (if any) and clears the entire queue.
     *
     * All in-flight bytes are abandoned. All pending requests are dropped.
     *
     * Thread-safe: may be called from any coroutine.
     */
    fun cancelAll() {
        scope.launch {
            queueMutex.withLock {
                activeStream?.close()
                // activeSink.abandon() called by the download loop's catch block.
                _queue.clear()
                publishState()
            }
        }
    }

    /**
     * Hook for pre-download gate evaluation (storage budget).
     *
     * Called after [NetworkDownloadStream.open] succeeds and [contentLength] is known.
     * Return a [DownloadFailureReason] to refuse the download (the stream will be closed
     * and the sink abandoned); return null to proceed.
     *
     * **Default behaviour:** always returns null (no gates are evaluated). A storage-budget
     * check ([StorageBudgetEvaluator]) is to be called here. There is no WiFi-only gate:
     * LAN-walled streams make a transport gate meaningless.
     *
     * This is an `open` function so tests and subclasses can inject gate logic without
     * re-wiring the entire download loop.
     */
    open suspend fun evaluatePreDownloadGates(
        request: DownloadRequest,
        contentLength: Long,
    ): DownloadFailureReason? = null

    /**
     * The main download loop. Runs for the lifetime of [scope].
     *
     * Waits for a work signal, then drains the queue one request at a time. Each
     * download runs to completion (or failure/cancellation) before the next request
     * is dequeued. Sequential ordering is enforced here — not by OkHttp dispatcher
     * limits alone (the dispatcher's `maxRequestsPerHost=1` is a belt-and-suspenders
     * guard; the coordinator is the trouser).
     */
    private suspend fun runActiveDownloadLoop() {
        while (scope.isActive) {
            workSignal.receive()

            while (scope.isActive) {
                val request = queueMutex.withLock {
                    if (_queue.isEmpty()) null
                    else {
                        val r = _queue.removeAt(0)
                        activeRequest = r
                        publishState()
                        r
                    }
                } ?: break

                executeDownload(request)
            }

            queueMutex.withLock {
                activeRequest = null
                activeStream = null
                activeSink = null
                publishState()
            }
        }
    }

    /**
     * Executes a single download request end-to-end.
     *
     * **Happy path:**
     * 1. Resolve [CacheDirectoryManager.resolveCacheDestination].
     * 2. Create [DownloadSink] via [sinkFactory].
     * 3. Build [NetworkDownloadStream] with `rangeStart = sink.currentByteCount()`.
     * 4. Call [evaluatePreDownloadGates].
     * 5. [NetworkDownloadStream.copyToSink] with throughput tracking.
     * 6. [DownloadSink.commit] on success.
     * 7. Emit [DownloadEvent.Completed] and record [DownloadStatus.Completed].
     *
     * **Failure path (any exception or typed failure):**
     * - Call [DownloadSink.abandon] to discard partial bytes.
     * - Emit [DownloadEvent.Failed] and record [DownloadStatus.Failed].
     * - Log the failure; do NOT re-throw (coordinator is resilient; loop continues).
     */
    private suspend fun executeDownload(request: DownloadRequest) {
        val playbackRequest = request.request

        Log.d(TAG, "executeDownload: starting '${playbackRequest.displayName}'")

        throughputTracker.reset()
        _events.tryEmit(DownloadEvent.Started(request))

        val serverId = playbackRequest.sourceServerId
        val friendlyName = playbackRequest.sourceFriendlyName ?: "Unknown Server"
        if (serverId == null) {
            val reason = DownloadFailureReason.NetworkOpenFailed(
                httpCode = 0,
                message = "sourceServerId is null — cannot determine cache destination",
            )
            recordFailure(request, reason)
            return
        }

        val urlLastPathSegment = playbackRequest.uriString.substringAfterLast('/')
            .substringBefore('?')  // strip query params
            .ifBlank { playbackRequest.displayName }

        val destination = try {
            cacheDirectoryManager.resolveCacheDestination(
                sourceServerId = serverId,
                friendlyName = friendlyName,
                urlLastPathSegment = urlLastPathSegment,
                mimeType = playbackRequest.mimeType,
            )
        } catch (e: Exception) {
            val reason = DownloadFailureReason.NetworkError(e)
            Log.e(TAG, "resolveCacheDestination failed: ${e.message}", e)
            recordFailure(request, reason)
            return
        }

        val sink = try {
            sinkFactory.createSink(request, destination)
        } catch (e: Exception) {
            val reason = DownloadFailureReason.NetworkError(e)
            Log.e(TAG, "sinkFactory.createSink failed: ${e.message}", e)
            recordFailure(request, reason)
            return
        }

        // Register sink as active so cancel() can call abandon() on it.
        queueMutex.withLock { activeSink = sink }

        val rangeStart = try {
            sink.currentByteCount()
        } catch (e: Exception) {
            0L  // Best-effort; fresh start if we can't query the partial size.
        }

        val stream = NetworkDownloadStream(
            url = playbackRequest.uriString,
            advertisedMimeType = playbackRequest.mimeType ?: "",
            sink = sink,
            // Name the server in the E16 unverifiable-fidelity
            // refusal so the dialog can point at the machine that needs curing.
            serverFriendlyName = playbackRequest.sourceFriendlyName,
        )
        // Register activeStream BEFORE calling stream.open() so that a
        // cancel() call arriving during the blocking TCP connect/execute phase can reach
        // stream.close() → Call.cancel(). Assigning it after open() returned
        // would leave a window where cancel-during-connect is a silent no-op.
        queueMutex.withLock { activeStream = stream }

        val outcome = stream.open(rangeStart = rangeStart)

        when (outcome) {
            is NetworkDownloadStream.OpenOutcome.Failed -> {
                stream.close()
                sink.abandon()
                recordFailure(request, outcome.reason)
                queueMutex.withLock {
                    activeStream = null
                    activeSink = null
                }
                return
            }
            is NetworkDownloadStream.OpenOutcome.Success -> {
                val gateRefusal = evaluatePreDownloadGates(request, outcome.contentLength)
                if (gateRefusal != null) {
                    stream.close()
                    sink.abandon()
                    recordFailure(request, gateRefusal)
                    queueMutex.withLock {
                        activeStream = null
                        activeSink = null
                    }
                    return
                }

                updateActiveStatus(request, bytesDownloaded = rangeStart, totalBytes = outcome.contentLength, bps = 0L)

                // Wire throughput tracker Flow so DownloadStatus.Active.bytesPerSecond
                // carries live data (a later migration heuristic can read it without retrofit).
                val throughputJob = scope.launch {
                    throughputTracker.bytesPerSecond().collect { bps ->
                        updateActiveStatus(
                            request = request,
                            bytesDownloaded = _state.value.let {
                                (it.activeDownload as? DownloadStatus.Active)?.bytesDownloaded ?: rangeStart
                            },
                            totalBytes = outcome.contentLength,
                            bps = bps,
                        )
                    }
                }

                try {
                    stream.copyToSink(
                        rangeStart = rangeStart,
                        progressEmitter = { cumulativeBytes ->
                            throughputTracker.recordBytes(DEFAULT_PROGRESS_CHUNK.toLong())
                            updateActiveStatus(
                                request = request,
                                bytesDownloaded = rangeStart + cumulativeBytes,
                                totalBytes = outcome.contentLength,
                                bps = (_state.value.activeDownload as? DownloadStatus.Active)?.bytesPerSecond ?: 0L,
                            )
                        },
                    )

                    stream.close()
                    sink.commit()

                    // Retrieve the committed Uri from the MediaStoreDownloadSink.
                    // For FileDownloadSink (tests) and any non-MediaStore sink,
                    // the cachedUri is null — callers that need the URI path use
                    // the CacheDestination directly.
                    val cachedUri: Uri? = when (sink) {
                        is MediaStoreDownloadSink -> {
                            // After commit(), the MediaStore Uri is stable.
                            // Re-query to get the non-pending Uri.
                            resolveCommittedUri(destination)
                        }
                        else -> null
                    }

                    Log.d(TAG, "Download complete: '${playbackRequest.displayName}' → $cachedUri")
                    recordCompletion(request, cachedUri)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    // Cancellation path — preserve partial file as resume artifact.
                    // Do NOT call sink.abandon() — the partial MediaStore entry stays with IS_PENDING=1
                    // for next-session Range-resume via `Range: bytes=N-`. Only clear references
                    // in the finally block; the bytes on disk are the surviving artifact.
                    stream.close()
                    Log.d(TAG, "Download cancelled (WL-31 preserve): '${playbackRequest.displayName}'")
                    throw ce
                } catch (e: Exception) {
                    stream.close()
                    try { sink.abandon() } catch (_: Exception) { /* best-effort */ }
                    val reason = DownloadFailureReason.NetworkError(e)
                    Log.d(TAG, "Download interrupted: '${playbackRequest.displayName}' — ${e.message}")
                    recordFailure(request, reason)
                } finally {
                    throughputJob.cancel()
                    queueMutex.withLock {
                        activeStream = null
                        activeSink = null
                    }
                }
            }
        }
    }

    /** Must be called under [queueMutex]. */
    private fun publishState() {
        val active: DownloadStatus = activeRequest?.let { DownloadStatus.Active(it, 0L, null, 0L) }
            ?: DownloadStatus.Idle
        _state.value = DownloadCoordinatorState(
            activeDownload = active,
            queueDepth = _queue.size,
            recentHistory = _state.value.recentHistory,
        )
    }

    private fun updateActiveStatus(
        request: DownloadRequest,
        bytesDownloaded: Long,
        totalBytes: Long?,
        bps: Long,
    ) {
        _state.update { current ->
            current.copy(
                activeDownload = DownloadStatus.Active(request, bytesDownloaded, totalBytes, bps),
            )
        }
    }

    private suspend fun recordFailure(request: DownloadRequest, reason: DownloadFailureReason) {
        Log.w(TAG, "Download failed: '${request.request.displayName}' — ${reason.displayMessage()}")
        val status = DownloadStatus.Failed(request, reason)
        _events.emit(DownloadEvent.Failed(request, reason))
        _state.update { current ->
            current.copy(
                activeDownload = DownloadStatus.Idle,
                recentHistory = (listOf(status) + current.recentHistory).take(HISTORY_CAPACITY),
            )
        }
    }

    private suspend fun recordCompletion(request: DownloadRequest, cachedUri: Uri?) {
        val status = DownloadStatus.Completed(request, cachedUri)
        _events.emit(DownloadEvent.Completed(request, cachedUri))
        _state.update { current ->
            current.copy(
                activeDownload = DownloadStatus.Idle,
                recentHistory = (listOf(status) + current.recentHistory).take(HISTORY_CAPACITY),
            )
        }
    }

    /**
     * After [DownloadSink.commit], queries MediaStore for the non-pending Uri.
     * Returns null if the query fails or if the context is unavailable.
     */
    private fun resolveCommittedUri(destination: com.voxmachinaaudio.player.data.CacheDestination): Uri? {
        return try {
            val projection = arrayOf(android.provider.MediaStore.MediaColumns._ID)
            val selection =
                "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} = ? AND " +
                "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "${android.provider.MediaStore.MediaColumns.IS_PENDING} = 0"
            val args = arrayOf(destination.relativePath, destination.sanitisedFilename)
            context?.contentResolver?.query(
                android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection, selection, args, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns._ID)
                    val id = cursor.getLong(idCol)
                    android.net.Uri.withAppendedPath(
                        android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        id.toString(),
                    )
                } else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "resolveCommittedUri: query failed: ${e.message}")
            null
        }
    }

    companion object {
        private const val DEFAULT_PROGRESS_CHUNK = 8 * 1024 // matches NetworkDownloadStream buffer
    }
}

/**
 * Default [DownloadCoordinator.SinkFactory] — creates [MediaStoreDownloadSink] instances.
 */
class MediaStoreSinkFactory(private val context: Context) : DownloadCoordinator.SinkFactory {
    override suspend fun createSink(
        request: DownloadRequest,
        destination: com.voxmachinaaudio.player.data.CacheDestination,
    ): DownloadSink = MediaStoreDownloadSink(
        contentResolver = context.contentResolver,
        destination = destination,
        mimeType = request.request.mimeType,
    )
}

/**
 * Test [DownloadCoordinator.SinkFactory] — creates [com.voxmachinaaudio.player.audio.source.network.FileDownloadSink] instances.
 *
 * Used by [DownloadCoordinatorTest] to avoid MediaStore/ContentResolver complexity
 * while exercising coordinator queue + state logic. The [DownloadSink] abstraction
 * makes this substitution clean — the coordinator's behaviour is identical regardless
 * of sink implementation.
 *
 * @param rootDir Parent directory in which to create download files. Each file is named
 *   by the [CacheDestination.sanitisedFilename].
 */
class FileDownloadSinkFactory(
    private val rootDir: java.io.File,
) : DownloadCoordinator.SinkFactory {
    override suspend fun createSink(
        request: DownloadRequest,
        destination: com.voxmachinaaudio.player.data.CacheDestination,
    ): DownloadSink {
        rootDir.mkdirs()
        val file = java.io.File(rootDir, destination.sanitisedFilename)
        return com.voxmachinaaudio.player.audio.source.network.FileDownloadSink(file)
    }
}
