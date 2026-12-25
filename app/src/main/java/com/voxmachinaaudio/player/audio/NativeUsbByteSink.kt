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

import android.util.Log
import com.voxmachinaaudio.player.audio.TransportBudget
import com.voxmachinaaudio.player.audio.source.PipelineDomain

/**
 * Concrete [UsbByteSink] that delegates to the native USB isochronous transport.
 *
 * Validates compatibility with the known-good S24_3LE stereo path,
 * enforces the frame law before every JNI call, and maintains Kotlin-side
 * counters for diagnostics.
 *
 * No transport policy. No decoder logic. No lifecycle logic.
 */
class NativeUsbByteSink : UsbByteSink {

    companion object {
        private const val TAG = "NativeUsbByteSink"

        /** [withdrawReservoir]: the withdrawal was refused before any change; the ring was flushed. */
        const val WITHDRAW_REFUSED = -1

        /** [withdrawReservoir]: the flush that followed a non-withdrawal failed to drain (a wedged transport). */
        const val WITHDRAW_WEDGED = -2

        /** The ring native will hold for this stream: loads the library, then asks native's one sizing function
         *  (the same one the open sizes by), so the diagnostics readout and the ring cannot differ. */
        fun reservoirCapacityFor(sampleRateHz: Int, bytesPerFrame: Int, overrideBytes: Int): Int {
            UsbIsoJniBridge.ensureLoaded()
            return UsbIsoJniBridge.nativeReservoirCapacityFor(sampleRateHz, bytesPerFrame, overrideBytes)
        }
    }

    private var isOpen = false
    private var bytesPerFrame = 0

    /** Budget-derived in-flight cap. Set before [open]. Defaults to [TransportBudget.MAX_INFLIGHT_MS] (100 ms, every sync type). */
    var maxInflightMs: Int = TransportBudget.MAX_INFLIGHT_MS

    /** Reservoir Depth slider's ring size in bytes. Set before [open]. 0 = the stream's default (a null override maps to 0).
     *  Sized by native ReservoirCapacityFor, once, at open. */
    var reservoirCapacityOverrideBytes: Int = 0

    /** Living Gain: pipeline domain for native gain applicability. Set before [open].
     *  0 = PCM (gain applicable), 1 = DoP (skip), 2 = DSD_NATIVE (skip). */
    var pipelineDomain: Int = 0

    /** Living Gain: sub-resolution bit shift for MSB-justified canonical output. Set before [open].
     *  Derived via [PayloadFormat.gainShiftBits]: 8 for S24_IN_32/S16_IN_S24_3LE (1 pad byte at
     *  LSB end), 16 for S16_IN_4BYTE_SUBSLOT (2 pad bytes at LSB end), -24 for S24_IN_32_LSB (NEGATIVE: LSB-justified,
     *  24 effective bits; not a shift), 0 for all other formats. WL-FC2. */
    var gainShiftBits: Int = 0

    /** Sealed Witness Phase II: CRC integrity eligibility. Set before [open].
     *  true for INTEGER_PASSTHROUGH, DSD_NATIVE, and FLOAT32-under-BP+DSD sessions.
     *  FLOAT32-under-BP: armed by SessionFactory when bitPerfect=true AND sourceIsDsd=true —
     *  covers the BP+DSD+DVC decimation path only. BP+mono-on-stereo-DAC (MONO_DUPE_PERMISSIVE)
     *  is excluded; channelDupeMatch is witnessed
     *  per shipped axis.
     *  DoP excluded: DoP traverses the reservoir → worker → ApplyGain path, but
     *  the native CRC accumulation blocks are gated by `g_integrity_eligible = false`
     *  for domain=1. The exclusion is structural: DoP is never assigned
     *  `integrityEligible = true` in SessionFactory. */
    var integrityEligible: Boolean = false

    /** Ledger: Kotlin formatted-output chunk size in bytes for checkpoint boundary-split.
     *  Set before [open]. 0 = no checkpointing (non-eligible sessions). */
    var integrityCheckpointInterval: Int = 0

    /** dwell after SET_INTERFACE alt=N. Set before [open].
     *  Dead default — every construction site overwrites this before [open]; the literal
     *  150 here mirrors PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS, which is
     *  the source of truth. This transport class stays free of a persistence import by
     *  design (its KDoc: "No transport policy. No decoder logic. No lifecycle logic."). */
    var postSetInterfaceDelayMs: Int = 150

    /** SET_INTERFACE attempt count (transient errnos are retried; see the
     *  retry policy). Set before [open]. The literal 5 mirrors
     *  PlaybackStateStore.DEFAULT_SET_INTERFACE_RETRY_COUNT; every SessionFactory site overwrites it. */
    var setInterfaceRetryCount: Int = 5

    /** Pre-open alt-0 bounce. Set before [open]. */
    var forceIfaceReset: Boolean = true

    /** Whether this session's clock
     *  readback matched the requested rate, permitting native feedback
     *  interpretation discovery. Set before [open] from
     *  [computeFeedbackDiscoveryPermitted][com.voxmachinaaudio.player.engine.session.PacedStreamingSession.Companion.computeFeedbackDiscoveryPermitted].
     *  False by default — a discovered shift is never attempted unless
     *  explicitly permitted. */
    var feedbackDiscoveryPermitted: Boolean = false

    /** The capture alt the session resolved once, at the capture claim: non-null only when the profile carries
     *  an answering source, the capacity rule passes at this rate, and the capture interface was claimed.
     *  Set before [open]; null by default. [open] hands native the capture geometry only when this is non-null. */
    var answeringCaptureAlt: AnsweringWitness.CaptureAlt? = null

    /** Why the session left the mode off before native was asked: [AnsweringCause.CAPACITY_MISS] or
     *  [AnsweringCause.CLAIM_REFUSED]; [AnsweringCause.OFF] otherwise. Shown only while native reports OFF. */
    var answeringSessionCause: AnsweringCause = AnsweringCause.OFF

    // Kotlin-side counters
    private var totalBytesWritten = 0L
    private var totalFramesWritten = 0L
    private var writeCount = 0L

    override fun open(
        deviceFd: Int,
        endpointProfile: DescriptorProfile,
        streamSpec: StreamSpec
    ) {
        check(!isOpen) { "Transport is already open." }

        require(streamSpec.channelCount == 2) {
            "Unsupported channel count: ${streamSpec.channelCount}. Only stereo (2) is implemented."
        }

        // Validate format↔subslotSize consistency — Law E1.
        // Exhaustive when — no else arm. New PayloadFormat
        // tokens must add an explicit require arm here; missing arm → compile error.
        when (streamSpec.payloadFormat) {
            PayloadFormat.S16_LE -> {
                require(streamSpec.subslotSize == 2) {
                    "S16_LE requires subslotSize=2, got ${streamSpec.subslotSize}"
                }
            }
            PayloadFormat.S24_3LE -> {
                require(streamSpec.subslotSize == 3) {
                    "S24_3LE requires subslotSize=3, got ${streamSpec.subslotSize}"
                }
            }
            PayloadFormat.S32_LE, PayloadFormat.S24_IN_32, PayloadFormat.S24_IN_32_LSB,
            PayloadFormat.DSD_RAW -> {
                require(streamSpec.subslotSize == 4) {
                    "${streamSpec.payloadFormat} requires subslotSize=4, got ${streamSpec.subslotSize}"
                }
            }
            PayloadFormat.DOP_24 -> {
                require(streamSpec.subslotSize == 3) {
                    "DOP_24 requires subslotSize=3, got ${streamSpec.subslotSize}"
                }
            }
            PayloadFormat.S16_IN_S24_3LE -> {
                // WL-FC2 Case C: 16-bit MSB-justified in 3-byte container.
                require(streamSpec.subslotSize == 3) {
                    "S16_IN_S24_3LE requires subslotSize=3, got ${streamSpec.subslotSize}"
                }
            }
            PayloadFormat.S16_IN_4BYTE_SUBSLOT -> {
                // WL-FC2 Case D: 16-bit MSB-justified in 4-byte subslot.
                // Descriptor bitResolution may be 24 or 32; subslotSize is always 4.
                require(streamSpec.subslotSize == 4) {
                    "S16_IN_4BYTE_SUBSLOT requires subslotSize=4, got ${streamSpec.subslotSize}"
                }
            }
        }

        bytesPerFrame = FrameMath.bytesPerFrame(streamSpec.channelCount, streamSpec.subslotSize)

        // Reset counters
        totalBytesWritten = 0L
        totalFramesWritten = 0L
        writeCount = 0L

        UsbIsoJniBridge.ensureLoaded()

        // The sole JNI-boundary
        // caller of SyncType.toNativeSyncType() — the raw ABI encoding is
        // real here and nowhere else in Kotlin (UsbIsoMath's diagnostics
        // helper compares the typed enum directly, no ABI contact).
        val syncTypeRaw = streamSpec.syncType.toNativeSyncType()

        // The capture stream that answers this alt: the profile's own answering source and the alt the session
        // resolved at the claim. Sentinels -1 / 0 when the mode is not armed.
        val answeringSource = endpointProfile.answering as? AnsweringWitness.Source
        val answeringAlt = answeringCaptureAlt
        val answeringArmed = answeringSource != null && answeringAlt != null

        val opened = UsbIsoJniBridge.nativeOpenIsoOutput(
            deviceFd = deviceFd,
            interfaceNumber = endpointProfile.interfaceNumber,
            alternateSetting = endpointProfile.alternateSetting,
            endpointAddress = streamSpec.endpointAddress,
            feedbackEndpointAddress = streamSpec.feedbackEndpointAddress,
            feedbackMaxPacketSize = streamSpec.feedbackMaxPacketSize,
            feedbackEndpointInterval = streamSpec.feedbackEndpointInterval,
            endpointSyncType = syncTypeRaw,
            maxPacketSize = streamSpec.maxPacketSize,
            sampleRateHz = streamSpec.sampleRateHz,
            channelCount = streamSpec.channelCount,
            subslotSize = streamSpec.subslotSize,
            bytesPerFrame = bytesPerFrame,
            endpointInterval = endpointProfile.endpointInterval,
            packetRateHz = UsbIsoMath.packetRateHz(endpointProfile.endpointInterval, endpointProfile.usbSpeedClass),
            feedbackPacketSize = when (endpointProfile.usbSpeedClass) {
                UsbSpeedClass.FULL -> 3   // 10.14 format, 3 bytes
                UsbSpeedClass.HIGH -> 4   // 16.16 format, 4 bytes
                UsbSpeedClass.SUPER -> 4  // Same microframe timing as HIGH
            },
            clockSourceId = endpointProfile.clockSourceId,
            acInterfaceNumber = endpointProfile.acInterfaceNumber,
            maxInflightMs = maxInflightMs,
            reservoirCapacityOverrideBytes = reservoirCapacityOverrideBytes,
            pipelineDomain = pipelineDomain,
            gainShiftBits = gainShiftBits,
            integrityEligible = if (integrityEligible) 1 else 0,
            integrityCheckpointInterval = integrityCheckpointInterval,
            postSetInterfaceDelayMs = postSetInterfaceDelayMs,
            setInterfaceRetryCount = setInterfaceRetryCount,
            forceIfaceReset = forceIfaceReset,
            feedbackDiscoveryPermitted = if (feedbackDiscoveryPermitted) 1 else 0,
            captureInterfaceNumber = if (answeringArmed) answeringSource!!.captureInterface else -1,
            captureAlternateSetting = if (answeringArmed) answeringAlt!!.alt else -1,
            captureEndpointAddress = if (answeringArmed) answeringSource!!.inEndpointAddress else -1,
            captureMaxPacketSize = if (answeringArmed) answeringAlt!!.maxPacketBytes else 0,
            captureBytesPerFrame = if (answeringArmed) answeringAlt!!.bytesPerFrame else 0,
            answeringPermitted = if (answeringArmed) 1 else 0,
        )

        if (!opened) {
            val error = UsbIsoJniBridge.nativeGetLastError()
            throw IllegalStateException("Native transport open failed: $error")
        }

        isOpen = true
    }

    override fun notifySetCurResult(succeeded: Boolean) {
        check(isOpen) { "Transport must be open before notifying SET_CUR result." }
        UsbIsoJniBridge.nativeSetSetCurResult(succeeded)
    }

    override fun write(buffer: PackedAudioBuffer) {
        check(isOpen) { "Transport is not open." }

        // Frame law: enforced before JNI
        require(buffer.bytes.size == buffer.frameCount * bytesPerFrame) {
            "Frame law violation: bytes.size=${buffer.bytes.size} but " +
                    "frameCount=${buffer.frameCount} * bytesPerFrame=$bytesPerFrame = " +
                    "${buffer.frameCount * bytesPerFrame}"
        }

        if (buffer.frameCount == 0) return

        val written = UsbIsoJniBridge.nativeWriteIsoOutput(
            pcmBytes = buffer.bytes,
            offset = 0,
            length = buffer.bytes.size,
            timeoutMs = 1000,
        )

        if (written < 0) {
            val error = UsbIsoJniBridge.nativeGetLastError()
            throw IllegalStateException("Native transport write failed: $error")
        }

        writeCount++
        totalBytesWritten += written
        totalFramesWritten += buffer.frameCount
    }

    /**
     * Write raw interleaved DSD bytes — native layer packs DoP markers and
     * appends to reservoir. Returns actual frames appended (honest on teardown).
     */
    fun writeDsdDop(
        rawDsd: ByteArray, dsdByteCount: Int, channelCount: Int, reverseBits: Boolean,
    ): Int {
        check(isOpen) { "Transport is not open." }
        if (dsdByteCount <= 0) return 0
        val framesWritten = UsbIsoJniBridge.nativeWriteDsdDopOutput(
            rawDsd, dsdByteCount, channelCount, reverseBits,
        )
        if (framesWritten < 0) {
            val error = UsbIsoJniBridge.nativeGetLastError()
            throw IllegalStateException("Native DoP write failed: $error")
        }
        writeCount++
        totalBytesWritten += framesWritten * 3 * channelCount
        totalFramesWritten += framesWritten
        return framesWritten
    }

    /** Reset native DoP marker state. Called from seek path. */
    fun resetDopMarker(even: Boolean) {
        UsbIsoJniBridge.nativeResetDopMarker(even)
    }

    /** Living Gain: set post-reservoir gain factors per channel.
     *  Thread-safe — two atomic writes in native. Scalar DVC paths set both halves
     *  equal; Channel Balance composes per-channel attenuation. */
    fun setGain(linearGainLeft: Float, linearGainRight: Float) {
        if (isOpen) UsbIsoJniBridge.nativeSetGain(linearGainLeft, linearGainRight)
    }

    /** Live write of the audio-focus duck scale (lock-free atomic natively). */
    fun setDuckScale(scale: Float) {
        if (isOpen) UsbIsoJniBridge.nativeSetDuckScale(scale)
    }

    // ---- The normalization factor, split from the lever pair ----

    /** Live write of the one normalization pair (ReplayGain / loudness factor and its ceiling, ONE unit); the bounded factor is multiplied into the
     *  lever pair natively per channel. */
    fun setNormalization(factor: Float, ceiling: Float) {
        if (isOpen) UsbIsoJniBridge.nativeSetNormalization(factor, ceiling)
    }

    /** Stage the factor on the reservoir's current write cursor — the §TR6(a) commit's instant,
     *  the same cursor [setBoundaryMarker] records — promoted byte-exact at §TR6(b).
     *
     *  Pacing-thread contract (the same one the bridge's commit-time normalization reads run
     *  under): the stage runs on the pacing thread inside the §TR6(a) commitCallback, BEFORE
     *  [setBoundaryMarker], under the same written-cursor value — no reservoir append can
     *  interleave, because the only appender is this thread and it is inside the callback —
     *  so the staged threshold and the marker's threshold are equal. The native side reads
     *  that cursor under the reservoir mutex nested inside the transport mutex.
     *
     *  A newest entry still ahead of the written cursor (the skip's unplaced entry, or a moved natural entry) is
     *  first relocated to this threshold, so nothing is refused. */
    fun stageNormalizationAtBoundary(factor: Float, ceiling: Float) {
        if (isOpen) UsbIsoJniBridge.nativeStageNormalizationAtBoundary(factor, ceiling)
    }

    /** Overwrite the newest staged factor, including an entry still ahead of the written cursor (its threshold is left as it is);
     *  a live write when nothing is staged. */
    fun updatePendingNormalization(factor: Float, ceiling: Float) {
        if (isOpen) UsbIsoJniBridge.nativeUpdatePendingNormalization(factor, ceiling)
    }

    /** Moves the newest pending entry (the unplaced entry, or one at the written cursor) to [deltaFrames]
     *  frames past the written cursor and sets its moved bit. Returns [deltaFrames], or -1, with nothing changed, when nothing
     *  matched, [deltaFrames] < 0, the offset would overflow, or the sink is closed. The float law follows this return, never the request. */
    fun moveNewestPendingNormalization(deltaFrames: Long): Long =
        if (isOpen) UsbIsoJniBridge.nativeMoveNewestPendingNormalization(deltaFrames) else -1L

    override fun close() {
        if (!isOpen) return

        UsbIsoJniBridge.nativeHaltIsoSubmissions()
        UsbIsoJniBridge.nativeCloseIsoOutput()

        isOpen = false
    }


    /** Returns transport strategy: 0 = INLINE, 1 = RESERVOIR. */
    fun transportStrategy(): Int = if (isOpen) UsbIsoJniBridge.nativeGetTransportStrategy() else 0

    /** Returns reservoir fill in bytes. 0 if strategy is INLINE. */
    fun reservoirFillBytes(): Int = if (isOpen) UsbIsoJniBridge.nativeGetReservoirFillBytes() else 0

    /** Bytes that have entered the reservoir, less those a flush or a withdrawal discarded. 0 if closed. */
    fun cumulativeWrittenBytes(): Long = if (isOpen) UsbIsoJniBridge.nativeGetCumulativeWrittenBytes() else 0L

    /** Returns the reservoir capacity in bytes as native holds it (sized once, at open). 0 if closed or no buffer. */
    fun reservoirCapacityBytes(): Int = if (isOpen) UsbIsoJniBridge.nativeGetReservoirCapacityBytes() else 0

    /** Returns total pipeline depth (reservoir + in-flight) in bytes. */
    fun pipelineDepthBytes(): Int = if (isOpen) UsbIsoJniBridge.nativeGetPipelineDepthBytes() else 0

    /** Returns source-only depth (reservoir + in-flight source bytes; silence excluded).
     *  Consulted by the drain-wait exit. */
    fun sourceDepthBytes(): Int = if (isOpen) UsbIsoJniBridge.nativeGetSourceDepthBytes() else 0

    /** Returns current in-flight URB count. Diagnostic only (D2 rider on Phase 2 exit). */
    fun inflightUrbCount(): Int = if (isOpen) UsbIsoJniBridge.nativeGetInflightUrbCount() else 0

    /** Flushes reservoir and drains in-flight URBs. For seek on ADAPTIVE.
     *  Returns true if drain succeeded, false if transport is wedged. */
    fun flushReservoir(): Boolean =
        if (isOpen) UsbIsoJniBridge.nativeFlushReservoir() else true

    /** The skip fade: the T14 cut's step 1 as a withdrawal, a sibling of [flushReservoir].
     *  Keeps [guardBytes] of the ring, copies [minBytes]..[maxBytes] beyond the guard (fewer than [minBytes] is a non-withdrawal) into the direct buffer [out]
     *  and truncates the ring there. Returns the bytes copied (> 0); 0 or [WITHDRAW_REFUSED] when nothing was
     *  withdrawn (the ring was then FLUSHED, exactly as [flushReservoir] flushes it); [WITHDRAW_WEDGED] when that
     *  flush's drain failed. A closed sink withdraws nothing, as [flushReservoir] flushes nothing.
     *
     *  With [hold] set, a success pushes one unplaced entry instead of staging one at the cut, and writes the pair
     *  in force at the cut to [cutPairOut] (factor, ceiling; two floats, written only on success). The copy is clamped at the earliest
     *  popped moved entry, and a clamped length under [minBytes] is a non-withdrawal. */
    fun withdrawReservoir(
        guardBytes: Int, maxBytes: Int, minBytes: Int, out: java.nio.ByteBuffer, hold: Boolean, cutPairOut: FloatArray,
    ): Int =
        if (isOpen) UsbIsoJniBridge.nativeWithdrawReservoir(guardBytes, maxBytes, minBytes, out, hold, cutPairOut) else 0

    /** Sealed Witness: read native integrity CRC values (lock-free JNI).
     *  Returns [sourceCrc, transportCrc, bytesHashed, chunksHashed,
     *  checkpointCrc, checkpointBytes, liveGeneration,
     *  checkpointLChannelCrc, checkpointRChannelCrc, generationForLedgerLookup]
     *  or null if closed. See [com.voxmachinaaudio.player.audio.diagnostics.NativeIntegritySnapshot]
     *  for the named index mapping — do not index this array raw.
     *  Indices 7,8 are the mono-dupe per-channel checkpoint
     *  CRCs (0 for non-mono-dupe), folded in here so all checkpoint-correlated
     *  values come from ONE snapshot — closes the phantom-MISMATCH-on-seek tear.
     *  Index 9 is the checkpoint snapshot's OWN generation,
     *  seqlock-coherent with indices 4/5/7/8 — the ONLY generation `ledger.lookup`
     *  may use. Index 6 is the LIVE generation (T14 gen-sync ONLY); the two
     *  legitimately diverge during a reset transient. */
    fun getIntegrityCrcs(): LongArray? = if (isOpen) UsbIsoJniBridge.nativeGetIntegrityCrcs() else null

    /** Sealed Witness Phase II: arm CRC accumulation after pre-roll silence.
     *  Must be called once per session before first content chunk. */
    fun armIntegrityCrcs() { if (isOpen) UsbIsoJniBridge.nativeArmIntegrityCrcs() }

    /** §TR6(c) — Sealed Witness drain-swap generation bump.
     *  Atomically sets the arm watermark to cumulative_written (the drain position
     *  of the first byte appended after the call; bytes already in the reservoir
     *  lie below it and belong to the previous generation), without reading the
     *  reservoir fill. Resets all CRC/counter state, increments the generation with release
     *  ordering, and returns the new generation value.
     *  Returns -1 if the transport is not open (non-eligible sessions or INLINE
     *  strategy — caller treats -1 as no-op). */
    fun bumpIntegrityGeneration(): Int =
        if (isOpen) UsbIsoJniBridge.nativeBumpIntegrityGeneration() else -1

    /** Set the session-class discriminator for mono-dupe L/R CRC accumulation.
     *  Call once at session arm for mono-dupe sessions before the native worker starts. */
    fun setIntegrityMonoDupeSession(monoDupe: Boolean) {
        if (isOpen) {
            UsbIsoJniBridge.nativeSetIntegrityMonoDupeSession(monoDupe)
        } else {
            android.util.Log.w(TAG,
                "setIntegrityMonoDupeSession($monoDupe) called against closed sink — silently no-op. " +
                "If this was a mono-dupe session, channelDupeMatch will be silently null. " +
                "Investigate session-arm ordering.")
        }
    }

    // getCheckpointLChannelCrc / getCheckpointRChannelCrc
    // removed. Read the L/R checkpoint CRCs from getIntegrityCrcs()[7],[8] instead —
    // one snapshot for all checkpoint-correlated values (closes the seek tear).

    /** Sets pause state for native silence classification (§TC4). */
    fun setPauseState(paused: Boolean) { if (isOpen) UsbIsoJniBridge.nativeSetPauseState(paused) }

    /** Sets domain-aware silence byte for native worker fallback (§TC4). */
    fun setSilenceByte(silenceByte: Int) { if (isOpen) UsbIsoJniBridge.nativeSetSilenceByte(silenceByte) }

    // There is no setProducerStarving: its only native reader (the worker's
    // distress detector) does not exist. The stall-visibility callback
    // (PacedStreamingSession.onStreamStallChanged) is independent and unchanged.

    /** §SC3: Set 2-frame silence cycle for drain-pause. */
    fun setSilencePattern(pattern: ByteArray) { if (isOpen) UsbIsoJniBridge.nativeSetSilencePattern(pattern) }

    /** §SC3: Freeze reservoir drain, drain in-flight URBs.
     *  Returns true if drain succeeded, false if transport is wedged. */
    fun pauseDrain(): Boolean =
        if (isOpen) UsbIsoJniBridge.nativePauseDrain() else true

    /** §SC3: Resume reservoir drain. */
    fun resumeDrain() { if (isOpen) UsbIsoJniBridge.nativeResumeDrain() }

    /** Silent Transit: request 10ms silence tail before transport teardown. */
    fun requestGracefulDrain() { if (isOpen) UsbIsoJniBridge.nativeRequestGracefulDrain() }

    /** Silent Transit: check if graceful drain silence tail has been fully delivered (bus-confirmed at reap-time). */
    fun isGracefulDrainComplete(): Boolean = if (isOpen) UsbIsoJniBridge.nativeIsGracefulDrainComplete() else true

    /** native USB worker thread Linux TID,
     *  or -1 if no worker is running. Valid after sink.open() returns. */
    fun workerTid(): Int = UsbIsoJniBridge.nativeGetWorkerThreadTid()

    /** wall-clock ms spent in the native
     *  readiness CV wait (strictly excludes mutex-acquisition time). ~0 = prompt. */
    fun lastHandshakeWaitMs(): Long = UsbIsoJniBridge.nativeGetLastHandshakeWaitMs()

    /** §SC11: Set boundary marker at current cumulative written bytes. */
    fun setBoundaryMarker(epoch: Int) { if (isOpen) UsbIsoJniBridge.nativeSetBoundaryMarker(epoch) }

    /** §SC11: Consume fired boundary events. Returns epoch array, or null if none. */
    fun consumeBoundaryEvents(): IntArray? = if (isOpen) UsbIsoJniBridge.nativeConsumeBoundaryEvents() else null

    /** §SC17: Clear all boundary markers and fired events. */
    fun clearBoundaryMarkers() { if (isOpen) UsbIsoJniBridge.nativeClearBoundaryMarkers() }

    override fun diagnostics(): TransportDiagnostics {
        val arr = if (isOpen) UsbIsoJniBridge.nativeGetDiagnosticsArray() else null
        val lastError = if (isOpen) UsbIsoJniBridge.nativeGetLastError() else ""

        // Validate array length — mismatch indicates native/Kotlin version skew
        if (arr != null && arr.size != UsbIsoJniBridge.DIAG_ARRAY_LENGTH) {
            Log.e(TAG, "Diagnostic array length mismatch: " +
                "expected ${UsbIsoJniBridge.DIAG_ARRAY_LENGTH}, got ${arr.size}. " +
                "Native and Kotlin diagnostic constants are out of sync.")
        }

        fun get(index: Int): Long = arr
            ?.takeIf { it.size == UsbIsoJniBridge.DIAG_ARRAY_LENGTH }
            ?.get(index) ?: 0L

        return TransportDiagnostics(
            packetLengthBytes       = get(UsbIsoJniBridge.DIAG_PACKET_LENGTH).toInt(),
            totalBytesWritten       = get(UsbIsoJniBridge.DIAG_TOTAL_BYTES_WRITTEN),
            totalFramesWritten      = get(UsbIsoJniBridge.DIAG_TOTAL_FRAMES_WRITTEN),
            writeCount              = get(UsbIsoJniBridge.DIAG_WRITE_COUNT),
            lastError               = lastError,
            setCurSucceeded         = get(UsbIsoJniBridge.DIAG_SET_CUR_OK) == 1L,
            feedbackDrainActive     = get(UsbIsoJniBridge.DIAG_FEEDBACK_ACTIVE) == 1L,
            feedbackUrbsSubmitted   = get(UsbIsoJniBridge.DIAG_FEEDBACK_SUBMITTED),
            feedbackUrbsReaped      = get(UsbIsoJniBridge.DIAG_FEEDBACK_REAPED),
            feedbackAnomalies       = get(UsbIsoJniBridge.DIAG_FEEDBACK_ANOMALIES),
            feedbackLastErrno       = get(UsbIsoJniBridge.DIAG_FEEDBACK_LAST_ERRNO).toInt(),
            feedbackRateHz          = get(UsbIsoJniBridge.DIAG_FEEDBACK_RATE).toDouble() / 65536.0,
            feedbackEmptyReaps      = get(UsbIsoJniBridge.DIAG_FEEDBACK_EMPTY_REAPS),
            feedbackTrusted         = get(UsbIsoJniBridge.DIAG_FEEDBACK_TRUSTED) == 1L,
            feedbackConvergenceCount = get(UsbIsoJniBridge.DIAG_FEEDBACK_CONVERGENCE).toInt(),
            // Sovereign Cadence reservoir diagnostics
            transportStrategy       = if (get(UsbIsoJniBridge.DIAG_TRANSPORT_STRATEGY) == 1L) "RESERVOIR" else "INLINE",
            reservoirFillBytes      = get(UsbIsoJniBridge.DIAG_RESERVOIR_FILL_BYTES).toInt(),
            reservoirLowWaterEvents = get(UsbIsoJniBridge.DIAG_RESERVOIR_LOW_WATER),
            reservoirStarvationCount = get(UsbIsoJniBridge.DIAG_RESERVOIR_STARVATION),
            starvationSilenceFrames = get(UsbIsoJniBridge.DIAG_STARVATION_SILENCE_FRAMES),
            pauseSilenceFrames      = get(UsbIsoJniBridge.DIAG_PAUSE_SILENCE_FRAMES),
            seekSilenceFrames       = get(UsbIsoJniBridge.DIAG_SEEK_SILENCE_FRAMES),
            gracefulDrainSilenceFrames = get(UsbIsoJniBridge.DIAG_GRACEFUL_DRAIN_SILENCE_FRAMES),
            maxAppendStallNs        = get(UsbIsoJniBridge.DIAG_MAX_APPEND_STALL_NS),
            maxWorkerReapWaitNs     = get(UsbIsoJniBridge.DIAG_MAX_WORKER_REAP_WAIT_NS),
            maxWorkerSubmitNs       = get(UsbIsoJniBridge.DIAG_MAX_WORKER_SUBMIT_NS),
            totalWorkerReapWaitNs   = get(UsbIsoJniBridge.DIAG_TOTAL_WORKER_REAP_WAIT_NS),
            workerBackpressureCount = get(UsbIsoJniBridge.DIAG_WORKER_BACKPRESSURE_COUNT),
            // Living Gain: per-channel gain pair.
            nativeGainLeft  = get(UsbIsoJniBridge.DIAG_NATIVE_GAIN_LEFT).toFloat() / 65536f,
            nativeGainRight = get(UsbIsoJniBridge.DIAG_NATIVE_GAIN_RIGHT).toFloat() / 65536f,
            feedbackRateDeviationPpm = get(UsbIsoJniBridge.DIAG_FEEDBACK_RATE_DEVIATION_PPM).toInt(),
            drainTimeoutCount       = get(UsbIsoJniBridge.DIAG_DRAIN_TIMEOUT_COUNT),
            isoFrameErrors          = get(UsbIsoJniBridge.DIAG_ISO_FRAME_ERRORS),
            packetClampCount        = get(UsbIsoJniBridge.DIAG_PACKET_CLAMP_COUNT),
            dvcClampCount           = get(UsbIsoJniBridge.DIAG_DVC_CLAMP_COUNT),
            // periodic feedback-interpretation fields.
            answeringCause          = AnsweringCause.fromNative(get(UsbIsoJniBridge.DIAG_ANSWERING_CAUSE).toInt())
                .let { if (it == AnsweringCause.OFF) answeringSessionCause else it },
            feedbackWidthArrived    = get(UsbIsoJniBridge.DIAG_FEEDBACK_WIDTH_ARRIVED).toInt(),
            feedbackShift           = get(UsbIsoJniBridge.DIAG_FEEDBACK_SHIFT).toInt(),
            // Decode the raw native int into the typed enum HERE,
            // at the sink boundary — as transportStrategy is decoded above —
            // rather than carrying a bare Int re-mapped at every consumer.
            feedbackDiscoveryState  = FeedbackDiscoveryState.fromNative(
                get(UsbIsoJniBridge.DIAG_FEEDBACK_DISCOVERY_STATE).toInt(),
            ),
        )
    }
}

/** Living Gain: map [PipelineDomain] to native gain domain int for JNI. */
fun PipelineDomain.toNativeGainDomain(): Int = when (this) {
    PipelineDomain.FLOAT32, PipelineDomain.INTEGER_PASSTHROUGH -> 0
    PipelineDomain.DOP -> 1
    PipelineDomain.DSD_NATIVE -> 2
    // Modulated DSD rides the native wire: gain domain 2 (no gain is ever applied to DSD bytes).
    PipelineDomain.DSD_MODULATED -> 2
}

/**
 * Living Gain: sub-resolution bit shift for canonical MSB-justified output after gain.
 *
 * After applying digital volume gain in fixed-point (Q15 multiply), the lower N bits of
 * each sample are below the meaningful sample data and must be zeroed to prevent
 * accumulating rounding artifacts. The shift value is determined by the number of
 * padding (zero) bytes at the LSB end of the transport container.
 *
 * - [PayloadFormat.S24_IN_32]: 8 — lower 8 bits (1 pad byte) zeroed. WL-FC1/WL-FC1b Case A/B.
 * - [PayloadFormat.S16_IN_S24_3LE]: 8 — 16 effective bits MSB-justified into 3-byte subslot.
 *   Native case-3 path (usb_iso_transport.cpp:1202) checks `g_gain_shift_bits > 0`, assembles
 *   the int24 from wire bytes, extracts the 16-bit effective sample via arithmetic `>> 8`,
 *   multiplies in the int16 effective domain, applies TPDF dither, clamps to [-32768, 32767],
 *   and repacks via `<< 8`. The repack guarantees byte0 = 0x00 (zero-pad preserved) because
 *   a value clamped to int16 range left-shifted by 8 never sets the lower 8 bits.
 *   WL-FC2 Case C (16-in-3-byte-subslot).
 * - [PayloadFormat.S16_IN_4BYTE_SUBSLOT]: 16 — 16 effective bits MSB-justified into 4-byte subslot
 *   (lower 16 bits = 2 pad bytes). Native case-4 path (usb_iso_transport.cpp:1271) extracts via
 *   arithmetic `>> 16`, multiplies in int16 effective domain, clamps to [-32768, 32767], repacks
 *   via `<< 16`, preserving zero-pad in the lower 2 bytes. WL-FC2 Case D.
 * - [PayloadFormat.S24_IN_32_LSB]: -24 — LSB-justified, 24 effective bits in the 4-byte container. The sign is the
 *   CONVENTION: a NEGATIVE value `-N` is not a shift but "LSB-justified, N effective bits"; the native shift-0 arm then
 *   clamps and counts at +-2^(N-1) (the sample's effective depth), where a true S32_LE (0) keeps +-2^31. A non-negative
 *   value is the MSB-justified shift (8 or 16) or 0. Kotlin never shifts by this value: it only carries it to
 *   `SetGainShiftEncoded` (usb_iso_transport.cpp), which owns the decoding.
 * - All other formats: 0 — no padding at LSB end; no masking needed.
 *
 * Exhaustive when — no else arm. New [PayloadFormat] tokens
 * must add an explicit arm here; missing arm → compile error.
 */
fun PayloadFormat.gainShiftBits(): Int = when (this) {
    PayloadFormat.S16_LE -> 0
    PayloadFormat.S24_3LE -> 0
    PayloadFormat.S32_LE -> 0
    PayloadFormat.S24_IN_32 -> 8   // 1 pad byte at LSB; zero lower 8 bits after gain. WL-FC1/WL-FC1b.
    PayloadFormat.S24_IN_32_LSB -> -24  // NEGATIVE = LSB-justified, 24 effective bits (see the KDoc): native clamps and counts at +-2^23; no shift.
    PayloadFormat.DOP_24 -> 0
    PayloadFormat.DSD_RAW -> 0
    PayloadFormat.S16_IN_S24_3LE -> 8   // 1 pad byte at LSB; zero lower 8 bits after gain. WL-FC2 Case C.
    PayloadFormat.S16_IN_4BYTE_SUBSLOT -> 16  // 2 pad bytes at LSB; zero lower 16 bits after gain. WL-FC2 Case D.
}
