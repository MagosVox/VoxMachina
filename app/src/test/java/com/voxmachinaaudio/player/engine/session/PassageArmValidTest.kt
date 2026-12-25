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

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.PassageSourceKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Woven Passage, G1b-i: [PassageHost.armValid], the pure arm validation `placeBoundary` calls with
 * live facts. All inputs but one are held at a passing value per test, so each clause is shown to fail alone.
 * Gate invariants discharged: G1b-1 (a policy / domain / transport change forfeits), G1b-3 (B lands at the
 * cut only when the mix is lawful), G1b-4 (a failure releases A whole). Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class PassageArmValidTest {

    private val held = 48_000

    private fun v(
        policy: FidelityPolicy? = FidelityPolicy.WIDE,
        float: Boolean = true,
        reservoir: Boolean = true,
        rate: Int = 192_000,
        committed: Long? = 7L,
        armed: Long? = 7L,
        dB: Long = 10L * held,
        kind: PassageSourceKind = PassageSourceKind.PCM,
        srcRate: Int = 96_000,
    ) = PassageHost.armValid(policy, float, reservoir, rate, committed, armed, dB, held, kind, srcRate)

    /**
     * TA1 (what tested): All six clauses satisfied (Wide, float, RESERVOIR, ids equal,
     *   dB = 10h >= 2h, PCM 96 kHz inside the envelope) returns true.
     *
     * TA2 (user-observable): When the next track is the one the fade was prepared for, the crossfade plays.
     *
     * TA3 (semantics): Preserves the G1b-i placeBoundary validation list (build list item 5).
     */
    @Test
    fun `all clauses satisfied validates`() = assertTrue(v())

    /**
     * TA1: a next track of exactly twice the mix's span against one a frame shorter, with a span longer and shorter
     *   than the held frames.
     * TA2: a stretched mix is never longer than half the next track.
     * TA3: local contract: the length clause counts the span.
     */
    @Test
    fun `the next track is measured against the span`() {
        fun valid(dB: Long, span: Int) = PassageHost.armValid(
            FidelityPolicy.WIDE, true, true, 192_000, 7L, 7L, dB, 1_000, PassageSourceKind.PCM, 96_000, span,
        )
        for (span in intArrayOf(909, 1_111)) {
            assertTrue("$span", valid(2L * span, span))
            assertFalse("$span", valid(2L * span - 1L, span))
        }
    }

    /**
     * TA1 (what tested): Each of policy (SOURCE_MATCHING, BIT_PERFECT, null), float domain false and RESERVOIR
     *   false, alone, makes the result false.
     *
     * TA2 (user-observable): If the listener changes fidelity policy or the output path changes while the last
     *   seconds are held, nothing is mixed: Source Matching, Bit Perfect and DSD never hear a crossfade.
     *
     * TA3 (semantics): Preserves the Regent's invariant (Wide only) and CII-0; discharges G1b-1.
     */
    @Test
    fun `a non-Wide policy, a non-float domain or a non-reservoir transport each forfeit alone`() {
        assertFalse(v(policy = FidelityPolicy.SOURCE_MATCHING))
        assertFalse(v(policy = FidelityPolicy.BIT_PERFECT))
        assertFalse(v(policy = null))
        assertFalse(v(float = false))
        assertFalse(v(reservoir = false))
    }

    /**
     * TA1 (what tested): The output rate is no longer compared with an armed rate (F4: the session's rate is
     *   fixed for its life and a rate change rebuilds the session, disposing the host): a live rate of 96 kHz
     *   and one of 192 kHz both validate when the other clauses hold; only the admission envelope bounds it.
     *
     * TA2 (user-observable): A crossfade is not forfeited by a rate comparison that can never differ; a real
     *   rate change rebuilds the session and the held tail goes with the old session.
     *
     * TA3 (semantics): Preserves the F4 fold (armValid has no armedOutputRateHz) and charter.D1 (a rebuild
     *   drops the session and its host).
     */
    @Test
    fun `the output rate is bounded by admission only, not by an armed rate`() {
        assertTrue(v(rate = 96_000))
        assertTrue(v(rate = 192_000))
    }


    /**
     * TA1 (what tested): Entry ids that differ fail; equal ids pass; a null committed id fails; a null armed
     *   id fails. The MediaStore id is not an input of the function.
     *
     * TA2 (user-observable): If the queue was edited in the last seconds so that a different track plays next,
     *   the engine does not fade into the wrong song.
     *
     * TA3 (semantics): Preserves the G1a-audit ruling "the id space is the queue entry id throughout" (Juris
     *   P1-3, Logis P2-6); the wrapper's argument is pinned in PassageWiringPinTest.
     */
    @Test
    fun `the id compare is in the queue entry id space`() {
        assertFalse(v(committed = 8L, armed = 7L))
        assertTrue(v(committed = 9L, armed = 9L))
        assertFalse(v(committed = null))
        assertFalse(v(armed = null))
    }

    /**
     * TA1 (what tested): With h = 48000, dB = 2h - 1 fails, dB = 2h passes, dB = 0 fails.
     *
     * TA2 (user-observable): A next track too short to hold the fade twice over never gets a half-formed
     *   blend; it plays as today.
     *
     * TA3 (semantics): Preserves "dB' is known and at least 2h" (campaign doc, Validation at the arm).
     */
    @Test
    fun `dB under 2h fails and exactly 2h passes`() {
        assertFalse(v(dB = 2L * held - 1))
        assertTrue(v(dB = 2L * held))
        assertFalse(v(dB = 0L))
    }

    /**
     * TA1 (what tested): A PCM source above 705.6 kHz, a DSD source above DSD256, an unknown source rate (0)
     *   and an output rate above 768 kHz (armed equal, so only admission fails) each fail alone; DSD256,
     *   PCM 705.6 kHz and an output rate of exactly 768 kHz pass.
     *
     * TA2 (user-observable): A next track the cost ceiling excludes never crossfades, however the publish-time
     *   table once admitted it.
     *
     * TA3 (semantics): Preserves the admission re-check at the arm (Juris P1-2, Logis P1-2).
     */
    @Test
    fun `an inadmissible probed source fails alone`() {
        assertFalse(v(kind = PassageSourceKind.PCM, srcRate = 705_601))
        assertFalse(v(kind = PassageSourceKind.DSD, srcRate = 11_289_601))
        assertFalse(v(srcRate = 0))
        assertFalse(v(rate = 768_001))
        assertTrue(v(rate = 768_000))
        assertTrue(v(kind = PassageSourceKind.DSD, srcRate = 11_289_600))
        assertTrue(v(srcRate = 705_600))
    }
}
