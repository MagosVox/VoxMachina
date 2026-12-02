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

import com.voxmachinaaudio.player.audio.tempered.SubOctaveSynthesiser
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.engine.tempered.TemperedProcessor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * TA1: the G3c render harness (scan, row, resolver with a tier mask, production stage from rest).
 * TA3: the harness render is bit-identical to the stage driven directly; the tier mask zeroes exactly the masked
 * tiers' own resolution fields; the stage's synthesisers carry the production post-filter (a Butterworth high-pass and low-pass
 * since G3d; the G3c seam and its elliptic variant are struck).
 */
class TemperedRenderTest {

    /** Tones beside the corner plus decaying kicks (the stage's tests' `kickAndTones`): every tier acts. */
    internal fun synthetic(fs: Int, seconds: Double, channels: Int = 2): FloatArray {
        val n = Math.round(seconds * fs).toInt()
        val tones = listOf(100.0 to 0.15, 125.0 to 0.15, 1000.0 to 0.2, 80.0 to 0.12)
        val hits = (0 until (seconds / 0.5).toInt()).map { 0.3 + it * 0.5 }
        val out = FloatArray(n * channels)
        for (i in 0 until n) {
            val t = i.toDouble() / fs
            for (c in 0 until channels) {
                var acc = 0.0
                for ((k, tone) in tones.withIndex()) acc += tone.second * sin(2.0 * PI * tone.first * t + 0.37 * k * (c + 1))
                for (h in hits) if (t >= h) acc += 0.3 * (1.0 - 0.1 * c) * exp(-(t - h) / 0.05) * sin(2.0 * PI * 90.0 * (t - h))
                out[i * channels + c] = acc.toFloat()
            }
        }
        return out
    }

    @Test
    fun `the harness render equals the production stage driven directly, bit for bit, with every tier acting`() {
        val fs = 44_100
        val x = synthetic(fs, 5.0)
        val row = TemperedRender.rowOf(TemperedRender.scan(x, 2, fs), fs)
        val res = TemperedRender.resolve(row, 10, TemperedRender.ALL) as TemperedResolution.Tempered
        assertTrue("every tier acts: a=${res.shelfGain} sigma=${res.sigma} k=${res.shapingGain}", res.shelfGain != 0.0 && res.sigma > 0.0 && res.shapingGain > 0.0)

        val rendered = TemperedRender.render(x, 2, fs, res)
        val direct = x.copyOf()
        val stage = TemperedProcessor(2, fs).apply { reset(res, fromRest = true, trackFrame = 0L) }
        var f = 0
        while (f < x.size / 2) { // a different block size from the harness's
            val n = minOf(1000, x.size / 2 - f)
            val block = direct.copyOfRange(f * 2, (f + n) * 2)
            stage.process(block, n)
            System.arraycopy(block, 0, direct, f * 2, n * 2)
            f += n
        }
        assertArrayEquals(direct, rendered, 0f)
        assertTrue("the stage changed the signal", !rendered.contentEquals(x))

        // The excerpt window is the same samples as the whole render's.
        val from = 2 * fs
        val window = TemperedRender.render(x, 2, fs, res, from = from, length = fs)
        assertArrayEquals(rendered.copyOfRange(from * 2, (from + fs) * 2), window, 0f)
    }

    @Test
    fun `the tier mask zeroes exactly the masked tiers through the production resolver`() {
        val fs = 48_000
        val x = synthetic(fs, 5.0)
        val row = TemperedRender.rowOf(TemperedRender.scan(x, 2, fs), fs)
        val t1 = TemperedRender.resolve(row, 10, TemperedRender.LIFT) as TemperedResolution.Tempered
        val t12 = TemperedRender.resolve(row, 10, TemperedRender.LIFT_SYNTH) as TemperedResolution.Tempered
        val t123 = TemperedRender.resolve(row, 10, TemperedRender.ALL) as TemperedResolution.Tempered
        assertTrue(t1.shelfGain != 0.0); assertEquals(0.0, t1.sigma, 0.0); assertEquals(0.0, t1.shapingGain, 0.0)
        assertTrue(t12.sigma > 0.0); assertEquals(0.0, t12.shapingGain, 0.0)
        assertTrue(t123.sigma > 0.0 && t123.shapingGain > 0.0)
        val off = TemperedRender.resolve(row, 0, TemperedRender.ALL)
        assertEquals(TemperedResolution.Identity(IdentityReason.SLIDER_AT_ZERO), off)
        assertArrayEquals(x, TemperedRender.render(x, 2, fs, off), 0f)
    }

    @Test
    fun `a synthesiser carries the production post-filter`() {
        val report = StringBuilder()
        for (fs in intArrayOf(44_100, 48_000, 96_000)) {
            for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
                val production = SubOctaveSynthesiser.postFilter(corner, fs)
                val seamed = SubOctaveSynthesiser(corner, fs)
                assertEquals(production, seamed.postSections)
                val tp = TemperedRender.t60Seconds(production, fs)
                if (fs == 48_000) report.append(" ${corner.toInt()} Hz: production %.2f s (%d sections);".format(tp, production.size))
            }
        }
        println("TemperedRenderTest T60 at 48 kHz:$report")
    }
}
