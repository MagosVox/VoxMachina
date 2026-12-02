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

package com.voxmachinaaudio.player.engine.gain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow

/**
 * Rite of the Woven Passage, G2: the skip fade's gain route (CII-7 skip; G2-c). The T14 seed's normalization write is
 * LIVE; while the session reports a skip-loaded host active, [GainController] sends it down UPDATE_PENDING (natively
 * "the newest pending entry, else live"; Gliding Level G3: under a native hold the withdrawal stages one unplaced entry that the seed's
 * writes update, placed at the mix's first byte). Pure controller test: the flag and
 * the bridge's ledger are injected. Each test carries TA1 / TA2 / TA3 (Doctrine/test_attestation_charter.md).
 */
class GainControllerSkipFadeRouteTest {

    private data class W(val linear: Float, val write: NormalizationWrite, val ceiling: Float = NO_CEILING_DB)

    private val norms = Collections.synchronizedList(mutableListOf<W>())
    private val skipActive = AtomicBoolean(false)
    private val pending = AtomicInteger(0)

    private fun controller() = GainController(
        dvcEnabled = { true },
        onGainChanged = { _, _ -> },
        onNormalizationChanged = { l, w -> norms.add(W(l.factor, w, l.ceiling)) },
        pendingBoundaries = { pending.get() },
        skipFadeActive = { skipActive.get() },
    )

    private fun db(d: Double): Float = 10.0.pow(d / 20.0).toFloat()

    /**
     * TA1 (what tested): With the flag true, `setReplayGain(-6 dB)` emits exactly one write (hand value 10^(-6/20)),
     *   UPDATE_PENDING; with the flag false the same call emits LIVE; flipping the flag back to false after a true
     *   write gives LIVE again (derived per call, not latched). With the flag true AND a boundary pending the write
     *   is still UPDATE_PENDING (the older window is unchanged).
     * TA2 (user-observable): After a skip fade the next track plays at its own loudness from the cut, while the
     *   fading-out guard stays at the old track's level; and with no skip fade every volume change behaves as before.
     * TA3 (semantics; JVM, the controller only; the native half is the device gtest): CII-7 "on a withdrawn skip,
     *   the seed's LIVE write is routed to UPDATE_PENDING; with no host, LIVE stays LIVE"; the Quenched Cog rule
     *   (derive per call, never latch). Fails if the route is latched, absent, or leaks to host-less sessions.
     */
    @Test
    fun `a skip-loaded host routes the seed's live write to UPDATE_PENDING, no host leaves it LIVE`() {
        val gc = controller()
        skipActive.set(true)
        gc.setReplayGain(db(-6.0))
        assertEquals(listOf(W(db(-6.0), NormalizationWrite.UPDATE_PENDING)), norms.toList())
        skipActive.set(false)
        norms.clear()
        gc.setReplayGain(db(-3.0))
        assertEquals(listOf(W(db(-3.0), NormalizationWrite.LIVE)), norms.toList())
        norms.clear()
        skipActive.set(true); pending.set(1)
        gc.setReplayGain(db(-9.0))
        assertEquals(NormalizationWrite.UPDATE_PENDING, norms.single().write)
    }

    /**
     * TA1 (what tested): With the flag true and no boundary pending, `setReplayGain(-6 dB)` leaves the displayed
     *   normalization live (displayedReplayGainLinear = the new hand value, i.e. not frozen at the old one), as a
     *   LIVE write does; the injected `pendingBoundaries` count is still 0 (the route is not folded into it).
     * TA2 (user-observable): The readout of the loudness adjustment keeps tracking the track that is playing during
     *   a skip fade; it is not held at the previous track's figure as it is across a gapless boundary.
     * TA3 (semantics; JVM): The build lock item 6 "It does NOT fold into pendingBoundaries()"; `inPendingWindow`'s
     *   other readers (displayed) are unaffected. Fails if the route is made part of the pending window.
     */
    @Test
    fun `the route does not enter the pending window - displayed stays live and the ledger count is untouched`() {
        val gc = controller()
        skipActive.set(true)
        gc.setReplayGain(db(-6.0))
        assertEquals(db(-6.0), gc.displayedReplayGainLinear, 1e-6f)
        assertEquals(0, pending.get())
        assertTrue(norms.single().write == NormalizationWrite.UPDATE_PENDING)
    }

    // ---- Rite of the Gliding Level, G3 (TA3 re-evaluation, lock section 5 "At close"): the seed now runs INSIDE the T14 rite ----

    /**
     * TA1 (what tested): The rite's seed sequence, as the `seedAtCut` closure runs it: `boundaryCleared()` first, then a normalization write, with the
     *   route open (`skipFadeActive` true, the rite having set it before the seed) and a window STALE from a superseded drain-swap commit (a prior
     *   `stageBoundaryAround {}` left the window armed and the stage pending). The write after the clear is exactly one, UPDATE_PENDING with the hand
     *   value 10^(-6/20), and never STAGE_AT_BOUNDARY (the stale stage was cleared) nor LIVE. With the route NOT open (the flush fallback, which sets
     *   no route) the same sequence writes LIVE, and a second write after it is LIVE too.
     * TA2 (user-observable): After a skip fade the next track is levelled to its own loudness inside the cut, whatever a drain-swap that the tap
     *   superseded had half-armed; and a skip that fell back to a plain cut still starts the next track at its own level from its first sound.
     * TA3 (semantics; JVM, the controller only; the rite's order is GlidingLevelRitePinTest): Lock G3 step 1: "On a withdrawal the seed's writes land in
     *   the unplaced entry through UPDATE_PENDING. On the flush fallback they land live after the flush, so B's first byte is B's"; queue.T14 and I-TB-3
     *   (the cleared hook closes any window a superseded commit left open); the Quenched Cog rule (the route is derived per call). Fails if the route
     *   stops being consulted after the clear, the stale stage survives the clear, or the fallback's write leaves LIVE.
     */
    @Test
    fun `the rite's seed after the clear routes UPDATE_PENDING with the route open and LIVE on the flush fallback`() {
        val gc = controller()
        gc.stageBoundaryAround { }                         // a superseded commit's window: armed, stage consumed by its own close
        norms.clear()
        skipActive.set(true)
        gc.boundaryCleared()                               // the closure's first act
        gc.setReplayGain(db(-6.0))                         // the closure's second act (the seed's write)
        assertEquals(listOf(W(db(-6.0), NormalizationWrite.UPDATE_PENDING)), norms.toList())
        // The flush fallback: no route was opened by the rite.
        norms.clear()
        skipActive.set(false)
        gc.boundaryCleared()
        gc.setReplayGain(db(-4.0))
        gc.setReplayGain(db(-2.0))
        assertEquals(listOf(W(db(-4.0), NormalizationWrite.LIVE), W(db(-2.0), NormalizationWrite.LIVE)), norms.toList())
    }

    /**
     * TA1 (what tested): The route is the OR of its three causes and each alone suffices: with `skipFadeActive` true, the ledger 0 and the edge predicate
     *   false a write is UPDATE_PENDING; with only the edge predicate true (the unplaced entry's edge is `Long.MAX_VALUE` from the rite, so
     *   `edgePending` holds across the guard and prefix even after `skipFadeActive` would drop) a write is UPDATE_PENDING; with all three false it is LIVE
     *   (the entry was removed on span 0, or its edge crossed).
     * TA2 (user-observable): A loudness change or a level re-read during a skip fade reaches the next track at the crossfade's edge and never steps the
     *   outgoing track's guard or prefix; once the edge has passed, changes are immediate again.
     * TA3 (semantics; JVM): Lock G3 step 1 (4) and section 3 "edgePending", I4 (at most one pending entry, the newest, until its threshold). Fails if either
     *   cause stops routing, or the three-way OR becomes an AND.
     */
    @Test
    fun `the skip route and the edge predicate each route UPDATE_PENDING alone, and LIVE returns when both are off`() {
        val edge = AtomicBoolean(false)
        val gc = GainController(
            dvcEnabled = { true }, onGainChanged = { _, _ -> },
            onNormalizationChanged = { l, w -> norms.add(W(l.factor, w, l.ceiling)) },
            pendingBoundaries = { pending.get() }, skipFadeActive = { skipActive.get() }, edgePending = { edge.get() },
        )
        skipActive.set(true); edge.set(false)
        gc.setReplayGain(db(-6.0))
        skipActive.set(false); edge.set(true)
        gc.setReplayGain(db(-5.0))
        skipActive.set(false); edge.set(false)
        gc.setReplayGain(db(-4.0))
        assertEquals(listOf(NormalizationWrite.UPDATE_PENDING, NormalizationWrite.UPDATE_PENDING, NormalizationWrite.LIVE), norms.map { it.write })
    }
}
