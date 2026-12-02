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

import com.voxmachinaaudio.player.audio.tempered.PunchFollower
import com.voxmachinaaudio.player.audio.tempered.SubOctaveSynthesiser
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/**
 * The Basshead's Benediction's scan scalars (execution doc §5.2, §5.4-0), measured in the loudness pass beside the
 * integrated loudness, on the same 400 ms blocks and the same gate ([LoudnessAccumulator] owns both and feeds this
 * class one frame at a time).
 *
 * The definitions are those of (`tools/tempered_bench/measure.py`, `render.py`'s `f_corner_of`), with each peak
 * but `P_A` taken as a 4x true peak through the shared [TruePeakInterpolator]:
 * - **`B_t`**: the gated mean-square of a 2nd-order Butterworth low-pass at `f_c` over the K-weighted gated
 *   mean-square, both summed over channels and taken over the same surviving blocks, in dB.
 * - **`f_corner`**: from the nine third-octave band levels (3rd-order Butterworth band-passes, each level relative
 *   to the K-weighted gated mean-square), the lowest band of the contiguous run, walking down from 80 Hz, that stays
 *   within `X` of the power mean of the 100 and 125 Hz bands; 100 Hz when even 80 falls short. A band with no
 *   energy has no level and ends the walk.
 * - **`P_low`**: the true peak of the production first-order low-pass `LP1` at `f_c`.
 * - **`P_A`** (it replaces `P_band`): the peak of the phase-halving divider's envelope `A = √(I² + Q²)`,
 *   taken over the scan's samples (a sample peak, not a true peak: the bound it feeds is on samples, and the stage's
 *   inter-sample excess is `ε_A`'s, `TemperedResolution`), `I` and `Q` the two all-pass branches of the quadrature pair on tier 2's
 *   source band (a 4th-order Butterworth band-pass `[2·f_T, 2·f_corner·2^(−1/6)]`; its upper edge is twice the post-filter's
 *   low-pass edge, §2 "Narrow the source band"), all through the [SubOctaveSynthesiser]'s own sections so the scan and the
 *   stage have one divider front (the scan's native port runs those same sections, held bit-for-bit: see the last paragraph). `A` is the divider's envelope, not `|band|`: it is not bounded below by it (the pair's quadrature
 *   error δ gives `A² ∈ [1 ± sin δ]` times the envelope's square, so `A` can sit up to about 0.44 % under at the family's
 *   worst δ of 0.508°, and about 0.033 % under at 44.1 kHz and above, δ = 0.038°), so the old `P_band` was not a bound for it. `f_corner` is known only at the end of the pass,
 *   so every admissible corner's front is run and the one for the track's `f_corner` is kept. None is kept when tier 2 is
 *   inadmissible (`f_corner ≤ f_T`). Stored as `sourceEnvelopePeakDbtp`, in dB.
 * - **The shelf's four energy ratios**: tier 1's
 *   shelf adds `a·LP1(x)` to the track, so over the same gated blocks any filtered view's energy is exactly
 *   quadratic in `a`. With `E0` the gated mean-square of `LP2(x)` (the `B_t` low-pass) and `K0` the K-weighted one:
 *   `c` = ⟨`LP2(x)·LP2(LP1 x)`⟩/`E0`, `d` = ⟨`LP2(LP1 x)²`⟩/`E0`, `c_K` = ⟨`K(x)·K(LP1 x)`⟩/`K0` and
 *   `d_K` = ⟨`K(LP1 x)²`⟩/`K0`. They give the shelf's exact effect on `B_t` and on the loudness, for this track.
 * - **The empty-band levels `E_b`**: the 40, 50, 63 and 80 Hz band levels above, re the power mean of the
 *   100 and 125 Hz bands (the reference the corner walk already forms), in dB. The bands tier 2 can fill.
 * - **The synthesis band energies `S_b`**: the synthesiser at σ = 1 ([SubOctaveSynthesiser]: the source band,
 *   the quadrature pair, the phase-halving divider, the Butterworth post-filter) is run through each admissible corner's chain, as `P_A`
 *   is (one run), and its output's energy in each third-octave band below that corner is accumulated through the SAME band
 *   filters that give `E_b` (fresh state), gated with the loudness, re the same 100/125 Hz reference, in dB. The
 *   track's own corner's bands are kept. The scan and the stage run the SAME divider (it has no hysteresis, so nothing is set
 *   at scan time that the stage must set differently; the zero-crossing divider's h = 0 scan figure and its disclosure are gone;
 *   the scan's native port of it is held bit-for-bit to it, see the last paragraph).
 *   `S_b` adds to `E_b` as uncorrelated energy in the resolver (an assumption, disclosed): the divider's output is
 *   phase-locked to its source, so where the track already carries the octave below, the landed band may sit up to about +3 dB
 *   above the profile (coherent) or below it (anti-phase); the assumption bounds the expectation, not each band.
 * - **`P_shape`**: the true peak of `d(t)·LP1(x)` per channel at k = 1, `d` from the [PunchFollower] on the
 *   channel mean, clamped at `d_max`; the figure tier 3's `k` is solved from (`TemperedResolution.shapingGainFor`).
 * - **The reference re `K0`**: the 100/125 Hz power mean the corner walk forms, in dB re the K-weighted gated
 *   mean-square, so `E_b` and `S_b` (stored re that reference) can be read re `K0` for the net-level figure.
 * - **The shaping's three K products** (the net level's tier-3 terms): with `s = d(t)·LP1(x)` at k = 1 per
 *   channel, through a K-weighting cascade of its own from rest, `xs` = ⟨`K(x)·K(s)`⟩/`K0`, `ls` = ⟨`K(LP1 x)·K(s)`⟩/`K0`
 *   and `ss` = ⟨`K(s)²`⟩/`K0`, gated with the loudness. The stage's output `H·(x + a·LP1x + k·s + σ·synth)` then has
 *   K-weighted energy `K0·(1 + 2a·c_K + a²·d_K + 2k·xs + 2ak·ls + k²·ss + σ²·T2K)`, exact in `(a, k)` (the tier-2
 *   cross terms taken as zero, as `S_b` is uncorrelated above).
 *
 * - **The upper band's five figures** (first-order, 3 kHz): with `HP1` the production first-order high-pass at
 *   [TemperedConstants.UPPER_CORNER_HZ] (`ButterworthDesign.highPass`, per channel, at the scan's rate), `P_high` = the
 *   SAMPLE peak of `HP1(x)` over the whole track and all channels, kept as the row's "upper band measured" marker (not a true peak and not a clip bound), and the four
 *   K-weighted products `xh` = ⟨`K(x)·K(HP1 x)`⟩/`K0`, `lh` = ⟨`K(LP1 x)·K(HP1 x)`⟩/`K0`, `sh` = ⟨`K(s)·K(HP1 x)`⟩/`K0` and
 *   `hh` = ⟨`K(HP1 x)²`⟩/`K0`, formed as the shelf's and the shaping's are (the same gated blocks, the same normalisation;
 *   `K(HP1 x)` is `HP1` on the loudness pass's `K(x)`, as `K(LP1 x)` is `LP1` on it: every filter is linear and starts from
 *   rest). The resolver reads the four K products (the size's clamp and the stated level) and the peak for presence and finiteness only (its value sets nothing). A scan rate whose Nyquist is at or below the corner ([upperBandMeasurable]) builds no
 *   `HP1` (`ButterworthDesign.highPass` needs the corner under Nyquist) and stores all five as NULL: the row is measured
 *   without them ([lowBandScalarsAbsent][com.voxmachinaaudio.player.data.loudness.lowBandScalarsAbsent] does not
 *   re-measure it for them).
 *
 * Every filter runs per channel in double precision from silence at the stream's start, as the loudness filters do.
 *
 * Amended for the loudness scan only: the scan may run a native implementation of this series'
 * per-frame work ([NativeLoudnessScanMeter], handed the coefficients this class builds, its raw state finished by [finishWith]),
 * held to a permanent bit-for-bit equality test against this Kotlin series and re-witnessed on the G8 whenever either side changes.
 */
internal class LowBandScanSeries(private val channelCount: Int, private val sampleRateHz: Int) {

    private val levelLowPass = Array(channelCount) {
        AssayCascade(ButterworthDesign.lowPass(TemperedConstants.LOW_BAND_LEVEL_ORDER, TemperedConstants.SHELF_CORNER_HZ, sampleRateHz))
    }
    private val bandSections = Array(TemperedConstants.THIRD_OCTAVE_CENTRES_HZ.size) { b ->
        val centre = TemperedConstants.THIRD_OCTAVE_CENTRES_HZ[b]
        ButterworthDesign.bandPass(
            TemperedConstants.THIRD_OCTAVE_ORDER, centre * THIRD_OCTAVE_EDGE_DOWN, centre * THIRD_OCTAVE_EDGE_UP, sampleRateHz,
        )
    }
    private val bands = Array(bandSections.size) { b -> Array(channelCount) { AssayCascade(bandSections[b]) } }
    private val onePole = Array(channelCount) {
        AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, sampleRateHz))
    }
    private val onePolePeak = Array(channelCount) { TruePeakInterpolator() }
    // The shelf's two views, `LP2(LP1 x)` and `K(LP1 x)`. Every filter here is linear and time-invariant and starts
    // from rest, so the order of a cascade does not change its output: each view is `LP1` applied to a signal the pass
    // already has, `LP2(x)` and the meter's own `K(x)`.
    private val shelfOfLevel = Array(channelCount) {
        AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, sampleRateHz))
    }
    private val shelfOfLoudness = Array(channelCount) {
        AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, sampleRateHz))
    }
    // Each admissible corner's synthesiser (σ = 1, see the class KDoc) per channel, and the third-octave band
    // filters below that corner on its output, the same sections as `bands`. `P_A` is read off the same run.
    private val synthesisers = Array(TemperedConstants.ADMISSIBLE_CORNERS_HZ.size) { s ->
        Array(channelCount) { SubOctaveSynthesiser(TemperedConstants.ADMISSIBLE_CORNERS_HZ[s], sampleRateHz) }
    }
    private val synthesisBands = Array(SYNTHESIS_SERIES.size) { i ->
        Array(channelCount) { AssayCascade(bandSections[SYNTHESIS_SERIES[i].second]) }
    }
    // The Coda's upper band: absent (null) when the scan rate leaves no room for the 3 kHz corner under Nyquist.
    private val upperBand: UpperBand? = if (upperBandMeasurable(sampleRateHz)) UpperBand(channelCount, sampleRateHz) else null
    private val follower = PunchFollower(sampleRateHz)
    private val shapingPeak = Array(channelCount) { TruePeakInterpolator() }
    // K(s) per channel on the shaping s = d·LP1(x), and the frame's K(x), K(LP1 x) held for the products.
    private val loudnessOfShaping = Array(channelCount) { AssayCascade(LoudnessAccumulator.kWeightingSections(sampleRateHz)) }
    private val loudnessOfFrame = DoubleArray(channelCount)
    private val shelfLoudnessOfFrame = DoubleArray(channelCount)
    private val onePoleOfFrame = DoubleArray(channelCount)
    private var frameSum = 0.0

    private var onePolePeakLinear = 0.0
    private val sourceEnvelopePeakLinear = DoubleArray(synthesisers.size)
    private var shapingPeakLinear = 0.0

    /**
     * The current frame's channel-summed energy per series ([SERIES]): the `B_t` low-pass, the nine bands, the
     * shelf's four products (`LP2(x)·LP2(LP1 x)`, `LP2(LP1 x)²`, `K(x)·K(LP1 x)`, `K(LP1 x)²`), the ten
     * synthesis band energies ([SYNTHESIS_SERIES]: per admissible corner, each band below it), then the shaping's
     * three K products (`K(x)·K(s)`, `K(LP1 x)·K(s)`, `K(s)²`), then the upper band's four K products (`K(x)·K(HP1 x)`,
     * `K(LP1 x)·K(HP1 x)`, `K(s)·K(HP1 x)`, `K(HP1 x)²`; all zero when [upperBand] is absent).
     */
    val frameEnergy = DoubleArray(SERIES)

    /*
     * Read-only views of the design this series runs (the loudness scan's native meter is
     * handed these exact coefficients at create). Every filter is the same design on every channel, so channel 0's is read.
     */
    internal val levelLowPassDesign: List<AssayBiquadCoefficients> get() = designOf(levelLowPass[0])
    internal val bandDesigns: List<List<AssayBiquadCoefficients>> get() = bandSections.toList()
    internal val onePoleDesign: List<AssayBiquadCoefficients> get() = designOf(onePole[0])
    internal val shelfOfLevelDesign: List<AssayBiquadCoefficients> get() = designOf(shelfOfLevel[0])
    internal val shelfOfLoudnessDesign: List<AssayBiquadCoefficients> get() = designOf(shelfOfLoudness[0])

    /** The upper band's `HP1` on `x` and on `K(x)`; null when [upperBandMeasurable] is false at this rate. */
    internal val upperPassDesign: List<AssayBiquadCoefficients>? get() = upperBand?.let { designOf(it.pass[0]) }
    internal val upperOfLoudnessDesign: List<AssayBiquadCoefficients>? get() = upperBand?.let { designOf(it.ofLoudness[0]) }

    /** The synthesiser of admissible corner [corner] (channel 0's; its section lists are its design). */
    internal fun synthesiserDesign(corner: Int): SubOctaveSynthesiser = synthesisers[corner][0]
    internal fun synthesisBandDesign(series: Int): List<AssayBiquadCoefficients> = designOf(synthesisBands[series][0])

    /** How many synthesis bands each admissible corner feeds, in [frameEnergy] order from the synthesis base. */
    internal val synthesisBandsBelow: IntArray get() = SYNTHESIS_BANDS_BELOW.copyOf()
    internal val synthesisSeriesCount: Int get() = SYNTHESIS_SERIES.size
    internal val shapingLoudnessDesign: List<AssayBiquadCoefficients> get() = designOf(loudnessOfShaping[0])

    /** The punch follower this series runs on the channel mean. */
    internal val followerDesign: PunchFollower get() = follower

    /**
     * Fold one channel's sample [x] of the current frame in, with [kWeighted], the loudness pass's K-weighted value
     * of the same sample. Call for every channel, then [finishFrame], then read [frameEnergy].
     */
    fun process(channel: Int, x: Double, kWeighted: Double) {
        val low = levelLowPass[channel].process(x)
        frameEnergy[0] += low * low
        for (b in bands.indices) {
            val y = bands[b][channel].process(x)
            frameEnergy[1 + b] += y * y
        }
        val lp1 = onePole[channel].process(x)
        onePoleOfFrame[channel] = lp1
        frameSum += x
        val p = onePolePeak[channel].push(lp1)
        if (p > onePolePeakLinear) onePolePeakLinear = p
        val shelfLow = shelfOfLevel[channel].process(low)
        val shelfK = shelfOfLoudness[channel].process(kWeighted)
        frameEnergy[SHELF_LOW_CROSS] += low * shelfLow
        frameEnergy[SHELF_LOW_POWER] += shelfLow * shelfLow
        frameEnergy[SHELF_LOUDNESS_CROSS] += kWeighted * shelfK
        frameEnergy[SHELF_LOUDNESS_POWER] += shelfK * shelfK
        loudnessOfFrame[channel] = kWeighted
        shelfLoudnessOfFrame[channel] = shelfK
        val upper = upperBand
        if (upper != null) {
            val upperP = abs(upper.pass[channel].process(x))
            if (upperP > upper.peakLinear) upper.peakLinear = upperP
            val upperK = upper.ofLoudness[channel].process(kWeighted)
            frameEnergy[UPPER_LOUDNESS_CROSS] += kWeighted * upperK
            frameEnergy[UPPER_SHELF_LOUDNESS_CROSS] += shelfK * upperK
            frameEnergy[UPPER_LOUDNESS_POWER] += upperK * upperK
            upper.loudnessOfFrame[channel] = upperK
        }
        var series = SYNTHESIS_BASE
        for (s in synthesisers.indices) {
            val unit = synthesisers[s][channel]
            val synth = unit.process(x)
            if (unit.envelope > sourceEnvelopePeakLinear[s]) sourceEnvelopePeakLinear[s] = unit.envelope
            for (b in 0 until SYNTHESIS_BANDS_BELOW[s]) {
                val y = synthesisBands[series - SYNTHESIS_BASE][channel].process(synth)
                frameEnergy[series] += y * y
                series++
            }
        }
    }

    /**
     * After every channel of the frame: the follower on the channel mean, `P_shape` through `s = d·LP1(x)`, and the
     * shaping's three K products through `K(s)`, and the upper band's `K(s)·K(HP1 x)`.
     */
    fun finishFrame() {
        val d = follower.process(frameSum / channelCount)
        frameSum = 0.0
        val upper = upperBand
        for (c in 0 until channelCount) {
            val s = d * onePoleOfFrame[c]
            val p = shapingPeak[c].push(s)
            if (p > shapingPeakLinear) shapingPeakLinear = p
            val ks = loudnessOfShaping[c].process(s)
            frameEnergy[SHAPING_LOUDNESS_CROSS] += loudnessOfFrame[c] * ks
            frameEnergy[SHAPING_SHELF_LOUDNESS_CROSS] += shelfLoudnessOfFrame[c] * ks
            frameEnergy[SHAPING_LOUDNESS_POWER] += ks * ks
            if (upper != null) frameEnergy[UPPER_SHAPING_LOUDNESS_CROSS] += ks * upper.loudnessOfFrame[c]
        }
    }

    fun clearFrame() {
        frameEnergy.fill(0.0)
    }

    /**
     * The scalars, from the gated mean-squares of the series over the surviving blocks ([gatedSeriesMeanSquare],
     * indexed as [frameEnergy]) and the K-weighted gated mean-square ([gatedKMeanSquare]). Both are null when no
     * block survived the gate; the level scalars are then absent and only the peaks (`P_low`, `P_shape`) are reported.
     */
    fun finish(gatedKMeanSquare: Double?, gatedSeriesMeanSquare: DoubleArray?): LowBandScalars =
        finishWith(ownPeaks(), gatedKMeanSquare, gatedSeriesMeanSquare)

    /**
     * This series' own linear peaks, as [finish] reads them, laid out [PEAK_ONE_POLE], [PEAK_SHAPING], [PEAK_UPPER] (0
     * when [upperBand] is absent, never read then) and the [TemperedConstants.ADMISSIBLE_CORNERS_HZ] source envelopes
     * from [PEAK_SOURCE_ENVELOPE]: the raw state a native producer hands over in the same layout.
     */
    internal fun ownPeaks(): DoubleArray {
        val peaks = DoubleArray(PEAKS)
        peaks[PEAK_ONE_POLE] = onePolePeakLinear
        peaks[PEAK_SHAPING] = shapingPeakLinear
        peaks[PEAK_UPPER] = upperBand?.peakLinear ?: 0.0
        for (s in sourceEnvelopePeakLinear.indices) peaks[PEAK_SOURCE_ENVELOPE + s] = sourceEnvelopePeakLinear[s]
        return peaks
    }

    /** [finish] over the linear [peaks] given in [ownPeaks]' layout (this series' own, or a native producer's). */
    internal fun finishWith(peaks: DoubleArray, gatedKMeanSquare: Double?, gatedSeriesMeanSquare: DoubleArray?): LowBandScalars {
        require(peaks.size == PEAKS) { "the low band carries $PEAKS linear peaks" }
        val lowPeakDbtp = toDb20(peaks[PEAK_ONE_POLE])
        val shapingPeakDbtp = toDb20(peaks[PEAK_SHAPING])
        val upper = upperBand
        val upperPeakDbtp = if (upper != null) toDb20(peaks[PEAK_UPPER]) else null
        if (gatedKMeanSquare == null || gatedSeriesMeanSquare == null || gatedKMeanSquare <= 0.0) {
            return LowBandScalars(
                lowBandLevelDb = null, cornerHz = null, lowPeakDbtp = lowPeakDbtp, sourceEnvelopePeakDbtp = null,
                shapingPeakDbtp = shapingPeakDbtp, upperPeakDbtp = upperPeakDbtp, scanSampleRateHz = sampleRateHz,
            )
        }
        val e0 = gatedSeriesMeanSquare[0]
        val levelMeasured = e0 > 0.0
        val levelDb = ratioDb(gatedSeriesMeanSquare[0], gatedKMeanSquare)
        val bandDb = DoubleArray(bands.size) { ratioDb(gatedSeriesMeanSquare[1 + it], gatedKMeanSquare) }
        val reference = referenceOf(bandDb)
        val corner = cornerOf(bandDb)
        val source = TemperedConstants.ADMISSIBLE_CORNERS_HZ.indexOfFirst { it == corner }
        val emptyBandDb = Array(TemperedConstants.SYNTHESIS_BANDS_HZ.size) { i ->
            (bandDb[TemperedConstants.SYNTHESIS_BAND_INDEX[i]] - reference).takeIf { it.isFinite() }
        }
        val synthesisBandDb = Array<Double?>(TemperedConstants.SYNTHESIS_BANDS_HZ.size) { null }
        if (source >= 0) {
            for ((series, pair) in SYNTHESIS_SERIES.withIndex()) {
                if (pair.first != source) continue
                val band = TemperedConstants.SYNTHESIS_BAND_INDEX.indexOf(pair.second)
                synthesisBandDb[band] = (ratioDb(gatedSeriesMeanSquare[SYNTHESIS_BASE + series], gatedKMeanSquare) - reference)
                    .takeIf { it.isFinite() }
            }
        }
        return LowBandScalars(
            lowBandLevelDb = levelDb.takeIf { it.isFinite() },
            cornerHz = corner,
            lowPeakDbtp = lowPeakDbtp,
            sourceEnvelopePeakDbtp = if (source >= 0) toDb20(peaks[PEAK_SOURCE_ENVELOPE + source]) else null,
            shelfLowCross = if (levelMeasured) gatedSeriesMeanSquare[SHELF_LOW_CROSS] / e0 else null,
            shelfLowPower = if (levelMeasured) gatedSeriesMeanSquare[SHELF_LOW_POWER] / e0 else null,
            shelfLoudnessCross = gatedSeriesMeanSquare[SHELF_LOUDNESS_CROSS] / gatedKMeanSquare,
            shelfLoudnessPower = gatedSeriesMeanSquare[SHELF_LOUDNESS_POWER] / gatedKMeanSquare,
            emptyBand40Db = emptyBandDb[0],
            emptyBand50Db = emptyBandDb[1],
            emptyBand63Db = emptyBandDb[2],
            emptyBand80Db = emptyBandDb[3],
            synthBand40Db = synthesisBandDb[0],
            synthBand50Db = synthesisBandDb[1],
            synthBand63Db = synthesisBandDb[2],
            synthBand80Db = synthesisBandDb[3],
            shapingPeakDbtp = shapingPeakDbtp,
            bandReferenceDb = reference.takeIf { it.isFinite() },
            shapingLoudnessCross = gatedSeriesMeanSquare[SHAPING_LOUDNESS_CROSS] / gatedKMeanSquare,
            shapingShelfLoudnessCross = gatedSeriesMeanSquare[SHAPING_SHELF_LOUDNESS_CROSS] / gatedKMeanSquare,
            shapingLoudnessPower = gatedSeriesMeanSquare[SHAPING_LOUDNESS_POWER] / gatedKMeanSquare,
            upperPeakDbtp = upperPeakDbtp,
            upperLoudnessCross = if (upper != null) gatedSeriesMeanSquare[UPPER_LOUDNESS_CROSS] / gatedKMeanSquare else null,
            upperShelfLoudnessCross = if (upper != null) gatedSeriesMeanSquare[UPPER_SHELF_LOUDNESS_CROSS] / gatedKMeanSquare else null,
            upperShapingLoudnessCross = if (upper != null) gatedSeriesMeanSquare[UPPER_SHAPING_LOUDNESS_CROSS] / gatedKMeanSquare else null,
            upperLoudnessPower = if (upper != null) gatedSeriesMeanSquare[UPPER_LOUDNESS_POWER] / gatedKMeanSquare else null,
            scanSampleRateHz = sampleRateHz,
        )
    }

    /** The upper band's per-channel state: `HP1` on `x`, `HP1` on the loudness pass's `K(x)`, the running sample peak of `HP1(x)` (no true-peak meter), and the frame's `K(HP1 x)`. */
    private class UpperBand(channelCount: Int, sampleRateHz: Int) {
        val pass = Array(channelCount) { AssayCascade(ButterworthDesign.highPass(1, TemperedConstants.UPPER_CORNER_HZ, sampleRateHz)) }
        val ofLoudness = Array(channelCount) { AssayCascade(ButterworthDesign.highPass(1, TemperedConstants.UPPER_CORNER_HZ, sampleRateHz)) }
        val loudnessOfFrame = DoubleArray(channelCount)
        /** The SAMPLE peak of `HP1(x)` over the whole track and every channel (one `abs` and compare per channel-sample); see [LowBandScalars.upperPeakDbtp]. */
        var peakLinear = 0.0
    }

    /** The measured scalars, in dB re the stated references; see the class KDoc for each definition. */
    data class LowBandScalars(
        /** `B_t` at `f_c`, dB re the K-weighted gated mean-square; null when no block survived the gate or the surviving blocks hold no energy in the `B_t` low-pass. */
        val lowBandLevelDb: Double?,
        /** `f_corner`, a nominal third-octave value in Hz; null when no block survived the gate. */
        val cornerHz: Double?,
        /** `P_low`, the `LP1` true peak, dBTP. Always measured. */
        val lowPeakDbtp: Double,
        /** `P_A`, the peak of the phase-halving divider's envelope for [cornerHz] (a sample peak, in dB; the column keeps the `Dbtp` suffix of the `P_band` it replaces); null when tier 2 is inadmissible. */
        val sourceEnvelopePeakDbtp: Double?,
        /** `c`, the shelf's cross term in the `B_t` low-pass, re `E0`; null with no gated block or no low-band energy. */
        val shelfLowCross: Double? = null,
        /** `d`, the shelf's own energy in the `B_t` low-pass, re `E0`; null as [shelfLowCross]. */
        val shelfLowPower: Double? = null,
        /** `c_K`, the shelf's cross term in the K-weighted view, re `K0`; null with no gated block. */
        val shelfLoudnessCross: Double? = null,
        /** `d_K`, the shelf's own K-weighted energy, re `K0`; null with no gated block. */
        val shelfLoudnessPower: Double? = null,
        /** `E_b`: the 40, 50, 63 and 80 Hz band levels re the 100/125 Hz power mean, dB; null where a band or the reference has no energy. */
        val emptyBand40Db: Double? = null,
        val emptyBand50Db: Double? = null,
        val emptyBand63Db: Double? = null,
        val emptyBand80Db: Double? = null,
        /** `S_b`: the synthesis energy at σ = 1 through [cornerHz]'s chain in each band below it, re the same reference, dB; null above the corner, when inadmissible, or with no energy. */
        val synthBand40Db: Double? = null,
        val synthBand50Db: Double? = null,
        val synthBand63Db: Double? = null,
        val synthBand80Db: Double? = null,
        /** `P_shape`, the true peak of `d(t)·LP1(x)` at k = 1 (`d` clamped at `d_max`), dBTP. Always measured. */
        val shapingPeakDbtp: Double,
        /** The 100/125 Hz power-mean reference, dB re `K0`; null with no gated block or no energy in either band. */
        val bandReferenceDb: Double? = null,
        /** `xs` = ⟨`K(x)·K(s)`⟩/`K0`, `s = d·LP1(x)` at k = 1; null with no gated block. */
        val shapingLoudnessCross: Double? = null,
        /** `ls` = ⟨`K(LP1 x)·K(s)`⟩/`K0`; null with no gated block. */
        val shapingShelfLoudnessCross: Double? = null,
        /** `ss` = ⟨`K(s)²`⟩/`K0`; null with no gated block. */
        val shapingLoudnessPower: Double? = null,
        /** `P_high`, the SAMPLE peak of `HP1(x)` (`HP1` the first-order high-pass at [TemperedConstants.UPPER_CORNER_HZ]) over the whole track and all channels, dB, floored as every peak here so it is always finite when the band is measurable. It is the row's "upper band measured" marker: not a true peak and not a clip bound; the name keeps `Dbtp` for schema stability only. NULL when the scan rate's Nyquist is at or below the corner ([upperBandMeasurable]). Measured even with no gated block. */
        val upperPeakDbtp: Double? = null,
        /** `xh` = ⟨`K(x)·K(HP1 x)`⟩/`K0`. NULL as [upperPeakDbtp], and with no gated block. */
        val upperLoudnessCross: Double? = null,
        /** `lh` = ⟨`K(LP1 x)·K(HP1 x)`⟩/`K0`. NULL as [upperLoudnessCross]. */
        val upperShelfLoudnessCross: Double? = null,
        /** `sh` = ⟨`K(s)·K(HP1 x)`⟩/`K0`, `s = d·LP1(x)` at k = 1. NULL as [upperLoudnessCross]. */
        val upperShapingLoudnessCross: Double? = null,
        /** `hh` = ⟨`K(HP1 x)²`⟩/`K0`. NULL as [upperLoudnessCross]. */
        val upperLoudnessPower: Double? = null,
        /** The rate this scan ran at, Hz (`source.sampleRateHz` of the decode; a DSD source's decimator rate): stored as `scanSampleRateHz`, the key of tier 2's rate term. */
        val scanSampleRateHz: Int? = null,
    ) {
        /** [emptyBand40Db] … [emptyBand80Db], indexed as [TemperedConstants.SYNTHESIS_BANDS_HZ]. */
        fun emptyBandsDb(): Array<Double?> = TemperedConstants.synthesisBandArray(emptyBand40Db, emptyBand50Db, emptyBand63Db, emptyBand80Db)

        /** [synthBand40Db] … [synthBand80Db], indexed as [TemperedConstants.SYNTHESIS_BANDS_HZ]. */
        fun synthBandsDb(): Array<Double?> = TemperedConstants.synthesisBandArray(synthBand40Db, synthBand50Db, synthBand63Db, synthBand80Db)
    }

    companion object {
        /** The `B_t` low-pass, the nine third-octave bands, the shelf's four products, the ten synthesis bands, the shaping's three K products and the upper band's four K products. */
        const val SERIES: Int = 31
        private const val SHELF_LOW_CROSS = 10
        private const val SHELF_LOW_POWER = 11
        private const val SHELF_LOUDNESS_CROSS = 12
        private const val SHELF_LOUDNESS_POWER = 13
        private const val SYNTHESIS_BASE = 14
        private const val SHAPING_LOUDNESS_CROSS = 24
        private const val SHAPING_SHELF_LOUDNESS_CROSS = 25
        private const val SHAPING_LOUDNESS_POWER = 26
        private const val UPPER_LOUDNESS_CROSS = 27
        private const val UPPER_SHELF_LOUDNESS_CROSS = 28
        private const val UPPER_SHAPING_LOUDNESS_CROSS = 29
        private const val UPPER_LOUDNESS_POWER = 30

        /**
         * Whether a scan at [scanRateHz] carries the upper band: its Nyquist lies above [TemperedConstants.UPPER_CORNER_HZ]
         * (`ButterworthDesign.highPass` requires the corner inside (0, fs/2)). The one test the scan, the absent-predicate
         * ([lowBandScalarsAbsent][com.voxmachinaaudio.player.data.loudness.lowBandScalarsAbsent]) and, written out as
         * `scanSampleRateHz > 6000`, its SQL twin share.
         */
        internal fun upperBandMeasurable(scanRateHz: Int): Boolean = scanRateHz / 2.0 > TemperedConstants.UPPER_CORNER_HZ

        /**
         * The synthesis series, in [frameEnergy] order from [SYNTHESIS_BASE]: for each admissible corner (index
         * into [TemperedConstants.ADMISSIBLE_CORNERS_HZ]) each third-octave band index below it, at or above `f_T`.
         */
        private val SYNTHESIS_SERIES: List<Pair<Int, Int>> = TemperedConstants.ADMISSIBLE_CORNERS_HZ.indices.flatMap { s ->
            TemperedConstants.SYNTHESIS_BAND_INDEX.filter { b ->
                TemperedConstants.THIRD_OCTAVE_NOMINAL_HZ[b] < TemperedConstants.ADMISSIBLE_CORNERS_HZ[s]
            }.map { b -> s to b }
        }
        private val SYNTHESIS_BANDS_BELOW: IntArray = IntArray(TemperedConstants.ADMISSIBLE_CORNERS_HZ.size) { s ->
            SYNTHESIS_SERIES.count { it.first == s }
        }

        init {
            check(SYNTHESIS_BASE + SYNTHESIS_SERIES.size == SHAPING_LOUDNESS_CROSS) { "the synthesis bands must end where the shaping products begin" }
            check(SHAPING_LOUDNESS_POWER + 1 == UPPER_LOUDNESS_CROSS) { "the shaping products must end where the upper band's begin" }
            check(UPPER_LOUDNESS_POWER + 1 == SERIES) { "SERIES must count the upper band's products" }
        }

        private val THIRD_OCTAVE_EDGE_DOWN = 10.0.pow(-1.0 / 20.0)
        private val THIRD_OCTAVE_EDGE_UP = 10.0.pow(1.0 / 20.0)
        private const val MIN_LINEAR_FOR_DB = 1.0e-12

        /** [ownPeaks]' layout: `P_low`'s, `P_shape`'s and `P_high`'s linear peaks, then each admissible corner's `P_A`. */
        internal const val PEAK_ONE_POLE = 0
        internal const val PEAK_SHAPING = 1
        internal const val PEAK_UPPER = 2
        internal const val PEAK_SOURCE_ENVELOPE = 3
        internal val PEAKS: Int = PEAK_SOURCE_ENVELOPE + TemperedConstants.ADMISSIBLE_CORNERS_HZ.size

        private fun designOf(cascade: AssayCascade): List<AssayBiquadCoefficients> = cascade.stages.map { it.coefficients }

        private fun toDb20(linear: Double): Double = 20.0 * log10(max(linear, MIN_LINEAR_FOR_DB))

        /** 10·log10(num/den), NaN when either has no energy (as in the bench's `_db10`). */
        private fun ratioDb(num: Double, den: Double): Double =
            if (num > 0.0 && den > 0.0) 10.0 * log10(num / den) else Double.NaN

        /** The power mean of the 100 and 125 Hz band levels, dB (NaN when either has no level). */
        internal fun referenceOf(bandDb: DoubleArray): Double =
            10.0 * log10((10.0.pow(bandDb[7] / 10.0) + 10.0.pow(bandDb[8] / 10.0)) / 2.0)

        /**
         * The bench's `f_corner_of` over the nine band levels: the reference is the power mean of the 100 and 125 Hz
         * bands; walking down from 80 Hz, each band at or above `reference − X` extends the run, and the first that
         * falls short (or has no level: every comparison with NaN is false) ends it. 100 Hz when even 80 falls short.
         */
        internal fun cornerOf(bandDb: DoubleArray): Double {
            val reference = referenceOf(bandDb)
            var index = 7
            for (i in 6 downTo 0) {
                if (bandDb[i] >= reference - TemperedConstants.CORNER_DROP_DB) index = i else break
            }
            return TemperedConstants.THIRD_OCTAVE_NOMINAL_HZ[index]
        }
    }
}
