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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.audio.assay.AssayCascade
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.KotlinRealFft
import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.audio.assay.TruePeakInterpolator
import com.voxmachinaaudio.player.audio.tempered.PunchFollower
import com.voxmachinaaudio.player.audio.tempered.SubOctaveSynthesiser
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.CrossfadeWindow
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedRow
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The shared fixtures of the stage tests (Basshead's Benediction G3b-G3d): the stress signals, the scan's peaks through the
 * production units, the resolver's bound, the golden fixture reader and the I4 machinery. No test lives here; the old
 * single class `TemperedStageTiersTest` ran about 9.5 minutes, and the Regent's rule is a few minutes a class and 30 s a test,
 * so the classes below it each take a slice (I4 by kind, tier 2's proofs, the tails, the rest).
 *
 * TA1: signals and measures only (the tests that use them carry their own TA1). TA2: none of its own. TA3: the signals are the
 * bench's and the Errant's replicas named at each declaration.
 */
abstract class TemperedStageTestBase {
    internal val all = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING)

    internal fun tempered(
        a: Double, sigma: Double, k: Double, h: Double, corner: Double?, pShape: Double, bound: Double = 1.0 / h,
    ) = TemperedResolution.Tempered(
        liftDb = 20.0 * log10(1.0 + a), shelfGain = a, boundLinear = bound, headroomLinear = h,
        netLevelDb = 0.0, reachesTarget = true, tiers = all, sigma = sigma, shapingGain = k,
        synthesisCornerHz = corner, shapingPeakLinear = pShape,
    )

    // ---- signals -------------------------------------------------------------------------------------------------

    /** `g3b_golden.kick_and_tones`: tones with per-channel phases plus decaying kicks, float32 rounding. */
    internal fun kickAndTones(fs: Int, seconds: Double, tones: List<Pair<Double, Double>>, hits: List<Double>, f0: Double, decay: Double, level: Double): FloatArray {
        val n = Math.round(seconds * fs).toInt()
        val out = FloatArray(n * 2)
        for (i in 0 until n) {
            val t = i.toDouble() / fs
            for (c in 0 until 2) {
                var acc = 0.0
                for ((k, tone) in tones.withIndex()) acc += tone.second * sin(2.0 * PI * tone.first * t + 0.37 * k * (c + 1))
                for (h0 in hits) if (t >= h0) acc += level * (1.0 - 0.1 * c) * exp(-(t - h0) / decay) * sin(2.0 * PI * f0 * (t - h0))
                out[i * 2 + c] = acc.toFloat()
            }
        }
        return out
    }

    /** `g3b_golden.fade_in_bass`: [kickAndTones] plus a bass that fades in linearly over [fadeS] and holds. */
    internal fun fadeInBass(fs: Int, seconds: Double, fadeS: Double, tones: List<Pair<Double, Double>>, bassHz: Double, bassLevel: Double, hits: List<Double>, f0: Double, decay: Double, level: Double): FloatArray {
        val x = kickAndTones(fs, seconds, tones, hits, f0, decay, level)
        val n = x.size / 2
        for (i in 0 until n) {
            val t = i.toDouble() / fs
            val env = min(1.0, t / fadeS)
            for (c in 0 until 2) x[i * 2 + c] = (x[i * 2 + c].toDouble() + env * bassLevel * sin(2.0 * PI * bassHz * t + 0.2 * c)).toFloat()
        }
        return x
    }



    internal val steadySet = listOf(StageStress.FADE_IN_BASS, StageStress.STEADY_BASS)
    internal val memorySet = listOf(StageStress.LOUD_BASS_STOP_KICKS)
    internal val gateSet = listOf(StageStress.BAND_TONE_FADE_IN)
    internal val onsetSet = StageStress.entries.filter { it !in steadySet && it !in memorySet && it !in gateSet }

    /** The source band's centre for [corner]: the geometric mean of `[2·f_T, 2·f_corner·2^(−1/6)]`. */
    internal fun bandCentreHz(corner: Double) = sqrt(2.0 * TemperedConstants.SYNTHESIS_FLOOR_HZ * 2.0 * corner * TemperedConstants.POST_FILTER_PASS_TOP_RATIO)

    internal fun stress(kind: StageStress, fs: Int, seconds: Double, corner: Double): FloatArray {
        val n = (seconds * fs).toInt()
        val out = FloatArray(n * 2)
        if (kind in gateSet) {
            val f = bandCentreHz(corner)
            for (i in 0 until n) {
                val t = i.toDouble() / fs
                val v = (min(1.0, t / STAGE_BAND_FADE_S) * 0.5 * sin(2.0 * PI * f * t)).toFloat()
                out[i * 2] = v
                out[i * 2 + 1] = v
            }
            return out
        }
        if (kind in memorySet) {
            for (i in 0 until n) {
                val t = i.toDouble() / fs
                val v = (loudBassStopKicks(t, repeating = true) / 1.65).toFloat()
                out[i * 2] = v
                out[i * 2 + 1] = v
            }
            return out
        }
        if (kind in steadySet) {
            for (i in 0 until n) {
                val t = i.toDouble() / fs
                val env = if (kind == StageStress.FADE_IN_BASS) min(1.0, t / STAGE_FADE_IN_S) else 1.0
                val v = (env * (0.5 * sin(2.0 * PI * 60.0 * t) + 0.3 * sin(2.0 * PI * 1000.0 * t))).toFloat()
                out[i * 2] = v
                out[i * 2 + 1] = v
            }
            return out
        }
        // The bed: 100 and 125 Hz as the reference, and every synthesis band from the corner up to 80 Hz within X of it.
        val bed = ArrayList<Pair<Double, Double>>()
        bed += 100.0 to 0.12
        bed += 125.0 to 0.12
        for (b in doubleArrayOf(80.0, 63.0, 50.0)) if (b >= corner) bed += b to 0.10
        val hits = (0 until (seconds * 4).toInt()).map { 0.05 + it * 0.25 }
        for (i in 0 until n) {
            val t = i.toDouble() / fs
            for (c in 0 until 2) {
                var acc = 0.0
                for ((k, tone) in bed.withIndex()) acc += tone.second * sin(2.0 * PI * tone.first * t + 0.37 * k * (c + 1))
                acc += when (kind) {
                    StageStress.KICKS -> {
                        var s = 0.0
                        for (h0 in hits) if (t >= h0) s += 0.6 * exp(-(t - h0) / 0.07) * sin(2.0 * PI * (45.0 + 60.0 * exp(-(t - h0) / 0.02)) * (t - h0))
                        s
                    }
                    StageStress.SUB_SWEEP -> 0.5 * sin(2.0 * PI * (20.0 * t + (100.0 - 20.0) / (2.0 * seconds) * t * t))
                    StageStress.SQUARE_BASS -> {
                        var s = 0.0
                        for (harmonic in intArrayOf(1, 3, 5, 7, 9)) s += 0.5 * sin(2.0 * PI * 55.0 * harmonic * t + 0.2 * c) / harmonic
                        s
                    }
                    StageStress.STEP -> if (t < seconds * 0.4) -acc else 0.5 + 0.3 * sin(2.0 * PI * 60.0 * t)
                    else -> error("steady kinds are built above")
                }
                out[i * 2 + c] = acc.coerceIn(-0.999, 0.999).toFloat()
            }
        }
        return out
    }

    /**
     * The debugger's stimulus at [t] seconds, unscaled (`adv4.scenario(80, 40, 0.143, 0.376, klen = 0.02, LA = 0.65,
     * hi = 1.0)`): its two kicks at +0 and +376 ms, or, [repeating], a kick every 376 ms from the stop.
     */
    internal fun loudBassStopKicks(t: Double, repeating: Boolean): Double {
        val env = when {
            t < 1.0 -> 0.5 - 0.5 * cos(PI * t)
            t < STAGE_BASS_STOP_S -> 1.0
            else -> 0.0
        }
        val tb = t - STAGE_BASS_STOP_S
        val kick = tb >= 0.0 && (tb % STAGE_MEMORY_KICK_PERIOD_S) < STAGE_MEMORY_KICK_LENGTH_S && (repeating || tb < 2 * STAGE_MEMORY_KICK_PERIOD_S)
        return 0.65 * env * sin(2.0 * PI * 80.0 * t) + 1.0 * sin(2.0 * PI * 3000.0 * t) + (if (kick) 0.143 * sin(2.0 * PI * 40.0 * t) else 0.0)
    }

    // ---- measures ------------------------------------------------------------------------------------------------

    internal fun truePeak(x: FloatArray, channels: Int): Double {
        val tp = Array(channels) { TruePeakInterpolator() }
        var peak = 0.0
        for (i in x.indices) peak = max(peak, tp[i % channels].push(x[i].toDouble()))
        return peak
    }

    internal fun truePeakOf(x: FloatArray, channels: Int, through: (Int, Double) -> Double): Double {
        val tp = Array(channels) { TruePeakInterpolator() }
        var peak = 0.0
        for (i in x.indices) peak = max(peak, tp[i % channels].push(through(i % channels, x[i].toDouble())))
        return peak
    }


    internal fun peaks(x: FloatArray, fs: Int, corner: Double): StagePeaks {
        val full = truePeak(x, 2)
        val lp1 = Array(2) { AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs)) }
        val low = truePeakOf(x, 2) { c, v -> lp1[c].process(v) }
        // P_A: the peak of the divider's envelope through the production synthesiser, the scan's own run (a sample peak).
        val units = Array(2) { SubOctaveSynthesiser(corner, fs) }
        var envelope = 0.0
        for (i in x.indices) {
            val unit = units[i % 2]
            unit.process(x[i].toDouble())
            if (unit.envelope > envelope) envelope = unit.envelope
        }
        val lp1b = Array(2) { AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs)) }
        val follower = PunchFollower(fs)
        val tp = Array(2) { TruePeakInterpolator() }
        var shape = 0.0
        val frames = x.size / 2
        for (f in 0 until frames) {
            val d = follower.process((x[2 * f].toDouble() + x[2 * f + 1].toDouble()) / 2.0)
            for (c in 0 until 2) shape = max(shape, tp[c].push(d * lp1b[c].process(x[2 * f + c].toDouble())))
        }
        return StagePeaks(full, low, envelope, shape)
    }

    internal fun db(ratio: Double) = 20.0 * log10(ratio)

    internal fun cornerIndex(corner: Double) = TemperedConstants.ADMISSIBLE_CORNERS_HZ.indexOfFirst { it == corner }

    internal fun stressResolution(p: StagePeaks, a: Double, sigma: Double, corner: Double, fs: Int): TemperedResolution.Tempered {
        // The resolver's guard: a P_shape under the no-low-band floor shapes nothing.
        val k = if (p.shape >= 10.0.pow(TemperedConstants.NO_LOW_BAND_DBTP / 20.0)) (10.0.pow(TemperedConstants.SHAPING_COST_FULL_DB / 20.0) - 1.0) * p.full / p.shape else 0.0
        // The resolver's bound: T2 carries the inter-sample term, the per-file-rate transfer term and the divider gate's residual,
        // σ·‖h‖₁·(P_A·(1 + ε_inter) + D(rate, corner)·P_full + √2·P_full·R(gate)) (the session rate is the file's here: one rate); T3 the settle window's, k·(P_shape + Δd·P_low).
        val bound = p.full + abs(a) * p.low +
            TemperedResolution.synthesisBoundTerm(sigma, TemperedConstants.POST_FILTER_L1_SUPREMUM[cornerIndex(corner)], p.a, p.full, fs, fs, corner) +
            TemperedResolution.shapingBoundTerm(k, p.shape, p.low)
        val h = minOf(1.0, p.full / bound)
        return tempered(a, sigma, k, h, corner, p.shape, bound)
    }

    internal fun fixture(section: String): List<JsonObject> {
        val text = requireNotNull(javaClass.classLoader?.getResource("tempered/g3b_golden_vectors.json")) {
            "fixture tempered/g3b_golden_vectors.json missing"
        }.readText()
        return Json.parseToJsonElement(text).jsonObject[section]!!.jsonArray.map { it.jsonObject }
    }

    internal fun JsonObject.d(key: String) = this[key]!!.jsonPrimitive.double
    internal fun JsonObject.i(key: String) = this[key]!!.jsonPrimitive.int
    internal fun JsonObject.tones(key: String) = this[key]!!.jsonArray.map { t -> t.jsonArray.let { it[0].jsonPrimitive.double to it[1].jsonPrimitive.double } }
    internal fun JsonObject.doubles(key: String) = this[key]!!.jsonArray.map { it.jsonPrimitive.double }

    /**
     * The sampled rate family (declared): both extremes, one of each geometry pair and every octave of the ladder
     * ([STAGE_I4_RATES]); the onset set's passage is shorter at the high rates, and at 352.8 kHz and above only the lift's
     * extreme `a` = +2.98 runs (the cut's bound is smaller and adds no new case), so the test stays inside its budget.
     * The steady set keeps its 1.5 s fade-in at every rate (the regime is the point) and holds 1 s after it; the memory
     * kind holds its bass to [STAGE_BASS_STOP_S] at every rate. Every signal then runs on for [afterFrames] past the last
     * phase, so each mid-track reset sees the whole window, tier 3's fade and 125 ms of the shaping in force; the 16
     * phases are run in parallel (one stage each) to keep the test inside its budget.
     */
    internal fun secondsAt(fs: Int) = when {
        fs >= 352_800 -> 0.6
        fs >= 176_400 -> 1.0
        else -> 1.5
    }

    /** The frames a mid-track reset is run on: the settle window, four fades' worth, and 125 ms of shaping in force. */
    internal fun afterFrames(settle: Int, fade: Int, fs: Int) = settle + 4 * fade + fs / 8

    /**
     * Where phase [phase] of [phases] resets: the onset, steady and gate sets spread over the middle 60 % of the
     * passage; the memory kind over the 1.5 s before the bass stops in 0.1 s steps, so phases 11–15 land 0–0.4 s
     * before the stop and phase 15 on the stop itself.
     */
    internal fun phaseStart(kind: StageStress, passageFrames: Int, fs: Int, phase: Int, phases: Int): Int =
        if (kind in memorySet) ((STAGE_BASS_STOP_S - 1.5 + 0.1 * phase) * fs).toInt()
        else (passageFrames * (0.2 + 0.6 * phase / phases.toDouble())).toInt()

    internal fun i4(
        kinds: List<StageStress>,
        secondsOf: (Int) -> Double,
        w: StageI4Worst,
        phases: Int = 16,
        rates: IntArray = STAGE_I4_RATES,
        corners: DoubleArray = TemperedConstants.ADMISSIBLE_CORNERS_HZ,
    ) {
        val pool = Executors.newFixedThreadPool(minOf(16, Runtime.getRuntime().availableProcessors()))
        try {
            for (fs in rates) {
                val fade = CrossfadeWindow.clampFrames(0L, fs)
                val settle = PunchFollower(fs).settleFrames
                val after = afterFrames(settle, fade, fs)
                for (corner in corners) {
                    for (kind in kinds) {
                        val passage = (secondsOf(fs) * fs).toInt()
                        val lastStart = (0 until phases).maxOf { phaseStart(kind, passage, fs, it, phases) }
                        val x = stress(kind, fs, (lastStart + after).toDouble() / fs, corner)
                        val frames = x.size / 2
                        val p = peaks(x, fs, corner)
                        val dryExcess = db(p.full / x.maxOf { abs(it) }.toDouble())
                        for (a in if (fs >= 352_800) doubleArrayOf(2.98) else doubleArrayOf(2.98, -0.749)) {
                            val res = stressResolution(p, a, 2.0, corner, fs)
                            val boundH = res.boundLinear * res.headroomLinear
                            w.cases++
                            // From rest over the whole file, as the scan measured it.
                            val y = x.copyOf()
                            TemperedProcessor(2, fs).apply { reset(res, fromRest = true, trackFrame = 0L) }.process(y, frames)
                            val rest = db(truePeak(y, 2) / boundH)
                            if (rest > w.rest) { w.rest = rest; w.at = "fs=$fs corner=$corner $kind a=$a" }
                            w.netRest = max(w.netRest, rest - dryExcess)
                            // A mid-track reset at every phase: tier 1's fade, the settle window, tier 3's fade, then 125 ms
                            // of the shaping in force; one stage per phase, in parallel.
                            val tasks = (0 until phases).map { phase ->
                                Callable {
                                    val start = phaseStart(kind, passage, fs, phase, phases)
                                    val length = minOf(frames - start, after)
                                    val seg = x.copyOfRange(start * 2, (start + length) * 2)
                                    TemperedProcessor(2, fs).apply { reset(res, fromRest = false, trackFrame = start.toLong()) }.process(seg, length)
                                    db(truePeak(seg, 2) / boundH)
                                }
                            }
                            for ((phase, future) in pool.invokeAll(tasks).withIndex()) {
                                val afterDb = future.get()
                                if (afterDb > w.reset) { w.reset = afterDb; w.atReset = "fs=$fs corner=$corner $kind a=$a phase=$phase" }
                                w.netReset = max(w.netReset, afterDb - dryExcess)
                            }
                        }
                    }
                }
            }
        } finally {
            pool.shutdown()
        }
    }

    internal fun assertI4(name: String, w: StageI4Worst) {
        println("TemperedStageTiersTest I4 ($name): ${w.cases} cases; worst from rest ${w.rest} dB (${w.at}), net of the dry file's own excess ${w.netRest} dB; " +
            "worst after a mid-track reset ${w.reset} dB (${w.atReset}), net ${w.netReset} dB")
        assertTrue("$name: from rest the output peak sits within B·H_t: ${w.rest} dB at ${w.at}", w.rest <= STAGE_NET_MARGIN_DB)
        assertTrue("$name: after a mid-track reset the output peak sits within B·H_t plus the fade residual: ${w.reset} dB at ${w.atReset}", w.reset <= STAGE_NET_MARGIN_DB)
    }

    // One test per kind per corner (G3c: the per-kind tests reached 27-37 s solo and past 30 s under contention, the 16
    // pool threads sharing the cores with the other test forks; a corner is a quarter of the work). The proof is the
    // union, the same cases as before: every kind, every corner, every sampled rate, every phase.
    internal fun i4Corner(name: String, kind: StageStress, corner: Double, secondsOf: (Int) -> Double = ::secondsAt, phases: Int = 16, rates: IntArray = STAGE_I4_RATES) {
        val w = StageI4Worst()
        i4(listOf(kind), secondsOf, w, phases, rates, doubleArrayOf(corner))
        assertI4("$name, corner ${corner.toInt()} Hz", w)
    }
}

/**
 * The stress signals of §5.4-1, each stereo, [seconds] long: the ONSET set, each with a tone bed that places
 * `f_corner` at the corner and carries an 80 Hz source for every corner; the STEADY set of Logis P0 (G3b), a 60 Hz
 * bass at 0.5 with a 1 kHz tone at 0.3, fading in linearly over 1.5 s or steady throughout, with no bed and no
 * onset; and the MEMORY kind of the Concillium's break (the debugger's `adv6.py`, found as the worst over its
 * sweep): an 80 Hz bass at 0.65 raised-cosine in over 1 s, held to [STAGE_BASS_STOP_S] and stopped dead, then 40 Hz
 * kicks of 20 ms at 0.143 at +0 and +376 ms and every 376 ms after (so the window's end and the shaping in force
 * meet kicks too), under a 3 kHz carrier at 1.0 throughout; the sum divided by 1.65 so the signal is full-scale;
 * and the GATE kind of the Errant's (2) ("Gate the divider briefly"): a tone at the source band's centre
 * (`√(2·f_T · 2·f_corner·2^(−1/6))`, so per corner) at 0.5, faded in linearly over [STAGE_BAND_FADE_S] (the scan sees no
 * onset; its source band never overshoots) and held, where only the gate keeps the cold source band-pass's
 * overshoot out of the divider.
 */
internal enum class StageStress { KICKS, SUB_SWEEP, SQUARE_BASS, STEP, FADE_IN_BASS, STEADY_BASS, LOUD_BASS_STOP_KICKS, BAND_TONE_FADE_IN }
/** `P_full`, `P_low`, `P_A` (for [corner]) and `P_shape`, as the scan defines them, with the production units. */
internal class StagePeaks(val full: Double, val low: Double, val a: Double, val shape: Double)
internal class StageI4Worst {
    var rest = Double.NEGATIVE_INFINITY
    var reset = Double.NEGATIVE_INFINITY
    var netRest = Double.NEGATIVE_INFINITY
    var netReset = Double.NEGATIVE_INFINITY
    var at = ""
    var atReset = ""
    var cases = 0
}

/** The rate samples and the stress windows every stage test shares (G3d split of the old single class). */
internal val STAGE_RATES = intArrayOf(44_100, 48_000, 88_200, 96_000, 176_400, 192_000, 352_800, 384_000, 705_600, 768_000)
/** The rate family sampled for I4: both extremes, one of each geometry pair, every octave of the ladder. */
internal val STAGE_I4_RATES = intArrayOf(8_000, 32_000, 44_100, 48_000, 96_000, 192_000, 384_000, 768_000)
/** The steady set's fade-in, seconds (Logis's replica). */
internal const val STAGE_FADE_IN_S = 1.5
/** The gate kind's fade-in, seconds (the Errant's replica, `errant_g3b_c.py`). */
internal const val STAGE_BAND_FADE_S = 4.0
/** The memory kind: where the loud bass stops dead, and the kicks' period and length after it (the debugger's figures). */
internal const val STAGE_BASS_STOP_S = 3.0
internal const val STAGE_MEMORY_KICK_PERIOD_S = 0.376
internal const val STAGE_MEMORY_KICK_LENGTH_S = 0.02
/** The tail drive's shape, seconds, and where its live state is captured. */
internal const val STAGE_TAIL_LOUD_S = 0.8
internal const val STAGE_TAIL_FADE_S = 0.8
internal const val STAGE_TAIL_TOTAL_S = 3.0
internal val STAGE_TAIL_CAPTURES_S = doubleArrayOf(STAGE_TAIL_LOUD_S, STAGE_TAIL_LOUD_S + STAGE_TAIL_FADE_S, STAGE_TAIL_TOTAL_S - 0.1)
/** G1's measured epsilon net of the dry file: the stage's excess sat at least 0.012 dB under the dry file's own. */
internal const val STAGE_NET_MARGIN_DB = 0.012
/** The shown net level against the meter: the tier-2 cross terms taken as zero, the band-centre K gains, the gate's block set. */
internal const val STAGE_NET_LEVEL_TOL_DB = 0.1
