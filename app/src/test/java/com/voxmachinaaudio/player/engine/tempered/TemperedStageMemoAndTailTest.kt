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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * The stage's construction-time gate memo and its closed-form end-of-stream tail (G3d round two).
 *
 * TA1: building the stage twice at the same (corner, rate) returns identical gate frames, and the cold 768 kHz build, whose gate walk
 * was the cost of a per-frame `pow`, completes inside a generous wall ceiling; the gate in milliseconds is the bench's (726, 230, 137,
 * 101 ms at corner 50, 63, 80, 100) and rate-free; the closed-form tail from the live state never under-reads a brute-force walk of
 * the ring-out (written out here from the old shadow-walk's definition: the last frame at which `|σ·H·synth|` still exceeds one 24-bit
 * LSB) at 48 kHz for corners 50 and 100 after loud content, is not grossly over it, and its query costs under 20 ms at 768 kHz, corner 50.
 * TA2: a stage never cuts a ring-out short at the end of the queue (the clipped tail the closed form must not cause) and never
 * blocks the pacing thread on the query.
 * TA3: gate ms within ±1.5 of the bench; tail ≥ walk; tail ≤ 1.5·walk + 50 ms (the standing proportion); cost ≤ 20 ms (best of three,
 * the first call of a JVM carrying class loading and JIT); cold build ≤ 2 s.
 *
 * ORACLES: the bench's gate times (the constants' KDoc, `phase_halver.gate_frames`); the brute-force walk is [ReferenceChannel], the
 * textbook arithmetic with the half-angle identity, sharing nothing with the stage's state-reading tail.
 */
class TemperedStageMemoAndTailTest : TemperedStageTestBase() {
    private val lsb = 1.0 / (1 shl 23)

    @Test
    fun `building the stage twice at one rate returns identical gate frames and the cold 768 kHz build is fast`() {
        val t0 = System.nanoTime()
        val first = TemperedProcessor(2, 768_000).synthesisGateFrames
        val coldMs = (System.nanoTime() - t0) / 1e6
        val second = TemperedProcessor(2, 768_000).synthesisGateFrames
        assertArrayEquals("one memo, one answer", first, second)
        println("TemperedStageMemoAndTailTest: cold 768 kHz stage build ${"%.0f".format(coldMs)} ms; gates ${first.toList()} frames")
        assertTrue("the cold 768 kHz build (gate walks included) is under 2 s, a guard against a per-frame pow: ${coldMs} ms", coldMs <= 2_000.0)
        // the bench's gate times, rate-free: 726, 230, 137, 101 ms at corners 50, 63, 80, 100
        val benchMs = doubleArrayOf(726.0, 230.0, 137.0, 101.0)
        val at48 = TemperedProcessor(2, 48_000).synthesisGateFrames
        for (i in benchMs.indices) {
            assertEquals("corner index $i at 768 kHz, ms", benchMs[i], 1000.0 * first[i] / 768_000, 1.5)
            assertEquals("corner index $i at 48 kHz, ms", benchMs[i], 1000.0 * at48[i] / 48_000, 1.5)
            assertEquals("corner index $i: rate-free to a millisecond", 1000.0 * at48[i] / 48_000, 1000.0 * first[i] / 768_000, 1.0)
        }
    }

    /** The tail drive: 80 Hz, `1.7·corner` and 70 Hz tones, loud for 0.8 s, a linear fade to 1.6 s, then silence (mono). */
    private fun drive(fs: Int, corner: Double, seconds: Double): FloatArray = FloatArray((seconds * fs).toInt()) { i ->
        val t = i.toDouble() / fs
        val env = when {
            t < 0.8 -> 1.0
            t < 1.6 -> 1.0 - (t - 0.8) / 0.8
            else -> 0.0
        }
        (env * (0.3 * sin(2.0 * PI * 80.0 * t) + 0.3 * sin(2.0 * PI * 1.7 * corner * t) + 0.3 * sin(2.0 * PI * 70.0 * t))).toFloat()
    }

    private val sigma = 2.0
    private val headroom = 0.9

    /**
     * Captures the stage at [cutS] seconds of the drive and compares its declared tail with the brute-force walk of the same drive through
     * the reference chain. Returns the best-of-three query cost, ms. Tier 2 alone (a = 0, k = 0), so the tail is the synthesis path's.
     */
    private fun tailCase(fs: Int, corner: Double, cutS: Double): Double {
        val x = drive(fs, corner, cutS)
        val proc = TemperedProcessor(1, fs).apply {
            reset(tempered(0.0, sigma, 0.0, headroom, corner, 0.0), fromRest = true, trackFrame = 0L)
        }
        var at = 0
        while (at < x.size) {
            val n = minOf(4096, x.size - at)
            proc.process(x.copyOfRange(at, at + n), n)
            at += n
        }
        var best = Double.POSITIVE_INFINITY
        var tail = 0
        for (attempt in 0 until 3) {
            if (attempt > 0) proc.process(FloatArray(1), 1) // dirties the cache so the query is computed again; the zero frame moves the state by nothing
            val t0 = System.nanoTime()
            tail = proc.tailFrames
            best = minOf(best, (System.nanoTime() - t0) / 1e6)
        }
        // The brute-force walk: the reference chain over the drive, then zeros; the last frame whose output is above one LSB. The stage
        // above took one more zero frame (the nudge), which the walk reproduces so the two sit at the same state.
        val ref = ReferenceChannel(fs, corner, sigma, headroom, 0.0)
        for (v in x) ref.output(v.toDouble())
        val nudges = 2 // attempts 1 and 2 each advanced the stage one zero frame
        for (i in 0 until nudges) ref.output(0.0)
        val limit = tail + fs / 2
        var last = -1
        for (i in 0 until limit) if (abs(ref.output(0.0).toDouble()) > lsb) last = i
        val walk = last + 1
        println("TemperedStageMemoAndTailTest tail fs=$fs corner=${corner.toInt()} cut=${cutS}s: declared $tail frames, walk $walk frames (${"%.0f".format(1000.0 * tail / fs)} ms / ${"%.0f".format(1000.0 * walk / fs)} ms), query ${"%.3f".format(best)} ms")
        assertTrue("fs=$fs corner=$corner cut=$cutS: the closed-form tail ($tail) never under-reads the brute-force walk ($walk)", tail >= walk)
        assertTrue("fs=$fs corner=$corner cut=$cutS: the tail ($tail) is not grossly over the walk ($walk)", tail <= 1.5 * walk + fs / 20)
        return best
    }

    @Test
    fun `the closed-form tail never under-reads the brute-force walk at 48 kHz, corner 50`() {
        for (cut in doubleArrayOf(0.8, 1.2, 2.0)) tailCase(48_000, 50.0, cut)
    }

    @Test
    fun `the closed-form tail never under-reads the brute-force walk at 48 kHz, corner 100`() {
        for (cut in doubleArrayOf(0.8, 1.2, 2.0)) tailCase(48_000, 100.0, cut)
    }

    @Test
    fun `the closed-form tail at 768 kHz corner 50 covers the walk and costs under 20 ms`() {
        val cost = tailCase(768_000, 50.0, 0.8)
        assertTrue("the tail query at 768 kHz, corner 50 costs under 20 ms (best of three): $cost ms", cost < 20.0)
    }
}
