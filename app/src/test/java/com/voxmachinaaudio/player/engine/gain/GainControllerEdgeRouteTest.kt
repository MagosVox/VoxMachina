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

import com.voxmachinaaudio.player.engine.session.GlidingSeam
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow

/**
 * Rite of the Gliding Level, G2 Proof row 4 (G2 step 4): write routing inside and outside a Passage's edge. While
 * `edgePending` holds a normalization write goes UPDATE_PENDING (natively "the newest pending entry", B's or C's) so a late
 * measurement or a toggle during the fade reaches the incoming track at the edge and never steps the outgoing one mid-fade;
 * outside the edge it is LIVE. The skip route's `skipFadeActive` is unchanged. Pure controller test: the three predicates
 * are injected and read per call (the Quenched Cog rule). Idiom: [GainControllerSkipFadeRouteTest].
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class GainControllerEdgeRouteTest {

    private data class W(val linear: Float, val write: NormalizationWrite)

    private val norms = Collections.synchronizedList(mutableListOf<W>())
    private val edge = AtomicBoolean(false)
    private val skip = AtomicBoolean(false)
    private val ledger = AtomicInteger(0)

    private fun controller() = GlidingSeam.controller(
        pendingBoundaries = { ledger.get() },
        skipFadeActive = { skip.get() },
        edgePending = { edge.get() },
        onNorm = { l, w -> norms.add(W(l, w)) },
    )

    private fun db(d: Double): Float = 10.0.pow(d / 20.0).toFloat()

    /**
     * TA1 (what tested): With `edgePending` true and no skip fade, no ledger boundary, `setReplayGain(-6 dB)` emits exactly one
     *   write, hand value 10^(-6/20), UPDATE_PENDING. With `edgePending` false the same call emits LIVE (hand value 10^(-3/20)).
     *   Flipping it true again gives UPDATE_PENDING (derived per call, not latched), and false once more gives LIVE.
     * TA2 (user-observable): A loudness change (a late measurement, a toggle) that arrives while a crossfade into a quieter
     *   track is still playing reaches the next track at the crossfade's end; the outgoing track is not stepped down in the
     *   middle of the fade. Outside a crossfade the change applies at once, as before.
     * TA3 (semantics; JVM, the controller only; the native half is the device gtest): G2 step 4 "While edgePending holds, a
     *   normalization write goes UPDATE_PENDING and not LIVE ... The routing predicate gains edgePending, as it holds
     *   skipFadeActive today"; the Quenched Cog rule (derive per call, never latch). Fails if the edge does not route, the
     *   route is latched past the edge, or LIVE is lost outside it.
     */
    @Test
    fun `an edge pending routes a write UPDATE_PENDING and outside the edge it is LIVE`() {
        val gc = controller()
        edge.set(true)
        gc.setReplayGain(db(-6.0))
        assertEquals(listOf(W(db(-6.0), NormalizationWrite.UPDATE_PENDING)), norms.toList())
        edge.set(false)
        norms.clear()
        gc.setReplayGain(db(-3.0))
        assertEquals(listOf(W(db(-3.0), NormalizationWrite.LIVE)), norms.toList())
        norms.clear()
        edge.set(true)
        gc.setReplayGain(db(-9.0))
        assertEquals(NormalizationWrite.UPDATE_PENDING, norms.single().write)
        norms.clear()
        edge.set(false)
        gc.setReplayGain(db(-4.0))
        assertEquals(NormalizationWrite.LIVE, norms.single().write)
    }

    /**
     * TA1 (what tested): The skip route is unchanged by the edge. With `skipFadeActive` true and `edgePending` false: UPDATE_PENDING
     *   (as today); with both true: UPDATE_PENDING; with `skipFadeActive` true, `edgePending` true and then false in turn, the route
     *   is UPDATE_PENDING each time; with neither (and no ledger boundary) LIVE. A boundary counted by the ledger with `edgePending`
     *   false is still UPDATE_PENDING (the older window), and with `edgePending` true as well, still UPDATE_PENDING.
     * TA2 (user-observable): The skip fade's level route is exactly as before: the next track is levelled to its own loudness
     *   from the cut, and a gapless boundary's pending window still defers a level change to the boundary.
     * TA3 (semantics; JVM): G2 step 4 and the lock's "with skipFadeActive unchanged"; G2-c of the Woven Passage (the existing
     *   `GainControllerSkipFadeRouteTest`). Fails if the new predicate replaces or masks `skipFadeActive` or the ledger window.
     */
    @Test
    fun `the skip route and the ledger window are unchanged beside the edge`() {
        val gc = controller()
        skip.set(true); edge.set(false)
        gc.setReplayGain(db(-6.0))
        assertEquals(NormalizationWrite.UPDATE_PENDING, norms.single().write)
        norms.clear()
        skip.set(true); edge.set(true)
        gc.setReplayGain(db(-5.0))
        assertEquals(NormalizationWrite.UPDATE_PENDING, norms.single().write)
        norms.clear()
        skip.set(false); edge.set(false)
        gc.setReplayGain(db(-4.0))
        assertEquals(NormalizationWrite.LIVE, norms.single().write)
        norms.clear()
        ledger.set(1); edge.set(false)
        gc.setReplayGain(db(-7.0))
        assertEquals(NormalizationWrite.UPDATE_PENDING, norms.single().write)
        norms.clear()
        edge.set(true)
        gc.setReplayGain(db(-8.0))
        assertEquals(NormalizationWrite.UPDATE_PENDING, norms.single().write)
    }

    /**
     * TA1 (what tested): With `edgePending` true and nothing else, `setReplayGain(-6 dB)` leaves the displayed normalization
     *   live (displayedReplayGainLinear = the new hand value 10^(-6/20)), as a LIVE write does, and the injected ledger count is
     *   still 0: the edge route is not folded into the pending window.
     * TA2 (user-observable): The loudness readout keeps tracking the track that is playing during a crossfade; it is not frozen
     *   at the previous track's figure as it is across a gapless boundary.
     * TA3 (semantics; JVM): The lock's "The routing predicate gains edgePending, as it holds skipFadeActive today" (the skip
     *   route's own rule, "it does NOT fold into pendingBoundaries()"). Fails if the edge makes the displayed state freeze.
     */
    @Test
    fun `the edge route does not enter the pending window`() {
        val gc = controller()
        edge.set(true)
        gc.setReplayGain(db(-6.0))
        assertEquals(db(-6.0), gc.displayedReplayGainLinear, 1e-6f)
        assertEquals(0, ledger.get())
        assertTrue(norms.single().write == NormalizationWrite.UPDATE_PENDING)
    }
}
