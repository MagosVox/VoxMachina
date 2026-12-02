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

// Zero engine.* or audio.* imports (charter.H1 hermeticity).
package com.voxmachinaaudio.player.heretical.session

import android.media.AudioDeviceInfo
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import kotlinx.coroutines.flow.StateFlow

/**
 * Internal sealed contract unifying the heretical pipeline's sink implementations.
 *
 * Abstracts both the push-model [HereticalAudioTrackSink] (AudioTrack / AudioFlinger)
 * and the pull-model `HereticalAAudioSink` (AAudio EXCLUSIVE MMAP NOIRQ)
 * behind one symmetric write contract. The pacing thread sees one interface regardless
 * of sink kind.
 *
 * ## Write contract (normative)
 *
 * The pacing thread calls EITHER [writeFloat] OR [writeBytes] depending on
 * [RealizedFormat.bytesPerFrame] and the format-axis flags established at COMMIT
 *. The sink is constructed with one
 * format-of-bytes-per-frame parameter; calling the "wrong" write method for the
 * constructed format throws [IllegalStateException].
 *
 * **On AAudio**: if the SPSC ring is full, the pacing thread blocks on a
 * wake primitive (POSIX unnamed semaphore — `sem_wait`) woken from the data callback
 * after each burst drain. The data callback's only operations are: SPSC index advance
 * (lock-free, release semantics), memcpy from ring to AAudio buffer, single `sem_post`.
 * NO mutex, NO condition variable, NO blocking syscall, NO JVM callback in the
 * callback's hot path.
 *
 * **On AudioTrack**: [writeFloat] / [writeBytes] delegate to `AudioTrack.write()` in
 * blocking mode. Back-pressure is provided by the AudioFlinger buffer fill.
 *
 * ## Close contract (normative)
 *
 * [close] sequence (both implementations):
 *   0. Atomic `closing` flag set to `true`. Subsequent [writeFloat] / [writeBytes]
 *      observe `closing` at entry and return [WriteResult.Closed] without touching the ring.
 *   1. Explicit `sem_post()` on the ring's wake semaphore (AAudio only) — wakes the pacing
 *      thread if blocked in `sem_wait` (ring-full back-pressure). Without this, close
 *      deadlocks when the pacing thread is mid-`sem_wait` at close time.
 *   2. Close-coordination semaphore waits for any in-flight [writeFloat] to complete its
 *      ring memcpy OR return [WriteResult.Closed].
 *   3. SPSC ring flushed (AAudio only — head/tail indices reset).
 *   4. Stream stopped and closed (idempotent via HandleRegistry for AAudio; `AudioTrack.release`
 *      for AudioTrack).
 *   5. [postureFlow]'s backing [kotlinx.coroutines.flow.MutableStateFlow] set to
 *      [HereticalPosture.Closed].
 *   6. Flow's collection scope cancelled.
 *
 * Disconnect-recovery: the disconnect-recovery worker does NOT reuse a closed sink. On
 * DISCONNECTED, the worker constructs a fresh sink. The session-level posture flow is
 * `flatMapLatest` over the current-sink reference, so subscribers see continuous emissions
 * across reopen boundaries without re-subscribing.
 */
internal interface HereticalSink {

    /**
     * Open the sink (construct and initialize the underlying transport).
     *
     * On AudioTrack: constructs the [android.media.AudioTrack] and pins the preferred device.
     * On AAudio: opens the AAudio stream, reads the realized rate/format, returns them.
     *
     * @return [Result.success] with [RealizedFormat] describing the transport as actually
     *   opened by the platform. [RealizedFormat] may differ from the requested format when
     *   the HAL realizes the stream at a different rate or encoding — COMMIT reads these
     *   values and adjusts the narrowing plan accordingly.
     *   [Result.failure] when the underlying stream could not be opened.
     */
    fun open(): Result<RealizedFormat>

    /**
     * Write float PCM frames to the sink.
     *
     * Must only be called when [RealizedFormat.bytesPerFrame] was negotiated for a float
     * encoding (`ENCODING_PCM_FLOAT`). Calling on an integer-encoding sink throws
     * [IllegalStateException].
     *
     * @param frames Interleaved stereo float array (frames × 2 samples).
     * @param frameCount Number of frames to write (NOT samples — the sink multiplies by
     *   channel count internally).
     * @return [WriteResult] describing the outcome.
     */
    fun writeFloat(frames: FloatArray, frameCount: Int): WriteResult

    /**
     * Write packed integer PCM bytes to the sink.
     *
     * Must only be called when [RealizedFormat.bytesPerFrame] was negotiated for an integer
     * encoding (`ENCODING_PCM_16BIT`, `ENCODING_PCM_24BIT_PACKED`, etc.). Calling on a
     * float-encoding sink throws [IllegalStateException].
     *
     * @param bytes Packed PCM byte array.
     * @param offsetInBytes Starting offset within [bytes].
     * @param sizeInBytes Number of bytes to write.
     * @return [WriteResult] describing the outcome.
     */
    fun writeBytes(bytes: ByteArray, offsetInBytes: Int, sizeInBytes: Int): WriteResult

    /**
     * Start transport.
     *
     * On AAudio: calls `AAudioStream_requestStart` then
     * `AAudioStream_waitForStateChange(STARTED, 500 ms timeout)`. Returns [Result.success]
     * when the stream is confirmed STARTED (transition COMPLETED, not merely initiated).
     * The 500 ms timeout is justified (cold-USB DMA-init latency up to
     * ~400 ms; 500 ms clears this with margin inside the 700 ms reconnect window).
     *
     * On AudioTrack: calls [android.media.AudioTrack.play] and registers the routing callback.
     *
     * @return [Result.success] on confirmed start; [Result.failure] on timeout or error.
     */
    fun start(): Result<Unit>

    /**
     * Pause transport. On AudioTrack: calls [android.media.AudioTrack.pause]. On AAudio:
     * calls `AAudioStream_requestPause`. No-op when already paused.
     *
     * @return [Result.success] on success; [Result.failure] on platform error.
     */
    fun pause(): Result<Unit>

    /**
     * Stop transport without releasing the underlying resource. Distinct from [close] — the
     * sink may be restarted via [start] after [stop] on the AudioTrack path. On AAudio,
     * stop is equivalent to close (AAudio streams are not reusable across start/stop without
     * close).
     *
     * @return [Result.success] on success; [Result.failure] on platform error.
     */
    fun stop(): Result<Unit>

    /**
     * Close the sink and release all resources. See class KDoc for the full close sequence.
     *
     * Idempotent: calling [close] on an already-closed sink is a safe no-op.
     * After [close] returns, [writeFloat] / [writeBytes] return [WriteResult.Closed].
     */
    fun close()

    /**
     * The [AudioDeviceInfo] of the currently routed output device, as witnessed from the
     * platform after [start]. Null before [start] or when the platform does not expose a
     * routed device (rare HAL edge case).
     *
     * Updated live via `AudioRouting.OnRoutingChangedListener` (AudioTrack) or the
     * AAudio device-change callback (AAudio path).
     */
    val routedDevice: AudioDeviceInfo?

    /**
     * Live posture emissions for this sink's session.
     *
     * Emits:
     * - [HereticalPosture.Selecting] at construction on the **PENITENT path only** — the
     *   pre-open decision phase before `HereticalAAudioSink` attempts EXCLUSIVE.
     *   On the **HERETICAL path**, [HereticalPosture.Resigned] is emitted immediately at
     *   construction (`HereticalAudioTrackSink` has no pre-open decision phase).
     * - [HereticalPosture.Resigned] after [open] completes on the HERETICAL path (AudioTrack).
     * - [HereticalPosture.PenitentGranted] after a confirmed EXCLUSIVE-tier STARTED stream under `PENITENT`.
     * - [HereticalPosture.PenitentNative] after a confirmed SHARED-tier rate-honored STARTED stream
     *   under `PENITENT` (native passthrough — accepted, but not an exclusive binding).
     * - [HereticalPosture.PenitentDenied] when the native petition is refused or lost.
     * - [HereticalPosture.Reconnecting] while the reconnect worker is in flight.
     * - [HereticalPosture.Closed] at [close].
     *
     * Subscribers using `.collect` receive [kotlinx.coroutines.CancellationException] after
     * observing [HereticalPosture.Closed]. Subscribers reading `.value` after [close] observe
     * [HereticalPosture.Closed].
     */
    val postureFlow: StateFlow<HereticalPosture>
}

/**
 * The transport as actually realized by the platform at [HereticalSink.open] time.
 *
 * May differ from the requested format. COMMIT reads these values, re-derives the
 * [com.voxmachinaaudio.player.heretical.diagnostics.Transformation], and adjusts
 * the narrowing plan.
 *
 * @param sampleRateHz Realized sample rate in Hz as reported by the platform.
 * @param encoding Realized encoding constant (e.g. [android.media.AudioFormat.ENCODING_PCM_FLOAT],
 *   [android.media.AudioFormat.ENCODING_PCM_16BIT]).
 * @param sharingMode Realized sharing mode constant (e.g. `AAUDIO_SHARING_MODE_EXCLUSIVE`
 *   for the AAudio path; a sentinel for the AudioTrack path which is always shared-mixer).
 * @param bytesPerFrame Bytes per stereo frame at the realized encoding (e.g. 8 for float,
 *   4 for i16). Used by the pacing loop for write-size computation.
 * @param performanceMode Realized AAudio performance mode (LOW_LATENCY=12 / POWER_SAVING=11 /
 *   NONE=10), or 0 = not-applicable on non-AAudio (AudioTrack) paths.
 *   An ASSERTED-register witness for the GRANTED Pipeline Card — a realized
 *   LOW_LATENCY stream may still be FastMixer-served, so it NEVER proves mixer bypass (C2 axiom).
 *   The AudioTrack fallback leaves this 0; its AUDIOTRACK stage discloses the mixer directly.
 * @param frameworkConversion Framework-conversion disqualifier: 0 = unknown / not-applicable
 *   (pre-API-34 or AudioTrack path), 1 = hardware params match realized (no format/rate/channel
 *   conversion at the framework→HAL interface — does NOT prove absence of mixing/effects), 2 =
 *   hardware params diverge (framework IS converting → the mixer is definitively in the path; a
 *   WITNESSED-NEGATIVE). Read by the GRANTED Pipeline Card.
 */
internal data class RealizedFormat(
    val sampleRateHz: Int,
    val encoding: Int,
    val sharingMode: Int,
    val bytesPerFrame: Int,
    val performanceMode: Int = 0,
    val frameworkConversion: Int = 0,
    // The hardware-endpoint rate (Hz) and RAW
    // aaudio_format_t (API 34+; 0 = unknown / pre-34). Trailing defaults — inert for the AudioTrack /
    // DSD sinks, which never populate them. Translated to an AudioFormat ENCODING_* at COMMIT.
    val hardwareSampleRateHz: Int = 0,
    val hardwareFormat: Int = 0,
)

/**
 * Result type for [HereticalSink.writeFloat] and [HereticalSink.writeBytes].
 *
 * Replaces the raw [Int] return of the [HereticalAudioTrackSink] write methods.
 *
 * **AudioTrack `Int` → [WriteResult] mapping:**
 * - Positive `Int` (frames written) → [Consumed(frameCount)]
 * - `AudioTrack.ERROR_INVALID_OPERATION` (−3) / `ERROR_BAD_VALUE` (−2) /
 *   `ERROR_DEAD_OBJECT` (−6) → [Error(code)]
 * - Short writes in blocking mode → re-enter; persistent short → [Error]
 */
internal sealed interface WriteResult {

    /**
     * The write succeeded. [frameCount] frames were consumed by the sink.
     *
     * @param frameCount Number of frames consumed (positive).
     */
    data class Consumed(val frameCount: Int) : WriteResult

    /**
     * The sink was closed while the write was in progress or at entry. The pacing thread
     * MUST observe this return and exit its loop cleanly — no further write attempts.
     */
    data object Closed : WriteResult

    /**
     * The sink is reconnecting (AAudio path only). The pacing thread MUST drop the current
     * frames and resync to live wall-clock on reconnect success. No retry; the reconnect
     * worker will signal readiness via [postureFlow] when the new sink is established.
     */
    data object Reconnecting : WriteResult

    /**
     * A non-recoverable platform error. The session should abort.
     *
     * @param code Raw platform error code (negative AudioTrack error constant or AAudio
     *   error code). Named in the [HereticalPosture.PenitentDenied] emission that follows.
     */
    data class Error(val code: Int) : WriteResult
}
