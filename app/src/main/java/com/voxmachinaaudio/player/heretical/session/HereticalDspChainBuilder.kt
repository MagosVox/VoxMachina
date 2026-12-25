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

import android.util.Log
import com.voxmachinaaudio.player.heretical.dsp.AuditoryCompConfiguration
import com.voxmachinaaudio.player.heretical.dsp.AuditoryCompProcessor
import com.voxmachinaaudio.player.heretical.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.heretical.dsp.ConvolverIr
import com.voxmachinaaudio.player.heretical.dsp.ConvolverProcessor
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedProcessor
import com.voxmachinaaudio.player.heretical.dsp.crossfeedLabel
import com.voxmachinaaudio.player.heretical.dsp.EqConfiguration
import com.voxmachinaaudio.player.heretical.dsp.EqProcessor
import com.voxmachinaaudio.player.heretical.dsp.HereticalTemperedResolution
import com.voxmachinaaudio.player.heretical.dsp.IrResampleDispatcher
import com.voxmachinaaudio.player.heretical.dsp.NativeIrResampleDispatcher
import com.voxmachinaaudio.player.heretical.dsp.TemperedProcessor
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource

/**
 * Active-state of the assembled heretical DSP chain, threaded out of
 * [HereticalDspChainBuilder.build] so [HereticalSessionFactory] can fold it into the
 * [com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot] —
 * giving the Pipeline Card per-stage DSP visibility. The builder
 * already constructs the processors from these configs; this struct reports which stages
 * went live and their witnessed parameters. No new import enters `heretical/` (seal intact).
 */
internal data class HereticalDspChainState(
    val eqActive: Boolean,
    val eqBandCount: Int,
    val eqPreampDb: Float,
    val crossfeedActive: Boolean,
    val crossfeedPreset: String?,
    val auditoryCompActive: Boolean,
    val auditoryCompReferenceLevelDb: Float?,
    val convolverActive: Boolean,
    val convolverIrName: String?,
    val headroomActive: Boolean,
    /**
     * The stage is LIVE in this chain: built, and reset with a resolution that changes the signal. False
     * when the track resolved identity, the slider is at 0, the policy refuses the stage, the stage's construction threw ([temperedBuildFailed]), or
     * the session's request was superseded before the stage was placed (no stage is built). The readout and the credit stamp read it (a session's credit is the credit of the
     * stage THIS session holds).
     */
    val temperedActive: Boolean = false,
    /** The stage was wanted (a resolution was handed in) and its construction threw: the session plays without it, and says so. */
    val temperedBuildFailed: Boolean = false,
    /** The room the convolver was built with: its taps and rate, and its file's frames and rate. Null without one. */
    val convolverIrTaps: Int? = null,
    val convolverIrRateHz: Int? = null,
    val convolverIrFileFrames: Int? = null,
    val convolverIrFileRateHz: Int? = null,
) {
    companion object {
        /** All stages inert — used when no DSP chain state is available. */
        val INERT = HereticalDspChainState(
            eqActive = false, eqBandCount = 0, eqPreampDb = 0f,
            crossfeedActive = false, crossfeedPreset = null,
            auditoryCompActive = false, auditoryCompReferenceLevelDb = null,
            convolverActive = false, convolverIrName = null,
            headroomActive = false,
        )
    }
}

/**
 * DSP chain wrapper source for the heretical pipeline.
 *
 * Wraps an [upstream] [PcmFloatSource] and applies the DSP processor chain in-place on each
 * [readInterleaved] call, at [upstream]'s rate.
 *
 * ## Pipeline position
 *
 * AudioTrack path, two instances:
 * ```
 * baseSource → [BassPrint stage, source rate] → HotSwappableResamplerSource
 *            → [EQ, crossfeed, compensation, room, output rate] → HereticalGainStage → HereticalPcmSource
 * ```
 * AAudio path, one instance holding every stage, at source rate, ahead of the resampler.
 *
 * ## Headroom
 *
 * The heretical/penitent path applies NO default headroom. The Engine plays the phone's own output
 * through Android and hands the bits off; level — volume, headroom, clip behaviour — is the phone's
 * domain, not the Engine's. The former default −2 dB safety floor (HeadroomApplier when EQ absent)
 * has been struck: a float passthrough is now genuinely untouched (no resample/repack/DSP),
 * matching its integer sibling — channel conform, when present, is
 * disclosed separately, outside this claim. The passthrough witness
 * (`transformation==null`, 2-word `PENITENT · GRANTED` badge) now covers BOTH the integer passthrough
 * AND the float-source same-rate passthrough — no float arm carries a default attenuation.
 *
 * When EQ is engaged, [EqProcessor] still owns its own preamp + userHeadroom + auto-attenuation —
 * that is user-configured DSP gain, not a default floor.
 *
 * **The Basshead's Benediction's stage is carved out beside the EQ's own preamp.** The stage owns its own attenuation `H_t = min(1, P_full/B)`, never above 1: it is the stage's bound on its OWN
 * additions to the file's peak, a stage-owned part of the user-configured DSP, never a default floor. It exists only in a built stage (the listener
 * turned BassPrint on and the track resolved), is never reported through [HereticalDspChainState.headroomActive] or the HEADROOM row, and its cost is
 * stated (the readout's level). At slider 0, or on a track that resolves identity, no stage is built; this lane applies no default headroom at all.
 *
 * ## DSP processor order (mirrors FloatPayloadAssembler)
 *
 * 0. [TemperedProcessor.process] (frames; the stage, first in the chain, ahead of the EQ, in double)
 * 1. [EqProcessor.process]  (samples)
 * 2. [CrossfeedProcessor.process] (samples)
 * 3. [AuditoryCompProcessor.process] (samples)
 * 4. [ConvolverProcessor.process] (frames)
 *
 * ## Thread safety
 *
 * Called from the heretical pacing thread. A next song's staged chain is primed on IO before it is handed over.
 */
internal class HereticalDspChainSource(
    private val upstream: PcmFloatSource,
    private val eqProcessor: EqProcessor?,
    private val convolverProcessor: ConvolverProcessor?,
    private val crossfeedProcessor: CrossfeedProcessor?,
    private val auditoryCompProcessor: AuditoryCompProcessor?,
    /**
     * The Basshead's Benediction's stage: ONE slot, FIRST in the chain, ahead of the EQ, built by
     * [HereticalDspChainBuilder.build] and dropped in [close]. Null when the session has no stage. Exposed to the factory so a deferred (Penitent) seek
     * can reset it once the seek is applied.
     */
    internal val temperedStage: TemperedProcessor? = null,
) : PcmFloatSource {

    private companion object {
        private const val TAG = "HereticalDspChainSource"
        private const val TAIL_UNARMED = -1
    }

    override val sampleRateHz: Int get() = upstream.sampleRateHz
    override val channelCount: Int get() = upstream.channelCount
    override val sourceBitDepth: Int get() = upstream.sourceBitDepth
    /** The frames the live chain delays the stream by (the graphic EQ's block, the room's block and peak). */
    val delayFrames: Int get() = (eqProcessor?.delayFrames ?: 0) + (convolverProcessor?.delayFrames ?: 0)

    /**
     * Not exhausted while the chain still owes its end-of-stream tail: the graphic EQ and the convolver hold their
     * last block of program audio and their ring-out (each block + taps - 1 frames: the EQ's FIR, the room's decay), until zeros are fed through them
     * ([readInterleaved] does that after upstream ends). The session loops read this to keep going past the content bound.
     */
    override val isExhausted: Boolean
        get() = cut || upstream.isExhausted &&
            (endsAtContent || if (tailRemaining == TAIL_UNARMED) liveTailFrames() == 0 else tailRemaining == 0)

    /**
     * True while a next song's chain is installed to take this one's place: this chain then ends with its content,
     * so no tail-only frames separate the two songs. Cleared if that next song is given up, which restores the tail.
     */
    @Volatile var endsAtContent = false

    /** True once this song is cut short for a skip: it then gives no more and reads nothing upstream. Never cleared. */
    @Volatile var cut = false

    /** Clear the effects' own history, so the next song does not sound through the last one's. */
    fun resetEffects() {
        eqProcessor?.resetState()
        convolverProcessor?.resetState()
        crossfeedProcessor?.resetState()
        auditoryCompProcessor?.resetState()
    }

    /**
     * True once the chain's upstream content has ended (monotonic: it never turns false). The session loops read it to lift
     * their content bound: past it the loop runs to the outer source's own end (the chain's tail, and any resampler's overflow
     * and flush wrapped above it), never on [targetFrames] alone. While the upstream has not ended, the bound still holds.
     */
    val contentEnded: Boolean get() = cut || upstream.isExhausted

    /** Tail frames still to flush: [TAIL_UNARMED] until upstream ends, then the live chain's delay, counting down. */
    private var tailRemaining: Int = TAIL_UNARMED

    /** The delay the live chain holds: the tempered stage's ring-out, the graphic EQ's block + taps - 1 and the room's block + taps - 1 (read, never assumed). */
    private fun liveTailFrames(): Int =
        (temperedStage?.tailFrames ?: 0) + (eqProcessor?.tailFrames ?: 0) + (convolverProcessor?.tailFrames ?: 0)

    /**
     * Read [requestedFrames] from [upstream], apply the DSP chain in-place, and
     * return the number of frames actually produced.
     *
     * Returns 0 on source exhaustion or starvation.
     */
    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (cut) return 0
        val actualFrames: Int
        // An ended upstream is not read again: a resampler swap landing on that read would restart an ended stream under the ring-out.
        val readFrames = if (upstream.isExhausted) 0 else upstream.readInterleaved(target, requestedFrames)
        if (readFrames > 0) {
            tailRemaining = TAIL_UNARMED // real audio flowed (a seek or swap rejoined the stream): any armed tail is void
            actualFrames = readFrames
        } else if (upstream.isExhausted && !endsAtContent) {
            // Upstream ended; feed zeros through the chain for exactly its delay so the
            // withheld last program frames emerge. Not on seek, pause or stop (those never reach an exhausted upstream).
            if (tailRemaining == TAIL_UNARMED) tailRemaining = liveTailFrames()
            actualFrames = minOf(tailRemaining, requestedFrames, target.size / channelCount)
            if (actualFrames <= 0) return readFrames
            java.util.Arrays.fill(target, 0, actualFrames * channelCount, 0f)
            tailRemaining -= actualFrames
        } else {
            return readFrames
        }

        val actualSamples = actualFrames * channelCount

        // NO default headroom on the heretical/penitent path. The Engine
        // plays the phone's own output through Android and hands the bits off; level — volume,
        // headroom, clip behaviour — is the phone's domain, not the Engine's. The former default
        // −2 dB safety floor (HeadroomApplier when EQ absent) is removed: a float passthrough is now
        // genuinely untouched, matching its integer sibling (no resample/repack/DSP — conform
        // disclosed separately). When EQ is engaged, EqProcessor still
        // owns its own preamp/userHeadroom/auto-attenuation below (that is user-configured DSP gain,
        // not a default floor). The Basshead's Benediction's stage, when built, owns its own `H_t` in
        // the same way: stage-owned, never above 1, never a default floor.

        // The stage is first: ahead of the EQ, over the frames this call produced (a tail's zeros included).
        temperedStage?.process(target, actualFrames)
        // DSP chain — mirrors FloatPayloadAssembler apply order
        eqProcessor?.process(target, actualSamples)
        crossfeedProcessor?.process(target, actualSamples)
        auditoryCompProcessor?.process(target, actualSamples)
        // Convolver: process(frames) — not samples (block-size contract)
        convolverProcessor?.process(target, actualFrames)

        return actualFrames
    }

    override fun close() {
        // The stage holds no native handle (pure Kotlin state, sized once at construction): closing the chain drops the one slot with it.
        upstream.close()
        try { eqProcessor?.destroy() } catch (e: Throwable) {
            Log.w(TAG, "close: EqProcessor.destroy() threw — possible native handle leak", e)
        }
        try { crossfeedProcessor?.destroy() } catch (e: Throwable) {
            Log.w(TAG, "close: CrossfeedProcessor.destroy() threw — possible native handle leak", e)
        }
        try { auditoryCompProcessor?.destroy() } catch (e: Throwable) {
            Log.w(TAG, "close: AuditoryCompProcessor.destroy() threw — possible native handle leak", e)
        }
        try { convolverProcessor?.destroy() } catch (e: Throwable) {
            Log.w(TAG, "close: ConvolverProcessor.destroy() threw — possible native handle leak", e)
        }
    }
}

/**
 * Assembles the heretical DSP chain from injected configurations.
 *
 * Constructs DSP processors at the rate the chain runs and wraps them in a
 * [HereticalDspChainSource] over the given [baseSource].
 *
 * Returns the assembled [PcmFloatSource] and a list of any DSP construction warnings
 * (processor name, exception type, message).
 */
internal object HereticalDspChainBuilder {

    private const val TAG = "HereticalDspChainBuilder"

    /**
     * Build the DSP chain over [baseSource] using the provided configuration accessors.
     *
     * All processors are constructed with [sourceSampleRateHz], which must be [baseSource]'s
     * rate: the decoded rate ahead of the resampler, the output rate after it.
     *
     * @return Pair of (assembled PcmFloatSource, list of construction warnings).
     */
    fun build(
        baseSource: PcmFloatSource,
        sourceSampleRateHz: Int,
        getEqConfiguration: () -> EqConfiguration?,
        getConvolverConfiguration: () -> ConvolverConfiguration?,
        getLoadedConvolverIr: () -> ConvolverIr?,
        getCrossfeedConfiguration: () -> CrossfeedConfiguration?,
        getAuditoryCompConfiguration: () -> AuditoryCompConfiguration?,
        temperedBuild: HereticalTemperedBuild? = null,
        irResampleDispatcher: () -> IrResampleDispatcher = { NativeIrResampleDispatcher() },
    ): Triple<HereticalDspChainSource, List<String>, HereticalDspChainState> {
        val dspWarnings = mutableListOf<String>()

        // The Basshead's Benediction's stage: built at the chain's TRUE source rate and channel count, from the ONE resolution the
        // factory resolved for this session (the value that also decided dspActive). A construction that throws leaves the stage null and is recorded
        // in the state, so the credit stamp and the readout follow the stage, never the want.
        var temperedStage: TemperedProcessor? = null
        var temperedBuildFailed = false
        if (temperedBuild?.resolution != null) {
            try {
                temperedStage = TemperedProcessor(channelCount = baseSource.channelCount, sampleRateHz = sourceSampleRateHz).also {
                    if (!temperedBuild.deferReset) it.reset(temperedBuild.resolution, temperedBuild.fromRest, temperedBuild.trackFrame)
                }
            } catch (e: Exception) {
                val warning = "TemperedProcessor construction failed at ${sourceSampleRateHz}Hz: ${e.javaClass.simpleName}: ${e.message}"
                Log.w(TAG, "build: $warning", e)
                dspWarnings += warning
                temperedStage = null
                temperedBuildFailed = true
            }
        }

        // EQ processor.
        val eqConfig = getEqConfiguration()
        val eqProc: EqProcessor? = if (eqConfig != null && eqConfig.enabled && !eqConfig.isFlat()) {
            try {
                EqProcessor(sampleRateHz = sourceSampleRateHz).also {
                    it.configure(
                        eqConfig.bands,
                        eqConfig.preampDb,
                        eqConfig.userHeadroomDb,
                        eqConfig.mode,
                    )
                }
            } catch (e: Exception) {
                val warning = "EqProcessor construction failed at ${sourceSampleRateHz}Hz: " +
                    "${e.javaClass.simpleName}: ${e.message}"
                Log.w(TAG, "build: $warning", e)
                dspWarnings += warning
                null
            }
        } else null

        // Convolver processor.
        var builtIr: ConvolverIr? = null
        val convolverConfig = getConvolverConfiguration()
        val convolverIr = getLoadedConvolverIr()
        val convolverProc: ConvolverProcessor? = if (convolverConfig != null
            && convolverConfig.enabled && convolverIr != null
        ) {
            try {
                // The engine's IR is fitted to the engine's last rate: re-fit it to this chain's rate.
                val fitted = fitConvolverIrToRate(convolverIr, sourceSampleRateHz, irResampleDispatcher)
                if (fitted == null) {
                    val warning = "ConvolverProcessor IR could not be fitted to ${sourceSampleRateHz}Hz"
                    Log.w(TAG, "build: $warning — continuing without convolver")
                    dspWarnings += warning
                    null
                } else ConvolverProcessor(
                    sampleRateHz = sourceSampleRateHz,
                    channelCount = 2,
                    blockSize = ConvolverProcessor.DEFAULT_BLOCK_SIZE,
                    ir = fitted,
                ).also { builtIr = fitted }
            } catch (e: Throwable) {
                val warning = "ConvolverProcessor construction failed at ${sourceSampleRateHz}Hz: " +
                    "${e.javaClass.simpleName}: ${e.message}"
                Log.w(TAG, "build: $warning", e)
                dspWarnings += warning
                null
            }
        } else null

        // Crossfeed processor.
        val crossfeedConfig = getCrossfeedConfiguration()
        val crossfeedProc: CrossfeedProcessor? = if (crossfeedConfig != null && crossfeedConfig.enabled) {
            try {
                CrossfeedProcessor(
                    sampleRateHz = sourceSampleRateHz,
                    preset = crossfeedConfig.preset,
                    custom = crossfeedConfig.custom,
                    channelCount = 2,
                )
            } catch (e: Exception) {
                Log.w(TAG, "build: CrossfeedProcessor failed — continuing without crossfeed", e)
                null
            }
        } else null

        // Auditory Compensation processor.
        val auditoryCompConfig = getAuditoryCompConfiguration()
        val auditoryCompProc: AuditoryCompProcessor? = if (auditoryCompConfig != null && auditoryCompConfig.enabled) {
            try {
                AuditoryCompProcessor(
                    sampleRateHz = sourceSampleRateHz,
                    referenceLevelDb = auditoryCompConfig.referenceLevelDb,
                    channelCount = 2,
                )
            } catch (e: Exception) {
                Log.w(TAG, "build: AuditoryCompProcessor failed — continuing without auditory comp", e)
                null
            }
        } else null

        val chainSource = HereticalDspChainSource(
            upstream = baseSource,
            eqProcessor = eqProc,
            convolverProcessor = convolverProc,
            crossfeedProcessor = crossfeedProc,
            auditoryCompProcessor = auditoryCompProc,
            temperedStage = temperedStage,
        )

        // Report which stages went live + their witnessed parameters. Active iff the
        // processor was actually constructed. Headroom is NOT applied on the heretical path, so
        // headroomActive is hardcoded false below. The stage's own `H_t` is never reported through
        // headroomActive or the HEADROOM row: the stage is reported as temperedActive.
        val state = HereticalDspChainState(
            eqActive = eqProc != null,
            eqBandCount = if (eqProc != null) (eqConfig?.bands?.count { it.enabled } ?: 0) else 0,
            eqPreampDb = if (eqProc != null) (eqConfig?.preampDb ?: 0f) else 0f,
            crossfeedActive = crossfeedProc != null,
            crossfeedPreset = crossfeedProc?.let { crossfeedLabel(it.preset, it.voicing) },
            auditoryCompActive = auditoryCompProc != null,
            auditoryCompReferenceLevelDb =
                if (auditoryCompProc != null) auditoryCompConfig?.referenceLevelDb else null,
            convolverActive = convolverProc != null,
            convolverIrName = if (convolverProc != null) convolverIr?.displayName else null,
            // The heretical path applies NO default headroom, so this is
            // always false now (the field is retained for the diagnostics snapshot shape; the
            // Pipeline Card HEADROOM stage gated on it therefore never renders for heretical).
            headroomActive = false,
            // Deferred (Penitent) stage: its reset follows the applied seek, so it reads as live here.
            temperedActive = temperedStage != null && (temperedBuild?.deferReset == true || temperedStage.isActive),
            temperedBuildFailed = temperedBuildFailed,
            convolverIrTaps = builtIr?.taps,
            convolverIrRateHz = builtIr?.finalRateHz,
            convolverIrFileFrames = builtIr?.let { it.rawSamples.size / it.channels },
            convolverIrFileRateHz = builtIr?.originalRateHz,
        )

        return Triple(chainSource, dspWarnings, state)
    }
}
