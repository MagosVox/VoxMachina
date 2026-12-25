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

package com.voxmachinaaudio.player.audio

/**
 * Thin JNI bridge to the native USB isochronous transport.
 *
 * No arithmetic. No policy. No diagnostics formatting.
 * Only loads the library and exposes native methods.
 *
 * Sub-charter Law Tr4: JNI diagnostics are not consumer APIs.
 * Index constants and [nativeGetDiagnosticsArray] are internal to
 * [NativeUsbByteSink] only. No consumer may access them directly.
 */
internal object UsbIsoJniBridge {

    @Volatile
    private var loaded = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                System.loadLibrary("voxmachina_secundus_transport")
                loaded = true
            }
        }
    }

    @JvmStatic
    external fun nativeOpenIsoOutput(
        deviceFd: Int,
        interfaceNumber: Int,
        alternateSetting: Int,
        endpointAddress: Int,
        feedbackEndpointAddress: Int,
        feedbackMaxPacketSize: Int,
        feedbackEndpointInterval: Int,
        endpointSyncType: Int,
        maxPacketSize: Int,
        sampleRateHz: Int,
        channelCount: Int,
        subslotSize: Int,
        bytesPerFrame: Int,
        endpointInterval: Int,
        packetRateHz: Int,
        feedbackPacketSize: Int,
        clockSourceId: Int,
        acInterfaceNumber: Int,
        /** Budget-derived in-flight cap in ms; native clamps it to [1, kMaxInflightMs] (100, every sync type). */
        maxInflightMs: Int,
        /** The Reservoir Depth slider's ring size in bytes. 0 = the stream's default.
         *  Sized by native ReservoirCapacityFor. */
        reservoirCapacityOverrideBytes: Int,
        /** Living Gain: pipeline domain for gain applicability. 0=PCM, 1=DoP, 2=DSD_NATIVE. */
        pipelineDomain: Int,
        /** Living Gain: 8 / 16 = MSB-justified sub-resolution shift (S24_IN_32 / S16_IN_4BYTE_SUBSLOT); NEGATIVE -N = LSB-justified, N effective bits (S24_IN_32_LSB: -24); 0 otherwise. Never used as a Kotlin shift. */
        gainShiftBits: Int,
        /** Sealed Witness Phase II: CRC integrity eligibility. 1 for INTEGER_PASSTHROUGH/DSD_NATIVE, 0 otherwise. */
        integrityEligible: Int,
        /** Ledger: Kotlin formatted-output chunk size in bytes for checkpoint boundary-split.
         *  0 = no checkpointing (non-eligible sessions). */
        integrityCheckpointInterval: Int,
        /** Dwell after SET_INTERFACE alt=N (mirrors Linux QUIRK_FLAG_IFACE_DELAY). */
        postSetInterfaceDelayMs: Int,
        /** SET_INTERFACE attempt count; the errnos in the native `ClassifySetInterfaceErrno` (`set_interface_retry.h`) are retried with growing waits, ETIMEDOUT at most once per walk (the alt-0 bounce spends that allowance only when it timed out). */
        setInterfaceRetryCount: Int,
        /** Pre-open alt-0 bounce (mirrors Linux usb_reset_interface()). */
        forceIfaceReset: Boolean,
        /** 1 when this session's clock
         *  readback matched the requested rate (see [computeFeedbackDiscoveryPermitted]
         *  in `PacedStreamingSession.kt`, the sole boundary enforcing it), 0
         *  otherwise. Native default (0/absent) is NOT_PERMITTED — a discovered
         *  interpretation shift is never attempted for a readback-null session. */
        feedbackDiscoveryPermitted: Int,
        /** Capture interface number of the answering source (the playback alt's implicit-feedback partner); -1 when the mode is not armed. */
        captureInterfaceNumber: Int,
        /** Capture alt chosen by the capacity rule; -1 when not armed. */
        captureAlternateSetting: Int,
        /** Capture IN endpoint address (bit 7 set); -1 when not armed. */
        captureEndpointAddress: Int,
        /** The chosen capture alt's `wMaxPacketSize`, normalized to bytes per service interval; 0 when not armed. */
        captureMaxPacketSize: Int,
        /** The chosen capture alt's bytes per frame (subslot size x channels); 0 when not armed. */
        captureBytesPerFrame: Int,
        /** 1 only when the session armed the answering mode (source present, capacity rule passed at this rate,
         *  capture claim succeeded), 0 otherwise. Native reads it as `== 1`, so any other value fails closed,
         *  and it additionally requires complete capture geometry above before it selects the capture alt. */
        answeringPermitted: Int,
    ): Boolean

    @JvmStatic
    external fun nativeWriteIsoOutput(
        pcmBytes: ByteArray,
        offset: Int,
        length: Int,
        timeoutMs: Int,
    ): Int

    @JvmStatic
    external fun nativeWriteDsdDopOutput(
        rawDsd: ByteArray,
        dsdByteCount: Int,
        channelCount: Int,
        reverseBits: Boolean,
    ): Int

    @JvmStatic
    external fun nativeResetDopMarker(even: Boolean)

    /** Living Gain: set post-reservoir gain factors per channel.
     *  Thread-safe — two atomic writes in native. Scalar DVC (no balance) sets both
     *  halves equal; Channel Balance composes (DVC × ducking × balance_left) into
     *  the left value and (DVC × ducking × balance_right) into the right value.
     *  For mono playback the right value is unused (the Kotlin side is responsible
     *  for not composing balance into mono sessions). */
    @JvmStatic
    external fun nativeSetGain(linearGainLeft: Float, linearGainRight: Float)

    /** Live write of the audio-focus duck as a linear scale (lock-free atomic store). The native bound is `ceiling x scale / max(gL, gR)`, so the duck is applied in full after the normalization bound. Non-finite, <= 0 or > 1 sanitizes to 1.0 natively; open and reset restore 1.0. */
    @JvmStatic
    external fun nativeSetDuckScale(scale: Float)

    // ---- The normalization factor, split from the lever pair ----

    /** Live write of the normalization pair: the factor (one scalar, both channels) and its linear ceiling (`FLT_MAX` = none), one unit natively (the bound is `min(factor, ceiling / max(gL, gR))`). Thread-safe — atomic store. Sanitized natively: a finite factor <= 0 floors to 1e-5; a non-finite factor, and a non-finite, non-positive or overflowing ceiling, go to unity (1.0). */
    @JvmStatic
    external fun nativeSetNormalization(factor: Float, ceiling: Float)

    /** Stage the factor behind the bytes already in the reservoir: it takes effect, byte-exact,
     *  on the first byte written AFTER this call — the same cursor [nativeSetBoundaryMarker]
     *  records. Takes the transport mutex exactly as the marker does, and reads the written
     *  cursor under the reservoir mutex nested inside it.
     *
     *  Pacing-thread contract: the stage runs on the pacing thread inside the §TR6(a)
     *  commitCallback, BEFORE [nativeSetBoundaryMarker], under the same written-cursor value
     *  (the pacing thread is the only appender and it is inside the callback), so the two
     *  thresholds are equal. Sanitized natively as [nativeSetNormalization] (a finite factor <= 0 floors to 1e-5; non-finite factors and the ceiling go to unity).
     *
     *  When the newest pending entry still sits ahead of the written cursor (the skip's unplaced entry, or a moved
     *  natural entry), the stage first relocates that entry to this threshold and sets its moved bit; nothing is refused. */
    @JvmStatic
    external fun nativeStageNormalizationAtBoundary(factor: Float, ceiling: Float)

    /** Overwrite the NEWEST staged factor (re-levels the incoming track only); a live write
     *  when nothing is staged. The newest entry may sit ahead of the written cursor (the skip's unplaced entry, or a moved
     *  natural entry): the write reaches it there and leaves its threshold and moved bit as they are. */
    @JvmStatic
    external fun nativeUpdatePendingNormalization(factor: Float, ceiling: Float)

    /** moves the NEWEST pending entry, which must be the unplaced entry or sit at the written
     *  cursor, to [deltaFrames] frames past the written cursor, and sets its moved bit. Returns [deltaFrames], or -1, with
     *  nothing changed, when the FIFO is empty, the newest entry is neither, [deltaFrames] < 0, or the offset would overflow.
     *  The caller's float law follows this return, never its request. Both callers run on the pacing thread while the written
     *  cursor is the mix's first byte, so 0 places the entry there and the crossfade's length places it at the crossfade's last byte. */
    @JvmStatic
    external fun nativeMoveNewestPendingNormalization(deltaFrames: Long): Long

    @JvmStatic
    external fun nativeHaltIsoSubmissions()

    @JvmStatic
    external fun nativeSetSetCurResult(succeeded: Boolean)

    @JvmStatic
    external fun nativeCloseIsoOutput(): Boolean

    @JvmStatic
    external fun nativeGetLastError(): String

    /**
     * Returns structured diagnostic array.
     * Array length is [DIAG_ARRAY_LENGTH].
     * Use index constants from companion object — never raw indices.
     * This method is internal to [NativeUsbByteSink] only.
     * Sub-charter Law Tr4: JNI diagnostics are not consumer APIs.
     */
    @JvmStatic
    external fun nativeGetDiagnosticsArray(): LongArray?

    /** Sealed Witness: read native integrity CRC values (lock-free).
     *  Returns a 10-long array — see
     *  [com.voxmachinaaudio.player.audio.diagnostics.NativeIntegritySnapshot]
     *  for the named index mapping (index 6 is the live
     *  generation, index 9 is the checkpoint snapshot's own generation).
     *  Internal to [NativeUsbByteSink] only. */
    @JvmStatic
    external fun nativeGetIntegrityCrcs(): LongArray?

    /** Sealed Witness Phase II: arm CRC accumulation after pre-roll silence.
     *  Called once per session before first content chunk. Without this,
     *  pre-roll silence bytes contaminate the native transport CRC. */
    @JvmStatic
    external fun nativeArmIntegrityCrcs()

    /** §TR6(c) — Sealed Witness drain-swap generation bump.
     *  Takes g_reservoir.mutex to read cumulative_written coherently with
     *  AppendToReservoir; sets the arm watermark to cumulative_written (drain
     *  units; the reservoir fill is not read and the drain cursor
     *  g_cumulative_drained_bytes is not touched); resets all CRC/counter state;
     *  increments generation with release ordering.
     *  Returns the new generation value atomically — no separate read race. */
    @JvmStatic
    external fun nativeBumpIntegrityGeneration(): Int

    /** Set the session-class discriminator for per-channel L/R CRC
     *  accumulation. Call once at session arm for mono-dupe sessions (before the worker
     *  starts). False by default; reset to false at nativeOpenIsoOutput. */
    @JvmStatic
    external fun nativeSetIntegrityMonoDupeSession(monoDupe: Boolean)

    /** Read the L-channel checkpoint CRC snapshot (lock-free).
     *  Returns the CRC value snapshotted at the last checkpoint boundary by the
     *  native worker. Only meaningful for mono-dupe sessions.
     *
     *  The standalone L- and R-channel checkpoint accessors
     *  were REMOVED. The L/R checkpoint CRCs are now folded into
     *  [nativeGetIntegrityCrcs] indices 7 and 8, so all checkpoint-correlated values
     *  are read in one JNI call (closes the phantom-MISMATCH-on-seek tear). */
    // external fun nativeGetCheckpointLChannelCrc(): Long  // removed → nativeGetIntegrityCrcs()[7]
    // external fun nativeGetCheckpointRChannelCrc(): Long  // removed → nativeGetIntegrityCrcs()[8]


    /** Returns current reservoir fill in bytes. 0 if strategy is INLINE. */
    @JvmStatic
    external fun nativeGetReservoirFillBytes(): Int

    /** Bytes that have entered the reservoir, less those a flush or a withdrawal discarded. */
    @JvmStatic
    external fun nativeGetCumulativeWrittenBytes(): Long

    /** Returns the reservoir's capacity in bytes as native holds it (sized once, at open). 0 if no buffer is open. */
    @JvmStatic
    external fun nativeGetReservoirCapacityBytes(): Int

    /** Returns total pipeline depth (reservoir + in-flight) in bytes. */
    @JvmStatic
    external fun nativeGetPipelineDepthBytes(): Int

    /** Returns source-only depth (reservoir + in-flight source bytes; silence excluded).
     *  Consulted by the drain-wait exit. */
    @JvmStatic
    external fun nativeGetSourceDepthBytes(): Int

    /** Returns current in-flight URB count. Diagnostic only (D2 rider on Phase 2 exit). */
    @JvmStatic
    external fun nativeGetInflightUrbCount(): Int

    /** Flushes reservoir and drains in-flight URBs. For seek coordination.
     *  Returns true if all in-flight URBs were successfully drained. */
    @JvmStatic
    external fun nativeFlushReservoir(): Boolean

    /** The T14 cut's step 1 as a withdrawal. Keeps [guardBytes] of
     *  the ring, copies up to [maxBytes] of the bytes beyond the guard into the DIRECT buffer [out], and truncates
     *  the ring at the cut. Returns the bytes copied (> 0); 0 or -1 when nothing was withdrawn, the ring then
     *  FLUSHED as [nativeFlushReservoir] flushes it; -2 when that flush's drain failed.
     *  With [hold] set, a success pushes ONE unplaced entry (threshold [Long.MAX_VALUE], moved clear) instead of an
     *  entry staged at the cut, so nothing promotes at the cut and the guard and prefix play under the live pair. The pair in force
     *  at the cut is written to [cutPairOut] (factor, ceiling), on success only. [cutPairOut] must hold 2 floats, else the withdrawal
     *  is refused (and flushed). The copy is clamped, before any change, at the earliest popped moved entry; a clamped length under
     *  [minBytes] is a non-withdrawal. */
    @JvmStatic
    external fun nativeWithdrawReservoir(
        guardBytes: Int, maxBytes: Int, minBytes: Int, out: java.nio.ByteBuffer, hold: Boolean, cutPairOut: FloatArray,
    ): Int

    /** Sets pause state for silence classification (§TC4). */
    @JvmStatic
    external fun nativeSetPauseState(paused: Boolean)

    /** Sets domain-aware silence byte for native worker fallback (§TC4). */
    @JvmStatic
    external fun nativeSetSilenceByte(silenceByte: Int)

    /**
     * The ring native will hold for this stream, in bytes. A pure call: no state, no
     * transport, no open needed. It runs the same sizing function the open site calls, so the diagnostics readout
     * and the ring cannot differ. [overrideBytes] 0 = the default.
     */
    @JvmStatic
    external fun nativeReservoirCapacityFor(sampleRateHz: Int, bytesPerFrame: Int, overrideBytes: Int): Int

    // There is no nativeSetProducerStarving: its only native reader (the worker's
    // distress detector) does not exist, so no write-only signal crosses the JNI ABI.

    /** Returns transport strategy: 0 = INLINE, 1 = RESERVOIR. */
    @JvmStatic
    external fun nativeGetTransportStrategy(): Int

    /** §SC3: Set 2-frame silence cycle for drain-pause. */
    @JvmStatic
    external fun nativeSetSilencePattern(pattern: ByteArray)

    /** §SC3: Freeze reservoir drain, drain in-flight URBs.
     *  Returns true if all in-flight URBs were successfully drained. */
    @JvmStatic
    external fun nativePauseDrain(): Boolean

    /** §SC3: Resume reservoir drain. */
    @JvmStatic
    external fun nativeResumeDrain()

    /** §SC11: Set boundary marker at current cumulative written bytes. */
    @JvmStatic
    external fun nativeSetBoundaryMarker(epoch: Int)

    /** §SC11: Consume fired boundary events. Returns epoch array, or null if none. */
    @JvmStatic
    external fun nativeConsumeBoundaryEvents(): IntArray?

    /** §SC17: Clear all boundary markers and fired events. */
    @JvmStatic
    external fun nativeClearBoundaryMarkers()

    /** Silent Transit: request 10ms silence tail before transport teardown. */
    @JvmStatic
    external fun nativeRequestGracefulDrain()

    /** returns the native USB worker thread's
     *  Linux TID after the readiness handshake, or -1 if no worker is running.
     *  Caller (PacedStreamingSession) uses this to invoke
     *  Process.setThreadPriority(workerTid, THREAD_PRIORITY_URGENT_AUDIO) cross-thread. */
    @JvmStatic
    external fun nativeGetWorkerThreadTid(): Int

    /** returns wall-clock milliseconds spent
     *  in the native readiness CV wait (excludes mutex-acquisition time).
     *  ~0 = prompt; ~500 = timeout ceiling. */
    @JvmStatic
    external fun nativeGetLastHandshakeWaitMs(): Long

    /** Silent Transit: check if graceful drain silence tail has been fully delivered (bus-confirmed at reap-time). */
    @JvmStatic
    external fun nativeIsGracefulDrainComplete(): Boolean

    // Mirror of native kDiag* constants.
    // Single source of truth: native side defines, Kotlin mirrors.
    // Any change to native constants must be mirrored here.
    // Runtime-only — static config moved to TransportConfig (Law T4).
    // Sub-charter Law Tr2.
    internal const val DIAG_PACKET_LENGTH        = 0
    internal const val DIAG_TOTAL_BYTES_WRITTEN  = 1
    internal const val DIAG_TOTAL_FRAMES_WRITTEN = 2
    internal const val DIAG_WRITE_COUNT          = 3
    internal const val DIAG_FEEDBACK_SUBMITTED   = 4
    internal const val DIAG_FEEDBACK_REAPED      = 5
    internal const val DIAG_FEEDBACK_ANOMALIES   = 6
    internal const val DIAG_FEEDBACK_ACTIVE      = 7
    internal const val DIAG_SET_CUR_OK           = 8
    internal const val DIAG_FEEDBACK_LAST_ERRNO  = 9
    internal const val DIAG_FEEDBACK_RATE        = 10  // Hz × 65536 fixed-point
    internal const val DIAG_FEEDBACK_EMPTY_REAPS = 11  // URBs with actual_length == 0
    // Sovereign Cadence: reservoir diagnostics (indices 12-21)
    internal const val DIAG_TRANSPORT_STRATEGY       = 12  // 0=INLINE, 1=RESERVOIR
    internal const val DIAG_RESERVOIR_FILL_BYTES      = 13
    internal const val DIAG_RESERVOIR_LOW_WATER       = 14
    internal const val DIAG_RESERVOIR_STARVATION      = 15
    internal const val DIAG_STARVATION_SILENCE_FRAMES = 16
    internal const val DIAG_PAUSE_SILENCE_FRAMES      = 17
    internal const val DIAG_SEEK_SILENCE_FRAMES       = 18
    internal const val DIAG_MAX_APPEND_STALL_NS       = 19
    internal const val DIAG_MAX_WORKER_REAP_WAIT_NS   = 20
    internal const val DIAG_MAX_WORKER_SUBMIT_NS      = 21
    internal const val DIAG_TOTAL_WORKER_REAP_WAIT_NS = 22
    internal const val DIAG_WORKER_BACKPRESSURE_COUNT = 23
    internal const val DIAG_FEEDBACK_TRUSTED          = 24
    internal const val DIAG_FEEDBACK_CONVERGENCE      = 25
    // Living Gain: per-channel diagnostic. Replaces the
    // earlier single DIAG_NATIVE_GAIN slot that averaged L/R.
    internal const val DIAG_NATIVE_GAIN_LEFT         = 26  // gain_left × 65536 fixed-point
    internal const val DIAG_NATIVE_GAIN_RIGHT        = 27  // gain_right × 65536 fixed-point
    internal const val DIAG_GRACEFUL_DRAIN_SILENCE_FRAMES = 28
    internal const val DIAG_FEEDBACK_RATE_DEVIATION_PPM = 29
    internal const val DIAG_DRAIN_TIMEOUT_COUNT      = 30
    internal const val DIAG_ISO_FRAME_ERRORS         = 31
    // periodic feedback-interpretation fields.
    internal const val DIAG_FEEDBACK_WIDTH_ARRIVED   = 32
    internal const val DIAG_FEEDBACK_SHIFT           = 33
    internal const val DIAG_FEEDBACK_DISCOVERY_STATE = 34
    // Packets the native sizer cut down to the endpoint maximum.
    internal const val DIAG_PACKET_CLAMP_COUNT       = 35
    // samples the native digital volume control saturated (count-only).
    internal const val DIAG_DVC_CLAMP_COUNT          = 36
    // Answering cause code: 0 off, 1 armed (the drain reads the capture stream), 2 alt refused, 3 allocation failed, 4 submit refused.
    internal const val DIAG_ANSWERING_CAUSE          = 37
    internal const val DIAG_ARRAY_LENGTH             = 38
}
