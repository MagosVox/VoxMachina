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

package com.voxmachinaaudio.player.audio.assay

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.tan

/**
 * Streaming ITU-R BS.1770 / EBU R128 loudness accumulator — feeds
 * [AssayResult]'s integrated LUFS, loudness-range (LRA), and true-peak
 * (dBTP) Tier-2 fields.
 *
 * **EI8 (note, not invariant).** This computes LUFS **standalone-correct to
 * R128** — the K-weighting filter, gating, and integration below implement
 * BS.1770-4 directly against literature reference coefficients, not shaped
 * around ReplayGain's API or reference level (-18 LUFS classic RG anchor).
 * If a future ReplayGain feature reuses this accumulator, that is a bonus, not
 * a design constraint honored here: the API is not shaped around ReplayGain.
 *
 * **EI1/EI9 preservation.** Like [SpectralAccumulator], this is fed the same
 * bounded slices the throttled decode loop already produces — no unthrottled
 * whole-track pass. K-weighting filtering is an O(1)-per-sample biquad
 * cascade (two IIR stages), and gating-block accumulation is O(1) per
 * sample; both ride inside the existing per-slice cost.
 *
 * **Algorithm (BS.1770-4 / EBU R128):**
 * 1. K-weighting: a high-shelf stage (~+4dB above ~1.68kHz, models the
 *    head's acoustic effect) cascaded with a high-pass stage (~38Hz,
 *    models reduced low-frequency sensitivity), applied per channel, via
 *    biquad coefficients re-derived per [sampleRateHz] from the standard's
 *    documented analog prototype (not hardcoded to the 48kHz reference
 *    table — the Assay must handle arbitrary hi-res source rates).
 * 2. Mean-square energy accumulated per channel over 400ms gating blocks
 *    with 75% overlap (100ms hop), summed across channels (channel
 *    weighting is 1.0 for L/R — surround +1.5dB Ls/Rs weighting is out of
 *    scope; the Assay's source material is mono/stereo, matching every
 *    other Tier-1 channel-domain metric in this package). Implemented via
 *    a fixed primitive ring of in-flight blocks (one opened every
 *    [hopFrames], closed after [blockFrames]), its capacity derived as
 *    ceil([blockFrames] / [hopFrames]) (4 at 44.1k, 96k and 352.8k; 5 at
 *    11025 Hz), rather than resampling the whole track — genuinely
 *    streaming, O(1) per frame, with no allocation per sample or frame, and
 *    none per hop beyond each retired block's stored figure.
 * 3. **Gating:** absolute gate at -70 LUFS discards silent blocks; a
 *    relative gate at (ungated mean - 10 LU) discards quiet-but-not-silent
 *    blocks, per BS.1770-4's two-pass gating algorithm.
 * 4. **Integrated loudness** = -0.691 + 10*log10(mean of gated block
 *    energies).
 * 5. **LRA** (EBU Tech 3342): absolute-gate blocks at -70 LUFS, relative-gate
 *    at (integrated - 20 LU), then LRA = P95 - P10 of the remaining block
 *    loudness distribution (in LU).
 * 6. **True peak** (ITU-R BS.1770-5 Annex 2): the raw (not K-weighted)
 *    signal of each channel is 4x oversampled through the standard's own
 *    48-tap, 4-phase polyphase FIR interpolator ([TruePeakInterpolator],
 *    coefficients in [TRUE_PEAK_PHASES], entered verbatim from the Annex 2
 *    table), streaming, with the 12-sample history carried across chunks.
 *    The peak is the maximum absolute value over the sample itself and the
 *    four interpolated phases, so the dBTP figure is never below the sample
 *    peak. Residual: the Annex 2 table's
 *    phases sit 1/8, 3/8, 5/8 and 7/8 of a sample after each input sample,
 *    so a peak can still fall up to 1/8 sample from the nearest phase;
 *    the standard bounds a 4x meter's under-read at 0.688 dB for a tone at
 *    half the sample rate (Attachment 1 to Annex 2), and the table's own
 *    passband is not flat (+0.014 dB at DC, +0.22 dB at fs/4 on the inner
 *    phases). Signals at 96 kHz and above are still oversampled 4x here —
 *    more than the standard requires, never less. A stream that begins
 *    abruptly from silence is a step and its reconstruction overshoots;
 *    that overshoot is part of the true peak, by the standard's definition.
 */
internal class LoudnessAccumulator(
    /** The channel count every slice is interleaved in (read by [NativeLoudnessScanMeter] for its design). */
    internal val channelCount: Int,
    sampleRateHz: Int,
    /**
     * When true, the low-band scan scalars ([LowBandScanSeries]) ride this pass: each
     * series' channel-summed energy is accumulated into every open gating block beside the K-weighted energy, each
     * retired block keeps its series means, and [finish] takes their gated means over exactly the blocks the
     * loudness gate keeps (the same `meanSquare > 0` admission, the same absolute and relative gates, the same
     * fallback). Off for the Assay; on for the loudness scan. Memory: [LowBandScanSeries.SERIES] + 1 doubles per
     * 100 ms block (32 doubles, 31 series plus the energy: about 9.2 MB for an hour).
     */
    measureLowBand: Boolean = false,
) {
    init {
        require(channelCount >= 1) { "channelCount must be >= 1" }
        require(sampleRateHz > 0) { "sampleRateHz must be > 0" }
    }

    /** The low-band series, null when off; [NativeLoudnessScanMeter] reads its design (its coefficients) from it. */
    internal val lowBand: LowBandScanSeries? = if (measureLowBand) LowBandScanSeries(channelCount, sampleRateHz) else null
    private val seriesStride = LowBandScanSeries.SERIES + 1 // the K-weighted mean-square, then the series

    /** Per retired (scored) block, in [blockLoudnessesLufs] order: its K mean-square, then each series' mean-square. */
    private var retainedSeries = DoubleArray(if (measureLowBand) 64 * seriesStride else 0)
    private var retainedBlocks = 0

    // Per-channel K-weighting biquad state (two cascaded stages).
    private val highShelf = Array(channelCount) { AssayBiquad(highShelfCoefficients(sampleRateHz)) }
    private val highPass = Array(channelCount) { AssayBiquad(highPassCoefficients(sampleRateHz)) }

    /** The K-weighting this meter runs, the high shelf then the high-pass (read-only: the native meter's design). */
    internal val kWeightingDesign: List<AssayBiquadCoefficients> get() = listOf(highShelf[0].coefficients, highPass[0].coefficients)

    // 400ms gating blocks, 100ms hop (75% overlap) — BS.1770-4.
    internal val blockFrames = (sampleRateHz * 0.4).toInt().coerceAtLeast(1)
    internal val hopFrames = (sampleRateHz * 0.1).toInt().coerceAtLeast(1)

    /**
     * The in-flight gating blocks as a fixed ring of slots, oldest at [ringHead]. A block opens every [hopFrames]
     * frames and retires after [blockFrames], one per frame at most, so no more than ceil(blockFrames / hopFrames)
     * are ever open at once: that is the capacity, and [openBlock] checks it is never exceeded.
     */
    internal val ringCapacity = (blockFrames + hopFrames - 1) / hopFrames

    /** The series each block carries beside its per-channel K sums: [LowBandScanSeries.SERIES] with the low band, else 0. */
    internal val seriesCount = if (lowBand != null) LowBandScanSeries.SERIES else 0

    /** Per slot, per channel running sum-of-squares, at `slot * channelCount + channel`. */
    private val slotSumSquares = DoubleArray(ringCapacity * channelCount)

    /** Per slot, channel-summed sum-of-squares per low-band series, at `slot * seriesCount + series`; empty when off. */
    private val slotSeriesSums = DoubleArray(ringCapacity * seriesCount)

    /** Per slot, how many frames the block has seen so far. */
    private val slotFramesSeen = IntArray(ringCapacity)
    private var ringHead = 0
    private var openCount = 0

    /** Frames until the next block opens; 0 opens one on the next frame, so the first opens at stream start. */
    private var framesUntilOpen = 0

    private val blockLoudnessesLufs = mutableListOf<Double>()

    private var truePeakLinear = 0.0
    // Per-channel 4x polyphase interpolator state (12-sample history), the
    // same one-instance-per-channel shape as the K-weighting biquads above.
    private val truePeak = Array(channelCount) { TruePeakInterpolator() }
    private var anySample = false

    /**
     * Fold one interleaved-float chunk into the loudness accumulator.
     */
    fun accumulate(interleaved: FloatArray, frameCount: Int) {
        if (frameCount <= 0) return
        anySample = true
        val ch = channelCount

        for (frame in 0 until frameCount) {
            val base = frame * ch

            // Open a new block exactly every hopFrames frames (including
            // frame 0, so the very first block starts at stream start).
            if (framesUntilOpen == 0) {
                openBlock()
                framesUntilOpen = hopFrames
            }
            framesUntilOpen--

            for (c in 0 until ch) {
                val raw = interleaved[base + c].toDouble()

                // K-weighting cascade -> mean-square accumulation for every
                // currently open block.
                val kWeighted = highPass[c].process(highShelf[c].process(raw))
                var slot = ringHead
                for (i in 0 until openCount) {
                    slotSumSquares[slot * ch + c] += kWeighted * kWeighted
                    slot = if (slot == ringCapacity - 1) 0 else slot + 1
                }

                // True peak (raw, not K-weighted) — the sample itself and
                // the four BS.1770 Annex 2 interpolated phases (KDoc item 6).
                val peak = truePeak[c].push(raw)
                if (peak > truePeakLinear) truePeakLinear = peak

                lowBand?.process(c, raw, kWeighted)
            }

            if (lowBand != null) {
                lowBand.finishFrame()
                val energy = lowBand.frameEnergy
                var slot = ringHead
                for (i in 0 until openCount) {
                    val seriesBase = slot * seriesCount
                    for (s in energy.indices) slotSeriesSums[seriesBase + s] += energy[s]
                    slot = if (slot == ringCapacity - 1) 0 else slot + 1
                }
                lowBand.clearFrame()
            }

            var slot = ringHead
            for (i in 0 until openCount) {
                slotFramesSeen[slot]++
                slot = if (slot == ringCapacity - 1) 0 else slot + 1
            }

            // Retire the oldest block once it has accumulated a full
            // 400ms span.
            if (openCount > 0 && slotFramesSeen[ringHead] >= blockFrames) {
                retireBlock(ringHead)
                dropOldest()
            }
        }
    }

    /** Open a block in the slot after the newest, its sums and frame count zeroed. */
    private fun openBlock() {
        check(openCount < ringCapacity) { "gating-block ring overrun: $openCount open of $ringCapacity" }
        val slot = (ringHead + openCount) % ringCapacity
        val ch = channelCount
        for (c in 0 until ch) slotSumSquares[slot * ch + c] = 0.0
        val seriesBase = slot * seriesCount
        for (s in 0 until seriesCount) slotSeriesSums[seriesBase + s] = 0.0
        slotFramesSeen[slot] = 0
        openCount++
    }

    /** Release the oldest open block's slot. */
    private fun dropOldest() {
        ringHead = if (ringHead == ringCapacity - 1) 0 else ringHead + 1
        openCount--
    }

    /** Score the ring's block in [slot] (this class's own producer retiring it). */
    private fun retireBlock(slot: Int) {
        scoreBlock(slotFramesSeen[slot], slotSumSquares, slot * channelCount, slotSeriesSums, slot * seriesCount)
    }

    /**
     * Score one block from its raw linear state: [framesSeen] frames, its per-channel K-weighted sums of squares at
     * `kSums[kBase + channel]` and its channel-summed series sums at `seriesSums[seriesBase + series]`. The one consumer
     * of a block's state, whichever producer accumulated it ([accumulate], or [NativeLoudnessScanMeter]).
     */
    private fun scoreBlock(framesSeen: Int, kSums: DoubleArray, kBase: Int, seriesSums: DoubleArray, seriesBase: Int) {
        if (framesSeen <= 0) return
        // Channel-SUM per BS.1770-4 (G=1.0 for L/R): meanSquare here is
        // Σ_i meanSquare_i, NOT an average across channels. The block's
        // per-channel sums are already the per-channel sum-of-squares; dividing
        // by framesSeen (a per-channel frame count) alone yields the
        // channel-summed mean square. Dividing by channelCount as well would
        // compute a channel-AVERAGE instead, under-reporting every stereo
        // file's integrated LUFS by 10*log10(channelCount) — 3.01 dB for
        // stereo. The channel sum runs from 0.0 in
        // channel order, as DoubleArray.sum() does, so the figure is unchanged.
        val ch = channelCount
        var sumSquares = 0.0
        for (c in 0 until ch) sumSquares += kSums[kBase + c]
        val meanSquare = sumSquares / framesSeen
        if (meanSquare > 0.0) {
            blockLoudnessesLufs.add(-0.691 + 10.0 * log10(meanSquare))
            if (lowBand != null) retainSeries(meanSquare, seriesSums, seriesBase, framesSeen)
        }
    }

    /** Keep a scored block's K mean-square and series mean-squares, aligned with [blockLoudnessesLufs]. */
    private fun retainSeries(kMeanSquare: Double, seriesSums: DoubleArray, seriesBase: Int, framesSeen: Int) {
        val needed = (retainedBlocks + 1) * seriesStride
        if (needed > retainedSeries.size) retainedSeries = retainedSeries.copyOf(max(needed, retainedSeries.size * 2))
        val base = retainedBlocks * seriesStride
        retainedSeries[base] = kMeanSquare
        for (s in 0 until seriesCount) retainedSeries[base + 1 + s] = seriesSums[seriesBase + s] / framesSeen
        retainedBlocks++
    }

    /**
     * Score [count] blocks a native producer retired, in retire order: block `i` saw `framesSeen[i]` frames, its K sums
     * are at `kSums[i * channelCount + channel]` and its series sums at `seriesSums[i * seriesCount + series]`, each as
     * accumulated, unscored. Never mixed with [accumulate] on one instance.
     */
    internal fun scoreRetired(count: Int, framesSeen: IntArray, kSums: DoubleArray, seriesSums: DoubleArray) {
        for (i in 0 until count) scoreBlock(framesSeen[i], kSums, i * channelCount, seriesSums, i * seriesCount)
    }

    /**
     * The low-band scalars over the blocks [keep] admits (the loudness gate's final set), or with no gated set at
     * all when [keep] is null. Null when the low band is not measured.
     */
    private fun finishLowBand(peaks: DoubleArray?, keep: ((Double) -> Boolean)?): LowBandScanSeries.LowBandScalars? {
        val series = lowBand ?: return null
        val linearPeaks = requireNotNull(peaks) { "the low band is measured, so its peaks are given" }
        if (keep == null) return series.finishWith(linearPeaks, null, null)
        var kept = 0
        var kSum = 0.0
        val seriesSum = DoubleArray(LowBandScanSeries.SERIES)
        for (i in 0 until retainedBlocks) {
            if (!keep(blockLoudnessesLufs[i])) continue
            val base = i * seriesStride
            kSum += retainedSeries[base]
            for (s in seriesSum.indices) seriesSum[s] += retainedSeries[base + 1 + s]
            kept++
        }
        if (kept == 0) return series.finishWith(linearPeaks, null, null)
        for (s in seriesSum.indices) seriesSum[s] /= kept
        return series.finishWith(linearPeaks, kSum / kept, seriesSum)
    }

    /**
     * Finalize into integrated LUFS / LRA / true-peak. Call only after the
     * full decoded stream has been folded in.
     */
    fun finish(): Result {
        if (!anySample) {
            return Result(integratedLoudnessLufs = null, loudnessRangeLu = null, truePeakDbtp = null)
        }

        // Retire any still-open blocks at end of stream — a genuinely
        // shorter-than-400ms tail block is scored on however many frames it
        // actually saw (honest partial-block energy, not padded with
        // silence), but only if it saw at least half a block's worth —
        // a 2-frame remainder is noise, not a real measurement.
        while (openCount > 0) {
            if (slotFramesSeen[ringHead] >= blockFrames / 2) retireBlock(ringHead)
            dropOldest()
        }
        return score(truePeakLinear, lowBand?.ownPeaks())
    }

    /**
     * [finish] from a native producer's raw state at end of stream: [anySample] as [accumulate] would have set it; the
     * [openCount] still-open blocks oldest first, laid out as [scoreRetired]'s (each scored only if it saw at least half
     * a block, as [finish] does); the linear true peak [truePeakLinear]; and the low band's linear peaks
     * [lowBandPeaks] in [LowBandScanSeries.ownPeaks] order. Never mixed with [accumulate] on one instance.
     */
    internal fun finishFromRaw(
        anySample: Boolean,
        openCount: Int,
        openFramesSeen: IntArray,
        openKSums: DoubleArray,
        openSeriesSums: DoubleArray,
        truePeakLinear: Double,
        lowBandPeaks: DoubleArray?,
    ): Result {
        if (!anySample) {
            return Result(integratedLoudnessLufs = null, loudnessRangeLu = null, truePeakDbtp = null)
        }
        for (i in 0 until openCount) {
            val framesSeen = openFramesSeen[i]
            if (framesSeen >= blockFrames / 2) scoreBlock(framesSeen, openKSums, i * channelCount, openSeriesSums, i * seriesCount)
        }
        return score(truePeakLinear, lowBandPeaks)
    }

    /** Gate, integrate and range the scored blocks; [truePeakLinear] and [lowBandPeaks] are the stream's linear peaks. */
    private fun score(truePeakLinear: Double, lowBandPeaks: DoubleArray?): Result {
        val truePeakDbtp = 20.0 * log10(max(truePeakLinear, MIN_LINEAR_FOR_DB))

        if (blockLoudnessesLufs.isEmpty()) {
            return Result(
                integratedLoudnessLufs = null,
                loudnessRangeLu = null,
                truePeakDbtp = truePeakDbtp,
                lowBand = finishLowBand(lowBandPeaks, null),
            )
        }

        // Pass 1: absolute gate at -70 LUFS.
        val absoluteGated = blockLoudnessesLufs.filter { it > ABSOLUTE_GATE_LUFS }
        if (absoluteGated.isEmpty()) {
            return Result(
                integratedLoudnessLufs = ABSOLUTE_GATE_LUFS,
                loudnessRangeLu = 0.0,
                truePeakDbtp = truePeakDbtp,
                lowBand = finishLowBand(lowBandPeaks, null),
            )
        }

        // Pass 2: relative gate at (ungated mean energy - 10 LU).
        val ungatedMeanEnergy = absoluteGated.map { lufsToEnergy(it) }.average()
        val relativeThresholdLufs = energyToLufs(ungatedMeanEnergy) - RELATIVE_GATE_OFFSET_LU
        val relativeGated = absoluteGated.filter { it > relativeThresholdLufs }
        val finalSet = relativeGated.ifEmpty { absoluteGated }

        val integrated = energyToLufs(finalSet.map { lufsToEnergy(it) }.average())

        // LRA (EBU Tech 3342): absolute gate -70 LUFS, relative gate at
        // (integrated - 20 LU), then P95 - P10 of the remaining set.
        val lraRelativeThreshold = integrated - LRA_RELATIVE_GATE_OFFSET_LU
        val lraSet = absoluteGated.filter { it > lraRelativeThreshold }.sorted()
        val lra = if (lraSet.size >= 2) {
            max(0.0, percentile(lraSet, 0.95) - percentile(lraSet, 0.10))
        } else {
            0.0
        }

        // The low-band series over exactly the final set: a block is in it when it passes the absolute gate and,
        // unless the relative gate emptied (the fallback to the absolute set), the relative gate too.
        val relativeApplies = relativeGated.isNotEmpty()
        val lowBand = finishLowBand(lowBandPeaks) { l -> l > ABSOLUTE_GATE_LUFS && (!relativeApplies || l > relativeThresholdLufs) }

        return Result(
            integratedLoudnessLufs = integrated,
            loudnessRangeLu = lra,
            truePeakDbtp = truePeakDbtp,
            lowBand = lowBand,
        )
    }

    data class Result(
        val integratedLoudnessLufs: Double?,
        val loudnessRangeLu: Double?,
        val truePeakDbtp: Double?,
        /** The Tempered Foundation's scan scalars; null unless the accumulator was built with `measureLowBand`. */
        val lowBand: LowBandScanSeries.LowBandScalars? = null,
    )

    companion object {
        private const val ABSOLUTE_GATE_LUFS = -70.0
        private const val RELATIVE_GATE_OFFSET_LU = 10.0
        private const val LRA_RELATIVE_GATE_OFFSET_LU = 20.0
        private const val MIN_LINEAR_FOR_DB = 1.0e-12

        /**
         * ITU-R BS.1770-5 (11/2023), Annex 2 "Guidelines for accurate
         * measurement of 'true-peak' level", §3 "Detailed description": "One
         * set of filter coefficients (for the order 48, 4-phase, FIR
         * interpolating) that would satisfy the requirements" — entered
         * verbatim, column by column (Phase 0 … Phase 3, twelve taps each,
         * top to bottom). Source:
         * https://www.itu.int/dms_pubrec/itu-r/rec/bs/R-REC-BS.1770-5-202311-I!!PDF-E.pdf
         * (the Annex 2 §3 table). Unity-gain normalised by the standard
         * (each phase sums to ~1: 1.0016 for the outer phases, 0.9730 for the
         * inner), so no 4x gain compensation is applied. Internal, not
         * private, so the test suite can derive its expected figures from the
         * very table the meter runs.
         */
        internal val TRUE_PEAK_PHASES: Array<DoubleArray> = arrayOf(
            // Phase 0
            doubleArrayOf(
                0.0017089843750, 0.0109863281250, -0.0196533203125, 0.0332031250000,
                -0.0594482421875, 0.1373291015625, 0.9721679687500, -0.1022949218750,
                0.0476074218750, -0.0266113281250, 0.0148925781250, -0.0083007812500,
            ),
            // Phase 1
            doubleArrayOf(
                -0.0291748046875, 0.0292968750000, -0.0517578125000, 0.0891113281250,
                -0.1665039062500, 0.4650878906250, 0.7797851562500, -0.2003173828125,
                0.1015625000000, -0.0582275390625, 0.0330810546875, -0.0189208984375,
            ),
            // Phase 2
            doubleArrayOf(
                -0.0189208984375, 0.0330810546875, -0.0582275390625, 0.1015625000000,
                -0.2003173828125, 0.7797851562500, 0.4650878906250, -0.1665039062500,
                0.0891113281250, -0.0517578125000, 0.0292968750000, -0.0291748046875,
            ),
            // Phase 3
            doubleArrayOf(
                -0.0083007812500, 0.0148925781250, -0.0266113281250, 0.0476074218750,
                -0.1022949218750, 0.9721679687500, 0.1373291015625, -0.0594482421875,
                0.0332031250000, -0.0196533203125, 0.0109863281250, 0.0017089843750,
            ),
        )

        private fun lufsToEnergy(lufs: Double): Double = 10.0.pow((lufs + 0.691) / 10.0)
        private fun energyToLufs(energy: Double): Double = -0.691 + 10.0 * log10(max(energy, 1e-15))

        private fun percentile(sorted: List<Double>, p: Double): Double {
            if (sorted.isEmpty()) return 0.0
            val idx = (p * (sorted.size - 1)).coerceIn(0.0, (sorted.size - 1).toDouble())
            val lo = idx.toInt()
            val hi = (lo + 1).coerceAtMost(sorted.size - 1)
            val frac = idx - lo
            return sorted[lo] * (1 - frac) + sorted[hi] * frac
        }

        /**
         * BS.1770-4 K-weighting high-shelf stage coefficients (Stage 1 —
         * models the acoustic effect of the head), bilinear-transformed from
         * the standard's documented analog prototype for an arbitrary [fs].
         *
         * Reference design values match the standard's canonical 48kHz
         * table (a: 1.0, -1.69065929318241, 0.73248077421585; b:
         * 1.53512485958697, -2.69169618940638, 1.19839281085285) when
         * evaluated at fs=48000 — re-derived per-[fs] here (rather than
         * hardcoding that single table) since the Assay must handle
         * arbitrary source sample rates (44.1k/48k/88.2k/96k/176.4k/192k
         * are all in-cohort for a hi-res-focused engine).
         */
        /**
         * The K-weighting cascade at [fs], the high shelf then the high-pass: the one design the loudness figure,
         * the scan's K-weighted products ([LowBandScanSeries]) and the resolver's band-centre K gains
         * (`TemperedResolution`) all read.
         */
        internal fun kWeightingSections(fs: Int): List<AssayBiquadCoefficients> =
            listOf(highShelfCoefficients(fs), highPassCoefficients(fs))

        private fun highShelfCoefficients(fs: Int): AssayBiquadCoefficients {
            val fc = 1681.9744509555319
            val gainDb = 3.999843853973347
            val q = 0.7071752369554196
            val k = tan(PI * fc / fs)
            val vh = 10.0.pow(gainDb / 20.0)
            val vb = vh.pow(0.4996667741545416)
            val a0 = 1.0 + k / q + k * k
            val b0 = (vh + vb * k / q + k * k) / a0
            val b1 = 2.0 * (k * k - vh) / a0
            val b2 = (vh - vb * k / q + k * k) / a0
            val a1 = 2.0 * (k * k - 1.0) / a0
            val a2 = (1.0 - k / q + k * k) / a0
            return AssayBiquadCoefficients(b0, b1, b2, a1, a2)
        }

        /**
         * BS.1770-4 K-weighting high-pass stage coefficients (Stage 2 —
         * models reduced low-frequency sensitivity of hearing), re-derived
         * per-[fs] the same way as [highShelfCoefficients].
         */
        private fun highPassCoefficients(fs: Int): AssayBiquadCoefficients {
            val fc = 38.13547087602444
            val q = 0.5003270373238773
            val k = tan(PI * fc / fs)
            val a0 = 1.0 + k / q + k * k
            val b0 = 1.0 / a0
            val b1 = -2.0 / a0
            val b2 = 1.0 / a0
            val a1 = 2.0 * (k * k - 1.0) / a0
            val a2 = (1.0 - k / q + k * k) / a0
            return AssayBiquadCoefficients(b0, b1, b2, a1, a2)
        }
    }
}
