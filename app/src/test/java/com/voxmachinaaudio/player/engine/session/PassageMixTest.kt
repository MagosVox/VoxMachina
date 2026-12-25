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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.common.PassageLaw
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

/**
 * Rite of the Woven Passage, G1b-i: [PassageMix], the single mixing site of charter.C1(a). Pure JVM; the
 * expected values are hand-figured from the ratified formula (out = cA*wA*A + wB*B, wA = cos t / (cos t +
 * sin t), wB = sin t / (cos t + sin t), t = (pi/2)*(i/span)) in [PassageSeam]'s oracle, never read back
 * from the code under test. Gate invariants discharged: G1b-2 (bounded, single site), G1b-6 (cA attenuates
 * A only; B's path is today's). Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class PassageMixTest {

    private val span = 1000

    /** One mono-channel-per-sample frame run: [channels] copies of v, the second channel negated. */
    private fun frames(n: Int, channels: Int = 2, f: (Int) -> Float): FloatArray =
        FloatArray(n * channels) { idx -> val fr = idx / channels; val ch = idx % channels; if (ch == 1) -f(fr) else f(fr) }

    /**
     * TA1 (what tested): Mixes a constant A (0.8) with a constant B (-0.4) at span indices 0, 250, 500 and
     *   1000 of a 1000-frame span (theta = 0, pi/8, pi/4, pi/2) with cA = 1, and asserts each output equals
     *   the hand-figured value: index 0 -> exactly A; index 500 -> exactly (A + B)/2 (wA = wB = 0.5);
     *   index 1000 -> exactly B; index 250 -> cos/sin weights to 1e-6.
     *
     * TA2 (user-observable): At the start of a crossfade the listener hears only the outgoing track, at the
     *   midpoint an equal blend, and at the end only the incoming track: no jump in loudness at either edge
     *   of the fade and no dip in the middle of it.
     *
     * TA3 (semantics): Preserves charter.C1(a) (ratified 2026-11-04): the constant-amplitude curve
     *   wA = cos t/(cos t + sin t), wB = sin t/(cos t + sin t), t = (pi/2)*(i/span), at its three named
     *   points. Discharges G1b-2.
     */
    @Test
    fun `the ratified curve at theta 0, pi over 4 and pi over 2 is A, the half sum and B`() {
        val a = frames(1) { 0.8f }
        val b = frames(1) { -0.4f }
        fun at(i: Int): FloatArray = PassageSeam.mix(a, b, 2, 1, i, span, PassageLaw.UNITY)
        assertEquals("theta=0 is exactly A", 0.8f, at(0)[0], 0f)
        assertEquals("theta=pi/4 is the half sum", (0.8f + -0.4f) / 2f, at(500)[0], 1e-7f)
        assertEquals("theta=pi/4, second channel", -(0.8f + -0.4f) / 2f, at(500)[1], 1e-7f)
        assertEquals("theta=pi/2 is exactly B", -0.4f, at(1000)[0], 1e-7f)
        assertEquals("theta=pi/8 follows the weights", PassageSeam.oracle(0.8f, -0.4f, 250, span, 1f).toFloat(), at(250)[0], 1e-6f)
    }

    /**
     * TA1 (what tested): Sweeps every index of a 1000-frame span with pseudo-random A and B in [-1, 1] and
     *   level pairs (1,1), (0.5,1), (0.1,1) and (1,0.5 with the wire held); asserts |out| <= max(|cA*A|, |cB*B|) + 1e-6 at every
     *   sample, and that each sample equals the heard-law oracle to 1e-5.
     *
     * TA2 (user-observable): The sum of two tracks never exceeds the louder of its two inputs, so a
     *   crossfade between two tracks that each sit under full scale cannot clip or distort at the DAC.
     *
     * TA3 (semantics): Preserves charter.C1(a)'s "cA <= 1, so the sum never exceeds the larger input"
     *   (wA + wB = 1, both >= 0: a convex combination). Discharges G1b-2.
     */
    @Test
    fun `the sum never exceeds the larger input over the whole span for every cA`() {
        val rnd = java.util.Random(42)
        val n = span
        val a = FloatArray(n * 2) { rnd.nextFloat() * 2f - 1f }
        val b = FloatArray(n * 2) { rnd.nextFloat() * 2f - 1f }
        // Gliding Level G2: the law replaces the latched cA. Equal levels, a louder next track (two depths) and a quieter one
        // with the wire held (the glide): every pair's output is the oracle and is bounded by the scaled inputs.
        for ((gA, gB, held) in listOf(Triple(1f, 1f, false), Triple(0.5f, 1f, false), Triple(0.1f, 1f, false), Triple(1f, 0.5f, true))) {
            var law = PassageLaw.of(gA, gB)
            if (held) law = law.withWireHeld()
            val out = PassageSeam.mix(a, b, 2, n, 0, span, law)
            for (f in 0 until n) for (c in 0 until 2) {
                val k = f * 2 + c
                val ca = GlidingSeam.cA(gA.toDouble(), gB.toDouble(), span, f)
                val cb = GlidingSeam.cB(gA.toDouble(), gB.toDouble(), span, f)
                val bound = max(abs(ca * a[k]), abs(cb * b[k])) + 1e-6
                assertTrue("g=$gA->$gB frame $f ch $c: |${out[k]}| > $bound", abs(out[k]) <= bound)
                assertEquals("g=$gA->$gB frame $f ch $c", GlidingSeam.heardOut(a[k], b[k], f, span, ca, cb).toFloat(), out[k], 1e-5f)
            }
        }
    }

    /**
     * TA1 (what tested): (1) With B silent and a louder next track (0.5 -> 1.0), A's scale is the constant gA/gB = 0.5: the output is
     *   exactly half the same mix under equal levels, at every index. (2) With A silent and a quieter next track whose wire is not
     *   held (today's law, cB = 1), the output equals the equal-levels mix: B is untouched.
     *
     * TA2 (user-observable): The outgoing track keeps its own level into a louder track, and a next track set quieter, with no glide
     *   placed, arrives at exactly the level it would play alone.
     *
     * TA3 (semantics): Preserves the adopted gain model (A is only attenuated; "B's gain path is today's" where the law is today's)
     *   and G1b-6 as the law restates it (Gliding Level G2: cA = gA/gB into a louder track). Nothing here writes a gain.
     */
    @Test
    fun `A is held at its own level into a louder track and B is untouched under today's law`() {
        val n = 400
        val a = frames(n) { 0.6f }
        val b = frames(n) { 0.5f }
        val zero = FloatArray(n * 2)
        val aOnlyFull = PassageSeam.mix(a, zero, 2, n, 0, n, PassageLaw.UNITY)
        val aOnlyHalf = PassageSeam.mix(a, zero, 2, n, 0, n, PassageLaw.of(0.5f, 1.0f))
        val bOnlyFull = PassageSeam.mix(zero, b, 2, n, 0, n, PassageLaw.UNITY)
        val bOnlyToday = PassageSeam.mix(zero, b, 2, n, 0, n, PassageLaw.of(1.0f, 0.5f))
        for (k in 0 until n * 2) {
            assertEquals("A scales with gA/gB at $k", aOnlyFull[k] * 0.5f, aOnlyHalf[k], 1e-6f)
            assertEquals("B is untouched at $k", bOnlyFull[k], bOnlyToday[k], 0f)
        }
    }

    /**
     * TA1 (what tested): A mix over indices 300..499 of a 1000-span, called as one call and as two calls
     *   (300..399 then 400..499) with the same startIndex progression, yields identical output; both
     *   channels of a frame carry the same weight.
     *
     * TA2 (user-observable): The blend is the same however the engine slices the audio into chunks: no
     *   audible seam, step or zipper at a chunk edge inside a crossfade.
     *
     * TA3 (semantics): Preserves charter.C1(a): theta is a function of the frame's index in the span, not
     *   of the chunk it arrived in. Discharges G1b-2.
     */
    @Test
    fun `the weight depends on the span index and not on the chunk slicing`() {
        val a = frames(200) { 0.9f }
        val b = frames(200) { -0.7f }
        val whole = PassageSeam.mix(a, b, 2, 200, 300, 1000, PassageLaw.of(0.8f, 1.0f))
        val first = PassageSeam.mix(a.copyOfRange(0, 200), b.copyOfRange(0, 200), 2, 100, 300, 1000, PassageLaw.of(0.8f, 1.0f))
        val second = PassageSeam.mix(a.copyOfRange(200, 400), b.copyOfRange(200, 400), 2, 100, 400, 1000, PassageLaw.of(0.8f, 1.0f))
        val joined = first.copyOf(200) + second.copyOf(200)
        for (k in 0 until 400) assertEquals("sample $k", whole[k], joined[k], 0f)
    }
}
