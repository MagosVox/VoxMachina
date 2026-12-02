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

import com.voxmachinaaudio.player.data.CacheDestination
import com.voxmachinaaudio.player.data.CacheDirectoryManager
import com.voxmachinaaudio.player.data.ServerFolderEntry
import com.voxmachinaaudio.player.data.ServerFolderLookup
import com.voxmachinaaudio.player.data.sanitiseFolderName
import com.voxmachinaaudio.player.data.mimeToExtension
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for [DownloadCoordinator].
 *
 * All tests use [MockWebServer] + [FileDownloadSinkFactory] to avoid MediaStore /
 * ContentResolver complexity. The [DownloadSink] abstraction makes this substitution
 * clean — the coordinator's queue, priority, state-flow, and event-flow behaviour
 * are sink-implementation-agnostic.
 *
 * **Coverage:**
 * - Single enqueue produces Started → Completed event sequence.
 * - Cancel during active download produces Failed event.
 * - Sequential queue: two enqueues run in FIFO order.
 * - PAIRED priority promotes to head over QUEUED.
 * - Duplicate enqueue (same URI) is silently ignored.
 * - State flow reflects Idle when queue is empty.
 * - recentHistory grows after completed downloads.
 * - cancelAll clears the queue.
 *
 * **No Gate 3 logic tested here** — [DownloadCoordinator.evaluatePreDownloadGates]
 * is a no-op in Gate 2. Gate 3 will introduce its own test class.
 *
 * Sovereign Archive Crusade Campaign V Gate 2.
 */
class DownloadCoordinatorTest {

    private lateinit var server: MockWebServer
    private lateinit var tempDir: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tempDir = kotlin.io.path.createTempDirectory("DownloadCoordinatorTest").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        server.shutdown()
        scope.cancel()
        tempDir.deleteRecursively()
    }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    private fun buildCoordinator(): DownloadCoordinator {
        val store = FakeServerFolderStore()
        val cdm = FakeCacheDirectoryManager(store, tempDir)
        // The coordinator only uses context.contentResolver.query() in resolveCommittedUri,
        // which is wrapped in try/catch — a null context is safe because any NPE is caught
        // and resolveCommittedUri returns null, causing the coordinator to fall back to Uri.EMPTY.
        return DownloadCoordinator(
            context = null,
            scope = scope,
            cacheDirectoryManager = cdm,
            sinkFactory = FileDownloadSinkFactory(tempDir),
        )
    }

    private fun buildRequest(
        urlPath: String = "/track.flac",
        displayName: String = "track.flac",
        priority: DownloadPriority = DownloadPriority.QUEUED,
    ): DownloadRequest {
        val url = server.url(urlPath).toString()
        return DownloadRequest(
            request = OneFilePlaybackRequest(
                uriString = url,
                displayName = displayName,
                sourceServerId = "uuid-test",
                sourceFriendlyName = "TestServer",
                mimeType = "audio/flac",
            ),
            priority = priority,
        )
    }

    private fun enqueueServerResponse(bytes: ByteArray = ByteArray(1024) { it.toByte() }) {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "audio/flac")
                .addHeader("Content-Length", bytes.size.toString())
                .setBody(okio.Buffer().write(bytes)),
        )
    }

    // ---------------------------------------------------------------------------
    // Started → Completed event sequence
    // ---------------------------------------------------------------------------

    @Test
    fun `single enqueue produces Started then Completed events`() = runBlocking {
        enqueueServerResponse()
        val coordinator = buildCoordinator()
        val events = mutableListOf<DownloadEvent>()
        val startedLatch = CountDownLatch(1)
        val completedLatch = CountDownLatch(1)

        // The collector subscribes before the test enqueues: events is a no-replay SharedFlow.
        val eventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.events.collect { event ->
                synchronized(events) { events.add(event) }
                when (event) {
                    is DownloadEvent.Started -> startedLatch.countDown()
                    is DownloadEvent.Completed -> completedLatch.countDown()
                    else -> {}
                }
            }
        }

        coordinator.enqueue(buildRequest())

        assertTrue("Started event must arrive within 5s", startedLatch.await(5, TimeUnit.SECONDS))
        assertTrue("Completed event must arrive within 5s", completedLatch.await(5, TimeUnit.SECONDS))

        synchronized(events) {
            assertTrue("First event must be Started", events.first() is DownloadEvent.Started)
            assertTrue("Last event must be Completed", events.last() is DownloadEvent.Completed)
        }

        eventJob.cancel()
    }

    @Test
    fun `completed download writes bytes to sink file`() = runBlocking {
        val body = ByteArray(256) { (it % 127).toByte() }
        enqueueServerResponse(body)
        val coordinator = buildCoordinator()
        val completedLatch = CountDownLatch(1)

        val eventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.events.collect { event ->
                if (event is DownloadEvent.Completed) completedLatch.countDown()
            }
        }

        coordinator.enqueue(buildRequest())
        assertTrue("Must complete within 5s", completedLatch.await(5, TimeUnit.SECONDS))

        val downloadedFile = tempDir.listFiles()?.firstOrNull { it.isFile && it.length() > 0 }
        assertTrue("Download file must exist and be non-empty", downloadedFile != null && downloadedFile.length() > 0)

        eventJob.cancel()
    }

    // ---------------------------------------------------------------------------
    // Cancel during active download
    // ---------------------------------------------------------------------------

    @Test
    fun `cancel during active download produces Failed event`() = runBlocking {
        // Large body with a body delay so we have time to cancel mid-download.
        // setBodyDelay delays the body; headers arrive immediately so open() returns fast.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "audio/flac")
                .addHeader("Content-Length", "1048576")
                .setBodyDelay(2, TimeUnit.SECONDS)
                .setBody(okio.Buffer().write(ByteArray(1048576))),
        )

        val coordinator = buildCoordinator()
        val failedLatch = CountDownLatch(1)

        val eventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.events.collect { event ->
                when (event) {
                    is DownloadEvent.Failed -> failedLatch.countDown()
                    else -> {}
                }
            }
        }

        coordinator.enqueue(buildRequest())

        // Wait for the state flow to show DownloadStatus.Active with a known contentLength.
        // This indicates that stream.open() has returned successfully and copyToSink is
        // blocked reading the body — the precise moment cancel() can interrupt the read.
        // Using state flow (StateFlow, replay=1) rather than the Started event (SharedFlow,
        // replay=0) avoids the race where Started fires before activeStream is assigned.
        val activeStateLatch = CountDownLatch(1)
        val stateJob = scope.launch {
            coordinator.state.collect { state ->
                if (state.activeDownload is DownloadStatus.Active &&
                    (state.activeDownload as DownloadStatus.Active).totalBytes != null
                ) {
                    activeStateLatch.countDown()
                }
            }
        }
        assertTrue("Active state must arrive within 5s", activeStateLatch.await(5, TimeUnit.SECONDS))
        stateJob.cancel()

        // Fix 8 (P2): cancel() now takes the full uriString (parity with enqueue dedup key).
        coordinator.cancel(
            sourceServerId = "uuid-test",
            uriString = server.url("/track.flac").toString(),
        )

        assertTrue("Failed event must arrive within 5s after cancel", failedLatch.await(5, TimeUnit.SECONDS))

        eventJob.cancel()
    }

    // ---------------------------------------------------------------------------
    // Sequential queue: FIFO ordering
    // ---------------------------------------------------------------------------

    @Test
    fun `two QUEUED enqueues execute in FIFO order`() = runBlocking {
        val body = ByteArray(64) { it.toByte() }
        enqueueServerResponse(body)
        enqueueServerResponse(body)

        val coordinator = buildCoordinator()
        val completionOrder = mutableListOf<String>()
        val allCompletedLatch = CountDownLatch(2)

        val eventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.events.collect { event ->
                if (event is DownloadEvent.Completed) {
                    synchronized(completionOrder) {
                        completionOrder.add(event.request.request.displayName)
                    }
                    allCompletedLatch.countDown()
                }
            }
        }

        coordinator.enqueue(buildRequest(urlPath = "/a.flac", displayName = "A.flac"))
        coordinator.enqueue(buildRequest(urlPath = "/b.flac", displayName = "B.flac"))

        assertTrue("Both downloads must complete within 10s", allCompletedLatch.await(10, TimeUnit.SECONDS))

        synchronized(completionOrder) {
            assertEquals("FIFO: A must complete before B. Order: $completionOrder",
                listOf("A.flac", "B.flac"), completionOrder)
        }

        eventJob.cancel()
    }

    // ---------------------------------------------------------------------------
    // PAIRED priority promotes to head
    // ---------------------------------------------------------------------------

    @Test
    fun `PAIRED request promotes to head over QUEUED requests`() = runBlocking {
        val body = ByteArray(64) { it.toByte() }
        enqueueServerResponse(body)
        enqueueServerResponse(body)
        enqueueServerResponse(body)

        val coordinator = buildCoordinator()
        val completionOrder = mutableListOf<String>()
        val allCompletedLatch = CountDownLatch(3)

        val eventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.events.collect { event ->
                if (event is DownloadEvent.Completed) {
                    synchronized(completionOrder) {
                        completionOrder.add(event.request.request.displayName)
                    }
                    allCompletedLatch.countDown()
                }
            }
        }

        // Enqueue two QUEUED requests, then a PAIRED one.
        // PAIRED jumps to head of the pending queue.
        coordinator.enqueue(buildRequest(urlPath = "/first_queued.flac", displayName = "FirstQueued.flac", priority = DownloadPriority.QUEUED))
        coordinator.enqueue(buildRequest(urlPath = "/second_queued.flac", displayName = "SecondQueued.flac", priority = DownloadPriority.QUEUED))
        coordinator.enqueue(buildRequest(urlPath = "/paired.flac", displayName = "Paired.flac", priority = DownloadPriority.PAIRED))

        assertTrue("All three must complete within 15s", allCompletedLatch.await(15, TimeUnit.SECONDS))

        synchronized(completionOrder) {
            val pairedIndex = completionOrder.indexOf("Paired.flac")
            val secondQueuedIndex = completionOrder.indexOf("SecondQueued.flac")
            assertTrue(
                "Paired must complete before SecondQueued. Order was: $completionOrder",
                pairedIndex < secondQueuedIndex,
            )
        }

        eventJob.cancel()
    }

    // ---------------------------------------------------------------------------
    // Duplicate enqueue is silently ignored
    // ---------------------------------------------------------------------------

    @Test
    fun `duplicate enqueue with same URI is ignored`() = runBlocking {
        val body = ByteArray(64) { it.toByte() }
        enqueueServerResponse(body)

        val coordinator = buildCoordinator()
        val completedLatch = CountDownLatch(1)
        val startedCount = AtomicInteger(0)

        val eventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.events.collect { event ->
                when (event) {
                    is DownloadEvent.Started -> startedCount.incrementAndGet()
                    is DownloadEvent.Completed -> completedLatch.countDown()
                    else -> {}
                }
            }
        }

        val request = buildRequest()
        coordinator.enqueue(request)
        coordinator.enqueue(request)  // Duplicate — must be ignored.

        assertTrue("Must complete within 5s", completedLatch.await(5, TimeUnit.SECONDS))

        // Fix 7 (P2): replaced Thread.sleep(300) with StateFlow polling.
        // Wait until state returns to Idle — confirming the download loop has settled
        // before asserting startedCount, eliminating the race that the sleep was hiding.
        coordinator.state.first { it.activeDownload is DownloadStatus.Idle && it.queueDepth == 0 }

        assertEquals("Only one download should have started", 1, startedCount.get())

        eventJob.cancel()
    }

    // ---------------------------------------------------------------------------
    // State flow
    // ---------------------------------------------------------------------------

    @Test
    fun `state flow shows idle when queue is empty`() = runBlocking {
        val coordinator = buildCoordinator()
        val state = coordinator.state.first()
        assertTrue("Initial state must be Idle", state.activeDownload is DownloadStatus.Idle)
        assertEquals("Initial queueDepth must be 0", 0, state.queueDepth)
    }

    @Test
    fun `recentHistory grows after completed downloads`() = runBlocking {
        val body = ByteArray(64) { it.toByte() }
        enqueueServerResponse(body)
        enqueueServerResponse(body)

        val coordinator = buildCoordinator()
        val allCompletedLatch = CountDownLatch(2)

        val eventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.events.collect { event ->
                if (event is DownloadEvent.Completed || event is DownloadEvent.Failed) {
                    allCompletedLatch.countDown()
                }
            }
        }

        coordinator.enqueue(buildRequest(urlPath = "/a.flac", displayName = "A.flac"))
        coordinator.enqueue(buildRequest(urlPath = "/b.flac", displayName = "B.flac"))

        assertTrue("Both must complete within 10s", allCompletedLatch.await(10, TimeUnit.SECONDS))

        // Fix 7 (P2): replaced Thread.sleep(300) with StateFlow polling.
        // Wait until both completions are reflected in recentHistory — eliminates the
        // fragile sleep that was racing the state update propagation.
        val state = coordinator.state.first { it.recentHistory.size >= 2 }
        assertEquals("History should contain 2 entries", 2, state.recentHistory.size)

        eventJob.cancel()
    }

    // ---------------------------------------------------------------------------
    // cancelAll
    // ---------------------------------------------------------------------------

    @Test
    fun `cancelAll clears queued requests`() = runBlocking {
        val coordinator = buildCoordinator()

        // Enqueue without providing server responses — queue builds up, nothing runs yet.
        // cancelAll should empty the queue before downloads start.
        coordinator.enqueue(buildRequest(urlPath = "/a.flac", displayName = "A.flac"))
        coordinator.enqueue(buildRequest(urlPath = "/b.flac", displayName = "B.flac"))

        // Fix 7 (P2): replaced Thread.sleep(100/200) with StateFlow polling.
        // Wait until at least one item is visible in the queue (enqueue coroutines have committed)
        // before calling cancelAll, then wait for the queue to drain to 0. Each wait is bounded
        // by 10 s of wall clock (runBlocking, so withTimeout is real time).
        coordinator.awaitState("queue to show an item") { it.queueDepth > 0 || it.activeDownload !is DownloadStatus.Idle }
        coordinator.cancelAll()
        coordinator.awaitState("queue to drain to 0") { it.queueDepth == 0 }

        val state = coordinator.state.first()
        assertEquals("Queue must be empty after cancelAll", 0, state.queueDepth)
    }

    /** Waits for [predicate] on the coordinator state under a 10 s wall-clock bound; a timeout names the wait and the state. */
    private suspend fun DownloadCoordinator.awaitState(what: String, predicate: (DownloadCoordinatorState) -> Boolean) {
        try {
            withTimeout(10_000) { state.first(predicate) }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("waiting for $what did not finish within 10 s of wall clock: state=${state.value}", e)
        }
    }
}

// ---------------------------------------------------------------------------
// Test infrastructure — package-private fakes
// ---------------------------------------------------------------------------

/**
 * In-memory [ServerFolderLookup] for coordinator tests.
 *
 * Implements the interface directly — no Android Context, no DataStore dependency.
 */
internal class FakeServerFolderStore : ServerFolderLookup {
    private val map = mutableMapOf<String, String>()

    override suspend fun getFolder(sourceServerId: String): String? = map[sourceServerId]

    override suspend fun recordFolderForFirstDownload(
        sourceServerId: String,
        candidateFriendlyName: String,
    ): String {
        return map.getOrPut(sourceServerId) {
            val sanitised = sanitiseFolderName(candidateFriendlyName)
            sanitised.ifBlank { "TestServer" }
        }
    }

    override fun observeAll(): kotlinx.coroutines.flow.Flow<Map<String, ServerFolderEntry>> =
        kotlinx.coroutines.flow.flowOf(emptyMap())
}

/**
 * [CacheDirectoryManager] that resolves destinations into [rootDir] using [sanitiseFilename]
 * from the production path. Backed by a [FakeServerFolderStore].
 */
internal class FakeCacheDirectoryManager(
    store: FakeServerFolderStore,
    private val rootDir: File,
) : CacheDirectoryManager(store) {

    override suspend fun resolveCacheDestination(
        sourceServerId: String,
        friendlyName: String,
        urlLastPathSegment: String,
        mimeType: String?,
    ): CacheDestination {
        val ext = mimeToExtension(mimeType ?: "")
        val sanitised = sanitiseFilename(urlLastPathSegment, ext)
        return CacheDestination(
            friendlyFolder = "TestServer",
            sanitisedFilename = sanitised,
            relativePath = rootDir.absolutePath + "/",
        )
    }
}

