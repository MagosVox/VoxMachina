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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-B - the ladder verdict for a run of the creed's own refusals.
 * [RejectionLadder.recordRejection] now takes the classifier's typed [TrackRejectionReason] through the
 * same window as the probe reason, and derives `allCreedRefusals` from that one window (the Walked Seam
 * law: no second accumulator). [rejectionLadderHaltMessage] selects the creed's halt copy first.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class RejectionLadderCreedVerdictTest {

    private val threshold = 3

    private val creedReasons = listOf(
        TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE,
        TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT,
        TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY,
        TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR,
    )

    private val authReason = ProbeFailureReason.NetworkAuthRejected(
        cause = NetworkInputStream.StreamAuthRejectedException("Authentication rejected (HTTP 401)"),
    )

    /**
     * TA1 (what tested): Three consecutive classification rejections, each one of the four creed
     *   reasons (all four are tried in rotation), trip a ladder of threshold 3 on the third with
     *   allCreedRefusals = true and allAuth = false; two creed refusals do not trip.
     * TA2 (user-observable): A queue in which every track is refused by the DSD Modulated policy halts
     *   with the policy's own words rather than the generic "no compatible tracks".
     * TA3 (semantics): Gate 2-B ladder verdict, derived inside recordRejection from the one window.
     */
    @Test
    fun `a run of the creed's own refusals is an all-creed verdict`() {
        val ladder = RejectionLadder(threshold)
        assertNull(ladder.recordRejection(null, creedReasons[0]))
        assertNull(ladder.recordRejection(null, creedReasons[1]))
        val verdict = ladder.recordRejection(null, creedReasons[2])
        assertNotNull(verdict)
        assertTrue(verdict!!.allCreedRefusals)
        assertFalse(verdict.allAuth)
        // And the fourth reason also counts: a fresh run led by it.
        val other = RejectionLadder(threshold)
        other.recordRejection(null, creedReasons[3])
        other.recordRejection(null, creedReasons[3])
        assertTrue(other.recordRejection(null, creedReasons[3])!!.allCreedRefusals)
    }

    /**
     * TA1 (what tested): A window of creed, creed, NO_NATIVE_DSD (a non-creed track reason) trips with
     *   allCreedRefusals = false; creed, null-reason probe slot, creed trips false; creed, creed, auth
     *   probe failure trips false for the creed verdict AND allAuth = false (one auth slot does not
     *   make a run auth); a run of three auth probe failures keeps allAuth = true and
     *   allCreedRefusals = false (the existing auth verdict is unchanged).
     * TA2 (user-observable): A mixed run keeps the generic halt copy; an all-auth run keeps the auth
     *   recap; neither is relabelled as a policy refusal.
     * TA3 (semantics): "A mixed run keeps the generic copy" and the auth verdict is untouched (WS-I4).
     */
    @Test
    fun `a mixed window is never an all-creed verdict and the auth verdict is unchanged`() {
        val nonCreed = TrackRejectionReason.NO_NATIVE_DSD
        assertFalse(nonCreed.isModulatedDsdRefusal)
        val mixed = RejectionLadder(threshold).run {
            recordRejection(null, creedReasons[0])
            recordRejection(null, creedReasons[0])
            recordRejection(null, nonCreed)
        }
        assertFalse(mixed!!.allCreedRefusals)

        val withNull = RejectionLadder(threshold).run {
            recordRejection(null, creedReasons[0])
            recordRejection(null)
            recordRejection(null, creedReasons[0])
        }
        assertFalse(withNull!!.allCreedRefusals)

        val withAuth = RejectionLadder(threshold).run {
            recordRejection(null, creedReasons[0])
            recordRejection(null, creedReasons[0])
            recordRejection(authReason)
        }
        assertFalse(withAuth!!.allCreedRefusals)
        assertFalse(withAuth.allAuth)

        val allAuth = RejectionLadder(threshold).run {
            recordRejection(authReason)
            recordRejection(authReason)
            recordRejection(authReason)
        }
        assertTrue(allAuth!!.allAuth)
        assertFalse(allAuth.allCreedRefusals)
    }

    /**
     * TA1 (what tested): After a trip (which clears), after reset(), a creed run that is interrupted by
     *   a reset (creed, creed, reset, creed, creed, creed) trips only on the sixth call and with
     *   allCreedRefusals = true; the fifth call does not trip.
     * TA2 (user-observable): A successful track between refusals starts the count again.
     * TA3 (semantics): The new slot type is cleared with the count (count and window together).
     */
    @Test
    fun `reset clears creed causes together with the count`() {
        val ladder = RejectionLadder(threshold)
        ladder.recordRejection(null, creedReasons[0])
        ladder.recordRejection(null, creedReasons[0])
        ladder.reset()
        assertNull(ladder.recordRejection(null, creedReasons[0]))
        assertNull(ladder.recordRejection(null, creedReasons[0]))
        assertTrue(ladder.recordRejection(null, creedReasons[0])!!.allCreedRefusals)
    }

    /**
     * TA1 (what tested): rejectionLadderHaltMessage(allAuth=false, null, allCreedRefusals=true) is
     *   exactly MODULATED_DSD_HALT_RECAP, which contains "No compatible tracks" and "DSD Modulated
     *   policy"; with allCreedRefusals = false the generic copy "No compatible tracks found. Playback
     *   halted." is unchanged;
     *   fed through the coordinator raw humanizer the
     *   recap is E30 (SKIP_ALL_EXHAUSTED), exactly as the generic halt.
     * TA2 (user-observable): The halt names the policy and is still filed as the queue-exhausted halt.
     * TA3 (semantics): The halt copy keeps the phrase the coordinator infers E30 from; the final wording
     *   (Gate 3: why + recourse) is pinned in `ModulatedDsdErrorCopyTest`, here only the phrase and the code.
     */
    @Test
    fun `the creed's halt copy is selected first and files as the exhausted halt`() {
        val creed = rejectionLadderHaltMessage(allAuthRejections = false, rejectionReason = null, allCreedRefusals = true)
        assertEquals(MODULATED_DSD_HALT_RECAP, creed)
        assertTrue(creed.contains("No compatible tracks"))
        assertTrue(creed.contains(ErrorCode.MODULATED_POLICY_PHRASE))
        assertEquals(
            "No compatible tracks found. Playback halted.",
            rejectionLadderHaltMessage(allAuthRejections = false, rejectionReason = null, allCreedRefusals = false),
        )
        val error = PlaybackCoordinator().apply { addError(creed) }.snapshot().errors.first()
        assertEquals(ErrorCode.SKIP_ALL_EXHAUSTED, error.code)
    }

    /**
     * TA1 (what tested): Three consecutive NO_NATIVE_DSD rejections (the reason a DSD FILE the DAC cannot
     *   carry natively raises, which BIT_PERFECT raises too) trip a threshold-3 ladder with
     *   allCreedRefusals = true when each is pushed `underCreed = true`, and with allCreedRefusals = false
     *   when each is pushed `underCreed = false`; a window of two creed reasons and one NO_NATIVE_DSD
     *   pushed under the creed is an all-creed verdict. `isModulatedDsdRefusal` is true for exactly the
     *   four MODULATED_DSD_* reasons over every `TrackRejectionReason`, and `isCreedRefusal(underCreed)`
     *   adds NO_NATIVE_DSD only under the creed.
     * TA2 (user-observable): A queue of DSD files the DAC cannot carry halts in the creed's own words
     *   only while the creed is the live policy; under Bit Perfect the same refusals keep the generic halt.
     * TA3 (semantics): The creed's DSD-file refusal classed by the policy at the push, not by the reason
     *   alone (the reason is shared with BIT_PERFECT), and the exhaustive classification of the enum.
     */
    @Test
    fun `a file refusal is the creed's only while the creed is live`() {
        val under = RejectionLadder(threshold)
        assertNull(under.recordRejection(null, TrackRejectionReason.NO_NATIVE_DSD, underCreed = true))
        assertNull(under.recordRejection(null, TrackRejectionReason.NO_NATIVE_DSD, underCreed = true))
        assertTrue(under.recordRejection(null, TrackRejectionReason.NO_NATIVE_DSD, underCreed = true)!!.allCreedRefusals)

        val notUnder = RejectionLadder(threshold)
        assertNull(notUnder.recordRejection(null, TrackRejectionReason.NO_NATIVE_DSD, underCreed = false))
        assertNull(notUnder.recordRejection(null, TrackRejectionReason.NO_NATIVE_DSD, underCreed = false))
        assertFalse(notUnder.recordRejection(null, TrackRejectionReason.NO_NATIVE_DSD, underCreed = false)!!.allCreedRefusals)

        val mixed = RejectionLadder(threshold)
        mixed.recordRejection(null, creedReasons[0], underCreed = true)
        mixed.recordRejection(null, creedReasons[1], underCreed = true)
        assertTrue(mixed.recordRejection(null, TrackRejectionReason.NO_NATIVE_DSD, underCreed = true)!!.allCreedRefusals)

        val creedSet = creedReasons.toSet()
        for (reason in TrackRejectionReason.values()) {
            assertEquals("isModulatedDsdRefusal for $reason", reason in creedSet, reason.isModulatedDsdRefusal)
            assertEquals(
                "isCreedRefusal(true) for $reason",
                reason in creedSet || reason == TrackRejectionReason.NO_NATIVE_DSD,
                reason.isCreedRefusal(true),
            )
            assertEquals("isCreedRefusal(false) for $reason", reason in creedSet, reason.isCreedRefusal(false))
        }
    }
}
