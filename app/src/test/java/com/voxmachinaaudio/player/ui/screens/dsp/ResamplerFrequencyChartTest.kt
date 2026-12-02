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

package com.voxmachinaaudio.player.ui.screens.dsp

import com.voxmachinaaudio.player.audio.ResamplerDescription
import com.voxmachinaaudio.player.audio.ResamplerStageDescription
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerStageInfo
import com.voxmachinaaudio.player.audio.diagnostics.passbandEdge
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow

/**
 * Rite of the Even Interval G2: the resampler frequency chart is the COMPOSITE response of the BUILT stages
 * ([computeCompositeResponseDb]: the product of each stage's response at its own filter rate), not a reconstruction
 * of a retired 64-phase table. This file re-binds the Iron Furnace Phase C pins (the polyphase storage convention and the
 * 8192-tap lock are retired with the kernel) to response pins that hold for any cascade: known analytic responses,
 * the product property, and the stated passband edge. Pure JVM; no native layer.
 *
 * The analytic reference is the two-point boxcar h = [0.5, 0.5] at filter rate fs: |H(f)| = |cos(pi f / fs)|, which is
 * exactly -3.0103 dB at f = fs / 4, a null at f = fs / 2 (its Nyquist) and, being periodic in f with period fs, 0 dB again at f = fs (its first image).
 */
class ResamplerFrequencyChartTest {

    private companion object {
        const val POINTS = 512
        const val FLOOR = -120f
        fun gridHz(i: Int, maxHz: Double): Double {
            val lo = log10(CHART_MIN_HZ)
            val hi = log10(maxHz)
            return 10.0.pow(lo + i.toDouble() / (POINTS - 1) * (hi - lo))
        }
        fun boxcarDb(f: Double, fs: Double): Double = 20.0 * log10(abs(cos(PI * f / fs)).coerceAtLeast(1e-30))
        val BOXCAR = floatArrayOf(0.5f, 0.5f)
    }

    // TA1: shape: the composite has CHART_POINTS = 512 points and every value lies in [floor, 0].
    // TA2/TA3: the chart draws a bounded curve for any cascade. Fails if: the grid size drifts or a value escapes the clamp.
    @Test
    fun `output has 512 points, all within the floor and zero`() {
        val r = computeCompositeResponseDb(listOf(ChartStage(BOXCAR, 48_000.0)), 24_000.0)
        assertEquals(POINTS, r.size)
        assertEquals(POINTS, CHART_POINTS)
        for ((i, db) in r.withIndex()) assertTrue("point $i = $db", db >= FLOOR && db <= 0f)
    }

    // TA1: a unity impulse and a pure delay (h[64] = 1) are flat 0 dB on every point (magnitude 1) -- the chart reads an all-pass as flat.
    //   A stage with NO DC gain (all-zero taps) has no passband to normalise to: it contributes nothing (0 dB), not the floor.
    // TA2: a stage the chart cannot normalise must not paint the curve with a fiction.
    // TA3: computeCompositeResponseDb normalisation (each stage to its own DC gain).
    @Test
    fun `unity impulse and pure delay are flat, a zero-DC stage adds nothing`() {
        val impulse = FloatArray(128).also { it[0] = 1f }
        val delay = FloatArray(128).also { it[64] = 1f }
        for (taps in listOf(impulse, delay)) {
            val r = computeCompositeResponseDb(listOf(ChartStage(taps, 48_000.0)), 24_000.0)
            for ((i, db) in r.withIndex()) assertEquals("point $i", 0.0, db.toDouble(), 1e-3)
        }
        val zeros = computeCompositeResponseDb(listOf(ChartStage(FloatArray(64), 48_000.0)), 24_000.0)
        for (db in zeros) assertEquals(0.0, db.toDouble(), 0.0)
    }

    // TA1: analytic pin: the boxcar at fs = 48 kHz, evaluated on the chart's own log grid up to 24 kHz, matches 20 log10|cos(pi f/fs)| at EVERY point within 1e-3 dB (double Goertzel);
    //   the first grid point at or below -3.0103 dB lies within one grid step (a factor (24000/20)^(1/511) = 1.4%) of fs/4 = 12 kHz.
    // TA2: the curve the listener reads is the filter's true response.
    // TA3: computeCompositeResponseDb / Goertzel evaluation; grid convention (20 Hz to maxHz, log-spaced).
    @Test
    fun `a boxcar matches its analytic response and crosses -3 dB at a quarter of its rate`() {
        val fs = 48_000.0
        val r = computeCompositeResponseDb(listOf(ChartStage(BOXCAR, fs)), 24_000.0)
        for (i in 0 until POINTS) {
            val want = boxcarDb(gridHz(i, 24_000.0), fs).coerceIn(-120.0, 0.0)
            assertEquals("point $i at ${gridHz(i, 24_000.0)} Hz", want, r[i].toDouble(), 1e-3)
        }
        val cross = (0 until POINTS).first { r[it] <= -3.0103f }
        val step = (24_000.0 / 20.0).pow(1.0 / (POINTS - 1))
        val f = gridHz(cross, 24_000.0)
        assertTrue("crossing at $f Hz is within one grid step of 12 kHz", f / 12_000.0 in (1.0 / step)..step)
    }

    // TA1: THE RESPONSE PIN (replacing the scrambled-layout pin): a configuration that STATES a passband edge of 0.5 Nyquist (a 96 kHz -> 48 kHz pair: lower Nyquist 24 kHz, so 12 kHz; its sharp
    //   stage cut 0.375 of its own Nyquist gives edge = 0.375 * 96000 / 24000 - 1 = 0.5), drawn with the composite of the two-stage set the config describes (the boxcar at the 48 kHz filter rate, and a
    //   unity stage), reads -3 dB (within the grid step) at exactly that stated edge. passbandEdge() is asserted equal to 0.5 first, so the stated figure and the drawn curve are the same number.
    // TA2: the chart and the Filter row cannot disagree about where the passband ends.
    // TA3: ResamplerConfiguration.passbandEdge x computeCompositeResponseDb; campaign section 2.4.
    @Test
    fun `a two-stage composite is minus 3 dB at the passband edge the configuration states`() {
        val config = ResamplerConfiguration(
            mode = ResampleMode.POLYPHASE_WINDOWED_SINC, 
            sourceRateHz = 96_000, targetRateHz = 48_000, filterMode = "MATHEMATICAL", described = true,
            stages = listOf(
                ResamplerStageInfo(3, 1, 1, 96_000, 96_000, 2, 4_096, 0, 0.375, 0.0, 0.0),
                ResamplerStageInfo(4, 1, 1, 96_000, 48_000, 1, 0, 0, 0.0, 0.0, 0.0),
            ),
        )
        val edge = config.passbandEdge()!!
        assertEquals(0.5, edge, 1e-12)
        val edgeHz = edge * 24_000.0
        val r = computeCompositeResponseDb(listOf(ChartStage(BOXCAR, 48_000.0), ChartStage(floatArrayOf(1f), 96_000.0)), 48_000.0)
        val cross = (0 until POINTS).first { r[it] <= -3.0103f }
        val step = (48_000.0 / 20.0).pow(1.0 / (POINTS - 1))
        val f = gridHz(cross, 48_000.0)
        assertTrue("-3 dB at $f Hz, the stated edge is $edgeHz Hz", f / edgeHz in (1.0 / step)..step)
    }

    // TA1: the product property: a composite of two boxcars (at 48 kHz and at 96 kHz) equals the SUM in dB of the two alone at every point (each clamp is inactive above -120);
    //   and a stage evaluated past its own Nyquist reads its periodic image: the 48 kHz boxcar over a 60 kHz axis nulls at 24 kHz (its Nyquist: the point nearest 24 kHz is below -30 dB) and returns to 0 dB at 48 kHz (a lone stage does not reject its own image; the chart shows it).
    // TA2: the chart shows cascades honestly: rejection of images is part of the response.
    // TA3: computeCompositeResponseDb product + image semantics.
    @Test
    fun `stages multiply, and a stage past its own Nyquist reads its image`() {
        val a = ChartStage(BOXCAR, 48_000.0)
        val b = ChartStage(BOXCAR, 96_000.0)
        val ra = computeCompositeResponseDb(listOf(a), 20_000.0)
        val rb = computeCompositeResponseDb(listOf(b), 20_000.0)
        val rab = computeCompositeResponseDb(listOf(a, b), 20_000.0)
        for (i in 0 until POINTS) assertEquals("point $i", (ra[i] + rb[i]).toDouble(), rab[i].toDouble(), 2e-3)

        val wide = computeCompositeResponseDb(listOf(a), 60_000.0)
        val nyq = (0 until POINTS).minByOrNull { abs(gridHz(it, 60_000.0) - 24_000.0) }!!
        assertTrue("response near 24 kHz = ${wide[nyq]}", wide[nyq] < -30f)
        val image = (0 until POINTS).minByOrNull { abs(gridHz(it, 60_000.0) - 48_000.0) }!!
        assertTrue("response near 48 kHz = ${wide[image]}", wide[image] > -0.5f)
    }

    // TA1: the chart's rate map: kinds 0 and 4 filter at the OUTPUT rate, kinds 1 and 3 at the INPUT rate, the polyphase (2) at rateIn * p -- (0, rin 44100, rout 88200) = 88200;
    //   (4, ..., rout 96000) = 96000; (1, rin 96000) = 96000; (3, rin 44100) = 44100; (2, p 160, rin 44100) = 7,056,000.
    // TA2/TA3: stageFilterRateHz vs resampler_cascade.h StageKind; a wrong rate would shift every curve.
    @Test
    fun `each stage kind filters at its documented rate`() {
        assertEquals(88_200.0, stageFilterRateHz(0, 1, 44_100, 88_200), 0.0)
        assertEquals(96_000.0, stageFilterRateHz(4, 1, 48_000, 96_000), 0.0)
        assertEquals(96_000.0, stageFilterRateHz(1, 1, 96_000, 48_000), 0.0)
        assertEquals(44_100.0, stageFilterRateHz(3, 1, 44_100, 44_100), 0.0)
        assertEquals(7_056_000.0, stageFilterRateHz(2, 160, 44_100, 48_000), 0.0)
    }

    @Test
    fun `axis words drop trailing zeros`() {
        assertEquals("22.05 kHz", formatChartHz(22_050.0))
        assertEquals("24 kHz", formatChartHz(24_000.0))
        assertEquals("800 Hz", formatChartHz(800.0))
        assertNull(resamplerChartCaption(48_000, 48_000))
        assertNull(resamplerChartCaption(null, 48_000))
        assertTrue(resamplerChartCaption(44_100, 48_000)!!.startsWith("Built stages at 44.1 kHz → 48 kHz"))
    }

    // ---- buildResamplerChartData over a fake native (handle-less: the chart designs each stage's taps through nativeDesignTaps, no engine is created) ----

    private class FakeNative(
        val description: ResamplerDescription?,
        val tapsFor: (Int) -> FloatArray = { floatArrayOf(0.5f, 0.5f) },
        val reportedCount: ((Int, Int) -> Int)? = null,
    ) : ResamplerChartNative {
        var designCalls = 0
        var describedAtChannels = -1
        override fun describe(src: Int, tgt: Int, mode: Int, channels: Int): ResamplerDescription? { describedAtChannels = channels; return description }
        override fun stageTaps(src: Int, tgt: Int, mode: Int, stageIndex: Int, out: FloatArray): Int {
            designCalls++
            val t = tapsFor(stageIndex)
            t.copyInto(out, 0, 0, minOf(t.size, out.size))
            return reportedCount?.invoke(stageIndex, t.size) ?: t.size
        }
    }

    private fun desc(vararg stages: ResamplerStageDescription, status: Int = 0) = ResamplerDescription(
        status, 10.0, 20.0, 0L, 0L, 0L, 0L, 160, 147, stages.toList(),
    )

    private fun stage(kind: Int, rin: Int, rout: Int, taps: Int, p: Int = 1) =
        ResamplerStageDescription(kind, p, 1, rin, rout, taps, 0, 0, 0.0, 0.0, 0.0, 0L)

    private val key = ResamplerChartKey(ResamplerFilterMode.MATHEMATICAL, 44_100, 48_000, 2)

    // TA1: a two-stage fake (an FFT lowpass of 2 taps and a halfband of 2 taps) builds a chart: the plotted taps are the FFT stage's ([0.5, 0.5], label "FFT lowpass stage", rate 44100 = its filter
    //   rate), the response has 512 points with the axis maximum max(44100, 48000)/2 = 24000, the taps were designed once per stage (2 handle-less design calls, no handle exists to create or
    //   release), and the response is the composite of the two stages read from the native (the FFT boxcar at 44.1 kHz alone is the first-stage factor: the response at its -3 dB crossing is
    //   11.025 kHz; the halfband adds more roll-off, so the composite crosses -3 dB at or below that).
    // TA2: the chart is made from the stages the native BUILT; a chart that leaked an engine handle per settings-screen visit would hold the tables of a conversion the listener is not playing.
    // TA3: buildResamplerChartData; the chart refuses an untrue answer; nativeDesignTaps (handle-less, G1-B).
    @Test
    fun `the chart is built from the described stages by handle-less design`() {
        val native = FakeNative(desc(stage(3, 44_100, 44_100, 2), stage(0, 44_100, 88_200, 2)))
        val d = buildResamplerChartData(key, native)
        assertNotNull(d); d!!
        assertEquals("FFT lowpass stage", d.coefficientsLabel)
        assertEquals(44_100, d.coefficientsRateHz)
        assertEquals(listOf(0.5f, 0.5f), d.coefficients.toList())
        assertEquals(24_000f, d.axisMaxHz, 0f)
        assertEquals(POINTS, d.frequencyResponseDb.size)
        assertEquals(2, native.designCalls)
        assertEquals("the chart describes the pair at the key's channel count (the ceiling is per channels)", key.channels, native.describedAtChannels)
        val cross = (0 until POINTS).first { d.frequencyResponseDb[it] <= -3.0103f }
        assertTrue(gridHz(cross, 24_000.0) <= 11_025.0 * 1.02)
    }

    // TA1: the chart REFUSES an untrue tap count: a native that reports 3 taps for a 2-tap stage (or fewer, or the NEGATED required length of a short array) yields null. Also null, with no
    //   design call made, for: a same-rate pair, a non-zero status, an empty stage list, no description.
    // TA2: a chart that cannot be true is not drawn.
    // TA3: buildResamplerChartData guards; the G1-B per-stage export contract (nativeDesignTaps returns the count, or the negated required length).
    @Test
    fun `the chart refuses a tap count that is not the stage's, and every unavailable step`() {
        val bad = FakeNative(desc(stage(3, 44_100, 44_100, 2)), reportedCount = { _, _ -> 3 })
        assertNull(buildResamplerChartData(key, bad))

        val none = FakeNative(desc(stage(3, 44_100, 44_100, 2)), tapsFor = { floatArrayOf() }, reportedCount = { _, _ -> 0 })
        assertNull(buildResamplerChartData(key, none))

        val negated = FakeNative(desc(stage(3, 44_100, 44_100, 2)), reportedCount = { _, _ -> -2 })
        assertNull("a negated required length is not a tap count", buildResamplerChartData(key, negated))

        val same = FakeNative(desc(stage(3, 44_100, 44_100, 2)))
        assertNull(buildResamplerChartData(key.copy(targetRateHz = 44_100), same)); assertEquals(0, same.designCalls)
        val st = FakeNative(desc(stage(3, 44_100, 44_100, 2), status = 5))
        assertNull(buildResamplerChartData(key, st)); assertEquals(0, st.designCalls)
        val empty = FakeNative(desc())
        assertNull(buildResamplerChartData(key, empty)); assertEquals(0, empty.designCalls)
        val nod = FakeNative(null)
        assertNull(buildResamplerChartData(key, nod)); assertEquals(0, nod.designCalls)
    }

    // TA1: the chart's plotted stage is the sharp FFT stage even when it is kind 5 (FFT xN): a two-stage fake (a halfband of 2 taps, then a kind-5 stage of 4 taps with distinct values) plots the KIND-5 stage's taps (the 4 distinct values, not the halfband's),
    //   labels it an FFT lowpass stage, and its coefficients rate is the stage's filter rate from stageFilterRateHz.
    // TA2: the impulse chart shows the stage that sets the passband edge for every cascade.
    // TA3: buildResamplerChartData plotted-stage choice (kinds 3, 4, 5); stageFilterRateHz kind 5.
    @Test
    fun `the chart plots the FFT xN stage when it is the sharp stage`() {
        val native = object : ResamplerChartNative {
            override fun describe(src: Int, tgt: Int, mode: Int, channels: Int) = desc(stage(1, 96_000, 48_000, 2), stage(5, 44_100, 132_300, 4, p = 3))
            override fun stageTaps(src: Int, tgt: Int, mode: Int, stageIndex: Int, out: FloatArray): Int {
                val t = if (stageIndex == 0) floatArrayOf(0.5f, 0.5f) else floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f)
                t.copyInto(out, 0, 0, minOf(t.size, out.size)); return t.size
            }
        }
        val d = buildResamplerChartData(key, native)
        assertNotNull(d); d!!
        assertEquals(listOf(0.1f, 0.2f, 0.3f, 0.4f), d.coefficients.toList())
        assertEquals("FFT lowpass stage", d.coefficientsLabel)
        assertEquals(stageFilterRateHz(5, 3, 44_100, 132_300).toInt(), d.coefficientsRateHz)
    }
}
