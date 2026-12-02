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

// Native-DSD pacing session — COPY of HereticalStreamingSession's byte arm, stripped to DSD.
// Zero engine.* or audio.* imports (charter.H1).
// I-USBISO-ISOLATED: no engine.session.PacedStreamingSession, no audio.NativeUsbByteSink imports.
package com.voxmachinaaudio.player.heretical.session

import android.media.AudioTrack
import android.os.PowerManager
import android.os.Process
import android.util.Log
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecShift
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.dsd.HereticalNativeDsdSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.LockSupport

/**
 * Native DSD pacing session.
 *
 * A stripped copy of [HereticalStreamingSession]'s **byte arm** (`:470–508`), adapted for
 * DSD-over-AudioFlinger. The float arm is absent; the sink is concrete-typed to
 * [HereticalDsdAudioTrackSink]. Drain-backpressure is provided free by AudioFlinger's
 * blocking `AudioTrack.write()` call (MODE_STREAM) — no native reservoir, no JNI transport.
 *
 * ## Key differences from HereticalStreamingSession
 *
 * - `bytesPerFrame = channelCount` (DSD U8: 1 byte per channel per byte-rate frame).
 * - `sampleRateHz` = **byte-rate** (bit-clock ÷ 8) — the lifecycle manager's accounting domain.
 * - `playbackHeadPositionFrames()` applies the canonical ÷8 on the SINK TERM only:
 *   `(sink.headPosition_bitclock / 8) + seekBaseFrames`
 * - Chunk size = `clamp(bitClockHz / 100, 4096, 65536)` (~10 ms at bit-clock, not CHUNK_FRAMES).
 * - `sessionSource?.close()` is OMITTED — the DSD chain has no resampler-unowned inner sub-chain;
 *   calling close twice would be a double-close hazard.
 * - `setNativeGain` / `updateGain` / `appendCodecShift` are **no-ops** (DSD arm).
 *   RG cannot apply to a 1-bit bitstream; gain calls are silently ignored.
 * - DEAD_OBJECT recovery + clean-copy error discipline copied verbatim from the byte arm.
 *
 * ## Accounting
 *
 * The `AudioTrack` is built at `bitClockHz`; `getPlaybackHeadPosition()` returns bit-clock frames.
 * `seekBaseFrames` is in byte-rate frames (the lifecycle manager converts ms → frames at byte-rate).
 * So head-position in byte-rate frames = `(sink.headPosition_bitclock / 8) + seekBaseFrames`.
 *
 * ## Hermetic wall (I-HERMETIC)
 *
 * Imports: android.*, kotlin.*, heretical.session.*, heretical.diagnostics.*, heretical.dsd.*,
 * heretical.HereticalPipelineEvent. Zero engine.* or audio.* imports.
 */
internal class HereticalDsdStreamingSession(
    internal val sink: HereticalDsdAudioTrackSink,
    private val source: HereticalNativeDsdSource,
    /** Expected track duration in byte-rate frames. Source exhaustion is the authoritative EOS. */
    private val targetFrames: Long,
    /**
     * Output sample rate = byte-rate (bit-clock ÷ 8).
     * DSD64 → 352,800 Hz; DSD128 → 705,600 Hz; DSD256 → 1,411,200 Hz; DSD512 → 2,822,400 Hz.
     * The lifecycle manager reads this for wake-lock, snapshot cadence, and seek calculations.
     */
    val sampleRateHz: Int,
    /** Bit-clock rate (e.g. 2,822,400 for DSD64). Used to compute chunk size and for log/telemetry. */
    internal val bitClockHz: Int,
    /** Wake lock, acquired before session construction; released in start()'s finally. */
    private val wakeLock: PowerManager.WakeLock?,
    /** Diagnostic snapshot for this session. */
    val diagnosticSnapshot: HereticalDiagnosticsSnapshot,
    /** Probed track duration in ms; -1 when the container did not expose one. */
    val probedDurationMs: Long = -1L,
    /** Event dispatcher — replaces engine event buses. */
    private val dispatchEvent: (HereticalPipelineEvent) -> Unit,
    /**
     * Frame offset (in byte-rate frames) from track start at which playback begins.
     * 0 = beginning. Non-zero on seek-via-restart. See the canonical formula below.
     */
    val seekBaseFrames: Long = 0L,
    /** Covenant-witnessed canonical device key; null for non-USB routes. */
    val resolvedDeviceKey: String? = null,
    /**
     * Posture captured at outcome-determination inside [start], before the teardown
     * `finally` block (mirrors HereticalStreamingSession.terminalPosture).
     */
    @Volatile var terminalPosture: HereticalPosture? = null,
    /** Device-presence probe for DEAD_OBJECT recovery. Default `{ true }` = always-present. */
    private val deviceStillPresentFn: () -> Boolean = { true },
) {

    internal companion object {
        private const val TAG = "HereticalDsdSession"
        private const val PAUSE_PARK_NS = 100_000_000L // 100 ms pause-poll interval
        private const val DEAD_OBJECT_MAX_ATTEMPTS = 3
        private const val DEAD_OBJECT_BACKOFF_NS = 100_000_000L // 100 ms

        /**
         * Compute the DSD write-chunk size in bytes.
         *
         * Target ~10 ms per chunk at the bit-clock rate to keep write-call overhead reasonable
         * without thrashing (DSD512 at CHUNK_FRAMES=4096 would fire ~5000 calls/s at byte-rate).
         *
         * `clamp(bitClockHz / 100, 4096, 65536)`.
         */
        internal fun computeChunkBytes(bitClockHz: Int): Int =
            (bitClockHz / 100).coerceIn(4096, 65536)
    }

    // ── Codec shift (no-op; DSD sessions don't track mid-session codec shifts) ─────

    private val _codecShiftHistory: MutableList<HereticalCodecShift> = CopyOnWriteArrayList()

    /**
     * No-op for DSD (gain/codec calls are silent no-ops on this arm).
     * Retained so the lifecycle manager's fan-out `?.appendCodecShift(shift)` compiles.
     */
    fun appendCodecShift(shift: HereticalCodecShift) {
        // DSD sessions do not track mid-session codec shifts (no BT codec on the DSD path).
        Log.d(TAG, "appendCodecShift: no-op on DSD session (${shift.fromCodec?.displayName} → ${shift.toCodec?.displayName})")
    }

    /** Current diagnostics snapshot — codec shift history is empty on the DSD path. */
    fun currentDiagSnapshot(): HereticalDiagnosticsSnapshot =
        diagnosticSnapshot.copy(codecShiftHistory = _codecShiftHistory.toList())

    /** Live posture flow from the underlying sink. */
    internal val postureFlow: StateFlow<HereticalPosture> get() = sink.postureFlow

    /**
     * Playback head position in byte-rate frames.
     *
     * Canonical formula: `(sink.headPosition_bitclock / 8) + seekBaseFrames`.
     * The ÷8 applies to the SINK TERM ONLY — seekBaseFrames is already in byte-rate frames.
     */
    fun playbackHeadPositionFrames(): Long =
        (sink.headPosition_bitclock / 8L) + seekBaseFrames


    private val _state = MutableStateFlow<SessionState>(SessionState.IDLE)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    @Volatile private var stopRequested = false
    @Volatile private var pauseRequested = false

    private var outcome: SessionOutcome? = null
    private var errorMessage: String? = null

    // ── No-op gain methods (gain cannot touch a 1-bit bitstream) ────────────

    /** No-op: gain cannot be applied to a DSD bitstream (DSD arm). */
    fun setNativeGain(left: Float, right: Float) {
        // DSD bitstream path: float gain is structurally inapplicable. Witness discloses this.
    }

    /** No-op: gain stage does not exist on the DSD arm. */
    fun updateGain(state: GainState) {
        // No float gain stage on the DSD path.
    }

    /** Vestigial stub — seek-via-restart handled by HereticalLifecycleManager. */
    fun seekTo(framePosition: Long) {
        Log.d(TAG, "seekTo($framePosition): vestigial stub — seek-via-restart handled by lifecycle manager")
    }

    /** True when state is terminal. */
    val isTerminal: Boolean get() = _state.value.isTerminal

    /** Terminal outcome, or null if not yet terminal. */
    fun terminalOutcome(): SessionOutcome? = if (_state.value.isTerminal) outcome else null

    /** Human-readable error message; non-null only when outcome is ERROR. */
    fun lastError(): String? = errorMessage

    /**
     * Run the DSD pacing loop.
     *
     * Opens [sink], writes DSD bytes from [source] in drain-backpressure mode until
     * [source.isExhausted], [stopRequested], or [targetFrames] is reached. Returns only
     * after reaching a terminal state. [sink.close()] is called in the `finally` block
     * unconditionally (AudioTrack release discipline).
     *
     * No `sessionSource?.close()` — DSD source chain has no resampler-unowned inner sub-chain
     * (double-close hazard avoided).
     */
    fun start() {
        val bytesPerFrame = sink.bytesPerFrame // = channelCount
        val chunkBytes = computeChunkBytes(bitClockHz)
        val readBuf = ByteArray(chunkBytes)

        var framesWritten = 0L

        try {
            // Stopped before it ever started (a superseded build releases it in place): run only the `finally` release below, which is safe on
            // a sink never opened (close() on a null track only posts Closed) and a source never read. Before the priority raise, so the build's IO thread is
            // never lifted to the audio priority.
            if (stopRequested) return

            // Invariant 9: elevate thread priority FIRST.
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val priority = try { Process.getThreadPriority(Process.myTid()) } catch (_: Throwable) { Int.MIN_VALUE }
            Log.i(TAG, "start: DSD thread priority=$priority bitClockHz=$bitClockHz " +
                "sampleRateHz=$sampleRateHz chunkBytes=$chunkBytes bytesPerFrame=$bytesPerFrame")

            check(_state.value == SessionState.IDLE) {
                "HereticalDsdStreamingSession.start() called from non-IDLE state: ${_state.value}"
            }

            _state.value = SessionState.STREAMING

            // open() failure → abort before write loop.
            val openResult = sink.open()
            if (openResult.isFailure) {
                Log.e(TAG, "start: sink.open() failed — aborting before write loop",
                    openResult.exceptionOrNull())
                outcome = SessionOutcome.ERROR
                errorMessage = "The Engine could not open an audio output for this track."
                return
            }

            // DSD sink has no float gain stage; start() does not set volume.
            val startResult = sink.start()
            if (startResult.isFailure) {
                Log.e(TAG, "start: sink.start() failed - aborting before write loop",
                    startResult.exceptionOrNull())
                outcome = SessionOutcome.ERROR
                errorMessage = "The Engine could not start the selected audio output for this track."
                return
            }

            while (!stopRequested && !source.isExhausted && framesWritten < targetFrames) {

                if (pauseRequested) {
                    if (_state.value != SessionState.PAUSED) {
                        _state.value = SessionState.PAUSED
                        sink.pause()
                    }
                    LockSupport.parkNanos(PAUSE_PARK_NS)
                    continue
                }

                if (_state.value == SessionState.PAUSED) {
                    _state.value = SessionState.STREAMING
                    sink.resumePlayback() // resume playback — audioTrack is private; use the exposed accessor
                }

                val remainingFrames = targetFrames - framesWritten
                val framesToRead = minOf(chunkBytes.toLong() / bytesPerFrame, remainingFrames).toInt()
                val maxBytes = framesToRead * bytesPerFrame

                val bytesRead = source.read(readBuf, 0, maxBytes)
                if (bytesRead <= 0) break

                // ── Drain-paced write loop (Invariant 12 partial-write discipline) ─
                var offsetInBytes = 0
                var remaining = bytesRead
                while (remaining > 0 && !stopRequested) {
                    val written = sink.write(readBuf, offsetInBytes, remaining)
                    if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                        // DEAD_OBJECT (-6) recovery — verbatim from the byte arm.
                        Log.w(TAG, "start: write returned DEAD_OBJECT (-6) — attempting in-place recovery")
                        if (recoverDeadAudioTrack()) {
                            offsetInBytes = 0
                            remaining = bytesRead
                            continue
                        }
                        Log.e(TAG, "start: write DEAD_OBJECT recovery failed/declined — output lost")
                        throw IllegalStateException("The Engine lost the audio output while playing this track.")
                    }
                    if (written < 0) {
                        Log.e(TAG, "start: write() returned error $written — output lost mid-stream")
                        throw IllegalStateException("The Engine lost the audio output while playing this track.")
                    }
                    if (written == 0) {
                        LockSupport.parkNanos(1_000_000L) // 1 ms busy-spin guard
                        continue
                    }
                    offsetInBytes += written
                    remaining -= written
                }

                framesWritten += (bytesRead / bytesPerFrame).toLong()
            }

            outcome = if (stopRequested) SessionOutcome.CANCELLED else SessionOutcome.COMPLETED
            // Capture terminal posture BEFORE finally block calls sink.close() → Closed.
            terminalPosture = sink.postureFlow.value

        } catch (e: com.voxmachinaaudio.player.heretical.dsd.DstSeekCancelled) {
            Log.e(TAG, "start: DstSeekCancelled during DSD write", e)
            outcome = SessionOutcome.ERROR
            errorMessage = "The Engine was interrupted while seeking in this track."
        } catch (e: com.voxmachinaaudio.player.heretical.dsd.DstDecodeFailure) {
            Log.e(TAG, "start: DstDecodeFailure during DSD write", e)
            outcome = SessionOutcome.ERROR
            errorMessage = "The Engine could not decode this DST track."
        } catch (e: com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdNativeException) {
            Log.e(TAG, "start: WavpackDsdNativeException during DSD write", e)
            outcome = SessionOutcome.ERROR
            errorMessage = "The Engine could not decode this WavPack-DSD track."
        } catch (e: Exception) {
            Log.e(TAG, "start: session error during DSD write", e)
            outcome = SessionOutcome.ERROR
            errorMessage = e.message ?: e.javaClass.simpleName
        } finally {
            // Invariant #1: close() releases the AudioTrack.
            // sink.stop() alone does NOT release. Guard mirrors the AudioTrack session sibling.
            try { sink.close() } catch (t: Throwable) {
                Log.w(TAG, "start: sink.close() threw — proceeding to source/wake-lock release", t)
            }
            // Source close: releases the DsdByteReader (file handle / native DST/WVDSD handle).
            // NOTE: sessionSource?.close() is INTENTIONALLY ABSENT — the DSD source chain has
            // no resampler-unowned inner sub-chain. Calling it would be a double-close hazard.
            try { source.close() } catch (t: Throwable) {
                Log.w(TAG, "start: source.close() threw", t)
            }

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

            Log.d(TAG, "start: DSD session ended — outcome=$terminal " +
                "framesWritten=$framesWritten / $targetFrames " +
                "sourceExhausted=${source.isExhausted}")
        }
    }

    /**
     * DEAD_OBJECT (-6) recovery: rebuild the sink's AudioTrack in-place.
     * Mirrors [HereticalStreamingSession.recoverDeadAudioTrack] exactly.
     */
    private fun recoverDeadAudioTrack(): Boolean {
        if (!deviceStillPresentFn()) {
            Log.w(TAG, "recoverDeadAudioTrack: device gone/indeterminate — stopping (no silent re-route)")
            return false
        }
        repeat(DEAD_OBJECT_MAX_ATTEMPTS) { attempt ->
            if (stopRequested) return false
            Log.i(TAG, "recoverDeadAudioTrack: attempt ${attempt + 1}/$DEAD_OBJECT_MAX_ATTEMPTS")

            val recreated = sink.recreateForRecovery()
            if (recreated.isFailure) {
                Log.w(TAG, "recoverDeadAudioTrack: recreate failed on attempt ${attempt + 1}",
                    recreated.exceptionOrNull())
                if (attempt < DEAD_OBJECT_MAX_ATTEMPTS - 1 && !stopRequested) {
                    LockSupport.parkNanos(DEAD_OBJECT_BACKOFF_NS)
                }
                return@repeat
            }

            // Post-recreate route verification (same logic as the PCM sibling).
            // A route violation here (routedId ≠ intendedId) is treated as TERMINAL:
            // the AudioTrack re-routed to a wrong device after recreation — this is a
            // persistent routing policy violation, not a transient dead-object. Returning
            // false immediately without further retries ensures the recovery-attempt budget
            // is not burned on a wrong route that will keep violating on each attempt.
            val intendedId = sink.preferredDeviceId
            val routedId = sink.routedDevice?.id
            if (intendedId != null && routedId != null && routedId != intendedId) {
                Log.w(TAG, "recoverDeadAudioTrack: fresh track routed to id=$routedId ≠ intended " +
                    "id=$intendedId — route violation is TERMINAL; refusing silent re-route; stopping")
                try { sink.close() } catch (_: Throwable) {}
                return false
            }

            Log.i(TAG, "recoverDeadAudioTrack: recovered on attempt ${attempt + 1}")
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

    /** Pause the write loop. */
    fun pause() {
        pauseRequested = true
    }

    /** Resume from paused state. */
    fun resume() {
        pauseRequested = false
    }
}
