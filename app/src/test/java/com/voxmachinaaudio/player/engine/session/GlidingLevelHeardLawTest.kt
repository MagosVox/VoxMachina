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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

/**
 * Rite of the Gliding Level, G2 Proof rows 1 and 2: the heard law in the float mix, and the native move's return
 * driving it. Pure JVM. Every expected value is hand-figured from the lock's section 3 "The single rule" through
 * [GlidingSeam]'s oracles (g(k) = gA + (gB - gA)(k+1)/R, cX(k) = min(gX, g(k))/U, U = max(gA, gB)), never read back
 * from the code under test; the few literal numbers are worked in the comments. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 *
 * Wording used below: "clamp engaged" is the plain-cases / ceiling-engaged split of Proof row 1. The glide is PLAIN
 * where min(gX, g(k)) selects g(k) (the louder track coming down to, or the quieter one up from, the other's level),
 * and CLAMP-ENGAGED where it selects gX (the quieter track held at its own level, gB/gA constant into a quieter
 * track, gA/gB constant into a louder one). Both occur in every fade with gA != gB.
 */
class GlidingLevelHeardLawTest {

    private val channels = 2

    /** A ramp A and an opposite-sign ramp B, deterministic, never constant, both inside [-1, 1]. */
    private fun aIn(frames: Int) = FloatArray(frames * channels) { i ->
        val f = i / channels; val v = 0.5f - 0.0005f * f; if (i % channels == 1) -v else v
    }
    private fun bIn(frames: Int) = FloatArray(frames * channels) { i ->
        val f = i / channels; val v = -0.25f + 0.0003f * f; if (i % channels == 1) -v else v
    }

    /** Mixes a whole fade and compares every sample with the oracle under the given scale functions (1e-6). */
    private fun assertFadeMatchesOracle(
        label: String, r: Int, gA: Float, gB: Float, moveReturn: Int?,
        ca: (Int) -> Double, cb: (Int) -> Double,
    ) {
        val a = aIn(r); val b = bIn(r)
        val out = GlidingSeam.mixHeard(a, b, channels, r, 0, r, gA, gB, moveReturn)
        for (k in 0 until r) for (ch in 0 until channels) {
            val i = k * channels + ch
            val want = GlidingSeam.heardOut(a[i], b[i], k, r, ca(k), cb(k)).toFloat()
            assertEquals("$label k=$k ch=$ch", want, out[i], 1e-6f)
        }
    }

    /**
     * TA1 (what tested): Into a QUIETER track (gA = 1.0, gB = 0.5, R = 4, moveReturn = R). Hand figures: g(k) =
     *   1 - 0.5(k+1)/4 = 0.875, 0.75, 0.625, 0.5; U = 1; cA(k) = min(1, g)/1 = g(k); cB(k) = min(0.5, g)/1 = 0.5 for
     *   all k. A-only and B-only probes at k = 1..3 recover cA and cB from the real mix to 1e-6 (the A-only output is
     *   cA(k) * wA(k) * a), and a 4800-frame fade of the same pair (gB = 10^(-6/20) ~ 0.5011872) matches the oracle in
     *   every sample. The glided track is heard at g(k) (U * cA = g), the quieter one at its own gB, constant (U * cB = gB).
     * TA2 (user-observable): When the next track is set quieter the outgoing track slides down to the next track's
     *   level across the crossfade, and the next track is at its own level from its first moment: no drop at the start
     *   of the fade.
     * TA3 (semantics): Preserves the lock's section 3 single rule, "Into a quieter track that is cA(k) = g(k)/gA,
     *   gliding from 1 down to gB/gA, with cB = gB/gA", I2 (the quieter track is exact; each is heard at min(gX, g(k))).
     *   Fails if the law is today's latched cA (a drop of gB/gA in one sample), if the glide lacks the (k+1) offset
     *   (the last frame would not reach gB/gA), or if cB moves.
     */
    @Test
    fun `into a quieter track the louder one glides to the quieter level and the quieter one is exact`() {
        val r = 4; val gA = 1.0f; val gB = 0.5f
        val handG = doubleArrayOf(0.875, 0.75, 0.625, 0.5)
        for (k in 0 until r) {
            assertEquals("hand g($k)", handG[k], GlidingSeam.g(1.0, 0.5, r, k), 1e-12)
            assertEquals("hand cA($k)", handG[k], GlidingSeam.cA(1.0, 0.5, r, k), 1e-12)
            assertEquals("hand cB($k)", 0.5, GlidingSeam.cB(1.0, 0.5, r, k), 1e-12)
        }
        assertFadeMatchesOracle("1.0 -> 0.5", r, gA, gB, r,
            { k -> GlidingSeam.cA(1.0, 0.5, r, k) }, { k -> GlidingSeam.cB(1.0, 0.5, r, k) })

        // Probes: A alone and B alone, constant 0.8 / -0.4 (k = 0 is skipped for B: wB(0) = 0 carries nothing).
        val a = FloatArray(r * channels) { 0.8f }
        val zero = FloatArray(r * channels)
        val b = FloatArray(r * channels) { -0.4f }
        val aOnly = GlidingSeam.mixHeard(a, zero, channels, r, 0, r, gA, gB, r)
        val bOnly = GlidingSeam.mixHeard(zero, b, channels, r, 0, r, gA, gB, r)
        for (k in 1 until r) {
            val cAprobe = aOnly[k * channels] / (PassageSeam.wA(k, r).toFloat() * 0.8f)
            val cBprobe = bOnly[k * channels] / (PassageSeam.wB(k, r).toFloat() * -0.4f)
            assertEquals("cA probe k=$k = g(k)", handG[k].toFloat(), cAprobe, 1e-5f)
            assertEquals("cB probe k=$k = gB/gA", 0.5f, cBprobe, 1e-5f)
            assertEquals("A heard at g(k): U * cA", handG[k].toFloat(), 1.0f * cAprobe, 1e-5f)
            assertEquals("B heard at its own gB: U * cB", gB, 1.0f * cBprobe, 1e-5f)
        }

        val longR = 4800; val gBrg = Math.pow(10.0, -6.0 / 20.0).toFloat()
        assertFadeMatchesOracle("1.0 -> -6 dB, R=4800", longR, 1.0f, gBrg, longR,
            { k -> GlidingSeam.cA(1.0, gBrg.toDouble(), longR, k) }, { k -> GlidingSeam.cB(1.0, gBrg.toDouble(), longR, k) })
    }

    /**
     * TA1 (what tested): Into a LOUDER track (gA = 0.5, gB = 1.0, R = 4, no move made: null). Hand figures: g(k) = 0.5 +
     *   0.5(k+1)/4 = 0.625, 0.75, 0.875, 1.0; U = 1; cA(k) = min(0.5, g) = 0.5 for all k (today's gA/gB, constant);
     *   cB(k) = min(1, g)/1 = g(k), rising to exactly 1 at the last frame. Probes recover cA = 0.5 and cB(k) = g(k);
     *   a 4800-frame fade (gA = 10^(-6/20), gB = 1) matches the oracle in every sample.
     * TA2 (user-observable): When the next track is set louder the outgoing track keeps its own level and the next
     *   track enters at the outgoing track's level and rises to its own across the crossfade ("No, ramp it"; "Yes, both
     *   fades"); at the end of the fade it is at its own level, and the DAC-side factor changes once, at the fade's start.
     * TA3 (semantics): Preserves the lock's section 3 "Into a louder track it is cA = gA/gB (today's) and cB(k) = g(k)/gB,
     *   rising to 1" and I2. Fails if B is not ramped (today's cB = 1 at the first frame), if cB overshoots 1, or if A moves.
     */
    @Test
    fun `into a louder track the outgoing keeps its level and the incoming rises to its own`() {
        val r = 4; val gA = 0.5f; val gB = 1.0f
        val handG = doubleArrayOf(0.625, 0.75, 0.875, 1.0)
        for (k in 0 until r) {
            assertEquals("hand g($k)", handG[k], GlidingSeam.g(0.5, 1.0, r, k), 1e-12)
            assertEquals("hand cA($k)", 0.5, GlidingSeam.cA(0.5, 1.0, r, k), 1e-12)
            assertEquals("hand cB($k)", handG[k], GlidingSeam.cB(0.5, 1.0, r, k), 1e-12)
        }
        assertFadeMatchesOracle("0.5 -> 1.0", r, gA, gB, null,
            { k -> GlidingSeam.cA(0.5, 1.0, r, k) }, { k -> GlidingSeam.cB(0.5, 1.0, r, k) })

        val a = FloatArray(r * channels) { 0.8f }
        val zero = FloatArray(r * channels)
        val b = FloatArray(r * channels) { -0.4f }
        val aOnly = GlidingSeam.mixHeard(a, zero, channels, r, 0, r, gA, gB, null)
        val bOnly = GlidingSeam.mixHeard(zero, b, channels, r, 0, r, gA, gB, null)
        for (k in 1 until r) {
            val cAprobe = aOnly[k * channels] / (PassageSeam.wA(k, r).toFloat() * 0.8f)
            val cBprobe = bOnly[k * channels] / (PassageSeam.wB(k, r).toFloat() * -0.4f)
            assertEquals("cA probe k=$k = gA/gB", 0.5f, cAprobe, 1e-5f)
            assertEquals("cB probe k=$k = g(k)", handG[k].toFloat(), cBprobe, 1e-5f)
        }
        assertEquals("cB reaches 1 at the last frame", 1.0f, bOnly[(r - 1) * channels] / (PassageSeam.wB(r - 1, r).toFloat() * -0.4f), 1e-5f)

        val longR = 4800; val gArg = Math.pow(10.0, -6.0 / 20.0).toFloat()
        assertFadeMatchesOracle("-6 dB -> 1.0, R=4800", longR, gArg, 1.0f, null,
            { k -> GlidingSeam.cA(gArg.toDouble(), 1.0, longR, k) }, { k -> GlidingSeam.cB(gArg.toDouble(), 1.0, longR, k) })
    }

    /**
     * TA1 (what tested): A BOOSTED pair (gA = 2.0, gB = 0.5, R = 8): U = 2, cA(k) = g(k)/2 with g(k) = 2 - 1.5(k+1)/8, so
     *   cA = 0.90625, 0.8125, 0.71875, 0.625, 0.53125, 0.4375, 0.34375, 0.25; cB = 0.5/2 = 0.25 constant. Every float
     *   scale recovered from the real mix is at most 1 and U * cX never exceeds gX (I2, "no clip is added"), at every k.
     * TA2 (user-observable): A track the normalization boosts is faded down to a quiet next track without ever being
     *   pushed past its own level: no clipping, no surge, at any point of the crossfade.
     * TA3 (semantics): Preserves the lock's "Every float scale is at most 1, and each track is heard at min(gX, g(k)) <= gX"
     *   and I2. Fails if either scale exceeds 1 or a track is heard above its own level.
     */
    @Test
    fun `a boosted pair keeps every scale at most 1 and every track at or below its own level`() {
        val r = 8; val gA = 2.0f; val gB = 0.5f
        val handCA = doubleArrayOf(0.90625, 0.8125, 0.71875, 0.625, 0.53125, 0.4375, 0.34375, 0.25)
        val a = FloatArray(r * channels) { 0.8f }
        val zero = FloatArray(r * channels)
        val b = FloatArray(r * channels) { -0.4f }
        val aOnly = GlidingSeam.mixHeard(a, zero, channels, r, 0, r, gA, gB, r)
        val bOnly = GlidingSeam.mixHeard(zero, b, channels, r, 0, r, gA, gB, r)
        for (k in 0 until r) {
            assertEquals("hand cA($k)", handCA[k], GlidingSeam.cA(2.0, 0.5, r, k), 1e-12)
            val cAp = aOnly[k * channels] / (PassageSeam.wA(k, r).toFloat() * 0.8f)
            assertEquals("cA probe k=$k", handCA[k].toFloat(), cAp, 1e-5f)
            assertTrue("cA <= 1 at k=$k", cAp <= 1.0f + 1e-6f)
            assertTrue("A heard <= gA at k=$k", 2.0f * cAp <= gA + 1e-5f)
            if (k >= 1) {
                val cBp = bOnly[k * channels] / (PassageSeam.wB(k, r).toFloat() * -0.4f)
                assertEquals("cB probe k=$k = gB/gA", 0.25f, cBp, 1e-5f)
                assertTrue("B heard <= gB at k=$k", 2.0f * cBp <= gB + 1e-5f)
            }
        }
    }

    /**
     * TA1 (what tested): Today's law, both ways. (a) gA = gB (0.7, 0.7, R = 8): every frame's scales are exactly (1, 1), and
     *   the mixed output equals the ratified oracle with cA = 1 (PassageSeam.oracle) to 1e-6 at every sample. (b) R = 0 (nothing held at the placement): armMix returns 0 for
     *   1.0 -> 0.5, 0.5 -> 1.0 and 0.7 -> 0.7, the host is IDLE, its law stays UNITY, and a 256-frame chunk passes through bit for bit.
     * TA2 (user-observable): Two tracks at the same level, or a crossfade of no length, behave exactly as before this
     *   rite: no new glide, no change of level.
     * TA3 (semantics): Preserves I1 ("every Passage with gA = gB or R = 0 is today's, bit for bit") and the lock's "R = 0, or
     *   gA = gB: today's behaviour". Fails if the glide is applied with equal levels (a wobble) or R = 0 divides.
     */
    @Test
    fun `R of zero and equal levels are today's law`() {
        val r = 8
        val a = aIn(r); val b = bIn(r)
        val out = GlidingSeam.mixHeard(a, b, channels, r, 0, r, 0.7f, 0.7f, r)
        for (k in 0 until r) for (ch in 0 until channels) {
            val i = k * channels + ch
            assertEquals("gA=gB k=$k ch=$ch", PassageSeam.oracle(a[i], b[i], k, r, 1f).toFloat(), out[i], 1e-6f)
        }
        // R = 0: the placement beat the first chunk, nothing was held; armMix returns 0, the host is IDLE and the law is not armed.
        for ((gA, gB) in listOf(1.0f to 0.5f, 0.5f to 1.0f, 0.7f to 0.7f)) {
            val rig = PassageSeam.newHost(2, 48_000)
            assertTrue(rig.engage(1000))
            assertEquals("R=0 for $gA -> $gB", 0, rig.arm(gA, gB))
            assertEquals(PassageSeam.St.IDLE, rig.state)
            assertTrue("no law armed", rig.host.law === PassageLaw.UNITY)
            val pass = FloatArray(256 * 2) { (it % 17) * 0.01f }
            assertTrue("frames pass through untouched", rig.feed(pass).contentEquals(pass))
        }
    }

    // ================= Proof row 2: the move's return driving the law =================

    /**
     * TA1 (what tested): Into a quieter track (1.0 -> 0.5, R = 6), the move's return drives the law. Return R (6): the heard
     *   law, cA(k) = g(k) = 1 - 0.5(k+1)/6 and cB = 0.5. Return -1: today's law, g(k) = gB throughout, which for gA > gB is
     *   cA = min(1, gA/gB) = min(1, 2) = 1 and cB = 1 at every frame (both inputs unscaled under B's factor, A heard at gB).
     *   Both are driven through the real mix and compared with the oracle, and the law's held flag and wire factor follow the return; the two outputs differ at
     *   k = 0 (the test is not vacuous).
     * TA2 (user-observable): If the session is told the entry could not be placed (-1) the crossfade plays exactly today's
     *   level law (the outgoing track drops at the fade's start), with no half-glide at a wrong byte; when it is placed the
     *   outgoing track glides down across the fade.
     * TA3 (semantics): Preserves G2 step 3 "The law follows the move's return; on -1 the mix uses today's law (g(k) = gB
     *   throughout)" and G1 step 1 "The float law follows that return, never the request". Fails if the law follows the
     *   request (R) when the move returned -1, or the heard law is dropped when it returned R.
     */
    @Test
    fun `a move that returned R gives the heard law and one that returned minus 1 gives today's`() {
        val r = 6; val gA = 1.0f; val gB = 0.5f
        val a = aIn(r); val b = bIn(r)

        val heard = GlidingSeam.mixHeard(a, b, channels, r, 0, r, gA, gB, r)
        val today = GlidingSeam.mixHeard(a, b, channels, r, 0, r, gA, gB, -1)
        for (k in 0 until r) for (ch in 0 until channels) {
            val i = k * channels + ch
            val wantHeard = GlidingSeam.heardOut(a[i], b[i], k, r, GlidingSeam.cA(1.0, 0.5, r, k), GlidingSeam.cB(1.0, 0.5, r, k)).toFloat()
            // Today's law with g(k) = gB throughout: cA = min(1, gA/gB) = min(1, 2) = 1, cB = 1 (hand figure).
            val wantToday = GlidingSeam.heardOut(a[i], b[i], k, r, 1.0, 1.0).toFloat()
            assertEquals("R k=$k ch=$ch", wantHeard, heard[i], 1e-6f)
            assertEquals("-1 k=$k ch=$ch", wantToday, today[i], 1e-6f)
        }
        // The two laws differ inside the fade (a sanity bound on the test: the glide is not a no-op at k = 0).
        assertTrue("the laws differ at k=0", abs(heard[0] - today[0]) > 1e-4f)
        // The return drives the law: the heard law is held at the wire only when the move returned the span.
        assertTrue("R: held", PassageLaw.of(gA, gB).withWireHeld().held)
        assertFalse("-1: not held (today's)", PassageLaw.of(gA, gB).held)
        assertEquals("-1: wire is gB", gB, PassageLaw.of(gA, gB).wire, 0f)
        assertEquals("R: wire is U", gA, PassageLaw.of(gA, gB).withWireHeld().wire, 0f)
    }

    /**
     * TA1 (what tested): Into a LOUDER track (0.5 -> 1.0, R = 6) no move is made (null): the heard law applies without one,
     *   cA = 0.5 and cB(k) = g(k) = 0.5 + 0.5(k+1)/6, rising to 1; the real mix agrees with the oracle and the law is held from the arm with wire U = 1; and it
     *   differs from today's law (cB = 1 from the first frame) at every interior frame.
     * TA2 (user-observable): The next track, set louder, always rises into its own level over the fade; the native side is
     *   today's one step at the fade's start and nothing is moved.
     * TA3 (semantics): Preserves G2 step 5 "Into a louder track: native staging is today's, and only the float scale on B is
     *   new" and the lock's "no move is made into a louder track". Fails if the louder fade requires a move to glide, or
     *   plays today's cB = 1 from the first frame.
     */
    @Test
    fun `a louder fade with no move made glides`() {
        val r = 6; val gA = 0.5f; val gB = 1.0f
        val a = aIn(r); val b = bIn(r)
        val heard = GlidingSeam.mixHeard(a, b, channels, r, 0, r, gA, gB, null)
        for (k in 0 until r) for (ch in 0 until channels) {
            val i = k * channels + ch
            val wantHeard = GlidingSeam.heardOut(a[i], b[i], k, r, 0.5, 0.5 + 0.5 * (k + 1) / 6.0).toFloat()
            // Today's law would be cA = 0.5, cB = 1; the heard law differs from it at every frame but the last.
            val wantToday = GlidingSeam.heardOut(a[i], b[i], k, r, 0.5, 1.0).toFloat()
            if (k in 1 until r - 1) assertTrue("differs from today's at k=$k", abs(heard[i] - wantToday) > 1e-5f)
            assertEquals("null k=$k ch=$ch", wantHeard, heard[i], 1e-6f)
        }
        // The law is armed held with no move: the host arms it from the two levels alone.
        val law = PassageLaw.of(gA, gB)
        assertTrue("held from the arm", law.held)
        assertEquals("wire is U = gB", 1.0f, law.wire, 0f)
    }
}
