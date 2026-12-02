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

import com.voxmachinaaudio.player.audio.assay.AssayBiquad
import com.voxmachinaaudio.player.audio.tempered.SubOctaveSynthesiser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * The subnormal flush (G3d round two): a stage that has run into silence must not keep denormal filter state alive
 * (a decaying double state walks through ~1e-308 .. 1e-324, where the CPU's denormal path is orders of magnitude slow on
 * the pacing thread), and the flush must never touch a chunk that carries signal (I1 and the bound's arithmetic untouched).
 *
 * TA1: after chunks of exact zeros, every filter state of the stage (the source band, both all-pass branches, the post-filter,
 * and the `LP1` state) is exactly 0.0 or at least 1e-30 in magnitude; and the filter sections eventually exactly 0.0 (the follower's envelope fixed point, at the fast floor's scale, is above the floor and is left). A chunk with any nonzero
 * sample, even one of 1e-40 whose responses sit under the flush threshold, gives output bit-identical to an unflushed
 * reference chain written out in this file; a bare production section agrees bit for bit with a plain textbook biquad.
 * TA2: a silent tail does not leave the pacing thread running denormal arithmetic; a quiet passage is never altered by the cure.
 * TA3: the state predicate `s == 0.0 || |s| >= 1e-30`; float bit equality (`floatToRawIntBits`) against the reference chain;
 * double bit equality for the section.
 *
 * ORACLES: the thresholds are the declared ones (1e-30 flush floor); the reference chain ([ReferenceChannel]) is the textbook
 * arithmetic and the half-angle identity written out in the test, with the production DESIGN (coefficients) only.
 *
 * HOOK: the stage's states are read through `TemperedProcessor.filterStatesForTest()` (LP1, every corner's synthesiser, the follower).
 * No hook seeds a state at ~1e-300 directly, so the drive is a loud burst and then zeros at 8 kHz (about 4.4 k frames to fall to 1e-30
 * through the slowest pole, the 22.9 Hz all-pass at radius 0.982 and the 28 Hz post-filter high-pass; the run below is 24 k frames).
 */
class TemperedStageFlushTest : TemperedStageTestBase() {
    private val fs = 8_000
    private val corner = 100.0
    private val chunk = 256

    private fun stage(a: Double = 0.5, sigma: Double = 2.0, h: Double = 0.9, k: Double = 0.0, pShape: Double = 0.0): TemperedProcessor =
        TemperedProcessor(2, fs).apply { reset(tempered(a, sigma, k, h, corner, pShape), fromRest = true, trackFrame = 0L) }

    /** Every filter state the stage holds, through the stage's test hook: LP1, every corner's synthesiser, the follower. */
    private fun states(p: TemperedProcessor): List<Double> = p.filterStatesForTest().toList()

    private fun burst(frames: Int): FloatArray = FloatArray(frames * 2) { i ->
        val t = (i / 2).toDouble() / fs
        (0.5 * sin(2.0 * PI * 80.0 * t) + 0.3 * sin(2.0 * PI * 60.0 * t + 0.4 * (i % 2))).toFloat()
    }

    @Test
    fun `after chunks of exact zeros every stage filter state is exactly zero or at least 1e-30`() {
        val p = stage(k = 0.3, pShape = 0.5) // all three tiers: LP1, the synthesiser bank and the follower
        var done = 0
        val loud = burst(fs / 2) // 0.5 s
        while (done < fs / 2) {
            val n = minOf(chunk, fs / 2 - done)
            p.process(loud.copyOfRange(done * 2, (done + n) * 2), n)
            done += n
        }
        val live = states(p)
        assertTrue("the burst leaves live state (the test is not vacuous)", live.any { abs(it) > 1e-3 })
        var worstViolation = 0.0
        var sawTinyUnflushedChunk = -1
        for (c in 0 until 24_000 / chunk) {
            val z = FloatArray(chunk * 2)
            p.process(z, chunk)
            for (s in states(p)) {
                if (s != 0.0 && abs(s) < 1e-30) { worstViolation = abs(s); if (sawTinyUnflushedChunk < 0) sawTinyUnflushedChunk = c }
            }
        }
        assertEquals("no state sits in (0, 1e-30) after an all-zero chunk (first seen at chunk $sawTinyUnflushedChunk, magnitude $worstViolation)", -1, sawTinyUnflushedChunk)
        // Every filter section (LP1, the synthesiser bank, the follower's band-pass and anti-alias) ends exactly 0.0. The follower's last five
        // states (the two envelopes, the smoother and the interpolation pair) are not asserted to reach 0: the slow envelope settles on a
        // fixed point above the flush floor (observed 1.32e-9, the fast floor's scale), which is a legitimate value, not a subnormal.
        // Coda G2: the fourth term's HP1 states (x1, y1 per channel, two channels) are appended LAST by filterStatesForTest, so the follower's five sit before them.
        val hpStates = 4
        val allStates = states(p)
        val hp = allStates.takeLast(hpStates)
        assertTrue("HP1's states end exactly 0.0: $hp", hp.all { it == 0.0 })
        val all = allStates.dropLast(hpStates)
        val sections = all.dropLast(5).withIndex().filter { it.value != 0.0 }
        assertTrue("every filter section is eventually exactly zero; nonzero (index=value, of ${all.size}): ${sections.take(12).joinToString { "${it.index}=${it.value}" }}", sections.isEmpty())
        assertTrue("the follower's envelopes are exactly 0.0 or at least 1e-30: ${all.takeLast(5)}", all.takeLast(5).all { it == 0.0 || abs(it) >= 1e-30 })
        val z = FloatArray(chunk * 2)
        p.process(z, chunk)
        assertTrue("the silent output is exactly 0f", z.all { it == 0f })
    }

    /**
     * I1 untouched: a burst, then chunks each carrying one nonzero sample of 1e-40 (a float subnormal), so every chunk has a
     * nonzero sample and the responses after the burst sit far under 1e-30. The stage's output is bit-identical to the
     * unflushed reference chain over the whole run (the burst, the quiet, the tiny samples).
     */
    @Test
    fun `a chunk that carries any nonzero sample is bit-identical to the unflushed reference chain`() {
        val a = 0.5
        val sigma = 2.0
        val h = 0.9
        val p = stage(a, sigma, h)
        val ref = Array(2) { ReferenceChannel(fs, corner, sigma, h, a) }
        val frames = fs / 2 + 24_000
        val x = FloatArray(frames * 2)
        burst(fs / 2).copyInto(x)
        var f = fs / 2
        while (f < frames) { x[f * 2] = 1e-40f; x[f * 2 + 1] = -1e-40f; f += chunk } // one nonzero frame per chunk
        val y = x.copyOf()
        var done = 0
        while (done < frames) {
            val n = minOf(chunk, frames - done)
            val block = y.copyOfRange(done * 2, (done + n) * 2)
            p.process(block, n)
            block.copyInto(y, done * 2)
            done += n
        }
        var firstDifference = -1
        for (i in 0 until frames * 2) {
            val expected = ref[i % 2].output(x[i].toDouble())
            if (java.lang.Float.floatToRawIntBits(expected) != java.lang.Float.floatToRawIntBits(y[i])) { firstDifference = i; break }
        }
        assertEquals("the stage is bit-identical to the unflushed reference over the whole run (first difference at sample $firstDifference)", -1, firstDifference)
    }

    /**
     * A bare production section from the stage's design agrees bit for bit with a textbook biquad on an ordinary signal: whatever
     * the flush is, it adds no branch that changes an arithmetic result on a section that carries signal.
     */
    @Test
    fun `a bare section of the stage's design is bit-identical to a textbook biquad on signal`() {
        val design = SubOctaveSynthesiser(corner, fs)
        for (sections in listOf(design.sourceSections, design.branchISections, design.branchQSections, design.postSections)) {
            for (coefficients in sections) {
                val production = AssayBiquad(coefficients)
                val reference = ReferenceBiquad(coefficients)
                for (n in 0 until 4_000) {
                    val x = if (n == 0) 1.0 else 0.4 * sin(2.0 * PI * 90.0 * n / fs) + (if (n > 3_000) 0.0 else 1e-3 * sin(n * 0.37))
                    val expected = reference.process(x)
                    assertEquals("section output bits at n=$n", java.lang.Double.doubleToRawLongBits(expected), java.lang.Double.doubleToRawLongBits(production.process(x)))
                }
            }
        }
    }
}
