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
import com.voxmachinaaudio.player.common.PassageMix
import com.voxmachinaaudio.player.engine.session.GlidingSeam.between
import com.voxmachinaaudio.player.engine.session.GlidingSeam.closeOf
import com.voxmachinaaudio.player.engine.session.GlidingSeam.code
import com.voxmachinaaudio.player.engine.session.GlidingSeam.idx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Rite of the Gliding Level, G3 (lock G3 step 2): the level callback's LAW, driven by the native move's RETURN, never by its request.
 *
 * DECLARED WEAK ROWS (TA3). The callback body, `QueueEventBridge.levelAtSkipMix`, is private to the bridge and places the entry through
 * `PacedStreamingSession.placeSkipEntry`, which calls the JNI-bound `NativeUsbByteSink`; no JVM test can run it (lock section 7, "No seam"). The
 * proof is therefore split, and each half is honest about what it is:
 *  - the LAWS the body selects are run through the REAL [PassageMix] against [GlidingSeam.skipScales], hand-figured from the lock's sentence (R gives the
 *    heard law into a quieter track; 0 gives the louder law when gA < gB and cA = cB = 1 otherwise; -1 gives cA = cB = 1): behavioural;
 *  - WHICH law the body selects for which return, the `finally`, and the throw fallback are pinned by SOURCE TEXT of the body: structural only.
 *
 * Hand figures, R = 6, A frame k = 0.5 - 0.02 k (left), B frame k = -0.25 + 0.015 k (left), right negated. Heard law gA = 1.0 -> gB = 0.25:
 * g(k) = 1 - 0.75 (k + 1) / 6, cA = g(k) = 0.875 .. 0.25, cB = 0.25. gA = 0.25 -> gB = 1.0: cA = 0.25, cB = g(k) = 0.375 .. 1.0. Every row asserts that
 * its input DISCRIMINATES (the expected samples differ from the alternative law's by more than 1e-3 at some frame). Each test carries TA1 / TA2 / TA3
 * (Doctrine/test_attestation_charter.md).
 */
class GlidingLevelSkipLawTest {

    private val r = 6
    private val ch = 2
    private fun aIn() = FloatArray(r * ch) { i -> val v = 0.5f - 0.02f * (i / ch); if (i % ch == 1) -v else v }
    private fun bIn() = FloatArray(r * ch) { i -> val v = -0.25f + 0.015f * (i / ch); if (i % ch == 1) -v else v }

    private fun mixed(law: PassageLaw): FloatArray {
        val out = FloatArray(r * ch)
        PassageMix.mix(aIn(), 0, bIn(), 0, out, 0, r, ch, 0, r, law)
        return out
    }

    /** The real mix under [law] equals the oracle for the returned [delta]; and the row discriminates it from the other candidate. */
    private fun assertLaw(law: PassageLaw, gA: Float, gB: Float, delta: Long) {
        val out = mixed(law)
        val a = aIn(); val b = bIn()
        var discriminates = false
        for (k in 0 until r) for (c in 0 until ch) {
            val i = k * ch + c
            val (ca, cb) = GlidingSeam.skipScales(gA.toDouble(), gB.toDouble(), r, k, delta)
            val want = GlidingSeam.heardOut(a[i], b[i], k, r, ca, cb)
            assertEquals("delta $delta gA $gA gB $gB frame $k ch $c", want, out[i].toDouble(), 1e-5)
            val alt = if (ca == 1.0 && cb == 1.0) GlidingSeam.heardOut(a[i], b[i], k, r, GlidingSeam.cA(gA.toDouble(), gB.toDouble(), r, k), GlidingSeam.cB(gA.toDouble(), gB.toDouble(), r, k))
                else GlidingSeam.heardOut(a[i], b[i], k, r, 1.0, 1.0)
            if (abs(alt - want) > 1e-3) discriminates = true
        }
        assertTrue("the input discriminates the law from its alternative", discriminates)
    }

    /**
     * TA1 (what tested): The three laws `levelAtSkipMix` can return, built as it builds them from the pair, run through the real PassageMix: (a) R into a
     *   quieter track (gA = 1.0, gB = 0.25), `PassageLaw.of(gA, gB).withWireHeld()`: the heard law (cA = 0.875 .. 0.25, cB = 0.25); (b) 0 into a louder track
     *   (gA = 0.25, gB = 1.0), `PassageLaw.of(gA, gB)` as it stands: the louder law (cA = 0.25, cB = 0.375 .. 1.0); (c) `PassageLaw.UNITY`: cA = cB = 1,
     *   which is also what an equal pair (0.5, 0.5) mixes to. Every row is compared with the oracle at every frame within 1e-5, and each discriminates.
     * TA2 (user-observable): Into a quieter track the outgoing track fades down to the next track's level, into a louder one it stays at its own while the
     *   next rises, and when the move failed nothing glides: the plain mix at the next track's level.
     * TA3 (semantics; JVM, real PassageMix): Lock G3 step 2 "R gives the heard law into a quieter track; 0 gives the law into a louder track when gA < gB,
     *   and cA = cB = 1 otherwise; -1 gives cA = cB = 1"; section 3 "The single rule". Fails if any of the three laws drifts from the lock's scales.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the three laws the callback returns mix as the lock's scales`() {
        assertLaw(PassageLaw.of(1.0f, 0.25f).withWireHeld(), 1.0f, 0.25f, r.toLong())
        assertLaw(PassageLaw.of(0.25f, 1.0f), 0.25f, 1.0f, 0L)
        assertLaw(PassageLaw.UNITY, 1.0f, 0.25f, -1L)
        assertLaw(PassageLaw.UNITY, 0.25f, 1.0f, -1L)
        assertLaw(PassageLaw.UNITY, 1.0f, 0.25f, 0L)
        val equal = mixed(PassageLaw.of(0.5f, 0.5f)); val a = aIn(); val b = bIn()
        for (k in 0 until r) assertEquals(GlidingSeam.heardOut(a[k * ch], b[k * ch], k, r, 1.0, 1.0), equal[k * ch].toDouble(), 1e-5)
        // The one trap `PassageLaw.of` alone sets: into a louder track it is already "held", so a failed move must NOT return it.
        assertTrue(PassageLaw.of(0.25f, 1.0f).held)
    }

    private val body: String get() {
        return GlidingSeam.bodyOf(code(GlidingSeam.source("engine/queue/QueueEventBridge.kt")), "private fun levelAtSkipMix(")
    }

    /**
     * TA1 (what tested): STRUCTURE OF THE BODY (weak, declared). In `levelAtSkipMix`: the law follows the move's RETURN in this order, `requested > 0L &&
     *   placed == requested` gives `levels.withWireHeld()`, then `placed == 0L && levels.gA < levels.gB` gives `levels`, and `else` gives `PassageLaw.UNITY`
     *   (so -1, and 0 with gA >= gB, give unity); `requested` is `spanFrames` only under `levels.gA > levels.gB`; the levels are read only under
     *   `getPassageNormalizationOnWire()`; the law is formed from `placed`, the move's return, never from `requested` alone.
     * TA2 (user-observable): When the transport could not place the level change where the glide assumed, the crossfade plays at the next track's level from
     *   its start, with no glide that the wire would contradict.
     * TA3 (semantics; STRUCTURE ONLY): Lock G3 step 2 "The returned Delta decides the law", G1 step 1 "The float law follows that return, never the request".
     *   Fails if the `when` is reordered, a branch reads `requested` only, or a failed move returns the louder law.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the body selects the law from the move's return in the lock's order`() {
        val b = body
        val sel = between(b, "law = when {", "}\n")
        val first = idx(sel, "requested > 0L && placed == requested -> levels.withWireHeld()")
        val second = idx(sel, "placed == 0L && levels.gA < levels.gB -> levels", first)
        idx(sel, "else -> PassageLaw.UNITY", second)
        assertTrue("R is requested only into a quieter track, and as the span", b.contains("if (levels.gA > levels.gB) requested = spanFrames.toLong()"))
        // Gliding Level G4 (TA3 re-evaluated, not weakened): the levels are read only where a sink carries the normalization: the DAC half decided in the rite
        // (the carried `outgoing` snapshot, non-null), or the wire's (`getPassageNormalizationOnWire()`); every other state reads nothing (`else -> null`), so the law is unity.
        val levelsWhen = between(b, "val levels = when {", "if (levels != null)")
        val hw = idx(levelsWhen, GlidingSeam.Tokens.HW_LEVELS)
        val wire = idx(levelsWhen, "getPassageNormalizationOnWire() -> PassageLaw.of(", hw)
        idx(levelsWhen, "else -> null", wire)
    }

    /**
     * TA1 (what tested): THE FINALLY (weak, declared; this is the row the mutation targets). In `levelAtSkipMix` the entry's placement,
     *   `placed = session.placeSkipEntry(requested, nativeMove = outgoing == null)`, occurs exactly once and ONLY inside the `finally` (not in the `try`, not in the `catch`); the `catch
     *   (t: Throwable)` sets `requested = 0L` and `read = null`, so a throw places the entry by Delta = 0 and the law is then taken from the return (unity,
     *   as no level was read); the `finally` is the last block of the `try`.
     * TA2 (user-observable): If the glide's level lookup fails at the first mixed frame of a skip, the next track still takes its own level at the crossfade
     *   (the unplaced entry never stays at the end of the stream), and the audio is the plain mix: no silence, no stuck hold.
     * TA3 (semantics; STRUCTURE ONLY): Lock G3 step 2 "The move sits in a `finally`. If anything throws, it moves the entry by Delta = 0", I4 "The `finally`
     *   moves the unplaced entry on every exit of the callback". Fails if the placement leaves the `finally`. MUTATION: delete the `finally`'s placement.
     * NOTE (finding, reported): as built, a throw yields UNITY even when the levels would have said louder (levels unread); the lock's "the law then follows
     *   the return" reads 0 with gA < gB as the louder law, which a throw before the read cannot know. UNITY is the safe law there; it is not pinned either way.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the placement sits in the finally and a throw requests Delta zero`() {
        val b = body
        assertEquals("one placement in the body", 1, Regex(Regex.escape(GlidingSeam.Tokens.PLACE_CALL)).findAll(b).count())
        val tryAt = idx(b, "try {")
        val catchAt = idx(b, "catch (t: Throwable) {", tryAt)
        val finallyAt = idx(b, "finally {", catchAt)
        val place = idx(b, GlidingSeam.Tokens.PLACE_CALL)
        assertTrue("the placement is inside the finally", place > finallyAt && place < closeOf(b, b.indexOf('{', finallyAt)))
        val catchBody = b.substring(catchAt, finallyAt)
        assertTrue("a throw requests Delta = 0 and reads no level", catchBody.contains("requested = 0L") && catchBody.contains("read = null"))
        assertFalse("no placement in the try", b.substring(tryAt, catchAt).contains("placeSkipEntry"))
    }
}
