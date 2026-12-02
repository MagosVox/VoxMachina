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

package com.voxmachinaaudio.player.engine.dsp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Basshead's Benediction G5, build list item 3: the TEMPERED Apply-Now policy loses its dead configuration, the retry
 * is the dirty flag's (no new held state), and the "applying" readout is derived per tick.
 *
 * SEAM NOTE: the retry is a collector in PlaybackViewModel.bindService (dirty flag + session conditions + pacing
 * presence -> applyTemperedNow) and has no pure seam; it is pinned here by its precondition, the orchestrator's own
 * behaviour (Blocked leaves the flag dirty; the same apply lands when the session can take it). The applying readout
 * is tested in BenedictionReadoutTest.
 */
class TemperedApplyPolicyTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val seeks = mutableListOf<Long>()

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun orchestrator() = DspApplyOrchestrator(scope, { seeks += it })

    private fun session(active: Boolean = true, reservoir: Boolean = true, dsd: Boolean = false) = DspApplySessionConditions(
        sessionActive = active,
        isReservoirStrategy = reservoir,
        isBitPerfect = false,
        isDsdTransport = dsd,
    )

    /**
     * TA1 (what tested): the registered TEMPERED policy has `visibilityTimeoutMs == null`, its `enforcedReasons`
     *   contain NO_ACTIVE_SESSION and do NOT contain NON_RESERVOIR_TRANSPORT; rewind stays 100 ms and the display mode
     *   stays HIDE_WHEN_BLOCKED (nothing else moved).
     * TA2 (user-observable): The Benediction has no Apply Now button, so no 30 s window can hide anything; INLINE is
     *   struck, so every sync type opens the reservoir and no transport blocks the apply.
     * TA3 (semantics): Build list item 3 ("`visibilityTimeoutMs = null`, and `NON_RESERVOIR_TRANSPORT` leaves
     *   `enforcedReasons` (INLINE is struck)").
     */
    @Test
    fun `TEMPERED policy has no visibility timeout and does not enforce the reservoir transport`() {
        val policy = DefaultStagePolicies.getValue(DspApplyStage.TEMPERED)
        assertNull(policy.visibilityTimeoutMs)
        assertFalse(BlockedReason.NON_RESERVOIR_TRANSPORT in policy.enforcedReasons)
        assertTrue(BlockedReason.NO_ACTIVE_SESSION in policy.enforcedReasons)
        assertEquals(100L, policy.rewindMs)
        assertEquals(DisplayMode.HIDE_WHEN_BLOCKED, policy.displayMode)
        // The sibling that still enforces it is untouched: the removal is TEMPERED's alone.
        assertTrue(BlockedReason.NON_RESERVOIR_TRANSPORT in DefaultStagePolicies.getValue(DspApplyStage.CROSSFEED).enforcedReasons)
    }

    /**
     * TA1 (what tested): through a real orchestrator, TEMPERED marked dirty under a non-reservoir session is NOT
     *   blocked (null reason) where CROSSFEED is (NON_RESERVOIR_TRANSPORT); and `visibilityTimedOutFlow(TEMPERED)`
     *   stays false after a markDirty.
     * TA2 (user-observable): A release under any transport applies; nothing times out underneath the listener.
     * TA3 (semantics): Build list item 3 (the same two removals, as the orchestrator reads them).
     */
    @Test
    fun `orchestrator does not block TEMPERED on a non-reservoir transport`() {
        val orch = orchestrator()
        orch.markDirty(DspApplyStage.TEMPERED)
        orch.markDirty(DspApplyStage.CROSSFEED)
        val nonReservoir = session(reservoir = false)
        assertNull(orch.blockedReason(DspApplyStage.TEMPERED, nonReservoir, inChain = true))
        assertEquals(BlockedReason.NON_RESERVOIR_TRANSPORT, orch.blockedReason(DspApplyStage.CROSSFEED, nonReservoir, inChain = true))
        assertFalse(orch.visibilityTimedOutFlow(DspApplyStage.TEMPERED).value)
    }

    /**
     * TA1 (what tested): TEMPERED dirty, applyNow under a session with no active session returns Blocked
     *   (NO_ACTIVE_SESSION) and the dirty flag is STILL true and no seek fired; the session then becomes active and the
     *   same applyNow returns Success, fires exactly one seek, and clears the flag.
     * TA2 (user-observable): A release the session cannot take yet is not lost: it lands when the session can take it.
     * TA3 (semantics): "Retry on its own", "built with no new held state": the orchestrator's TEMPERED dirty flag IS the
     *   retry's memory (Blocked never cleans it).
     */
    @Test
    fun `a blocked apply leaves TEMPERED dirty and the same apply lands when the session can take it`() {
        val orch = orchestrator()
        orch.markDirty(DspApplyStage.TEMPERED)
        val blocked = orch.applyNow(DspApplyStage.TEMPERED, session(active = false), inChain = true, currentTrackOutputFrames = 480_000L, outputSampleRateHz = 48_000)
        assertTrue(blocked is ApplyResult.Blocked)
        assertTrue(orch.isDirty(DspApplyStage.TEMPERED))
        assertTrue(seeks.isEmpty())
        val landed = orch.applyNow(DspApplyStage.TEMPERED, session(), inChain = true, currentTrackOutputFrames = 480_000L, outputSampleRateHz = 48_000)
        assertEquals(ApplyResult.Success, landed)
        assertFalse(orch.isDirty(DspApplyStage.TEMPERED))
        assertEquals(1, seeks.size)
    }
}
