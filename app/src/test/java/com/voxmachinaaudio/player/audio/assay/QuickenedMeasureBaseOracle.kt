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

// FROZEN ORACLE (Rite of the Quickened Measure): the base LoudnessAccumulator and TruePeakInterpolator at ae5b73ddc,
// copied mechanically (git show, then the two class names renamed, nothing else), so the rite's ring and doubled
// history are proven bit-identical against the code they replaced, whatever the working copy holds. It builds the
// unedited AssayBiquad and LowBandScanSeries from production, so it is not circular for the loudness figures; the
// interpolators inside LowBandScanSeries are production on both sides and are proven by the standalone
// BaseTruePeakInterpolator comparison in QuickenedMeasureParityTest. Retired at the rite's seal; the committed
// QuickenedMeasureGoldenTest keeps raw-bit figures this oracle produced.

/**
 * Streaming ITU-R BS.1770 / EBU R128 loudness accumulator — feeds
 * [AssayResult]'s integrated LUFS, loudness-range (LRA), and true-peak
 * (dBTP) Tier-2 fields.
 *
 * Rite of the Charta Unbound — Gate 2 ("Spectral & Loudness").
 *
 * **EI8 (note, not invariant).** This computes LUFS **standalone-correct to
 * R128** — the K-weighting filter, gating, and integration below implement
 * BS.1770-4 directly against literature reference coefficients, not shaped
 * around ReplayGain's API or reference level (-18 LUFS classic RG anchor).
 * If a future ReplayGain rite reuses this accumulator, that is a bonus, not
 * a design constraint honored here (campaign doc: "do NOT shape its API
 * around the unbuilt ReplayGain rite").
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
 *    a fixed-size ring of `BLOCKS_PER_STREAM` in-flight blocks (one opened
 *    every [hopFrames], closed after [blockFrames]) rather than resampling
 *    the whole track — genuinely streaming, O(1) amortized per frame.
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
 *    48-tap, 4-phase polyphase FIR interpolator ([BaseTruePeakInterpolator],
 *    coefficients in [TRUE_PEAK_PHASES], entered verbatim from the Annex 2
 *    table), streaming, with the 12-sample history carried across chunks.
 *    The peak is the maximum absolute value over the sample itself and the
 *    four interpolated phases, so the dBTP figure is never below the sample
 *    peak (Rite of the True Boundary, I-TB-1). Residual: the Annex 2 table's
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
internal class BaseLoudnessAccumulator(
    private val channelCount: Int,
    sampleRateHz: Int,
    /**
     * When true, the Rite of the Tempered Foundation's scan scalars ([LowBandScanSeries]) ride this pass: each
     * series' channel-summed energy is accumulated into every open gating block beside the K-weighted energy, each
     * retired block keeps its series means, and [finish] takes their gated means over exactly the blocks the
     * loudness gate keeps (the same `meanSquare > 0` admission, the same absolute and relative gates, the same
     * fallback). Off for the Assay; on for the loudness scan. Memory: [LowBandScanSeries.SERIES] + 1 doubles per
     * 100 ms block (32 doubles, 31 series plus the energy, since the Coda G1: about 9.2 MB for an hour).
     */
    measureLowBand: Boolean = false,
) {
    init {
        require(channelCount >= 1) { "channelCount must be >= 1" }
        require(sampleRateHz > 0) { "sampleRateHz must be > 0" }
    }

    private val lowBand: LowBandScanSeries? = if (measureLowBand) LowBandScanSeries(channelCount, sampleRateHz) else null
    private val seriesStride = LowBandScanSeries.SERIES + 1 // the K-weighted mean-square, then the series

    /** Per retired (scored) block, in [blockLoudnessesLufs] order: its K mean-square, then each series' mean-square. */
    private var retainedSeries = DoubleArray(if (measureLowBand) 64 * seriesStride else 0)
    private var retainedBlocks = 0

    // Per-channel K-weighting biquad state (two cascaded stages).
    private val highShelf = Array(channelCount) { AssayBiquad(highShelfCoefficients(sampleRateHz)) }
    private val highPass = Array(channelCount) { AssayBiquad(highPassCoefficients(sampleRateHz)) }

    // 400ms gating blocks, 100ms hop (75% overlap) — BS.1770-4.
    private val blockFrames = (sampleRateHz * 0.4).toInt().coerceAtLeast(1)
    private val hopFrames = (sampleRateHz * 0.1).toInt().coerceAtLeast(1)

    /** One in-flight gating block: per-channel running sum-of-squares plus
     *  how many frames it has seen so far. */
    private class OpenBlock(channelCount: Int, seriesCount: Int) {
        val sumSquares = DoubleArray(channelCount)
        /** Channel-summed sum-of-squares per low-band series; empty when the low band is not measured. */
        val seriesSums = DoubleArray(seriesCount)
        var framesSeen = 0
    }

    private val openBlocks = ArrayDeque<OpenBlock>()
    private var framesProcessed = 0L

    private val blockLoudnessesLufs = mutableListOf<Double>()

    private var truePeakLinear = 0.0
    // Per-channel 4x polyphase interpolator state (12-sample history), the
    // same one-instance-per-channel shape as the K-weighting biquads above.
    private val truePeak = Array(channelCount) { BaseTruePeakInterpolator() }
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
            if (framesProcessed % hopFrames == 0L) {
                openBlocks.addLast(OpenBlock(ch, if (lowBand != null) LowBandScanSeries.SERIES else 0))
            }

            for (c in 0 until ch) {
                val raw = interleaved[base + c].toDouble()

                // K-weighting cascade -> mean-square accumulation for every
                // currently open block.
                val kWeighted = highPass[c].process(highShelf[c].process(raw))
                for (block in openBlocks) {
                    block.sumSquares[c] += kWeighted * kWeighted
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
                for (block in openBlocks) {
                    for (s in energy.indices) block.seriesSums[s] += energy[s]
                }
                lowBand.clearFrame()
            }

            for (block in openBlocks) block.framesSeen++
            framesProcessed++

            // Retire the oldest block once it has accumulated a full
            // 400ms span.
            if (openBlocks.isNotEmpty() && openBlocks.first().framesSeen >= blockFrames) {
                retireBlock(openBlocks.removeFirst())
            }
        }
    }

    private fun retireBlock(block: OpenBlock) {
        if (block.framesSeen <= 0) return
        // Channel-SUM per BS.1770-4 (G=1.0 for L/R): meanSquare here is
        // Σ_i meanSquare_i, NOT an average across channels. block.sumSquares
        // is already the per-channel sum-of-squares; dividing by framesSeen
        // (a per-channel frame count) alone yields the channel-summed mean
        // square. Dividing by channelCount as well would compute a
        // channel-AVERAGE instead, under-reporting every stereo file's
        // integrated LUFS by 10*log10(channelCount) — 3.01 dB for stereo
        // (Gate 2 Veritas P0, Logis).
        val meanSquare = block.sumSquares.sum() / block.framesSeen
        if (meanSquare > 0.0) {
            blockLoudnessesLufs.add(-0.691 + 10.0 * log10(meanSquare))
            if (lowBand != null) retainSeries(meanSquare, block)
        }
    }

    /** Keep a scored block's K mean-square and series mean-squares, aligned with [blockLoudnessesLufs]. */
    private fun retainSeries(kMeanSquare: Double, block: OpenBlock) {
        val needed = (retainedBlocks + 1) * seriesStride
        if (needed > retainedSeries.size) retainedSeries = retainedSeries.copyOf(max(needed, retainedSeries.size * 2))
        val base = retainedBlocks * seriesStride
        retainedSeries[base] = kMeanSquare
        for (s in block.seriesSums.indices) retainedSeries[base + 1 + s] = block.seriesSums[s] / block.framesSeen
        retainedBlocks++
    }

    /**
     * The low-band scalars over the blocks [keep] admits (the loudness gate's final set), or with no gated set at
     * all when [keep] is null. Null when the low band is not measured.
     */
    private fun finishLowBand(keep: ((Double) -> Boolean)?): LowBandScanSeries.LowBandScalars? {
        val series = lowBand ?: return null
        if (keep == null) return series.finish(null, null)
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
        if (kept == 0) return series.finish(null, null)
        for (s in seriesSum.indices) seriesSum[s] /= kept
        return series.finish(kSum / kept, seriesSum)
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
        while (openBlocks.isNotEmpty()) {
            val block = openBlocks.removeFirst()
            if (block.framesSeen >= blockFrames / 2) retireBlock(block)
        }

        val truePeakDbtp = 20.0 * log10(max(truePeakLinear, MIN_LINEAR_FOR_DB))

        if (blockLoudnessesLufs.isEmpty()) {
            return Result(
                integratedLoudnessLufs = null,
                loudnessRangeLu = null,
                truePeakDbtp = truePeakDbtp,
                lowBand = finishLowBand(null),
            )
        }

        // Pass 1: absolute gate at -70 LUFS.
        val absoluteGated = blockLoudnessesLufs.filter { it > ABSOLUTE_GATE_LUFS }
        if (absoluteGated.isEmpty()) {
            return Result(
                integratedLoudnessLufs = ABSOLUTE_GATE_LUFS,
                loudnessRangeLu = 0.0,
                truePeakDbtp = truePeakDbtp,
                lowBand = finishLowBand(null),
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
        val lowBand = finishLowBand { l -> l > ABSOLUTE_GATE_LUFS && (!relativeApplies || l > relativeThresholdLufs) }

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
         * the scan's K-weighted products ([LowBandScanSeries], G2a and G3b) and the resolver's band-centre K gains
         * (`TemperedResolution`, G3b) all read.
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

/**
 * One channel's BS.1770-5 Annex 2 true-peak interpolator: a 4x zero-stuffed oversampler and the standard's 48-tap
 * low-pass FIR, evaluated in polyphase form. Each of the four output phases is a 12-tap dot product over the same
 * 12-sample input history ([BaseLoudnessAccumulator.TRUE_PEAK_PHASES]; phase k, tap j is the standard's tap 4j + k, so
 * output phase k of input sample n is Σ_j h[4j + k] · x[n − j]). The history is a ring buffer that persists across
 * calls (streaming: the first taps see silence before the stream starts, exactly as a file that begins from digital
 * silence would).
 */
internal class BaseTruePeakInterpolator {
    private val history = DoubleArray(TAPS_PER_PHASE)
    private var newest = 0

    /**
     * Fold one sample in and return the largest absolute value over the sample itself and the four interpolated
     * phases that follow it.
     */
    fun push(x: Double): Double {
        newest = if (newest == 0) TAPS_PER_PHASE - 1 else newest - 1
        history[newest] = x
        var peak = abs(x)
        for (phase in BaseLoudnessAccumulator.TRUE_PEAK_PHASES) {
            var acc = 0.0
            var idx = newest
            for (tap in 0 until TAPS_PER_PHASE) {
                acc += phase[tap] * history[idx]
                idx = if (idx == TAPS_PER_PHASE - 1) 0 else idx + 1
            }
            val mag = abs(acc)
            if (mag > peak) peak = mag
        }
        return peak
    }

    private companion object {
        const val TAPS_PER_PHASE = 12
    }
}
