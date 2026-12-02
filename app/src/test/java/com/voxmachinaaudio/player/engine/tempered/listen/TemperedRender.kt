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

package com.voxmachinaaudio.player.engine.tempered.listen

import com.voxmachinaaudio.player.audio.assay.AssayBiquadCoefficients
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedRow
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import com.voxmachinaaudio.player.engine.tempered.TemperedProcessor
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * The G3c render harness (test-side, never ships): WAV samples in, the PRODUCTION scan ([LoudnessAccumulator] with
 * `measureLowBand`, at the file's rate), the row, [TemperedResolution.resolve] at a notch with a tier mask (the
 * resolver's own `tiers` set: the masked tiers' σ / k / a come out of it as 0, no path in the stage), then the
 * production [TemperedProcessor] from rest over the whole track. There is no post-filter variant (G3d: the stage's
 * post-filter seam is struck, the G3c "gentle" elliptic variant with it, for it put an elliptic post-filter behind the
 * phase-halving divider, a combination no bound covers). The render runs the production post-filter alone.
 */
internal object TemperedRender {
    const val CHUNK = 4096

    val LIFT = setOf(TemperedTier.LIFT)
    val LIFT_SYNTH = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS)
    val ALL = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING)

    fun scan(x: FloatArray, channels: Int, fs: Int, lowBand: Boolean = true): LoudnessAccumulator.Result {
        val acc = LoudnessAccumulator(channelCount = channels, sampleRateHz = fs, measureLowBand = lowBand)
        val frames = x.size / channels
        var f = 0
        while (f < frames) {
            val k = minOf(CHUNK, frames - f)
            acc.accumulate(x.copyOfRange(f * channels, (f + k) * channels), k)
            f += k
        }
        return acc.finish()
    }

    /** The row the scanner would store for [result] (the entity recipe of the stage's own tests). */
    fun rowOf(result: LoudnessAccumulator.Result, fs: Int): TemperedRow? {
        val low = result.lowBand ?: return null
        val entity = LoudnessMeasurementEntity(
            songId = 1L, fingerprint = "f", bitDepth = 24, sampleRate = fs, mimeType = "audio/flac", fileSize = 1L,
            integratedLufs = result.integratedLoudnessLufs ?: return null, truePeakDbtp = result.truePeakDbtp ?: return null,
            measuredAtMs = 1L, provenance = LoudnessProvenance.SCANNED,
            lowBandLevelDb = low.lowBandLevelDb, lowCornerHz = low.cornerHz, lowPeakDbtp = low.lowPeakDbtp,
            sourceEnvelopePeakDbtp = low.sourceEnvelopePeakDbtp, scanSampleRateHz = low.scanSampleRateHz, shelfLowCross = low.shelfLowCross, shelfLowPower = low.shelfLowPower,
            shelfLoudnessCross = low.shelfLoudnessCross, shelfLoudnessPower = low.shelfLoudnessPower,
            emptyBand40Db = low.emptyBand40Db, emptyBand50Db = low.emptyBand50Db, emptyBand63Db = low.emptyBand63Db, emptyBand80Db = low.emptyBand80Db,
            synthBand40Db = low.synthBand40Db, synthBand50Db = low.synthBand50Db, synthBand63Db = low.synthBand63Db, synthBand80Db = low.synthBand80Db,
            shapingPeakDbtp = low.shapingPeakDbtp, bandReferenceDb = low.bandReferenceDb,
            shapingLoudnessCross = low.shapingLoudnessCross, shapingShelfLoudnessCross = low.shapingShelfLoudnessCross,
            shapingLoudnessPower = low.shapingLoudnessPower,
            upperPeakDbtp = low.upperPeakDbtp, upperLoudnessCross = low.upperLoudnessCross, upperShelfLoudnessCross = low.upperShelfLoudnessCross,
            upperShapingLoudnessCross = low.upperShapingLoudnessCross, upperLoudnessPower = low.upperLoudnessPower,
        )
        return TemperedRow.of(entity)
    }

    fun resolve(row: TemperedRow?, notch: Int, tiers: Set<TemperedTier>): TemperedResolution =
        TemperedResolution.resolve(row, notch, FidelityPolicy.SOURCE_MATCHING, tiers)

    /** Seconds for the slowest pole of [sections] to fall 60 dB (a pole at radius r decays as r^n). */
    fun t60Seconds(sections: List<AssayBiquadCoefficients>, fs: Int): Double {
        var rMax = 0.0
        for (s in sections) {
            val disc = s.a1 * s.a1 - 4.0 * s.a2
            val r = if (disc < 0.0) sqrt(s.a2) else maxOf(abs(-s.a1 + sqrt(disc)), abs(-s.a1 - sqrt(disc))) / 2.0
            rMax = maxOf(rMax, r)
        }
        return ln(1000.0) / (-ln(rMax)) / fs
    }

    /**
     * Run the production stage over the whole of [x] from rest at track frame 0 (`fromRest`, a join), in
     * [CHUNK]-frame blocks, and return frames `[from, from + length)` of the output (the whole track by default).
     * An identity [resolution] returns the input window untouched, as the stage does.
     */
    fun render(
        x: FloatArray,
        channels: Int,
        fs: Int,
        resolution: TemperedResolution,
        from: Int = 0,
        length: Int = x.size / channels - from,
        chunk: Int = CHUNK,
    ): FloatArray {
        val stage = TemperedProcessor(channels, fs)
        stage.reset(resolution, fromRest = true, trackFrame = 0L)
        val frames = x.size / channels
        val end = from + length
        val out = FloatArray(length * channels)
        val buf = FloatArray(chunk * channels)
        var f = 0
        while (f < minOf(frames, end)) {
            val n = minOf(chunk, frames - f)
            System.arraycopy(x, f * channels, buf, 0, n * channels)
            stage.process(buf, n)
            val lo = maxOf(f, from)
            val hi = minOf(f + n, end)
            if (hi > lo) System.arraycopy(buf, (lo - f) * channels, out, (lo - from) * channels, (hi - lo) * channels)
            f += n
        }
        return out
    }

    fun db(linear: Double) = 20.0 * log10(linear)
}
