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

// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical.session

import android.media.AudioFormat
import android.media.AudioTrack
import android.os.PowerManager
import android.os.Process
import android.util.Log
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecShift
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.LockSupport

/**
 * Heretical pipeline streaming session — real audio via [HereticalAudioSource] and [HereticalAudioTrackSink].
 *
 * ## Lifecycle
 *
 * ```
 * IDLE → [start()] → STREAMING → [stop()] → COMPLETED / CANCELLED
 *                              → [pause()] → PAUSED → [resume()] → STREAMING
 * ```
 *
 * [start] opens the [HereticalAudioTrackSink], begins writing real PCM on the calling thread, and
 * returns only after reaching a terminal state. The session is NOT reusable after any
 * terminal state.
 *
 * ## Thread priority
 *
 * [Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)] (-19) is called as
 * the FIRST statement of [start], before [HereticalAudioTrackSink.open].
 *
 * ## Pause suspend
 *
 * Pause spin uses [LockSupport.parkNanos] at 100 ms intervals, matching the USB pipeline's
 * PacedStreamingSession pause pattern.
 *
 * ## Wake lock
 *
 * [wakeLock] is acquired by [HereticalSessionFactory] before session construction and
 * released in [start]'s `finally` block.
 *
 * ## Partial-write discipline
 *
 * [HereticalAudioTrackSink.write] in blocking MODE_STREAM may return fewer bytes than requested.
 * The write loop advances `offsetInBytes` by `written` and retries from the current
 * offset until the full chunk is drained, before incrementing [framesWritten].
 *
 * ## setVolume rate-limiting
 *
 * Rapid [setNativeGain] calls are debounced at ~30 Hz (33 ms minimum interval between
 * [HereticalAudioTrackSink.setVolume] calls) to prevent zipper noise.
 *
 * ## AudioTrack release discipline
 *
 * [HereticalAudioTrackSink.close] is called on EVERY stop path in [start]'s `finally`. It calls
 * `AudioTrack.release()` and removes the routing listener — [HereticalAudioTrackSink.stop] alone
 * only quiesces and does NOT release. Because `close()` is the call made, no zombie AudioTrack
 * instances survive after [start] returns.
 */
internal class HereticalStreamingSession(
    private val sink: HereticalAudioTrackSink,
    private val source: HereticalAudioSource,
    /** Expected track duration in frames. */
    private val targetFrames: Long,
    /** Output sample rate in Hz. */
    val sampleRateHz: Int,
    /**
     * Wake lock acquired by [HereticalSessionFactory] for the session duration.
     * Released in [start]'s `finally` block (Invariant 11 — screen-off protection).
     */
    private val wakeLock: PowerManager.WakeLock?,
    /** Diagnostic snapshot for this session. */
    val diagnosticSnapshot: HereticalDiagnosticsSnapshot,
    /**
     * Track duration in milliseconds probed by [MediaExtractorPcmSource.open] at construction
     * time. -1 when the container did not expose a duration.
     *
     * Surfaced via [HereticalLifecycleManager] → [HereticalMediaSyncProjection] so the
     * seek bar and lock-screen length display the real track length instead of −1.
     */
    probedDurationMs: Long = -1L,
    /**
     * Injected event dispatcher (no engine.* event types).
     * The service adapts HereticalPipelineEvent to its own event buses.
     */
    private val dispatchEvent: (HereticalPipelineEvent) -> Unit,
    /**
     * Frame offset from track start at which seek-via-restart began.
     *
     * When a seek restarts the session, the new AudioTrack's playback head resets to 0
     * but [HereticalAudioTrackSink.playbackHeadPositionFrames] must report the ABSOLUTE track
     * position. This constructor val is safe-published to the snapshot-poll thread because
     * it is a `val` on the constructor — immutable once constructed.
     *
     * 0L when playing from the beginning (default — not a seek-via-restart session).
     */
    val seekBaseFrames: Long = 0L,
    /**
     * Reference to the float-domain gain stage in the pipeline.
     *
     * When non-null, [setNativeGain] routes gain updates into the stage's [AtomicReference]
     * (true float-domain gain — RG, DVC, balance). When null (or fallback), the
     * legacy [pendingGain] path remains active.
     *
     * The gain stage is the LAST float stage before [HereticalPcmSource]; injecting it here
     * lets the service-side gain-push path reach the stage without importing heretical internals.
     */
    private val gainStage: HereticalGainStage? = null,
    /**
     * AudioTrack output encoding for this session. Derived from
     * [HereticalAudioFormat.encoding] at construction time.
     *
     * Drives the pacing loop's choice of write path:
     * - [AudioFormat.ENCODING_PCM_FLOAT] → [HereticalAudioTrackSink.writeFloat] with pre-allocated FloatArray.
     * - All integer encodings → [HereticalAudioTrackSink.write] with ByteArray (16-bit or 24-bit).
     */
    private val outputEncoding: Int = AudioFormat.ENCODING_PCM_16BIT,
    /**
     * The resampler-unowned base sub-chain (DSP chain → channel-conform →
     * native decoder). [HotSwappableResamplerSource] deliberately does NOT close its `inner`
     * ("owned by the session"), so [start]'s finally MUST close this or the native decoder
     * handle and dup'd FD leak on every teardown / policy change / track advance.
     *
     * Null only for legacy or test construction with no resampler-fronted chain.
     */
    private val sessionSource: PcmFloatSource? = null,
    /**
     * Live reference to the [HotSwappableResamplerSource] in this session's pipeline.
     *
     * Used exclusively for filter-mode hot-swap via [HotSwappableResamplerSource.offerFilterMode].
     * This reference does NOT participate in session teardown — the resampler is closed via
     * [sessionSource] teardown in [start]'s finally block.
     *
     * Null when resampling is bypassed (source rate == output rate) or when no resampler
     * was constructed for this session.
     */
    private val resampler: HotSwappableResamplerSource? = null,
    /**
     * Covenant-witnessed canonical device key,
     * resolved in [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.create]
     * via `selectCanonicalDeviceKeyByName(productName)` BEFORE this session was constructed.
     *
     * Null for non-USB routes or un-witnessed USB DACs (honest-null posture — per-route
     * ladders silently exclude via IS NOT NULL filter; listener-scope ladders credit normally).
     *
     * Read-only: set once at construction; never mutated.
     */
    val resolvedDeviceKey: String? = null,
    /**
     * Posture captured at outcome-determination
     * INSIDE [start], BEFORE the teardown `finally` block.
     *
     * Written by [start]'s pacing loop at the moment it determines the terminal outcome
     * (natural-EOS, stop, or error). The [HereticalLifecycleManager.emitWaywardTelemetry]
     * helper reads this AFTER [start] returns — by which time the teardown `finally` will have
     * called `sink.close()` (which DOES emit [HereticalPosture.Closed]); but this field is
     * captured BEFORE the `finally` runs (at outcome-determination), so the capture precedes that
     * emission and the read is race-free.
     *
     * Null before [start] returns (session has not yet terminated).
     * Always non-null after [start] returns if the session terminated normally.
     *
     * **On the AudioTrack path ([HereticalStreamingSession]):** the only legal terminal postures
     * for HERETICAL sessions are [HereticalPosture.Resigned] variants. For PENITENT sessions
     * running through this AudioTrack fallback the terminal posture is [HereticalPosture.PenitentDenied].
     * The capture at outcome-determination precedes the teardown `finally` (where
     * `sink.close()` emits `Closed`), so reading `terminalPosture` after `start()` returns is
     * race-free on this session type. (The open-failure abort path returns before this capture
     * and leaves `terminalPosture` null by design — covered by the null-defensive
     * [com.voxmachinaaudio.player.heretical.PenitentGrantState.fromPosture] map.)
     */
    @Volatile var terminalPosture: com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture? = null,
    /**
     * Device-presence probe for AudioTrack DEAD_OBJECT (-6)
     * recovery. Returns true when the intended output device is still physically present, OR when
     * the session pinned no device (the system-follow path — a recreate then correctly follows the
     * current system output). Returns false when the pinned device is GONE or the probe is
     * indeterminate; recovery then STOPS rather than silently re-routing to another endpoint (e.g.
     * the speaker), honoring fidelity-truth.
     *
     * Injected by [HereticalSessionFactory] (closing over AudioManager + the resolved device id) so
     * this session never imports the framework device registry directly (charter.H1 hermeticity — mirrors
     * the AAudio worker's wiredConnectedFn). Default `{ true }` preserves legacy/test call-sites
     * that do not exercise recovery; production always injects the real probe.
     */
    private val deviceStillPresentFn: () -> Boolean = { true },
    /**
     * The decoder source this session plays from, when it can state why its stream ended;
     * null otherwise. Read by [endedAtShapeChange].
     */
    private val decodeEndWitness: com.voxmachinaaudio.player.common.DecodeEndWitness? = null,
    isDst: Boolean = false,
    /** The library id of the song the session is created for. */
    songId: Long? = null,
    /** That song's decode chain, where it sits under [sessionSource]. */
    firstChain: HereticalDspChainSource? = sessionSource as? HereticalDspChainSource,
    /** A seek in the first song lands on the exact frame. */
    exactSeek: Boolean = false,
) {

    /** True when the session's decoder source ended where a decoded frame changed shape. */
    val endedAtShapeChange: Boolean get() = heard.record.decodeEndWitness?.endedAtShapeChange == true

    internal companion object {
        private const val TAG = "HereticalStreamingSession"

        /** Number of output frames per audio-write chunk. 4096 frames × stereo × 2B = 16 384 bytes. */
        internal const val CHUNK_FRAMES = 4096
        private const val STARVED_JOIN_LIMIT_NS = 3_000_000_000L
        private const val WAKE_LOCK_PER_SONG_MS = 12L * 60L * 60L * 1000L + 10_000L

        /** Pause-poll interval in nanoseconds (100 ms). Mirrors PacedStreamingSession. */
        private const val PAUSE_PARK_NS = 100_000_000L

        /** Minimum interval between AudioTrack.setVolume calls (33 ms ≈ 30 Hz). */
        private const val VOLUME_DEBOUNCE_MS = 33L

        /**
         * Bounded AudioTrack DEAD_OBJECT (-6) recovery.
         * Max attempts mirror the AAudio reconnect worker (3); the 100 ms backoff matches its
         * cadence. Bounding the loop (and checking stopRequested each attempt/backoff) keeps the
         * recovery from re-introducing a strand on the AudioTrack pacing thread.
         */
        private const val DEAD_OBJECT_MAX_ATTEMPTS = 3
        private const val DEAD_OBJECT_BACKOFF_NS = 100_000_000L // 100 ms
    }

    private val _codecShiftHistory: MutableList<HereticalCodecShift> = CopyOnWriteArrayList()

    /**
     * Append a [HereticalCodecShift] to the mid-session codec shift log.
     *
     * Called from the service's ACTION_CODEC_CONFIG_CHANGED handler while this session is active.
     * Does NOT trigger session teardown or resampler retarget.
     */
    fun appendCodecShift(shift: HereticalCodecShift) {
        _codecShiftHistory.add(shift)
        Log.i(TAG, "appendCodecShift: recorded shift #${_codecShiftHistory.size} — " +
            "from=${shift.fromCodec?.displayName} to=${shift.toCodec?.displayName} " +
            "at ${shift.timestampMs} (§H8 static-target: no teardown)")
    }

    /** Snapshot of [diagnosticSnapshot] enriched with the current [_codecShiftHistory]. */
    fun currentDiagSnapshot(): HereticalDiagnosticsSnapshot =
        heard.record.diagnostics.copy(codecShiftHistory = _codecShiftHistory.toList())

    /**
     * Live posture flow from the underlying sink.
     *
     * Exposes [HereticalSink.postureFlow] through the session boundary so the lifecycle manager
     * can observe posture changes without importing [HereticalAudioTrackSink] directly.
     * For the HERETICAL path this is always [HereticalPosture.Resigned]; for the PENITENT
     * AudioTrack-fallback path it is [HereticalPosture.PenitentDenied].
     */
    internal val postureFlow get() = sink.postureFlow

    /**
     * Current AudioTrack head position in frames, extended to [Long] and offset by [seekBaseFrames].
     *
     * Delegates to [HereticalAudioTrackSink.playbackHeadPositionFrames] so the
     * snapshot-poll loop in [HereticalLifecycleManager] can publish a real position
     * instead of the 0L stub. Returns 0 when the AudioTrack is not yet open.
     *
     * After seek-via-restart the new AudioTrack head starts at 0, but the
     * reported position must reflect the absolute track offset. [seekBaseFrames] carries
     * the seek target so seekbar truth is maintained across restart boundaries.
     */
    fun playbackHeadPositionFrames(): Long {
        // The queue names a song this session never reached: it starts from its beginning.
        if (skipDropped) return 0L
        val song = heard
        return (headFrames() - song.startFrame).coerceAtLeast(0L) + song.record.seekBaseFrames
    }

    /**
     * The output's play head on the session's own frame count. The track's counter is 32 bits and, in a session of
     * many songs, wraps: it is unwrapped against the frames written ([HereticalAudioTrackSink] does the same).
     */
    private fun headFrames(): Long {
        val base = headBase
        val head = sink.playbackHeadPositionFrames()
        val wraps = ((writtenFrames - base - head + (1L shl 31)) shr 32) shl 32
        return base + wraps + head
    }

    /** Frames of this session handed to the sink; and the frame at which the sink's current track began. */
    @Volatile private var writtenFrames = 0L
    @Volatile private var headBase = 0L

    /** What this session needs to run its song into the next; null when it cannot. Set by the factory. */
    internal var joinSeat: HereticalJoinSeat? = null

    /** The running join, attached before [start]; null for a session of one song. */
    internal var join: HereticalJoin? = null
        set(value) {
            field = value
            crossfade?.trackHoldsEnough = ::trackHoldsEnough
            crossfade?.skipPending = { field?.isSkipPending == true }
        }

    // Frames written and not yet passed by the head, against two thirds of what the track can hold.
    private fun trackHoldsEnough(): Boolean =
        (writtenFrames - headFrames()) * 3L >= sink.bufferCapacityFrames * 2L

    /** A skip is being blended in, or was when the loop ended. */
    val isSkipPending: Boolean get() = join?.isSkipPending == true

    /** Set where the output was lost: the AudioTrack write failed and could not be recovered. */
    private var writeFailed = false

    /** True when the output was lost with a skip pending: the skip is given up and nothing is started. */
    @Volatile internal var skipDropped = false
        private set

    private fun failOutput(): Nothing {
        writeFailed = true
        throw IllegalStateException("The Engine lost the audio output while playing this track.")
    }

    /** Filter changes applied above held frames, each with the output frame at which it is first heard. */
    private val filterModesDue = ArrayDeque<Pair<Long, () -> Unit>>()

    // With frames held under the resampler's output, a changed mode is told when the head reaches it.
    private fun nameFilterModesWhenHeard() {
        val source = resampler ?: return
        val publish = source.onFilterModeApplied ?: return
        source.onFilterModeApplied = { mode, rateHz ->
            val held = crossfade?.heldUnmixed ?: 0
            if (held == 0 && filterModesDue.isEmpty()) {
                publish(mode, rateHz)
            } else {
                filterModesDue.addLast(writtenFrames + held to { publish(mode, rateHz) })
            }
        }
    }

    private fun publishFilterModes(head: Long) {
        while (filterModesDue.firstOrNull()?.let { it.first <= head } == true) filterModesDue.removeFirst().second()
    }

    /** The crossfade stage under the gain stage, where the session has one. */
    private val crossfade: HereticalCrossfadeSource? get() = joinSeat?.crossfade

    /** Told, on the pacing thread, when the listener begins to hear the next song. */
    @Volatile internal var onSongHeard: ((previous: HereticalSongRecord) -> Unit)? = null

    /** Set when the song heard must be restarted at this position: a join that could not be completed. */
    @Volatile internal var restartAtFrames: Long? = null
        private set

    /** The song the listener hears, and the session's output frame at which it began. */
    @Volatile var heard: HereticalHeard = HereticalHeard(
        HereticalSongRecord(
            entryId = null,
            songId = songId,
            chain = firstChain,
            seekBaseFrames = seekBaseFrames,
            probedDurationMs = probedDurationMs,
            diagnostics = diagnosticSnapshot,
            decodeEndWitness = decodeEndWitness,
            isDst = isDst,
            exactSeek = exactSeek,
        ),
        0L,
    )
        private set

    /** The heard song's probed duration in milliseconds, or -1. */
    val probedDurationMs: Long get() = heard.record.probedDurationMs

    /**
     * Live resampler reference for filter-mode hot-swap.
     *
     * Returns the [HotSwappableResamplerSource] installed in this session's pipeline, or null
     * when no resampler is active (bypass mode — source rate == output rate).
     *
     * Callers invoke [HotSwappableResamplerSource.offerFilterMode] on this reference from the
     * lifecycle manager. Thread-safe: [HotSwappableResamplerSource.offerFilterMode] writes an
     * [java.util.concurrent.atomic.AtomicReference] drained by the pacing thread at the top
     * of each [HotSwappableResamplerSource.readInterleaved] call.
     */
    internal val activeResampler: HotSwappableResamplerSource?
        get() = resampler

    private val _state = MutableStateFlow<SessionState>(SessionState.IDLE)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    @Volatile private var stopRequested = false
    @Volatile private var pauseRequested = false

    /**
     * Legacy scalar gain used when [gainStage] is null (or fallback path).
     * When [gainStage] is non-null, this field is written but the [AudioTrack.setVolume]
     * debounce path is kept only as a hard-mute escape hatch (gain = 0.0f from the stage
     * is the operating path; AudioTrack.setVolume(1.0f) is set once at session open).
     *
     * [gainStage] is the primary gain path; this field drives [AudioTrack.setVolume]
     * only when gainStage is null.
     */
    @Volatile private var pendingGain = 1.0f
    private var lastVolumeApplyMs = 0L

    private var outcome: SessionOutcome? = null
    private var errorMessage: String? = null

    /**
     * Run the pacing loop. Opens [sink], begins writing real PCM, and returns only after
     * reaching a terminal state.
     *
     * **AudioTrack release discipline:** [HereticalAudioTrackSink.close] (which releases the
     * AudioTrack — [HereticalAudioTrackSink.stop] alone does not) and [source.close] are both
     * called in the `finally` block unconditionally.
     */
    fun start() {
        // Derive bytesPerFrame from the negotiated encoding.
        // ENCODING_PCM_FLOAT → 8 (4 bytes/sample × 2 ch)
        // ENCODING_PCM_24BIT_PACKED → 6 (3 bytes/sample × 2 ch)
        // ENCODING_PCM_16BIT (default) → 4 (2 bytes/sample × 2 ch)
        val bytesPerFrame = when (outputEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT        -> 4 * 2
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3 * 2
            else                                   -> 2 * 2
        }
        val isFloatPath = (outputEncoding == AudioFormat.ENCODING_PCM_FLOAT)

        // Pre-allocate the appropriate work buffer. Only one is used per session —
        // the other stays at zero size so there is no dead allocation.
        val chunkFloats = if (isFloatPath) CHUNK_FRAMES * 2 else 0 // stereo
        val chunkBytes  = if (!isFloatPath) CHUNK_FRAMES * bytesPerFrame else 0
        val floatBuf = if (isFloatPath) FloatArray(chunkFloats) else FloatArray(0)
        val readBuf  = if (!isFloatPath) ByteArray(chunkBytes)  else ByteArray(0)

        var framesWritten = 0L
        var starvedSinceNanos = 0L

        try {
            // Stopped before it ever started (a superseded build releases it in place): run only the `finally` release below, which is safe on
            // a sink never opened (close() on a null track only posts Closed) and a source never read. Before the priority raise, so the build's IO thread is
            // never lifted to the audio priority.
            if (stopRequested) return

            // Elevate thread priority FIRST, before any audio work.
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val sessionPriority = try { Process.getThreadPriority(Process.myTid()) } catch (_: Throwable) { Int.MIN_VALUE }
            Log.i(TAG, "start: thread priority=$sessionPriority encoding=$outputEncoding bytesPerFrame=$bytesPerFrame")

            check(_state.value == SessionState.IDLE) {
                "HereticalStreamingSession.start() called from non-IDLE state: ${_state.value}"
            }

            if (wakeLock != null) {
                Log.i(TAG, "start: wake lock isHeld=${wakeLock.isHeld}")
            } else {
                Log.w(TAG, "start: no wake lock provided — screen-off may terminate playback")
            }

            _state.value = SessionState.STREAMING
            nameFilterModesWhenHeard()

            // An open() failure — e.g. AudioFlinger NO_MEMORY
            // making AudioTrack.Builder.build() throw — must abort cleanly with the TRUE cause,
            // never march into a null-track write that surfaces a misleading writeFloat -3.
            // Set outcome + errorMessage and return BEFORE the write
            // loop. The `finally` still runs (Kotlin guarantee) and releases via sink.close().
            // A throw is deliberately avoided — it would be re-caught below and overwrite the
            // precise message. Full developer detail goes to logcat; the user sees clean copy.
            val openResult = sink.open()
            if (openResult.isFailure) {
                Log.e(TAG, "start: sink.open() failed — aborting before write loop",
                    openResult.exceptionOrNull())
                outcome = SessionOutcome.ERROR
                errorMessage = "The Engine could not open an audio output for this track."
                return
            }
            // When gainStage is active, float-domain gain handles level.
            // Set AudioTrack volume to unity (1.0f); the stage applies all gain in PCM.
            // When gainStage is null (legacy path), pendingGain drives AudioTrack.setVolume.
            sink.setVolume(if (gainStage != null) 1.0f else pendingGain)
            lastVolumeApplyMs = System.currentTimeMillis()
            // Pass BT profile + codec display name so HereticalAudioTrackSink can map the
            // routed device type to the correct HereticalRoute on BT sub-pipeline paths.
            sink.start(
                btProfile = diagnosticSnapshot.profile,
                btCodecDisplayName = diagnosticSnapshot.codec?.displayName,
            )

            // targetFrames bounds the CONTENT (a misreported duration cannot run on) until the chain's upstream has ended; after
            // that the loop runs to the outer source's own end (room decay, resampler overflow and flush), never a margin added here.
            while (!stopRequested && !source.isExhausted && (framesWritten < targetFrames || chainContentEnded())) {

                // Pause handling.
                if (pauseRequested) {
                    if (_state.value != SessionState.PAUSED) {
                        _state.value = SessionState.PAUSED
                        sink.pause()
                        noteCrossfadeAudible(false)
                    }
                    LockSupport.parkNanos(PAUSE_PARK_NS)
                    // A pause is not part of a starved wait.
                    starvedSinceNanos = 0L
                    continue
                }

                if (_state.value == SessionState.PAUSED) {
                    _state.value = SessionState.STREAMING
                    sink.resume()
                }

                val joining = join
                if (joining != null) {
                    joining.tick(framesWritten)
                    if (joining.restartHeard || joining.lapsed) break
                }

                val remainingFrames = targetFrames - framesWritten
                // Past the content bound only the tail is read; the loop ends on the outer source's exhaustion or a zero read.
                val framesToRead = if (remainingFrames > 0) minOf(CHUNK_FRAMES.toLong(), remainingFrames).toInt() else CHUNK_FRAMES

                // Branch on float vs integer path.
                val framesThisChunk: Long
                if (isFloatPath) {
                    // ── Float path: HereticalPcmSource.readFloat → sink.writeFloat ──────────
                    val pcmSource = source as? HereticalPcmSource
                    val floatsRead = readOrRestart { pcmSource?.readFloat(floatBuf, framesToRead) ?: 0 }
                    if (floatsRead <= 0) {
                        starvedSinceNanos = awaitJoinedSource(starvedSinceNanos) ?: break
                        continue
                    }

                    // Partial-write discipline for float (float overload).
                    var offsetInFloats = 0
                    var remainingFloats = floatsRead * 2 // stereo: frames × 2 samples
                    while (remainingFloats > 0 && !stopRequested) {
                        val written = sink.writeFloat(floatBuf, offsetInFloats, remainingFloats)
                        if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                            // The output AudioTrack died (route-steal,
                            // AudioFlinger death, or device unplug — all surface as -6). Attempt
                            // in-place recovery and resume at the CHUNK BOUNDARY: re-issue the WHOLE
                            // chunk (the data is still in floatBuf), do NOT advance framesWritten,
                            // and reset the partial-write offset to the chunk start (a mid-chunk
                            // byte-offset resume against a fresh track would click). On failure
                            // (device gone / attempts exhausted), fall through to the truthful
                            // clean-copy throw below.
                            Log.w(TAG, "start: writeFloat returned DEAD_OBJECT (-6) — attempting in-place recovery")
                            if (recoverDeadAudioTrack()) {
                                offsetInFloats = 0
                                remainingFloats = floatsRead * 2
                                continue
                            }
                            Log.e(TAG, "start: writeFloat DEAD_OBJECT recovery failed/declined — output lost")
                            failOutput()
                        }
                        if (written < 0) {
                            // Any OTHER negative (e.g. -3 INVALID_OPERATION) is a genuine,
                            // non-recoverable platform write error. Raw code to logcat; the user
                            // sees clean copy — never the dev-register "writeFloat() returned -3".
                            Log.e(TAG, "start: writeFloat() returned error $written — output lost mid-stream")
                            failOutput()
                        }
                        if (written == 0) {
                            LockSupport.parkNanos(1_000_000L) // 1 ms — busy-spin guard
                            continue
                        }
                        offsetInFloats += written
                        remainingFloats -= written
                    }
                    framesThisChunk = floatsRead.toLong()
                } else {
                    // ── Byte path: existing HereticalAudioSource.read → sink.write ──────────
                    val maxBytes = framesToRead * bytesPerFrame
                    val bytesRead = readOrRestart { source.read(readBuf, 0, maxBytes) }
                    if (bytesRead <= 0) {
                        starvedSinceNanos = awaitJoinedSource(starvedSinceNanos) ?: break
                        continue
                    }

                    // Partial-write discipline
                    var offsetInBytes = 0
                    var remaining = bytesRead
                    while (remaining > 0 && !stopRequested) {
                        val written = sink.write(readBuf, offsetInBytes, remaining)
                        if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                            // Byte arm — identical contract to the float
                            // arm): -6 → in-place recovery, resume at the chunk boundary by
                            // re-issuing the whole chunk from readBuf (offset 0), framesWritten
                            // unadvanced. On failure, fall through to the clean-copy throw.
                            Log.w(TAG, "start: write returned DEAD_OBJECT (-6) — attempting in-place recovery")
                            if (recoverDeadAudioTrack()) {
                                offsetInBytes = 0
                                remaining = bytesRead
                                continue
                            }
                            Log.e(TAG, "start: write DEAD_OBJECT recovery failed/declined — output lost")
                            failOutput()
                        }
                        if (written < 0) {
                            // Any OTHER negative is a real, non-recoverable mid-stream write error.
                            // Raw code to logcat; user sees clean copy, never "write() returned -3".
                            Log.e(TAG, "start: write() returned error $written — output lost mid-stream")
                            failOutput()
                        }
                        if (written == 0) {
                            LockSupport.parkNanos(1_000_000L) // 1 ms — busy-spin guard
                            continue
                        }
                        offsetInBytes += written
                        remaining -= written
                    }
                    framesThisChunk = (bytesRead / bytesPerFrame).toLong()
                }

                framesWritten += framesThisChunk
                writtenFrames = framesWritten
                starvedSinceNanos = 0L
                if (!stopRequested) {
                    join?.let {
                        val head = headFrames()
                        publishFilterModes(head)
                        hearNext(it, head)
                        noteCrossfadeAudible(head >= it.mixStartFrame && head < it.mixEndFrame)
                    }
                }

                // Volume debounce.
                // Only applies when gainStage is null (legacy scalar path).
                if (gainStage == null) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastVolumeApplyMs >= VOLUME_DEBOUNCE_MS) {
                        sink.setVolume(pendingGain)
                        lastVolumeApplyMs = nowMs
                    }
                }
            }

            outcome = when {
                stopRequested -> SessionOutcome.CANCELLED
                else -> SessionOutcome.COMPLETED
            }
            // Capture terminalPosture at outcome-determination, BEFORE the
            // finally block runs. The finally calls sink.close(), which DOES emit Closed;
            // but this capture precedes it, so reading
            // postureFlow.value here is race-free on the AudioTrack session type.
            terminalPosture = sink.postureFlow.value

        } catch (e: com.voxmachinaaudio.player.heretical.dsd.DstSeekCancelled) {
            // DstSeekCancelled is a subclass of DstDecodeFailure —
            // caught FIRST (most-specific). Full dev detail is in logcat; user sees clean copy.
            Log.e(TAG, "start: session error during audio write", e)
            outcome = SessionOutcome.ERROR
            errorMessage = "The Engine was interrupted while seeking in this track."
        } catch (e: com.voxmachinaaudio.player.heretical.dsd.DstDecodeFailure) {
            // DST decode failure. DstSeekCancelled handled above.
            // Full dev detail (class.method prefix + native code) is in logcat; never surfaces.
            Log.e(TAG, "start: session error during audio write", e)
            outcome = SessionOutcome.ERROR
            errorMessage = "The Engine could not decode this DST track."
        } catch (e: com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdNativeException) {
            // WavPack-DSD decode failure — native message is
            // developer-register; clean user copy replaces it.
            Log.e(TAG, "start: session error during audio write", e)
            outcome = SessionOutcome.ERROR
            errorMessage = "The Engine could not decode this WavPack-DSD track."
        } catch (e: Exception) {
            Log.e(TAG, "start: session error during audio write", e)
            outcome = SessionOutcome.ERROR
            errorMessage = e.message ?: e.javaClass.simpleName
        } finally {
            // RELEASE the AudioTrack. sink.stop()
            // only quiesces (STOPPED state); it does NOT call AudioTrack.release(). Only
            // sink.close() releases the native track AND removes the routing listener, so this
            // is the single call that prevents a per-track-transition AudioTrack leak (which
            // exhausts AudioFlinger → createTrack NO_MEMORY → playback death). Guarded so an
            // escaping release() cannot starve the source/wake-lock releases below it (the
            // decoder/FD teardown) — mirrors the AAudio sibling
            // (HereticalAAudioStreamingSession.start's finally).
            join?.let {
                // A song that played to its end has been written whole and will be heard. A stopped one moves nothing.
                if (!stopRequested && outcome == SessionOutcome.COMPLETED) {
                    publishFilterModes(Long.MAX_VALUE)
                    hearNext(it, Long.MAX_VALUE)
                }
                // A skip still pending is given up: the song the queue names starts from its beginning. A lost output
                // starts nothing.
                val lost = writeFailed && !stopRequested
                val pending = it.closeSkips(takeExit = !lost)
                skipDropped = lost && pending
                val skipping = pending && !lost
                it.end()
                noteCrossfadeAudible(false)
                if ((skipping || it.restartHeard) && !stopRequested) {
                    restartAtFrames = if (skipping) 0L else playbackHeadPositionFrames()
                }
            }

            try { sink.close() } catch (t: Throwable) {
                Log.w(TAG, "start: sink.close() threw — proceeding to source/wake-lock release", t)
            }
            // Close BOTH the top source AND the resampler-unowned base sub-chain.
            // source.close() propagates pcmSource2 → gainStage → effects chain → ironFurnace (HotSwappableResamplerSource),
            // which by contract does NOT close its `inner`. sessionSource IS that inner (DSP chain →
            // channel-conform → native decoder). Without this second close the FlacDecoderWrapper /
            // FfmpegDecoderWrapper native handle and dup'd FD leak on every teardown. Each close is
            // guarded independently so one throwing cannot skip the other or the wake-lock release below.
            try { source.close() } catch (t: Throwable) { Log.w(TAG, "start: source.close() threw", t) }
            try { sessionSource?.close() } catch (t: Throwable) { Log.w(TAG, "start: sessionSource.close() threw", t) }

            try {
                if (wakeLock?.isHeld == true) {
                    wakeLock.release()
                    Log.d(TAG, "start: wake lock released")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "start: wake lock release threw", t)
            }

            val terminal = outcome ?: SessionOutcome.CANCELLED
            outcome = terminal
            _state.value = when (terminal) {
                SessionOutcome.COMPLETED -> SessionState.COMPLETED
                SessionOutcome.CANCELLED -> SessionState.CANCELLED
                SessionOutcome.ERROR -> SessionState.ERROR
            }

            Log.d(TAG, "start: session ended — outcome=$terminal " +
                "framesWritten=$framesWritten / $targetFrames " +
                "sourceExhausted=${source.isExhausted}")

            // dispatchEvent is NOT called from here: HereticalLifecycleManager.launchSession
            // calls onComplete(event) after start() returns, the single dispatch path.
            // Dispatching from both sites would fire SessionCompleted twice, triggering
            // double auto-advance (one queue-advance per dispatch).
        }
    }

    /**
     * The DSP chain's upstream content has ended; false with no chain (a pass-through). Once true the loop is no longer bound by
     * targetFrames: it runs on to the outer source's end so the room's decay and any resampler's overflow and flush are written.
     */
    private fun chainContentEnded(): Boolean = (join?.writing ?: heard.record).chain?.contentEnded == true

    /**
     * One read of the source. A next song that fails after its commit and before it is heard costs the heard song a
     * restart, not the session an error.
     */
    private inline fun readOrRestart(read: () -> Int): Int = try {
        read()
    } catch (e: Exception) {
        val joining = join
        if (joining == null || !joining.isUnheard) throw e
        Log.w(TAG, "join refused: the next song could not be read", e)
        joining.restartHeard = true
        0
    }

    /**
     * A read of nothing that is not the end, while a next song is staged or committed, waits a bounded time. Returns
     * the wait's start to try again, or null to leave the loop. An expired wait ends the song as usual before the
     * commit, and restarts the heard song after it.
     */
    private fun awaitJoinedSource(sinceNanos: Long): Long? {
        val joining = join ?: return null
        if (stopRequested) return null
        // The head can cross the boundary during the wait.
        val wasJoining = joining.isJoining
        hearNext(joining, headFrames())
        // A wait already started runs its length, also when the next song becomes the heard one in it.
        if (source.isExhausted || (sinceNanos == 0L && !wasJoining) || joining.restartHeard || joining.lapsed) return null
        val now = System.nanoTime()
        val since = if (sinceNanos == 0L) now else sinceNanos
        if (now - since > STARVED_JOIN_LIMIT_NS) {
            Log.w(TAG, "join refused: no audio within the wait")
            if (joining.isUnheard) {
                joining.restartHeard = true
                return null
            }
            // Inside a mix the held tail is still owed: it is played out alone before the song ends.
            return if (crossfade?.abandonMix() == true) since else null
        }
        LockSupport.parkNanos(1_000_000L)
        return since
    }

    /** True while the play head lies within a mix's span: what is heard is two songs. */
    @Volatile var crossfadeAudible = false
        private set

    /** Told, on the pacing thread, when [crossfadeAudible] changes. */
    @Volatile internal var onCrossfadeAudible: (() -> Unit)? = null

    private fun noteCrossfadeAudible(audible: Boolean) {
        if (audible == crossfadeAudible) return
        crossfadeAudible = audible
        onCrossfadeAudible?.invoke()
    }

    /** Move on to the next song once the output has played up to it. */
    private fun hearNext(joining: HereticalJoin, head: Long) {
        val song = joining.hear(head) ?: return
        val previous = heard.record
        val next = song.record
        heard = song
        // The wake lock's cap is counted again from each song.
        try { wakeLock?.acquire(WAKE_LOCK_PER_SONG_MS) } catch (t: Throwable) { Log.w(TAG, "wake lock renewal threw", t) }
        sink.followOriginDepth(next.originDepthBits)
        onSongHeard?.invoke(previous)
        if (previous.decodeEndWitness?.endedAtShapeChange == true) {
            dispatchEvent(com.voxmachinaaudio.player.heretical.HereticalPipelineEvent.SessionCompleted(0L, endedAtShapeChange = true))
        }
    }

    /**
     * Recover from an AudioTrack DEAD_OBJECT (-6) by
     * recreating the sink's track IN PLACE and resuming at the chunk boundary.
     *
     * Returns true when the sink is live again on the intended device (the caller then re-issues
     * the WHOLE current chunk — a slight repeat is acceptable; a mid-chunk byte-offset resume
     * against a fresh track would click). Returns false when the caller must STOP: the intended
     * output device is GONE, the rebuild could not land on it, or the bounded attempts are
     * exhausted. The recovery NEVER silently re-routes to another device (fidelity-truth) and
     * NEVER re-parks the pacing thread without bound — it checks [stopRequested] at the top of
     * every attempt and every backoff.
     *
     * Runs on the pacing thread; the sink instance is REUSED (its internal AudioTrack is rebuilt
     * via [HereticalAudioTrackSink.recreateForRecovery]), so there is no reference swap and no
     * leak — start()'s finally still closes the same `val sink`.
     */
    private fun recoverDeadAudioTrack(): Boolean {
        // Device-gone guard FIRST — never recreate onto a different (e.g. speaker) device. The
        // injected probe returns false when the pinned device is absent OR the query is
        // indeterminate (safe default = STOP); true on the system-follow path (no pin).
        if (!deviceStillPresentFn()) {
            Log.w(TAG, "recoverDeadAudioTrack: intended output device is gone/indeterminate — " +
                "stopping (no silent re-route to another device)")
            return false
        }
        repeat(DEAD_OBJECT_MAX_ATTEMPTS) { attempt ->
            if (stopRequested) return false
            Log.i(TAG, "recoverDeadAudioTrack: attempt ${attempt + 1}/$DEAD_OBJECT_MAX_ATTEMPTS")

            val recreated = sink.recreateForRecovery(
                btProfile = diagnosticSnapshot.profile,
                btCodecDisplayName = diagnosticSnapshot.codec?.displayName,
            )
            if (recreated.isFailure) {
                Log.w(TAG, "recoverDeadAudioTrack: recreate failed on attempt ${attempt + 1}",
                    recreated.exceptionOrNull())
                if (attempt < DEAD_OBJECT_MAX_ATTEMPTS - 1 && !stopRequested) {
                    LockSupport.parkNanos(DEAD_OBJECT_BACKOFF_NS)
                }
                return@repeat
            }

            // Restore the session's level on the fresh track (the rebuild opens at the sink's
            // construction default; the pacing loop's debounce would otherwise lag by ≤33 ms).
            sink.setVolume(if (gainStage != null) 1.0f else pendingGain)

            // Post-recreate route verification (belt-and-suspenders to the presence probe): if a
            // device was pinned but the fresh track landed on a DIFFERENT known device, AudioFlinger
            // silently re-routed (e.g. to the speaker). Refuse it — close and stop rather than play
            // the wrong endpoint. A null preferredDeviceId is the intentional system-follow path (no
            // pin), where following the current system output is correct, so it is not checked.
            //
            // Abort ONLY on a DEFINITE mismatch (routedId is non-null AND differs). routedDevice is
            // populated asynchronously by the routing listener and can read null in the brief window
            // right after start() — treating that transient null as "wrong device" would falsely
            // burn a recovery attempt. The independent deviceStillPresentFn probe
            // (checked above) is the primary device-gone guard; this check only catches a CONFIRMED
            // re-route to another endpoint.
            val intendedId = sink.preferredDeviceId
            val routedId = sink.routedDevice?.id
            if (intendedId != null && routedId != null && routedId != intendedId) {
                Log.w(TAG, "recoverDeadAudioTrack: fresh track routed to id=$routedId ≠ intended " +
                    "id=$intendedId — refusing the silent re-route; stopping")
                try { sink.close() } catch (_: Throwable) {}
                return false
            }

            Log.i(TAG, "recoverDeadAudioTrack: recovered on attempt ${attempt + 1} " +
                "(routedId=$routedId)")
            // The new track counts from zero. What the lost one still held died with it, a boundary included.
            headBase = writtenFrames
            if (!stopRequested) join?.let { hearNext(it, Long.MAX_VALUE) }
            return true
        }
        Log.w(TAG, "recoverDeadAudioTrack: all $DEAD_OBJECT_MAX_ATTEMPTS attempts exhausted — stopping")
        return false
    }

    /** Signal the session to stop. Idempotent. */
    fun stop() {
        stopRequested = true
        pauseRequested = false
    }

    /** Pause the audio-write loop. */
    fun pause() {
        pauseRequested = true
    }

    /** Resume from paused state. */
    fun resume() {
        pauseRequested = false
    }

    /**
     * Push a fresh [GainState] to the float-domain gain stage.
     *
     * Forwards [state] to [HereticalGainStage.updateGainState], an [AtomicReference] swap applied at the next chunk
     * boundary in the pacing IO thread: no session rebuild, no AudioTrack interaction. With a join attached it goes
     * through the join's level lock, and while a mix is sounding it is kept and applied at the mix's end.
     *
     * No-op when [gainStage] is null (or degraded fallback path).
     */
    fun updateGain(state: GainState) {
        // During a mix the gain stands at the louder of the two levels: a change waits for its end.
        val joining = join
        if (joining != null) joining.updateLevel(state) else gainStage?.updateGainState(state)
    }

    /**
     * Vestigial stub, bypassed by the seek-via-restart path at [HereticalLifecycleManager.seekTo].
     * [HereticalLifecycleManager.seekTo] stops this session and starts a new one at the
     * target frame; this method is never called on the live seek path.
     */
    fun seekTo(framePosition: Long) {
        Log.d(TAG, "seekTo($framePosition): vestigial stub — seek-via-restart handled by HereticalLifecycleManager since V.3.5")
    }

    /** True when [state] is in a terminal state. */
    val isTerminal: Boolean get() = _state.value.isTerminal

    /** The terminal outcome, or null if not yet terminal. */
    fun terminalOutcome(): SessionOutcome? = if (_state.value.isTerminal) outcome else null

    /** Human-readable error message, non-null only when outcome is [SessionOutcome.ERROR]. */
    fun lastError(): String? = errorMessage

    /**
     * Update the gain for this session.
     *
     * The heretical gain stage applies only ReplayGain. DVC and channel balance
     * are OS-level controls (hardware volume; Accessibility audio-balance) and must NOT be
     * applied here — they would double-apply on the Android mixer path.
     *
     * ## Float-domain path ([gainStage] non-null), RG-only
     *
     * The [left]/[right] pair from `GainController.onGainChanged` carries a pre-composed
     * DVC+balance+RG scalar — that composition is irrelevant for heretical. This path is
     * a no-op: RG updates are pushed exclusively via [refreshGain] (on [HereticalLifecycleManager]),
     * which calls [HereticalGainStage.updateGainState] with the new RG-only [GainState].
     *
     * ## Legacy scalar path ([gainStage] null)
     *
     * When no gain stage is wired (or degraded fallback), per-channel gains are
     * collapsed to `max(left, right)` and applied via [AudioTrack.setVolume] through
     * [pendingGain] debounced at ~30 Hz. The legacy path is retained for
     * backward compatibility.
     */
    fun setNativeGain(left: Float, right: Float) {
        val stage = gainStage
        if (stage != null) {
            // Float-domain path is RG-only; DVC/balance are OS-level.
            // setNativeGain carries a pre-composed DVC+balance+RG pair — not consumed.
            // RG updates arrive via refreshGain (HereticalLifecycleManager) → updateGainState instead.
            // No-op on this path.
        } else {
            // Legacy path: collapse to max scalar for AudioTrack.setVolume (Invariant 13).
            pendingGain = left.coerceAtLeast(right)
        }
    }

}
