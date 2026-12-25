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

// Kotlin wrapper around the native AAudio handle produced by aaudio_sink_jni.cpp.
// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.heretical.session

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.util.Log
import com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.RefusalPhase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Kotlin-side [HereticalSink] implementation for the AAudio native-petition transport.
 *
 * Wraps the native handle ([aaudio_sink_jni.cpp]) via `external fun` JNI bindings.
 * Emits posture through [postureFlow]; the factory drives posture transitions.
 *
 * ## Two accepted native tiers
 *
 * The native open() runs a sequenced `[EXCLUSIVE, SHARED]` petition at the source's native
 * rate and concrete format, and owns **BOTH format AND rate equality** per-mode — it returns ONLY a
 * stream whose realized format AND rate both match the request, or failure. This Kotlin sink owns the
 * **posture/tier decision** + a defensive rate assert + the discovered-rate capture (on the failure
 * path) for the heretical fallback:
 *  - realized rate ≠ requested rate → DECLINE (the realized rate is captured before close for the
 *    heretical resample-fallback target; see [consumeDiscoveredRealizedRate]).
 *  - realized rate == requested rate, sharing == EXCLUSIVE → strongest tier (the factory emits
 *    [HereticalPosture.PenitentGranted] — exclusive/MMAP semantics hold here).
 *  - realized rate == requested rate, sharing == SHARED → native tier (the factory emits
 *    [HereticalPosture.PenitentNative] — native rate, mixer in path, firmware-carried, witnessed only
 *    at this negotiation layer; NOT a mixer-bypass claim).
 *
 * ## Native library loading
 *
 * The companion `init` block calls `System.loadLibrary("voxmachina_secundus_transport")` once
 * at class-load time. [System.loadLibrary] is idempotent — if the library was already loaded by
 * the FLAC bridge the call is a fast no-op. This guard ensures JNI entry points are reachable
 * even when a PENITENT session opens before the first FLAC track loads the library (non-FLAC
 * first-track scenario that would otherwise produce [UnsatisfiedLinkError]).
 *
 * ## Offset-unit contract
 *
 * Per [aaudio_sink_jni.cpp] KDoc:
 * - [nativeWriteFloat]: `offset` parameter is in **FRAMES** (advances by `offset × channelCount` floats).
 * - [nativeWriteBytes]: `offset` parameter is in **BYTES** (advances byte pointer directly).
 *
 * The pacing-loop callers ([writeFloat], [writeBytes]) must honour these units exactly.
 * A non-zero-frame-offset write that passes bytes instead of frames silently corrupts audio.
 *
 * ## WriteResult ordinal contract
 *
 * Native returns:
 * - `0` → [WriteResult.Consumed]
 * - `1` → [WriteResult.Closed]
 * - `2` → [WriteResult.Reconnecting]
 * - `3` → [WriteResult.Error]
 *
 * ## Sharing-mode constant
 *
 * [AAUDIO_SHARING_MODE_EXCLUSIVE] = 0, [AAUDIO_SHARING_MODE_SHARED] = 1 — matches NDK AAudio.h enum declaration order.
 *
 * ## Format constants
 *
 * `AAUDIO_FORMAT_PCM_I16`=1, `AAUDIO_FORMAT_PCM_FLOAT`=2, `AAUDIO_FORMAT_PCM_I24_PACKED`=3,
 * `AAUDIO_FORMAT_PCM_I32`=4 — all raw AAudio format values, NOT [AudioFormat] constants.
 * The petition requests the source's CONCRETE native format (I16 / FLOAT,
 * and I24_PACKED / I32 where the source is 24/32-bit) — NOT `AAUDIO_FORMAT_UNSPECIFIED`. A concrete
 * request makes the format half of the witness gate non-vacuous: native rejects any open whose
 * REALIZED format diverges from the request. [AudioFormat.ENCODING_PCM_24BIT_PACKED] and
 * [AudioFormat.ENCODING_PCM_32BIT] are API 31+; guarded behind `Build.VERSION.SDK_INT >= 31` before
 * any reference.
 *
 * ## Charter PE2 compliance
 *
 * [deviceId] is always > 0 — enforced at the [open] call site (the factory resolves
 * [routedDevice] before constructing this sink). The native guard at JNI entry returns 0 on
 * `deviceId ≤ 0`, producing [Result.failure] at [open].
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1).
 */
internal class HereticalAAudioSink(
    /**
     * Requested sample rate in Hz. The PENITENT path requests the source rate (not a
     * hardcoded 48 kHz) so hi-res sources at 96k/192k/etc. can confirm passthrough. The HAL may
     * still realize at a different rate — COMMIT reads the realized rate via [getSampleRate] and
     * either confirms passthrough (rate matched) or builds the float output chain at the realized
     * rate (rate diverged — the resampler is born at the realized
     * rate via buildOutputChain, not retargeted after the fact).
     */
    private val requestedSampleRateHz: Int,
    /**
     * Requested AAudio format constant — the source's CONCRETE native format:
     * one of [AAUDIO_FORMAT_PCM_I16]=1, [AAUDIO_FORMAT_PCM_FLOAT]=2, [AAUDIO_FORMAT_PCM_I24_PACKED]=3,
     * or [AAUDIO_FORMAT_PCM_I32]=4. The petition requests the real format directly (NOT
     * `AAUDIO_FORMAT_UNSPECIFIED`) so the realized-format equality check is a genuine witness — a
     * 24-bit source realized as I16 is a MISS, not a silent pass.
     */
    private val requestedFormat: Int,
    /** Stereo channel count (always 2 on the heretical pipeline). */
    private val channelCount: Int,
    /** AudioDeviceInfo.getId() of the target output device. Must be > 0 (Charter PE2). */
    private val deviceId: Int,
    /**
     * For a FLOAT output, the integer depth the signal ORIGINATED at (source
     * truth; 0 = float origin / unknown / DSD). The reconnect worker passes the SAME value to the fresh sink.
     */
    private val originDepthBits: Int = 0,
) : HereticalSink {

    companion object {
        private const val TAG = "HereticalAAudioSink"

        /**
         * Ensure the native transport library is loaded before any JNI call on this class.
         *
         * The `voxmachina_secundus_transport` library is normally loaded by the FLAC bridge
         * on the heretical path before any [HereticalAAudioSink] is constructed. However, when
         * a PENITENT session is the first session for a non-FLAC track, the FLAC bridge has not
         * yet fired and the library may be unloaded. [System.loadLibrary] is idempotent — the
         * second call on an already-loaded library is a no-op. Placing it here ensures the JNI
         * entry points are always reachable regardless of which track opened first.
         */
        init {
            System.loadLibrary("voxmachina_secundus_transport")
        }

        // WriteResult ordinal constants (must match aaudio_sink_jni.cpp kWrite* constants).
        private const val ORDINAL_CONSUMED     = 0
        private const val ORDINAL_CLOSED       = 1
        private const val ORDINAL_RECONNECTING = 2
        private const val ORDINAL_ERROR        = 3

        // AAudio sharing-mode constants — NDK AAudio.h enum declaration order
        // (EXCLUSIVE declared first = 0, SHARED second = 1). Raw NDK values;
        // nativeGetSharingMode returns them unremapped.
        const val AAUDIO_SHARING_MODE_EXCLUSIVE = 0
        const val AAUDIO_SHARING_MODE_SHARED    = 1

        /**
         * Recommended timeout for [drainToEmpty].
         * 150 ms ring + 2 AudioFlinger periods (~40 ms) + dead-HAL safety = 300 ms.
         * Mirrors the native kEofDrainTimeoutMs constant in aaudio_sink.h.
         */
        const val EOF_DRAIN_TIMEOUT_MS: Int = 300

        // AAudio format constants (matching AAudio.h — passed via AAudioRequest.encoding).
        // NOT AudioFormat.ENCODING_* constants; these are raw AAudio enum values.
        // NDK aaudio.h truth (UNSPECIFIED=0, I16=1, FLOAT=2, I24_PACKED=3, I32=4).
        const val AAUDIO_FORMAT_PCM_I16        = 1
        const val AAUDIO_FORMAT_PCM_FLOAT      = 2
        // I24_PACKED and I32 are API 31+ in the NDK and in AudioFormat. The integer values
        // match AAudio.h and are safe to use as request / comparison constants on all API levels
        // because the AAudio native open call only acts on them at runtime (device build) and
        // the Kotlin side gates translation behind Build.VERSION.SDK_INT >= 31.
        const val AAUDIO_FORMAT_PCM_I24_PACKED = 3
        const val AAUDIO_FORMAT_PCM_I32        = 4

        /**
         * Clear the native process-lifetime route-outcome cache.
         *
         * The sequenced `[EXCLUSIVE, SHARED]` petition consults a per-route outcome cache keyed
         * on `(deviceId, sourceRate, sourceFormat)` so track 2+ skips straight to the winning mode. The
         * native deviceId guard auto-flushes only when the petitioned deviceId CHANGES; a different
         * physical device behind the SAME `AudioDeviceInfo.getId()` (route swap / re-plug reuse) is the
         * session boundary's responsibility to clear. Call this on a mid-session route change / session-
         * boundary sink demotion (the `swapSink` lineage) so a stale outcome cannot mis-route the next
         * petition. Static (process-global cache) — no handle.
         */
        fun resetRouteCache() = nativeResetRouteCache()

        // NOT @JvmStatic: a plain companion external fun binds to the JNI symbol
        // Java_..._HereticalAAudioSink_00024Companion_nativeResetRouteCache (see aaudio_sink_jni.cpp).
        // @JvmStatic would relocate the binding to the outer class and break the symbol match.
        private external fun nativeResetRouteCache()
    }


    /** Native sink handle. 0 = not open / closed. */
    private var nativeHandle: Long = 0L

    /**
     * Structured refusal reason for the most recent [open] failure, set deterministically at each
     * failure return so the factory consumes the truth directly instead of re-inferring it from a
     * zeroed handle (the Galaxy-S24-Ultra "internal error at open" lie). Null on success or before the first attempt. Survives the handle being zeroed
     * because it is Kotlin-side state, not a native read.
     *
     * INVARIANT: every `Result.failure` return from [open] MUST assign this first. There
     * are exactly three failure exits — hard native open fail, realized-rate mismatch, unsupported
     * realized format — and all three assign it. [consumeRefusalReason]'s INTERNAL default is reached
     * only if a future exit forgets the assignment.
     */
    private var pendingRefusalReason: AAudioRefusalReason? = null

    /**
     * Realized sample rate discovered on the most recent [open] DECLINE. Captured from the live native stream BEFORE [nativeClose] on the rate-mismatch exit, so
     * the heretical fallback can resample to the rate the petition actually discovered rather than the
     * blind 48 kHz codec fallback. `0` is the CODEC_FALLBACK sentinel (the
     * cached-Neither / hard-open-fail paths return realized rate `0` — never feed 0 Hz to the fallback).
     * Cleared at each [open] entry alongside [pendingRefusalReason].
     */
    private var discoveredRealizedRateHz: Int = 0


    private val _postureFlow = MutableStateFlow<HereticalPosture>(HereticalPosture.Selecting)
    override val postureFlow: StateFlow<HereticalPosture> = _postureFlow.asStateFlow()


    /** Set by the factory after [open] once the native stream is open. */
    override var routedDevice: AudioDeviceInfo? = null
        internal set


    /**
     * Open the AAudio native-petition stream (sequenced `[EXCLUSIVE, SHARED]` + LOW_LATENCY) for this sink.
     *
     * Calls [nativeOpen]; if successful, reads back realized sharing-mode, sample-rate, format,
     * and frames-per-burst via the native getter family. Native owns format AND rate equality
     * per-mode; this method owns the accepted-tier/posture decision + a defensive rate
     * assert (native guarantees realized == requested rate on any success handle).
     *
     * @return [Result.success] with [RealizedFormat] when the native stream opened successfully AND
     *   the realized rate matched the requested source rate — on EITHER the EXCLUSIVE tier
     *   ([RealizedFormat.sharingMode] == [AAUDIO_SHARING_MODE_EXCLUSIVE]) or the SHARED native tier
     *   ([AAUDIO_SHARING_MODE_SHARED]). [Result.failure] otherwise — on a rate mismatch the realized
     *   rate is captured via [consumeDiscoveredRealizedRate] for the heretical resample target; the
     *   factory falls through to [HereticalAudioTrackSink] and emits [HereticalPosture.PenitentDenied].
     */
    override fun open(): Result<RealizedFormat> {
        // Clear any stale reason / discovered rate from a prior attempt so a success or a later exit
        // cannot inherit it.
        pendingRefusalReason = null
        discoveredRealizedRateHz = 0
        val handle = nativeOpen(requestedSampleRateHz, requestedFormat, channelCount, deviceId, originDepthBits)
        if (handle <= 0L) {
            // Hard native open failure OR total-miss (every mode declined on format or rate).
            // The sink is already deleted; the handle-keyed getter cannot reach it.
            //
            // Discovered-rate threading on total-miss:
            //   First check the handle-independent TLS rate channel.  Non-zero means the native
            //   loop ran at least one mode that OPENED and matched FORMAT but was declined on RATE
            //   — that is the realized rate the heretical fallback should resample to.
            //   Zero means a hard open/builder failure or a pure format-miss — fall through to the
            //   existing Other(code)/INTERNAL path.
            val declinedRate = nativeGetLastDeclinedRealizedRate()
            if (declinedRate != 0) {
                discoveredRealizedRateHz = declinedRate
                pendingRefusalReason = AAudioRefusalReason.RATE_NOT_HONORED
                Log.w(TAG, "nativeOpen total-miss: all modes declined — last declined rate=$declinedRate " +
                    "(deviceId=$deviceId requested=$requestedSampleRateHz fmt=$requestedFormat) " +
                    "→ RATE_NOT_HONORED; heretical fallback will resample to discovered rate")
                return Result.failure(
                    IllegalStateException("AAudio all modes declined on rate — last declined rate=$declinedRate")
                )
            }
            // No rate-miss recorded; hard open/builder failure.
            val errorCode = nativeGetSynchronousOpenError()
            pendingRefusalReason = if (errorCode != 0)
                AAudioRefusalReason.Other(errorCode) else AAudioRefusalReason.INTERNAL
            Log.w(TAG, "nativeOpen failed for deviceId=$deviceId sampleRate=$requestedSampleRateHz " +
                "format=$requestedFormat — errorCode=$errorCode reason=$pendingRefusalReason")
            return Result.failure(
                IllegalStateException("AAudio open failed — errorCode=$errorCode")
            )
        }
        nativeHandle = handle

        val sharingMode  = nativeGetSharingMode(handle)
        val realizedRate = nativeGetSampleRate(handle)
        val realizedFmt  = nativeGetFormat(handle)
        val framesPerBurst = nativeGetFramesPerBurst(handle)

        Log.i(TAG, "nativeOpen OK handle=$handle sharingMode=$sharingMode realizedRate=$realizedRate " +
            "realizedFmt=$realizedFmt framesPerBurst=$framesPerBurst")

        // DEFENSIVE ASSERT.
        //
        // Native code owns the per-mode rate gate: the loop rejects any mode whose realized
        // rate != requestedSampleRate_, closes it, and tries the next mode.  A successful nativeOpen
        // (handle > 0) therefore GUARANTEES realizedRate == requestedSampleRateHz by construction.
        // This block is a native-contract-violation detector: if future native regression or a
        // pathological HAL somehow returns a success handle with a mismatched rate, we catch it here
        // rather than silently stamping the session as "native rate."
        //
        // NOTE: discovered rate capture + close are still present here as defensive belt-and-suspenders.
        // In the normal (correct-native) case this branch is unreachable.
        if (realizedRate != requestedSampleRateHz) {
            Log.e(TAG, "NATIVE CONTRACT VIOLATION: nativeOpen returned handle=$handle but " +
                "realizedRate=$realizedRate != requestedSampleRateHz=$requestedSampleRateHz " +
                "(sharingMode=$sharingMode) — native rate guarantee broken; declining defensively")
            discoveredRealizedRateHz = realizedRate
            pendingRefusalReason = AAudioRefusalReason.RATE_NOT_HONORED
            nativeClose(handle)
            nativeHandle = 0L
            return Result.failure(
                IllegalStateException("AAudio native contract violation: realized rate $realizedRate " +
                    "≠ requested $requestedSampleRateHz on success handle — petition declined")
            )
        }

        // Rate matched. BOTH native tiers are accepted from here:
        //   sharingMode == EXCLUSIVE → strongest tier (factory emits PenitentGranted; mixer-bypass
        //                              witnessed at the API layer).
        //   sharingMode == SHARED    → native tier (factory emits PenitentNative; native rate, mixer
        //                              in path, firmware-carried — NOT a bypass claim).
        // The realized sharingMode is carried out in RealizedFormat.sharingMode so the factory chooses
        // the posture.

        // i24/i32 realization is faithfully served on BOTH tiers (i24/i32 native format table
        // + Kotlin encoding map + partial-frame guard). Formats not in the known set below are still
        // denied — mislabeling an unknown format as FLOAT or I16 would corrupt the ring.
        //
        // API-31 guard: AAUDIO_FORMAT_PCM_I24_PACKED and I32 are API 31+ in the NDK. The
        // platform can only realize them on API ≥ 31 hardware. On SDK < 31 these constants will
        // never be returned by the HAL, but we guard the encoding translation defensively anyway
        // so that the AudioFormat.ENCODING_PCM_24BIT_PACKED / ENCODING_PCM_32BIT references
        // (also API 31+) are never reached on older devices.
        val api31OrHigher = android.os.Build.VERSION.SDK_INT >= 31

        val isKnownFormat = when (realizedFmt) {
            AAUDIO_FORMAT_PCM_FLOAT      -> true
            AAUDIO_FORMAT_PCM_I16        -> true
            AAUDIO_FORMAT_PCM_I24_PACKED -> api31OrHigher  // only accept on API 31+
            AAUDIO_FORMAT_PCM_I32        -> api31OrHigher  // only accept on API 31+
            else                         -> false
        }
        if (!isKnownFormat) {
            // Realized a format we cannot faithfully pack — ABORT. This exit we DO name specifically
            // (INVALID_FORMAT): we directly observed the realized format, so naming it is witnessed
            // truth, not a guess.
            pendingRefusalReason = AAudioRefusalReason.INVALID_FORMAT
            Log.w(TAG, "nativeOpen realized unknown or unsupported format $realizedFmt " +
                "(api31OrHigher=$api31OrHigher) — denying native petition to avoid ring corruption")
            nativeClose(handle)
            nativeHandle = 0L
            return Result.failure(
                IllegalStateException("AAudio realized unsupported format $realizedFmt — petition denied")
            )
        }

        // Convert AAudio format constant → Android AudioFormat encoding constant for RealizedFormat
        // via the single shared translation [aaudioFormatToEncoding] (reused by the hardware-endpoint path; no second mapping). The isKnownFormat gate above
        // (incl. the api31OrHigher check) guarantees a recognized, API-supported format here, so the
        // helper returns non-null; the elvis is a defensive unreachable mirroring the prior error().
        val encodingConst = aaudioFormatToEncoding(realizedFmt)
            ?: error("unreachable — unknown formats denied above")
        // Bytes per sample via the single Kotlin source of truth [bytesPerSampleForAAudioFormat]
        // (shared with swapSink's reconnect revalidation — no drift). Must match native
        // bytesPerSampleForFormat (aaudio_sink.h) exactly: I24_PACKED = 3-byte LE = libFLAC S24_3LE;
        // I32 = 4-byte LE. A native↔Kotlin split (native says 6, Kotlin says 8) would corrupt the ring.
        val bytesPerFrame = channelCount * bytesPerSampleForAAudioFormat(realizedFmt)

        // Witness fields for the GRANTED Pipeline Card.
        // performanceMode is asserted-register; frameworkConversion is a witnessed-negative on API 34+.
        val performanceMode     = nativeGetPerformanceMode(handle)
        val frameworkConversion = nativeGetFrameworkConversion(handle)
        // The hardware-endpoint rate/format (API 34+;
        // 0 = unknown / pre-34) — REPORTED lower-layer witness carried out for the Endpoint Rate row.
        // Format stays RAW aaudio_format_t here; translated once at COMMIT via [aaudioFormatToEncoding].
        val hardwareSampleRate  = nativeGetHardwareSampleRate(handle)
        val hardwareFormat      = nativeGetHardwareFormat(handle)
        return Result.success(
            RealizedFormat(
                sampleRateHz        = realizedRate,
                encoding            = encodingConst,
                sharingMode         = sharingMode,
                bytesPerFrame       = bytesPerFrame,
                performanceMode     = performanceMode,
                frameworkConversion = frameworkConversion,
                hardwareSampleRateHz = hardwareSampleRate,
                hardwareFormat       = hardwareFormat,
            )
        )
    }

    /**
     * Start the AAudio stream and wait up to 500 ms for STARTED confirmation.
     *
     * 500 ms timeout is justified: cold-USB DMA-init latency up to ~400 ms;
     * 500 ms clears this with margin and sits within the disclosed 700 ms reconnect window.
     *
     * @return [Result.success] when the stream reaches STARTED; [Result.failure] on timeout or
     *   native error.
     */
    override fun start(): Result<Unit> {
        val handle = nativeHandle
        if (handle == 0L) return Result.failure(IllegalStateException("start() called on closed sink"))
        val result = nativeStart(handle)
        return if (result == 0) {
            Log.i(TAG, "nativeStart OK handle=$handle")
            Result.success(Unit)
        } else {
            Log.w(TAG, "nativeStart failed handle=$handle result=$result")
            Result.failure(IllegalStateException("AAudio start failed — result=$result"))
        }
    }

    /** Pause the AAudio stream. */
    override fun pause(): Result<Unit> {
        val handle = nativeHandle
        if (handle == 0L) return Result.failure(IllegalStateException("pause() called on closed sink"))
        val result = nativePause(handle)
        return if (result == 0) Result.success(Unit)
        else Result.failure(IllegalStateException("AAudio pause failed — result=$result"))
    }

    /**
     * Stop the AAudio stream (transition to STOPPED). This does NOT release the native handle —
     * [nativeHandle] stays non-zero and the [SinkRegistry] entry remains live. Call [close] to
     * release the native EXCLUSIVE stream. A stopped AAudio stream is not reusable, but it still
     * holds the HAL binding until closed.
     */
    override fun stop(): Result<Unit> {
        val handle = nativeHandle
        if (handle == 0L) return Result.failure(IllegalStateException("stop() called on closed sink"))
        val result = nativeStop(handle)
        return if (result == 0) Result.success(Unit)
        else Result.failure(IllegalStateException("AAudio stop failed — result=$result"))
    }

    /**
     * Close the sink and release native resources.
     *
     * Sequence per [HereticalSink.close] contract:
     * 0. Sets closing flag on native side (subsequent write JNI calls return Closed).
     * 1-3. Native close wakes pacing sem_post, drains in-flight write, flushes SPSC ring.
     * 4. Stream stopped + closed (idempotent via HandleRegistry).
     * 5. [postureFlow] emits [HereticalPosture.Closed].
     *
     * Idempotent: calling on an already-closed sink is a safe no-op.
     */
    override fun close() {
        val handle = nativeHandle
        if (handle == 0L) {
            Log.d(TAG, "close(): already closed — no-op")
            _postureFlow.value = HereticalPosture.Closed
            return
        }
        Log.i(TAG, "close(): closing handle=$handle")
        nativeClose(handle)
        nativeHandle = 0L
        _postureFlow.value = HereticalPosture.Closed
    }


    /**
     * Write [frameCount] float frames from [frames] to the SPSC ring.
     *
     * **OFFSET-UNIT CONTRACT**: [frameCount] is the count of frames to write. The JNI bridge
     * advances by `0 × channelCount` floats (offset is always 0 for the full-buffer write).
     * The pacing loop must pass frame-unit offsets to [nativeWriteFloat], not sample or byte
     * offsets.
     *
     * @param frames Interleaved stereo float array.
     * @param frameCount Number of frames to write.
     */
    override fun writeFloat(frames: FloatArray, frameCount: Int): WriteResult {
        val handle = nativeHandle
        if (handle == 0L) return WriteResult.Closed
        // offset = 0 FRAMES (frame-unit per the JNI contract).
        return ordinalToWriteResult(nativeWriteFloat(handle, frames, 0, frameCount))
    }

    /**
     * Write [sizeInBytes] bytes from [bytes] starting at [offsetInBytes] to the SPSC ring.
     *
     * **OFFSET-UNIT CONTRACT**: [offsetInBytes] is in **BYTES** per the JNI contract.
     * The native bridge advances the byte pointer by [offsetInBytes] directly.
     *
     * @param bytes Packed PCM byte array.
     * @param offsetInBytes Starting offset within [bytes] in bytes.
     * @param sizeInBytes Number of bytes to write.
     */
    override fun writeBytes(bytes: ByteArray, offsetInBytes: Int, sizeInBytes: Int): WriteResult {
        val handle = nativeHandle
        if (handle == 0L) return WriteResult.Closed
        // offsetInBytes is in BYTES (byte-unit per the JNI contract).
        return ordinalToWriteResult(nativeWriteBytes(handle, bytes, offsetInBytes, sizeInBytes))
    }


    /** Returns true if the silent-MMAP watchdog has tripped on this sink. */
    fun isWatchdogTripped(): Boolean {
        val handle = nativeHandle
        return handle != 0L && nativeIsWatchdogTripped(handle)
    }

    /**
     * CAS-acquire the native reconnect flag (`reconnectInFlight_`, false→true). Returns true to
     * EXACTLY ONE caller; all subsequent callers return false until the sink is closed.
     *
     * RETIRED FROM THE RECONNECT PATH:
     * [HereticalReconnectWorker.runReconnect] does not call this. The errorCallback / watchdog
     * already CAS the same native flag to win the signal slot and wake the producer, so a
     * worker-side acquire would always fail and silently abort the reconnect. Reconnect dedup is
     * now owned by the signal layer (`signalReconnectOnce` + capacity-1 `reconnectSignal` + a single
     * sequential `reconnectLaunchJob`). This primitive is retained as a correct, side-effecting CAS
     * but currently has no production caller; excise in a hygiene pass if no use re-emerges.
     */
    fun tryAcquireReconnect(): Boolean {
        val handle = nativeHandle
        return handle != 0L && nativeTryAcquireReconnect(handle)
    }

    /**
     * Returns the last AAudio error code written by the error callback (cross-thread atomic).
     * Distinct from the thread-local same-thread error channel. Returns 0 (AAUDIO_OK) when no
     * error has been signalled on this sink.
     */
    fun lastErrorCode(): Int {
        val handle = nativeHandle
        return if (handle != 0L) nativeGetLastErrorCode(handle) else 0
    }

    /**
     * The structured reason for the most recent [open] failure.
     * Returns [AAudioRefusalReason.INTERNAL] if no reason was recorded — defensively unreachable
     * given [open]'s three-exit invariant. The factory calls this in its open-failure branch
     * instead of inferring from [lastErrorCode] (which reads 0 on the zeroed handle).
     */
    fun consumeRefusalReason(): AAudioRefusalReason =
        pendingRefusalReason ?: AAudioRefusalReason.INTERNAL

    /**
     * The realized sample rate discovered on the most recent [open] DECLINE. Returns the rate the native stream realized at before it was closed on the
     * rate-mismatch exit, so the heretical fallback can resample to it instead of the blind codec
     * fallback. Returns `0` (the CODEC_FALLBACK sentinel) when the decline carried no discovered rate
     * — a hard native open failure, an unsupported-format decline, or a cached-Neither early return,
     * none of which realized a usable rate. Survives the handle being zeroed (Kotlin-side state).
     */
    fun consumeDiscoveredRealizedRate(): Int = discoveredRealizedRateHz


    /**
     * Wait for the HAL to consume all buffered frames from the SPSC ring (EOF-drain).
     *
     * Call this BEFORE [stop] on genuine EOF so the
     * last ~150 ms of audio (deep ring fill) reaches the DAC instead of being truncated.
     *
     * Done-condition is tier-split:
     *   EXCLUSIVE — ring is empty (tail - head == 0, MMAP-level truth).
     *   SHARED    — getFramesRead() >= framesOfferedToRing_ (AAudio FIFO truth; ~20–40 ms
     *               AudioFlinger mixer residual remains, accepted).
     *
     * SILENCE CONTRACT: does NOT feed silence — silence would advance framesOfferedToRing_
     * and trip the Running-phase watchdog. Call ONLY after the producer
     * pacing loop has exited (framesOfferedToRing_ is frozen).
     *
     * [timeoutMs] bounds the wait so a disconnected HAL at EOF cannot hang teardown.
     * The native constant [kEofDrainTimeoutMs] = 300 ms is the recommended value.
     *
     * Sets the native draining_ flag during the wait so any data-callback
     * zero-fills are counted in drainZeroFillCount (not starvation zeroFillCount).
     *
     * EXIT CLASSIFIER (enforced by the caller — [HereticalAAudioStreamingSession.start]):
     *   EOF (genuine source exhaustion, !stopRequested, !aborted)  → call drainToEmpty
     *   cut stream ([StreamCutException][com.voxmachinaaudio.player.heretical.source.StreamCutException]) → call drainToEmpty
     *   any other error                                            → skip (discard)
     *   user-stop ([stopRequested])                                → skip (discard)
     *   seek / reconnect                                           → skip (discard)
     *   ABORT (unexpected WriteResult.Closed)                      → skip (discard)
     */
    fun drainToEmpty(timeoutMs: Int = EOF_DRAIN_TIMEOUT_MS) {
        val handle = nativeHandle
        if (handle == 0L) return
        nativeDrainToEmpty(handle, timeoutMs)
    }

    /**
     * Number of deliberate-drain zero-fills. Distinct from starvation [getZeroFillCount].
     *
     * **Surfacing intentionally deferred** (diagnostic_surface_charter §E1 tracked follow-up):
     * the native split between [getDrainZeroFillCount] and [getZeroFillCount] exists so that
     * end-of-track drain silence is NOT miscounted as starvation when a future diagnostic consumer
     * reads these counters.  No production consumer reads this value today; exposing it on the
     * Pipeline Card or a diagnostic screen is a separately tracked obligation.  The counter is
     * correct and accumulating — it is the *surfacing* that is deferred, not the measurement.
     */
    fun getDrainZeroFillCount(): Long = nativeGetDrainZeroFillCount(nativeHandle)


    // ---- Diagnostic snapshot fields (queried by factory at COMMIT time) ----

    /** Realized sharing mode (0 = EXCLUSIVE, 1 = SHARED — NDK AAudio.h enum order). */
    fun getSharingMode(): Int = nativeGetSharingMode(nativeHandle)

    /** Realized performance mode (LOW_LATENCY=12 / POWER_SAVING=11 / NONE=10). Asserted-register. */
    fun getPerformanceMode(): Int = nativeGetPerformanceMode(nativeHandle)

    /** Framework-conversion disqualifier: 0=unknown(pre-34) 1=matched 2=diverged (witnessed-negative on 2). */
    fun getFrameworkConversion(): Int = nativeGetFrameworkConversion(nativeHandle)

    /** Realized sample rate in Hz as reported by the platform. */
    fun getSampleRate(): Int = nativeGetSampleRate(nativeHandle)

    /** Realized AAudio format constant. */
    fun getFormat(): Int = nativeGetFormat(nativeHandle)

    /** Frames per burst of the AAudio EXCLUSIVE stream. Used for pacing-loop chunk sizing. */
    fun getFramesPerBurst(): Int = nativeGetFramesPerBurst(nativeHandle)

    /** Number of zero-fill events (callback fired with insufficient frames available). */
    fun getZeroFillCount(): Long = nativeGetZeroFillCount(nativeHandle)

    /** Frames offered to the SPSC ring by the producer (pacing thread). Monotonically increasing. */
    fun getFramesOffered(): Long = nativeGetFramesOffered(nativeHandle)

    /** Frames consumed by the AAudio data callback (HAL-reported via AAudioStream_getFramesRead). */
    fun getFramesRead(): Long = nativeGetFramesRead(nativeHandle)


    /** Emit a posture update. Called by the factory on COMMIT and by the reconnect worker. */
    internal fun emitPosture(posture: HereticalPosture) {
        _postureFlow.value = posture
        Log.d(TAG, "emitPosture: $posture")
    }


    private fun ordinalToWriteResult(ordinal: Int): WriteResult = when (ordinal) {
        ORDINAL_CONSUMED     -> WriteResult.Consumed(0)   // frame count not tracked at this layer
        ORDINAL_CLOSED       -> WriteResult.Closed
        ORDINAL_RECONNECTING -> WriteResult.Reconnecting
        else                 -> WriteResult.Error(ordinal)
    }

    // ---- JNI external declarations ----
    // Entry points: Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_native<Op>
    // Library: voxmachina_secundus_transport (already loaded by the FLAC bridge — do NOT loadLibrary again).

    private external fun nativeOpen(sampleRate: Int, format: Int, channelCount: Int, deviceId: Int, originDepthBits: Int): Long
    private external fun nativeStart(handle: Long): Int
    private external fun nativePause(handle: Long): Int
    private external fun nativeStop(handle: Long): Int
    private external fun nativeClose(handle: Long)

    // Write methods — offset-unit contract: writeFloat offset = FRAMES, writeBytes offset = BYTES.
    private external fun nativeWriteFloat(handle: Long, frames: FloatArray, offset: Int, count: Int): Int
    private external fun nativeWriteBytes(handle: Long, bytes: ByteArray, offset: Int, count: Int): Int

    // Primitive getters.
    private external fun nativeGetFramesRead(handle: Long): Long
    private external fun nativeGetFramesOffered(handle: Long): Long
    private external fun nativeGetFramesPerBurst(handle: Long): Int
    private external fun nativeGetSharingMode(handle: Long): Int
    private external fun nativeGetPerformanceMode(handle: Long): Int
    private external fun nativeGetFrameworkConversion(handle: Long): Int
    // Handle-INDEPENDENT: reads this thread's synchronous tls_lastError so a failed nativeOpen
    // (which deleted the sink and returned 0) can still surface its real AAUDIO code.
    private external fun nativeGetSynchronousOpenError(): Int
    // Handle-INDEPENDENT: reads tls_lastDeclinedRealizedRate — the realized rate of the
    // last per-mode rate-miss in native open().  0 = no rate-miss (hard failure or format-only miss);
    // >0 = realized rate that triggered the rate gate (RATE_NOT_HONORED flag).  Valid to call
    // immediately after nativeOpen() returns 0 (before the next nativeOpen call on this thread).
    private external fun nativeGetLastDeclinedRealizedRate(): Int
    private external fun nativeGetSampleRate(handle: Long): Int
    private external fun nativeGetFormat(handle: Long): Int
    // Hardware-endpoint rate/format (API 34+; 0 = unknown).
    private external fun nativeGetHardwareSampleRate(handle: Long): Int
    private external fun nativeGetHardwareFormat(handle: Long): Int
    private external fun nativeGetZeroFillCount(handle: Long): Long
    // EOF drain — blocks until ring empty (EXCLUSIVE) or framesRead >= offered (SHARED).
    private external fun nativeDrainToEmpty(handle: Long, timeoutMs: Int)
    // Deliberate-drain silence counter (distinct from starvation zeroFillCount).
    private external fun nativeGetDrainZeroFillCount(handle: Long): Long
    private external fun nativeIsWatchdogTripped(handle: Long): Boolean
    private external fun nativeTryAcquireReconnect(handle: Long): Boolean
    private external fun nativeGetLastErrorCode(handle: Long): Int
}

/**
 * Translate a raw `aaudio_format_t` constant to its [android.media.AudioFormat] `ENCODING_*` value,
 * or `null` when the format is unrecognized OR unsupported at the running API level.
 *
 * The SINGLE `aaudio_format_t → ENCODING_*` translation.
 * Reused by the realized-format path ([HereticalAAudioSink.open]) AND the hardware-endpoint path
 * (Endpoint Rate row COMMIT population) — no second mapping.
 *
 * Top-level (NOT in the companion) so it is host-testable without triggering the companion's
 * `System.loadLibrary` native init — mirrors the [narrowingSpecFor] precedent. References to the
 * `AAUDIO_FORMAT_*` `const val`s are compile-time-inlined and do NOT load the native library.
 *
 * API-31 guard: [AudioFormat.ENCODING_PCM_24BIT_PACKED] and [AudioFormat.ENCODING_PCM_32BIT] are
 * API 31+ constants. They are safe to *reference* on any SDK (they compile to plain `int` literals,
 * no runtime symbol resolution), so naming them never crashes. The guard prevents those values from
 * being *returned* below SDK 31 — where the platform cannot have realized those formats anyway — so
 * those arms yield `null` instead.
 */
internal fun aaudioFormatToEncoding(aaudioFmt: Int): Int? {
    val api31OrHigher = android.os.Build.VERSION.SDK_INT >= 31
    return when (aaudioFmt) {
        HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT      -> AudioFormat.ENCODING_PCM_FLOAT
        HereticalAAudioSink.AAUDIO_FORMAT_PCM_I16        -> AudioFormat.ENCODING_PCM_16BIT
        HereticalAAudioSink.AAUDIO_FORMAT_PCM_I24_PACKED ->
            if (api31OrHigher) AudioFormat.ENCODING_PCM_24BIT_PACKED else null
        HereticalAAudioSink.AAUDIO_FORMAT_PCM_I32        ->
            if (api31OrHigher) AudioFormat.ENCODING_PCM_32BIT else null
        else                                             -> null
    }
}
