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

import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.CrossfadeWindow
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

/**
 * The Basshead's Benediction stage (G2b; execution doc §5.3b): `y = H_t·(x + g·a·LP1(x))`.
 *
 * TA1:
 * - identity (slider 0, every identity reason, no resolution) leaves every sample bit-identical (I1);
 * - the full form matches an independent double-precision model on the scan's own LP1 coefficients, at every fielded rate;
 * - a reset from rest applies the full form at once; a mid-track reset fades the added term in over 10 ms by the ramp's
 *   linear law, with `H_t` on the dry signal from the first sample; chunking never changes the output;
 * - a reset clears the filter state;
 * - the declared tail covers the ring-out down to one 24-bit LSB;
 * - the seek-transient sweep: over every fielded rate, `P_full`/`P_low` up to the sentinel and `a` across the shelf's
 *   bound, the worst output through and after the fade stays within `B·H_t` = `P_full` plus the fade's residual, which
 *   is held under G1's measured net margin (ε net of the dry file, §2 amended).
 *
 * TA2: a listener at slider 0 hears the file untouched; above it the lift starts with no click at a seek, and the
 * stage never pushes a track above its own peak by more than the dry file itself exceeds it.
 *
 * TA3: §5.1 ("From rest and after a cold reset"), §5.3b, I1 and §7's true-peak invariant.
 */
class TemperedProcessorTest {

    private fun tempered(a: Double, h: Double) = TemperedResolution.Tempered(
        liftDb = 20.0 * log10(1.0 + a), shelfGain = a, boundLinear = 1.0 / h, headroomLinear = h,
        netLevelDb = 0.0, reachesTarget = true, tiers = setOf(TemperedTier.LIFT),
    )

    private fun signal(frames: Int, channels: Int, fs: Int, seed: Int = 0): FloatArray = FloatArray(frames * channels) { i ->
        val n = i / channels
        val c = i % channels
        val t = n.toDouble() / fs
        (0.3 * sin(2 * PI * 50 * t + c + seed) + 0.2 * sin(2 * PI * 900 * t + 0.3 * c) +
            0.1 * sin(2 * PI * 7000 * t + seed)).toFloat()
    }

    /** The independent model: one double-precision one-pole per channel, `g` from the ramp's law. */
    private fun model(x: FloatArray, channels: Int, fs: Int, a: Double, h: Double, fromRest: Boolean): FloatArray {
        val s = ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs).single()
        val fade = CrossfadeWindow.clampFrames(0L, fs)
        val x1 = DoubleArray(channels)
        val y1 = DoubleArray(channels)
        val out = FloatArray(x.size)
        for (i in x.indices) {
            val c = i % channels
            val n = i / channels
            val xi = x[i].toDouble()
            val lp = s.b0 * xi + s.b1 * x1[c] - s.a1 * y1[c]
            x1[c] = xi
            y1[c] = lp
            if (fromRest || n >= fade) {
                out[i] = (h * (xi + a * lp)).toFloat()
            } else {
                val g = ((n + 0.5f) / fade).coerceAtMost(1f)
                val dry = (h * xi).toFloat()
                val wet = (h * (xi + a * lp)).toFloat()
                out[i] = (1f - g) * dry + g * wet
            }
        }
        return out
    }

    @Test
    fun `identity leaves every sample bit-identical`() {
        val identities: List<TemperedResolution?> = listOf(null) + IdentityReason.entries.map { TemperedResolution.Identity(it) }
        for (r in identities) {
            for (fromRest in listOf(true, false)) {
                val p = TemperedProcessor(2, 48_000)
                p.reset(r, fromRest, 0L)
                val x = signal(4096, 2, 48_000)
                val y = x.copyOf()
                p.process(y, 4096)
                assertArrayEquals("identity $r (fromRest $fromRest) is untouched", x, y, 0f)
                assertFalse(p.isActive)
                assertEquals(0, p.tailFrames)
            }
        }
    }

    @Test
    fun `the full form matches the model at every fielded rate`() {
        for (fs in RATES) {
            for (a in listOf(-0.5, 0.4, 2.98)) {
                val h = 1.0 / (1.0 + abs(a))
                val x = signal(fs / 20, 2, fs, seed = fs)
                val p = TemperedProcessor(2, fs).apply { reset(tempered(a, h), fromRest = true, trackFrame = 0L) }
                val y = x.copyOf()
                p.process(y, fs / 20)
                assertArrayEquals("fs=$fs a=$a", model(x, 2, fs, a, h, fromRest = true), y, 0f)
            }
        }
    }

    @Test
    fun `a mid-track reset fades the added term in over 10 ms and chunking never changes the output`() {
        for (fs in listOf(44_100, 96_000, 768_000)) {
            val frames = CrossfadeWindow.clampFrames(0L, fs) * 3
            val x = signal(frames, 2, fs, seed = 3)
            val expected = model(x, 2, fs, 1.5, 0.6, fromRest = false)
            val whole = x.copyOf()
            TemperedProcessor(2, fs).apply { reset(tempered(1.5, 0.6), fromRest = false, trackFrame = 0L) }.process(whole, frames)
            assertArrayEquals("fs=$fs one chunk", expected, whole, 0f)
            // H_t applies to the dry signal from the first sample.
            assertEquals((0.6 * x[0]).toDouble(), whole[0].toDouble(), 2e-3 * abs(x[0].toDouble()) + 1e-6)
            val chunked = x.copyOf()
            val p = TemperedProcessor(2, fs).apply { reset(tempered(1.5, 0.6), fromRest = false, trackFrame = 0L) }
            var at = 0
            var step = 7
            while (at < frames) {
                val n = minOf(step, frames - at)
                val part = chunked.copyOfRange(at * 2, (at + n) * 2)
                p.process(part, n)
                part.copyInto(chunked, at * 2)
                at += n
                step = step * 3 % 1013 + 1
            }
            assertArrayEquals("fs=$fs chunked", expected, chunked, 0f)
        }
    }

    @Test
    fun `a reset clears the filter state`() {
        val fs = 48_000
        val x = signal(2048, 2, fs)
        val p = TemperedProcessor(2, fs).apply { reset(tempered(2.0, 0.4), fromRest = true, trackFrame = 0L) }
        p.process(signal(3000, 2, fs, seed = 9), 3000) // leave state behind
        p.reset(tempered(2.0, 0.4), fromRest = true, trackFrame = 0L)
        val y = x.copyOf()
        p.process(y, 2048)
        assertArrayEquals(model(x, 2, fs, 2.0, 0.4, fromRest = true), y, 0f)
    }

    @Test
    fun `the declared tail covers the ring-out down to one 24-bit LSB`() {
        for (fs in RATES) {
            val a = 2.98
            val h = 1.0 / (1.0 + a)
            val p = TemperedProcessor(1, fs).apply { reset(tempered(a, h), fromRest = true, trackFrame = 0L) }
            assertEquals("fs=$fs: at rest the stage owes nothing", 0, p.tailFrames)
            // Full-scale DC drives the one-pole to its full state; the tail is read from that LIVE state (G3b); then zeros ring out.
            p.process(FloatArray(fs / 2) { 1f }, fs / 2)
            val tail = p.tailFrames
            assertTrue("fs=$fs tail $tail", tail > 0)
            val ring = FloatArray(tail + 1)
            p.process(ring, tail + 1)
            assertTrue("fs=$fs: the ring-out has fallen below one LSB at the declared tail (${ring[tail]})",
                abs(ring[tail].toDouble()) <= 1.0 / (1 shl 23))
            assertTrue("fs=$fs: the ring-out is still above one LSB well before it", abs(ring[tail / 2].toDouble()) > 1.0 / (1 shl 23))
        }
    }

    /**
     * The seek-transient sweep (mirroring `DsdDecimatorG2SeekTransient`). After a mid-track reset the one-pole's error
     * is `p^k·(p·y[-1] + b1·x[-1])` against its steady state, at most `p^k·(p·P_low + b1·P_full)`; the stage's output at
     * frame k is then at most `H_t·(P_full + g_k·|a|·(P_low + p^k·(p·P_low + b1·P_full)))`, with `g_k` the ramp the
     * stage itself applies (read off the processor: dry and full forms are both known). The worst over every k, through
     * the fade and after it, is the stage's excess over `B·H_t` = `P_full`.
     */
    @Test
    fun `the seek transient stays within the bound plus the fade residual across the fielded domain`() {
        var worstDb = 0.0
        var worstAt = ""
        for (fs in RATES) {
            val s = ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs).single()
            val pole = -s.a1
            val gains = rampOf(fs)
            for (ratioDb in RATIOS_DB) {
                val pFull = 1.0
                val pLow = 10.0.pow(-ratioDb / 20.0)
                for (a in SHELF_GAINS) {
                    val bound = pFull + abs(a) * pLow
                    val e0 = pole * pLow + s.b1 * pFull
                    var worst = 0.0
                    var decay = 1.0
                    for (k in 0 until gains.size + fs / 10) {
                        val g = if (k < gains.size) gains[k] else 1.0
                        worst = maxOf(worst, (pFull + g * abs(a) * (pLow + decay * e0)) / bound)
                        decay *= pole
                    }
                    val db = 20.0 * log10(worst)
                    if (db > worstDb) { worstDb = db; worstAt = "fs=$fs P_full/P_low=${ratioDb}dB a=$a" }
                }
            }
        }
        assertTrue("the fade's worst residual is $worstDb dB at $worstAt; G1's net margin is $NET_MARGIN_DB dB",
            worstDb <= NET_MARGIN_DB)
        // The swept supremum, hand-figured (C:\t\fade.py): 0.0101 dB at 44.1 kHz, the sentinel ratio, a = 2.98.
        assertEquals(0.0101, worstDb, 0.0005)
    }

    /** The stage's own fade weights, read off the processor: x = 1 on one channel, a = 1, H = 1, LP1 state known. */
    private fun rampOf(fs: Int): DoubleArray {
        val fade = CrossfadeWindow.clampFrames(0L, fs)
        val x = FloatArray(fade) { 1f }
        val y = x.copyOf()
        TemperedProcessor(1, fs).apply { reset(tempered(1.0, 1.0), fromRest = false, trackFrame = 0L) }.process(y, fade)
        val s = ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs).single()
        var x1 = 0.0
        var y1 = 0.0
        return DoubleArray(fade) { k ->
            val lp = s.b0 * 1.0 + s.b1 * x1 - s.a1 * y1
            x1 = 1.0
            y1 = lp
            ((y[k] - 1.0) / lp).coerceIn(0.0, 1.0)
        }.also { g ->
            assertEquals("fs=$fs: the ramp starts at half a frame", 0.5 / fade, g[0], 1e-4)
            assertEquals("fs=$fs: the ramp ends at full weight", 1.0, g[fade - 1], 1e-4 + 1.0 / fade)
        }
    }

    @Test
    fun `measured signals through a seek stay within the bound plus the residual`() {
        // A bass sine at the low band's peak plus a treble tone carrying the rest of P_full, reset at many phases.
        for (fs in listOf(44_100, 48_000, 192_000)) {
            val fade = CrossfadeWindow.clampFrames(0L, fs)
            val n = fs / 2
            for (pLow in listOf(0.5, 0.05)) {
                val x = FloatArray(n) { i ->
                    val t = i.toDouble() / fs
                    (pLow * sin(2 * PI * 30 * t) + (0.98 - pLow) * sin(2 * PI * 5000 * t + 0.3)).toFloat()
                }
                val pFull = x.maxOf { abs(it) }.toDouble()
                // P_low as the scan measures it: the peak of the production LP1 over the file from rest.
                val s = ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs).single()
                var x1 = 0.0
                var y1 = 0.0
                var lowPeak = 0.0
                for (v in x) {
                    val lp = s.b0 * v + s.b1 * x1 - s.a1 * y1
                    x1 = v.toDouble()
                    y1 = lp
                    lowPeak = maxOf(lowPeak, abs(lp))
                }
                val a = 2.98
                val h = pFull / (pFull + a * lowPeak)
                for (phase in 0 until 16) {
                    val at = fs / 4 + phase * fs / (30 * 16)
                    val seg = x.copyOfRange(at, minOf(n, at + 4 * fade))
                    val p = TemperedProcessor(1, fs).apply { reset(tempered(a, h), fromRest = false, trackFrame = at.toLong()) }
                    p.process(seg, seg.size)
                    val peak = seg.maxOf { abs(it) }.toDouble()
                    assertTrue("fs=$fs P_low=$pLow phase=$phase: $peak > $pFull",
                        20.0 * log10(peak / pFull) <= NET_MARGIN_DB)
                }
            }
        }
    }

    private companion object {
        val RATES = intArrayOf(44_100, 48_000, 88_200, 96_000, 176_400, 192_000, 352_800, 384_000, 705_600, 768_000)
        /** `P_full`/`P_low` from equal to the "measured, no low band" sentinel's 90 dB. */
        val RATIOS_DB = doubleArrayOf(0.0, 3.0, 6.0, 10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 90.0)
        /** `a` across the shelf's ±12 dB bound (−0.749 … 2.98). */
        val SHELF_GAINS = doubleArrayOf(-0.749, -0.5, -0.25, 0.05, 0.25, 0.5, 1.0, 2.0, 2.98)
        /** G1's measured ε net of the dry file: the stage's excess sat at least 0.012 dB under the dry file's own. */
        const val NET_MARGIN_DB = 0.012
    }
}
