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
 * The stage with all three tiers (G3b; execution doc §5.4-1, tier 2 the phase-halving divider since G3d): `y = H_t·(x + σ·post(halve(I, Q)) + (g₁·a + g₃·k·d(t))·LP1(x))`.
 * TA1: I1 (notch 0 and every identity leave every sample bit-identical, with all three tiers enabled); I5 (the stage reproduces the
 * bench's three-tier render sample for sample, from rest and after a mid-track reset with tier 1's fade, tier 3's settle window and
 * its fade mirrored in the bench); the settle residual `Δd` through the production stage at every decimation offset; the debugger's
 * stimulus at the seek it broke; no allocation in `process` or the tail query; the JVM cost (reported).
 * TA2: a listener at slider 0 hears the file untouched; at a seek the punch returns only once the follower provably remembers what the
 * scan remembered; the stage the listener hears is the stage the bench rendered.
 * TA3: bit identity exact; golden samples, RMS and true peak within 2e-6 (float32 output); the settle residual within its margin
 * `k·Δd·P_low` (ratio ≤ 1); the debugger's margin within 0.012 dB; 0 bytes allocated.
 */
class TemperedStageTiersTest : TemperedStageTestBase() {
    // ---- I1 ------------------------------------------------------------------------------------------------------

    @Test
    fun `identity leaves every sample bit-identical with all three tiers enabled`() {
        val x = kickAndTones(48_000, 0.5, listOf(90.0 to 0.25, 1000.0 to 0.1), listOf(0.1, 0.3), 55.0, 0.08, 0.5)
        val identities = ArrayList<TemperedResolution?>()
        identities += null
        for (r in IdentityReason.entries) identities += TemperedResolution.Identity(r)
        identities += TemperedResolution.resolve(null, 0, FidelityPolicy.SOURCE_MATCHING, all)
        assertEquals(IdentityReason.SLIDER_AT_ZERO, (identities.last() as TemperedResolution.Identity).reason)
        for (r in identities) for (fromRest in listOf(true, false)) {
            val p = TemperedProcessor(2, 48_000)
            p.reset(r, fromRest, 0L)
            val y = x.copyOf()
            p.process(y, x.size / 2)
            assertArrayEquals("identity $r (fromRest $fromRest)", x, y, 0f)
            assertFalse(p.isActive)
            assertEquals(0, p.tailFrames)
        }
        // A tempered resolution with every gain at 0 and H_t = 1 is the identity too.
        val p = TemperedProcessor(2, 48_000).apply { reset(tempered(0.0, 0.0, 0.0, 1.0, 63.0, 1.0), fromRest = true, trackFrame = 0L) }
        val y = x.copyOf()
        p.process(y, x.size / 2)
        assertArrayEquals(x, y, 0f)
        assertTrue(p.isActive)
    }

    @Test
    fun `the stage reproduces the bench's three-tier render on every golden vector`() {
        val stageVectors = fixture("stage")
        assertEquals(setOf(50.0, 63.0, 80.0, 100.0), stageVectors.map { it.d("corner_hz") }.toSet())
        var worstSample = 0.0
        var worstRms = 0.0
        var worstPeak = 0.0
        for (v in stageVectors) {
            val fs = v.i("fs")
            val corner = v.d("corner_hz")
            val x = kickAndTones(fs, v.d("seconds"), v.tones("tones"), v.doubles("hits"), v.d("f0"), v.d("decay"), v.d("level"))
            // The bench's inputs, reproduced by the production units before the stage is trusted with them.
            val p = peaks(x, fs, corner)
            assertEquals("$fs/$corner P_full", v.d("p_full"), p.full, 1e-6)
            assertEquals("$fs/$corner P_low", v.d("p_low"), p.low, 1e-6)
            assertEquals("$fs/$corner P_A", v.d("p_a"), p.a, 1e-6)
            assertEquals("$fs/$corner P_shape", v.d("p_shape"), p.shape, 1e-5)
            val res = tempered(v.d("a"), v.d("sigma"), v.d("k"), v.d("headroom"), corner, p.shape, bound = v.d("bound"))
            val y = x.copyOf()
            TemperedProcessor(2, fs).apply { reset(res, fromRest = true, trackFrame = 0L) }.process(y, x.size / 2)
            val stride = v.i("stride")
            val golden = v["out_sampled"]!!.jsonArray.map { r -> r.jsonArray.map { it.jsonPrimitive.double } }
            for ((j, frame) in golden.withIndex()) for (c in 0 until 2) {
                worstSample = max(worstSample, abs(frame[c] - y[(j * stride) * 2 + c]))
            }
            var sum = 0.0
            for (s in y) sum += s.toDouble() * s
            worstRms = max(worstRms, abs(sqrt(sum / y.size) - v.d("out_rms")))
            worstPeak = max(worstPeak, abs(truePeak(y, 2) - v.d("out_true_peak")))
        }
        println("TemperedStageTiersTest golden: worst sample $worstSample, RMS $worstRms, true peak $worstPeak")
        assertTrue("samples within 2e-6: $worstSample", worstSample <= 2e-6)
        assertTrue("RMS within 2e-6: $worstRms", worstRms <= 2e-6)
        assertTrue("true peak within 2e-6: $worstPeak", worstPeak <= 2e-6)
    }

    @Test
    fun `after a mid-track reset the stage reproduces the bench's fades and settle window on every golden vector`() {
        var worstSample = 0.0
        var worstRms = 0.0
        var worstPeak = 0.0
        for (v in fixture("reset")) {
            val fs = v.i("fs")
            val corner = v.d("corner_hz")
            val x = fadeInBass(fs, v.d("seconds"), v.d("fade_s"), v.tones("tones"), v.d("bass_hz"), v.d("bass_level"), v.doubles("hits"), v.d("f0"), v.d("decay"), v.d("level"))
            val p = peaks(x, fs, corner)
            assertEquals("$fs/$corner P_full", v.d("p_full"), p.full, 1e-6)
            assertEquals("$fs/$corner P_low", v.d("p_low"), p.low, 1e-6)
            assertEquals("$fs/$corner P_A", v.d("p_a"), p.a, 1e-6)
            assertEquals("$fs/$corner P_shape", v.d("p_shape"), p.shape, 1e-5)
            val res = tempered(v.d("a"), v.d("sigma"), v.d("k"), v.d("headroom"), corner, p.shape, bound = v.d("bound"))
            val proc = TemperedProcessor(2, fs)
            // The window, the fade and the divider's gate are the bench's, frame for frame.
            assertEquals("$fs: the settle window", v.i("settle_frames"), proc.settleFrames)
            assertEquals("$fs: the fade", v.i("fade_frames"), CrossfadeWindow.clampFrames(0L, fs))
            assertEquals("$fs/$corner: the divider's gate", v.i("gate_frames"), proc.synthesisGateFrames[cornerIndex(corner)])
            for (r in v["resets"]!!.jsonArray.map { it.jsonObject }) {
                val n0 = r.i("at_frame")
                val seg = x.copyOfRange(n0 * 2, x.size)
                proc.reset(res, fromRest = false, trackFrame = n0.toLong())
                proc.process(seg, seg.size / 2)
                val stride = r.i("stride")
                val golden = r["out_sampled"]!!.jsonArray.map { row -> row.jsonArray.map { it.jsonPrimitive.double } }
                for ((j, frame) in golden.withIndex()) for (c in 0 until 2) {
                    worstSample = max(worstSample, abs(frame[c] - seg[(j * stride) * 2 + c]))
                }
                var sum = 0.0
                for (s in seg) sum += s.toDouble() * s
                worstRms = max(worstRms, abs(sqrt(sum / seg.size) - r.d("out_rms")))
                worstPeak = max(worstPeak, abs(truePeak(seg, 2) - r.d("out_true_peak")))
            }
        }
        println("TemperedStageTiersTest reset golden: worst sample $worstSample, RMS $worstRms, true peak $worstPeak")
        assertTrue("samples within 2e-6: $worstSample", worstSample <= 2e-6)
        assertTrue("RMS within 2e-6: $worstRms", worstRms <= 2e-6)
        assertTrue("true peak within 2e-6: $worstPeak", worstPeak <= 2e-6)
    }

    /**
     * The settle residual `Δd` through the production stage at one rate and one stimulus kind (the Errant's A, B or C), at every
     * decimation offset, aligned and unaligned to the track frame. One test per (rate, kind) so no single test runs past the
     * 30 s ceiling (the pair at 44.1 and 48 kHz over three kinds was one 40 s test before G3d's cure pass). The aligned
     * excess must sit within `k·Δd·P_low`; the unaligned figure is reported.
     */
    private fun settleResidualMargin(fs: Int, kind: Char) {
        var worstRatio = 0.0
        var worstUnaligned = 0.0
        var at = ""
        val dec = PunchFollower(fs).decimation
        val settle = PunchFollower(fs).settleFrames
        val fade = CrossfadeWindow.clampFrames(0L, fs)
        val x = errantStimulus(kind, fs)
        val frames = x.size / 2
        val p = peaks(x, fs, 63.0)
        val k = (10.0.pow(TemperedConstants.SHAPING_COST_FULL_DB / 20.0) - 1.0) * p.full / p.shape
        val margin = k * TemperedConstants.SHAPING_SETTLE_RESIDUAL_D_DB * p.low
        val scan = x.copyOf()
        TemperedProcessor(2, fs).apply { reset(tempered(0.0, 0.0, k, 1.0, null, p.shape), fromRest = true, trackFrame = 0L) }.process(scan, frames)
        val base = ((if (kind == 'C') 2.2 else 2.0) * fs).toInt()
        for (offset in 0 until dec) {
            val n0 = base + offset
            for (aligned in booleanArrayOf(true, false)) {
                val trackFrame = if (aligned) n0.toLong() else 0L
                val y1 = x.copyOfRange(2 * n0, x.size)
                val y2 = y1.copyOf()
                TemperedProcessor(2, fs).apply { reset(tempered(0.0, 0.0, k, 1.0, null, p.shape), fromRest = false, trackFrame = trackFrame) }.process(y1, frames - n0)
                TemperedProcessor(2, fs).apply { reset(tempered(0.0, 0.0, 2 * k, 1.0, null, p.shape), fromRest = false, trackFrame = trackFrame) }.process(y2, frames - n0)
                var excess = 0.0
                for (i in (settle + fade) * 2 until y1.size) {
                    val stage = y2[i].toDouble() - y1[i].toDouble()
                    val ref = scan[2 * n0 + i].toDouble() - x[2 * n0 + i].toDouble()
                    excess = max(excess, abs(stage - ref))
                }
                val ratio = excess / margin
                if (aligned) { if (ratio > worstRatio) { worstRatio = ratio; at = "fs=$fs kind=$kind offset=$offset" } }
                else worstUnaligned = max(worstUnaligned, ratio)
            }
        }
        println("TemperedStageTiersTest Δd through the production stage: worst |k·(d_stage − d_scan)·LP1| after the window = ${"%.4f".format(worstRatio)} of the margin k·Δd·P_low ($at); unaligned phase ${"%.3f".format(worstUnaligned)} of the margin (REPORTED)")
        assertTrue("aligned, the shaping's disagreement sits within the margin: $worstRatio of it at $at", worstRatio <= 1.0)
    }

    @Test fun `after an aligned mid-track reset the production stage's shaping sits within the settle residual's margin at every decimation offset, 44_1 kHz kind A`() = settleResidualMargin(44_100, 'A')
    @Test fun `after an aligned mid-track reset the production stage's shaping sits within the settle residual's margin at every decimation offset, 44_1 kHz kind B`() = settleResidualMargin(44_100, 'B')
    @Test fun `after an aligned mid-track reset the production stage's shaping sits within the settle residual's margin at every decimation offset, 44_1 kHz kind C`() = settleResidualMargin(44_100, 'C')
    @Test fun `after an aligned mid-track reset the production stage's shaping sits within the settle residual's margin at every decimation offset, 48 kHz kind A`() = settleResidualMargin(48_000, 'A')
    @Test fun `after an aligned mid-track reset the production stage's shaping sits within the settle residual's margin at every decimation offset, 48 kHz kind B`() = settleResidualMargin(48_000, 'B')
    @Test fun `after an aligned mid-track reset the production stage's shaping sits within the settle residual's margin at every decimation offset, 48 kHz kind C`() = settleResidualMargin(48_000, 'C')

    /** The Errant's three stimuli, stereo (the mono forms of `PunchFollowerTest.errantStimulus`), 8 s at [fs]. */
    private fun errantStimulus(kind: Char, fs: Int): FloatArray {
        val n = 8 * fs
        val out = FloatArray(n * 2)
        for (i in 0 until n) {
            val t = i.toDouble() / fs
            val v = when (kind) {
                'A' -> {
                    var s = (if (t < 5.0) min(1.0, t / 1.5) else 0.0) * 0.5 * sin(2.0 * PI * 60.0 * t)
                    for (t0 in doubleArrayOf(6.0, 6.5, 7.0)) if (t >= t0 && t < t0 + 0.12) s += 0.05 * sin(2.0 * PI * 55.0 * (t - t0)) * exp(-(t - t0) / 0.04)
                    s
                }
                'B' -> min(1.0, t / 1.5) * (if (t < 5.0) 0.25 else 1.0) * 0.5 * sin(2.0 * PI * 60.0 * t)
                else -> {
                    var s = 0.0
                    var t0 = 0.5
                    while (t0 < 7.8) {
                        if (t >= t0 && t < t0 + 0.25) s += 0.5 * sin(2.0 * PI * 55.0 * (t - t0)) * exp(-(t - t0) / 0.06)
                        t0 += 0.5
                    }
                    s
                }
            }.toFloat()
            out[2 * i] = v
            out[2 * i + 1] = v
        }
        return out
    }

    /**
     * The debugger's own stimulus (`adv6.py`'s worst: `scenario(80, 40, LB = 0.143, tau = 0.376, klen = 0.02,
     * LA = 0.65, hi = 1.0)` at 48, 44.1 and 96 kHz), unscaled and with its two kicks only, through the PRODUCTION stage
     * with tier 3 alone at the 3 dB cost and the seek at the stop, exactly as `adv4.scenario` ran it: the margin re
     * `B·H_t` is reported and must sit within the bound (it read +1.43 to +1.58 dB under the 365 ms window). The
     * signal is also run with the kicks repeating past the window, so the shaping in force meets them.
     */
    @Test
    fun `the debugger's stimulus through the production stage sits within the bound at the seek it broke`() {
        val report = StringBuilder()
        var worst = Double.NEGATIVE_INFINITY
        for (fs in intArrayOf(48_000, 44_100, 96_000)) {
            val fade = CrossfadeWindow.clampFrames(0L, fs)
            val settle = PunchFollower(fs).settleFrames
            for (repeating in listOf(false, true)) {
                val seconds = if (repeating) STAGE_BASS_STOP_S + (afterFrames(settle, fade, fs) + fs / 10).toDouble() / fs else STAGE_BASS_STOP_S + STAGE_MEMORY_KICK_PERIOD_S + STAGE_MEMORY_KICK_LENGTH_S + 0.08
                val n = (seconds * fs).toInt()
                val x = FloatArray(n * 2)
                for (i in 0 until n) {
                    val v = loudBassStopKicks(i.toDouble() / fs, repeating).toFloat()
                    x[2 * i] = v
                    x[2 * i + 1] = v
                }
                val p = peaks(x, fs, 63.0)
                val res = stressResolution(p, 0.0, 0.0, 63.0, fs) // tier 3 alone at the 3 dB cost, as adv4 ran it
                val boundH = res.boundLinear * res.headroomLinear
                val start = (STAGE_BASS_STOP_S * fs).toInt()
                val seg = x.copyOfRange(start * 2, x.size)
                TemperedProcessor(2, fs).apply { reset(res, fromRest = false, trackFrame = start.toLong()) }.process(seg, seg.size / 2)
                val margin = db(truePeak(seg, 2) / boundH)
                worst = max(worst, margin)
                report.append(" fs=$fs ${if (repeating) "kicks repeating past the window" else "adv6's two kicks"}: ${"%.3f".format(margin)} dB (k=${"%.3f".format(res.shapingGain)} P_shape=${"%.3f".format(p.shape)} B·H=${"%.4f".format(boundH)});")
            }
        }
        println("TemperedStageTiersTest adv6 through the production stage, seek at the stop, margin re B·H_t:$report")
        assertTrue("the debugger's stimulus sits within B·H_t: $worst dB", worst <= STAGE_NET_MARGIN_DB)
    }

    @Test
    fun `process and the tail query allocate nothing on the pacing thread`() {
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        for (fs in intArrayOf(48_000, 768_000)) {
            val x = stress(StageStress.KICKS, fs, 0.5, 63.0)
            val p = peaks(x, fs, 63.0)
            val proc = TemperedProcessor(2, fs)
            val chunk = 1024
            for (fromRest in listOf(true, false)) {
                proc.reset(tempered(1.5, 1.0, 0.1, 0.5, 63.0, p.shape), fromRest, 0L)
                val buf = x.copyOf()
                // Warm: the JIT compiles on its own threads; the interpreter's own frames allocate nothing either
                // (proven under -Xint, G3b cure pass: 0 bytes). A deoptimisation during the long tail walk can
                // rematerialise a scalar-replaced object on this thread once (72 bytes seen in round 2), so the
                // assertion is read on the fifth round, after the compiled shapes have settled.
                for (round in 0 until 5) {
                    var at = 0
                    while (at < buf.size / 2) {
                        val n = minOf(chunk, buf.size / 2 - at)
                        val before = bean.getThreadAllocatedBytes(id)
                        proc.process(buf, n) // in place on the head of the buffer: the content is irrelevant here
                        val allocated = bean.getThreadAllocatedBytes(id) - before
                        if (round == 4) assertEquals("fs=$fs fromRest=$fromRest: process allocated $allocated bytes", 0L, allocated)
                        at += n
                    }
                    val before = bean.getThreadAllocatedBytes(id)
                    val tail = proc.tailFrames
                    val allocated = bean.getThreadAllocatedBytes(id) - before
                    if (round == 4) assertEquals("fs=$fs fromRest=$fromRest: the tail query ($tail frames) allocated $allocated bytes", 0L, allocated)
                }
            }
        }
    }

    @Test
    fun `the stage's JVM cost per second of audio at 44_1 and 768 kHz stereo, worst corner`() {
        for (fs in intArrayOf(44_100, 768_000)) {
            var worstMs = 0.0
            var worstCorner = 0.0
            for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
                val seconds = 2.0
                val x = stress(StageStress.KICKS, fs, seconds, corner)
                val p = peaks(x, fs, corner)
                val proc = TemperedProcessor(2, fs)
                val res = tempered(1.5, 1.0, 0.1, 0.5, corner, p.shape)
                var best = Double.MAX_VALUE
                for (round in 0 until 4) {
                    val buf = x.copyOf()
                    proc.reset(res, fromRest = true, trackFrame = 0L)
                    val t0 = System.nanoTime()
                    var at = 0
                    while (at < buf.size / 2) {
                        val n = minOf(4096, buf.size / 2 - at)
                        proc.process(buf, n)
                        at += n
                    }
                    best = minOf(best, (System.nanoTime() - t0) / 1e6 / seconds)
                }
                if (best > worstMs) { worstMs = best; worstCorner = corner }
            }
            println("TemperedStageTiersTest cost: fs=$fs worst corner=$worstCorner ${"%.2f".format(worstMs)} ms per second of stereo audio (${"%.1f".format(worstMs / 10)} % of one core)")
        }
    }
}
