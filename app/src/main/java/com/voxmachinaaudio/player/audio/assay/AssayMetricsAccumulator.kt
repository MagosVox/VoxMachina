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

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Streaming single-pass accumulator for [AssayResult] Tier-1 time-domain
 * metrics, and Tier-2 spectral/loudness metrics.
 *
 * Pure Kotlin, no Android dependency, no buffering of the whole file —
 * [accumulate] is fed successive interleaved-float chunks and the
 * accumulator folds them into running state (EI2/EI3: presence claims are
 * valid incrementally; universal claims are only trustworthy after
 * [finish] is called on the full decoded stream).
 *
 * **EI1/EI9 preservation.** [SpectralAccumulator] and
 * [LoudnessAccumulator] are folded into the *same* [accumulate] call the
 * decode driver already makes once per throttled slice
 * ([AssayDecodeDriver]'s ~80ms-slice + yield loop) — no separate pass
 * over the buffer is added here. A heavier per-chunk FFT/K-weighting cost
 * rides inside the existing throttle discipline rather than running after
 * it.
 *
 * One instance per assay decode. Not thread-safe — the assay decode driver
 * owns a single instance on its own background thread.
 */
internal class AssayMetricsAccumulator(
    private val channelCount: Int,
    /** Declared container bit depth — the quantization-grid resolution to
     *  test samples against (see [BitDepthWitness]). Not itself a measured
     *  value; e.g. 16/24/32 for PCM containers. Clamped to a sane float-PCM
     *  range by the caller before construction. */
    containerBitDepth: Int,
    /** Source sample rate, needed by [SpectralAccumulator] (bin-to-Hz
     *  mapping) and [LoudnessAccumulator] (K-weighting coefficient
     *  derivation, gating-block frame counts). */
    private val sampleRateHz: Int,
) {

    init {
        require(channelCount >= 1) { "channelCount must be >= 1, was $channelCount" }
        require(sampleRateHz > 0) { "sampleRateHz must be > 0, was $sampleRateHz" }
    }

    private val spectral = SpectralAccumulator(channelCount, sampleRateHz)
    private val loudness = LoudnessAccumulator(channelCount, sampleRateHz)

    // Float-domain quantization-grid witness. The assay decode driver feeds
    // this accumulator interleaved float chunks off the standard
    // BufferedSourcePipeline — the same source the audio session itself
    // consumes — so bit-depth analysis here is float-domain by construction.
    // Integer-domain bit analysis (driving an exact witness off
    // FlacIntegerPcmSource/FfmpegIntegerPcmSource directly, no float
    // round-trip) is a documented extension point, not built here —
    // a second decode source off the integer path would reopen the EI4
    // "no second decoder" risk; the decode uses
    // the float path uniformly across FLAC/FFmpeg sources.
    private val bitDepthWitness = BitDepthWitness(containerBitDepth)

    private var monoWitnessed = true      // starts true; falsified on first L != R
    private var phaseInvertedWitnessed = true  // starts true; falsified on first L != -R
    private var sawAnySample = false

    private var clippedCount = 0L
    private var currentClipRun = LongArray(0)  // per-channel running clip-run length
    private var longestClipRun = 0L

    private val dcSum = DoubleArray(0).let { DoubleArray(channelCount) }
    private var sampleCountPerChannel = 0L

    private var peak = 0.0
    private var sumSquares = 0.0
    private var totalSampleCount = 0L

    private var leadingSilenceFrames = 0L
    private var trailingSilenceRunFrames = 0L
    private var sawNonSilentFrame = false
    private var framesDecoded = 0L

    // Correlation accumulators (stereo only — channel 0 vs channel 1).
    private var corrSumXY = 0.0
    private var corrSumX2 = 0.0
    private var corrSumY2 = 0.0

    init {
        currentClipRun = LongArray(channelCount)
    }

    /**
     * Fold one interleaved-float chunk into the running accumulators.
     *
     * @param interleaved Interleaved float samples, [frameCount] *
     *   [channelCount] entries, nominal range [-1.0, 1.0].
     * @param frameCount Number of frames present in [interleaved] (may be
     *   less than the buffer's logical capacity).
     */
    fun accumulate(interleaved: FloatArray, frameCount: Int) {
        if (frameCount <= 0) return
        val ch = channelCount

        // fold this same slice into the spectral/loudness
        // accumulators — same call, same throttled iteration, no extra
        // pass (EI1/EI9 preservation, see class KDoc).
        spectral.accumulate(interleaved, frameCount)
        loudness.accumulate(interleaved, frameCount)

        for (frame in 0 until frameCount) {
            val base = frame * ch
            var frameHasSignal = false

            for (c in 0 until ch) {
                val s = interleaved[base + c].toDouble()
                val mag = abs(s)

                if (mag > SILENCE_THRESHOLD) frameHasSignal = true

                // Peak / RMS
                if (mag > peak) peak = mag
                sumSquares += s * s
                totalSampleCount++

                // DC offset
                dcSum[c] += s
                sampleCountPerChannel++

                // Clipping — full-scale defined as >= CLIP_THRESHOLD magnitude.
                if (mag >= CLIP_THRESHOLD) {
                    clippedCount++
                    currentClipRun[c]++
                    if (currentClipRun[c] > longestClipRun) longestClipRun = currentClipRun[c]
                } else {
                    currentClipRun[c] = 0L
                }

                // Bit-depth witness on this sample.
                bitDepthWitness.witness(s)
            }

            // Mono / phase witnesses need exactly 2 channels to be meaningful.
            if (ch == 2) {
                val l = interleaved[base].toDouble()
                val r = interleaved[base + 1].toDouble()
                if (abs(l - r) > EQUALITY_EPSILON) monoWitnessed = false
                if (abs(l + r) > EQUALITY_EPSILON) phaseInvertedWitnessed = false

                corrSumXY += l * r
                corrSumX2 += l * l
                corrSumY2 += r * r
            }

            // Leading/trailing silence bookkeeping.
            if (frameHasSignal) {
                sawNonSilentFrame = true
                trailingSilenceRunFrames = 0L
            } else {
                if (!sawNonSilentFrame) leadingSilenceFrames++
                trailingSilenceRunFrames++
            }

            sawAnySample = true
        }

        framesDecoded += frameCount
    }

    /**
     * Finalize accumulation into an [AssayResult]-shaped snapshot.
     *
     * Call only after the full decoded stream has been folded in via
     * [accumulate] — universal claims (mono, phase, "no clipping") are only
     * honest once the whole stream has been witnessed (EI2/EI3). The
     * returned snapshot itself carries no [AssayResult.sealed] flag — the
     * caller (the decode driver) sets that on the [AssayResult] it builds
     * from this snapshot, since sealing is a decode-lifecycle concern, not
     * an accumulator concern.
     */
    fun finish(): Snapshot {
        val dcOffsets = if (sampleCountPerChannel > 0) {
            val perChannelCount = sampleCountPerChannel / channelCount
            dcSum.map { if (perChannelCount > 0) it / perChannelCount else 0.0 }
        } else {
            List(channelCount) { 0.0 }
        }

        val rms = if (totalSampleCount > 0) sqrt(sumSquares / totalSampleCount) else 0.0
        val crest = if (rms > MIN_RMS_FOR_CREST && peak.isFinite()) peak / rms else 0.0

        val correlation = if (channelCount == 2 && corrSumX2 > 0.0 && corrSumY2 > 0.0) {
            (corrSumXY / sqrt(corrSumX2 * corrSumY2)).coerceIn(-1.0, 1.0)
        } else null

        val spectralResult = spectral.finish()
        val loudnessResult = loudness.finish()

        return Snapshot(
            effectiveBitDepthStrict = bitDepthWitness.strictEffectiveBits(),
            effectiveBitDepthFloor = bitDepthWitness.practicalFloorBits(),
            monoInStereo = if (channelCount == 2 && sawAnySample) monoWitnessed else null,
            outOfPhase = if (channelCount == 2 && sawAnySample) phaseInvertedWitnessed else null,
            clippedSampleCount = clippedCount,
            longestClippedRunSamples = longestClipRun,
            dcOffsetPerChannel = dcOffsets,
            peakLinear = if (sawAnySample) peak else 0.0,
            rmsLinear = rms,
            crestFactor = crest,
            leadingSilenceFrames = leadingSilenceFrames,
            trailingSilenceFrames = trailingSilenceRunFrames,
            interChannelCorrelation = correlation,
            framesDecoded = framesDecoded,
            spectralEdgeHz = spectralResult.spectralEdgeHz,
            spectralEdgeFloorDbfs = if (spectralResult.spectralEdgeHz != null || spectralResult.noiseFloorDbfs != null) {
                SpectralAccumulator.SPECTRAL_FLOOR_DBFS
            } else {
                null
            },
            noiseFloorDbfs = spectralResult.noiseFloorDbfs,
            integratedLoudnessLufs = loudnessResult.integratedLoudnessLufs,
            loudnessRangeLu = loudnessResult.loudnessRangeLu,
            truePeakDbtp = loudnessResult.truePeakDbtp,
        )
    }

    /** Immutable finalized snapshot — the Tier-1 + Tier-2 subset of [AssayResult]. */
    data class Snapshot(
        val effectiveBitDepthStrict: Int?,
        val effectiveBitDepthFloor: Int?,
        val monoInStereo: Boolean?,
        val outOfPhase: Boolean?,
        val clippedSampleCount: Long,
        val longestClippedRunSamples: Long,
        val dcOffsetPerChannel: List<Double>,
        val peakLinear: Double,
        val rmsLinear: Double,
        val crestFactor: Double,
        val leadingSilenceFrames: Long,
        val trailingSilenceFrames: Long,
        val interChannelCorrelation: Double?,
        val framesDecoded: Long,
        /** Top frequency with energy above [spectralEdgeFloorDbfs]. */
        val spectralEdgeHz: Double?,
        /** Absolute dBFS floor used for [spectralEdgeHz] (RULED decision 2:
         *  -130 dBFS, see [SpectralAccumulator.SPECTRAL_FLOOR_DBFS]). */
        val spectralEdgeFloorDbfs: Double?,
        /** Measured noise floor in dBFS. */
        val noiseFloorDbfs: Double?,
        /** EBU R128 integrated loudness, LUFS. */
        val integratedLoudnessLufs: Double?,
        /** EBU R128 loudness range, LU. */
        val loudnessRangeLu: Double?,
        /** 4x-oversampled true peak, dBTP. */
        val truePeakDbtp: Double?,
    )

    companion object {
        /** Below this magnitude a sample is treated as digital silence for
         *  leading/trailing-silence bookkeeping. -96 dBFS-ish floor — well
         *  below dither noise on any real source, avoids false "non-silent"
         *  reads on dithered near-silence. */
        const val SILENCE_THRESHOLD = 1.0 / 32768.0

        /** Magnitude at/above which a sample is counted as full-scale/clipped.
         *  0.999 rather than exactly 1.0 — float decode of a 16/24-bit
         *  integer full-scale sample may round to slightly under 1.0. */
        const val CLIP_THRESHOLD = 0.999

        /** Tolerance for L==R / L==-R equality witnesses — float decode
         *  round-trip noise, not a real signal difference. */
        const val EQUALITY_EPSILON = 1.0 / 16777216.0  // 2^-24, below 24-bit LSB

        /** RMS floor below which crest factor is reported 0.0 rather than a
         *  meaningless/huge ratio on near-silent material. */
        const val MIN_RMS_FOR_CREST = 1.0e-9
    }
}

/**
 * Witnesses effective bit depth from a float-domain PCM stream.
 *
 * Float samples do not carry an intrinsic integer "bit position" the way
 * raw integer PCM does. This witness approximates both figures by
 * quantization-grid detection against the source's *declared* container bit
 * depth [containerBitDepth] (the number of bits the container promises,
 * e.g. 16/24/32 — not a measured value, purely the grid resolution to test
 * against):
 *
 *  - **Strict effective bits**: for each sample, quantize to every grid
 *    N = 1..[containerBitDepth] and find the smallest N whose grid
 *    reproduces the sample within [GRID_EPSILON]. The strict figure is the
 *    maximum such N witnessed across the stream — i.e. the highest
 *    resolution any single sample demonstrably required.
 *  - **Practical floor bits**: the same per-sample grid-fit N, but taking
 *    the bit depth at which [FLOOR_PERCENTILE] of samples already fit
 *    (rather than the single highest outlier) — the "genuinely used"
 *    resolution, insensitive to one dithered/padded low-bit sample.
 *
 * This is a float-domain *approximation*. An exact witness operating on the
 * native integer decode path directly (no float round-trip noise) is a
 * documented extension point, not built — a second decode
 * source off the integer path would reopen the EI4 "no second decoder" risk.
 */
internal class BitDepthWitness(private val containerBitDepth: Int) {
    init {
        require(containerBitDepth in 1..32) {
            "containerBitDepth must be 1..32, was $containerBitDepth"
        }
    }

    private var maxBitsWitnessed = 0
    // Histogram: count of samples whose smallest fitting grid is exactly N bits.
    private val bitsHistogram = LongArray(containerBitDepth + 1)
    private var sawAnyNonZero = false

    fun witness(sample: Double) {
        val mag = abs(sample)
        if (mag < MIN_MAGNITUDE_TO_WITNESS) return

        // Full-scale-magnitude samples (|sample| >= FULL_SCALE_THRESHOLD, ~1.0)
        // trivially "fit" the coarsest 2-bit grid — every grid's endpoint sits
        // at +-1.0 by construction (see the degenerate-boundary test). Folding
        // these into the grid-fit histogram would collapse a genuinely
        // brickwall-limited/clipped 24-bit master to "2-bit effective" — a
        // false accusation the doctrinal spine forbids.
        // These samples carry no resolution information and are already
        // counted by the clipping metric (AssayMetricsAccumulator.CLIP_THRESHOLD)
        // — excluded here, not witnessed toward the grid-fit floor/strict figures
        // (and NOT counted toward sawAnyNonZero — a stream of ONLY full-scale
        // samples must report null, not a spurious low-bit conclusion).
        if (mag >= FULL_SCALE_THRESHOLD) return

        sawAnyNonZero = true
        val fittedBits = smallestFittingGrid(sample)
        bitsHistogram[fittedBits]++
        if (fittedBits > maxBitsWitnessed) maxBitsWitnessed = fittedBits
    }

    /** Strict effective bits: the highest-resolution grid any single
     *  witnessed sample demonstrably required, 1..[containerBitDepth]. */
    fun strictEffectiveBits(): Int? {
        if (!sawAnyNonZero) return null
        return maxBitsWitnessed.coerceIn(1, containerBitDepth)
    }

    /** Practical floor bits: smallest N such that at least
     *  [FLOOR_PERCENTILE] of witnessed samples fit an N-bit grid — the
     *  "genuinely used" resolution, robust to a single outlier sample. */
    fun practicalFloorBits(): Int? {
        if (!sawAnyNonZero) return null
        val total = bitsHistogram.sum()
        if (total == 0L) return null
        var cumulative = 0L
        for (bits in 1..containerBitDepth) {
            cumulative += bitsHistogram[bits]
            if (cumulative.toDouble() / total.toDouble() >= FLOOR_PERCENTILE) {
                return bits
            }
        }
        return containerBitDepth
    }

    /**
     * Smallest N in 1..[containerBitDepth] such that quantizing [sample] to
     * an N-bit signed grid and back reproduces [sample] within
     * [GRID_EPSILON]. Full-scale is normalized [-1.0, 1.0].
     */
    private fun smallestFittingGrid(sample: Double): Int {
        for (bits in 1..containerBitDepth) {
            val levels = (1L shl (bits - 1)) - 1L  // signed N-bit full-scale step count
            if (levels <= 0L) continue
            val quantized = kotlin.math.round(sample * levels) / levels
            if (abs(quantized - sample) <= GRID_EPSILON) {
                return bits
            }
        }
        return containerBitDepth
    }

    companion object {
        /** Samples below this magnitude are treated as exact silence, not
         *  witnessed toward the bit-depth grid fit (avoids counting
         *  denormal/rounding noise as a 1-bit-grid witness). */
        const val MIN_MAGNITUDE_TO_WITNESS = 1.0e-9

        /** Magnitude at/above which a sample is excluded from the grid-fit
         *  witness histogram as a clip-boundary case
         *  rather than folded in as a spuriously coarse-grid-fitting sample.
         *  Mirrors [AssayMetricsAccumulator.CLIP_THRESHOLD] — the same
         *  full-scale magnitude the clipping metric already counts, so this
         *  witness and the clipping count agree on what "full-scale" means. */
        const val FULL_SCALE_THRESHOLD = AssayMetricsAccumulator.CLIP_THRESHOLD

        /** Tolerance for the quantization-grid-fit test, relative to
         *  full-scale 1.0. Chosen well below a 32-bit LSB so genuine
         *  low-resolution content still fits its true grid. */
        const val GRID_EPSILON = 1.0 / (1L shl 30)

        /** Percentile of samples that must fit a grid for
         *  [practicalFloorBits] to report that grid size. */
        const val FLOOR_PERCENTILE = 0.999
    }
}
