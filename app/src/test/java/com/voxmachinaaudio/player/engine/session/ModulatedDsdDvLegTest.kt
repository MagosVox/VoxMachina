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
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-A - the CE1 cure: the digital-volume leg of the float-domain decision
 * is closed on the LIVE policy at the single point the pending snapshot is read, so a snapshot captured
 * under WIDE can never decimate a DSD file after the listener has moved to the MODULATED_DSD creed.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatedDsdDvLegTest {

    /**
     * TA1 (what tested): [SessionCreationDispatcher.effectiveDvLeg] over every [FidelityPolicy] x
     *   snapshot {true, false}: false for MODULATED_DSD whatever the snapshot; equal to the snapshot
     *   for every other policy (so WIDE with a true snapshot stays true).
     * TA2 (user-observable): A DSD file played under the modulation creed stays DSD on the wire even
     *   if digital volume was on a moment earlier under another policy; no silent decimation to PCM.
     * TA3 (semantics): The CE1 finding of the Rite of the Shaped Bit (stale pending snapshot) and
     *   `refusesSoftwareVolume` (the creed refuses software volume; the stored setting is preserved).
     */
    @Test
    fun `a stale digital-volume snapshot is closed by the creed and by nothing else`() {
        for (policy in FidelityPolicy.entries) for (snapshot in listOf(true, false)) {
            val expected = if (policy == FidelityPolicy.MODULATED_DSD) false else snapshot
            assertEquals("$policy snapshot=$snapshot", expected, SessionCreationDispatcher.effectiveDvLeg(snapshot, policy))
        }
        assertTrue(SessionCreationDispatcher.effectiveDvLeg(true, FidelityPolicy.WIDE))
    }

    /**
     * TA1 (what tested): Reads the dispatcher source (comments blanked) and asserts the pending
     *   snapshot is consumed exactly once, directly as the `dvSnapshot` argument of `effectiveDvLeg`
     *   with `assemblyPolicy` (the session's captured policy base; re-pointed from `fidelityPolicyLive()` by the Rite of the Concordant Postures G1, C2) as the policy; the closed value is the one handed to
     *   `maybeOverrideDsdSpecForDsp` at the early call, and the only other `consumePendingDvSnapshot()`
     *   is the entry catch's discarded clear of a failed launch's snapshot (Rite of the Held Start §3.1),
     *   so none exists to bypass the closure.
     * TA2 (user-observable): None directly (a structural guard); it keeps the cure from being routed
     *   around by a later edit, which is what would bring the silent decimation back.
     * TA3 (semantics): The CE1 cure's own contract ("read once, early; the in-lock call receives the
     *   same value").
     */
    @Test
    fun `the snapshot is read once and closed at its single source`() {
        val code = ShapedBitSources.code(ShapedBitSources.source("engine/session/SessionCreationDispatcher.kt"))
        val squashed = code.replace(Regex("""\s+"""), " ")
        assertEquals(
            1,
            Regex("""effectiveDvLeg\( dvSnapshot = consumePendingDvSnapshot\(\) \?: digitalVolumeEnabledLive\(\), policy = assemblyPolicy, \)""")
                .findAll(squashed).count(),
        )
        // Rite of the Held Start §3.1: the second consume is the entry catch's clear of a failed launch's snapshot. Its value is
        // discarded (a bare statement between the payload release and the skip), so it cannot feed any DV leg.
        val consumes = Regex("""consumePendingDvSnapshot\(\)""").findAll(code).map { it.range.first }.toList()
        assertEquals(2, consumes.size)
        val entry = code.indexOf("fun executeCreateSession(")
        val body = code.indexOf("private fun createSessionBody(")
        assertTrue("the entry wrapper precedes its body", entry in 0 until body)
        assertEquals("one consume lies in the entry wrapper", 1, consumes.count { it in entry until body })
        assertTrue("the wrapper's consume is the catch's discarded clear, between the release and the skip",
            Regex("""\} catch \(e: Exception\) \{.*claimPrewarmPayload\(\)\?\.release\(\) consumePendingDvSnapshot\(\) skipTrackAfterColdBuildFailure\(launch\)""")
                .containsMatchIn(code.substring(entry, body).replace(Regex("""\s+"""), " ")))
        // That the closed value is the one the early override receives is witnessed behaviourally by
        // WideChainProductionPathRigTest."a stale digital volume snapshot is closed on the live policy at the early override".
    }
}
