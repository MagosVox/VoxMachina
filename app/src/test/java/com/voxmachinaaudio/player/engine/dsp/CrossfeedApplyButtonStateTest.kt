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
import org.junit.Test

/**
 * The crossfeed Apply Now button shares EQ's display mode (HIDE_WHEN_BLOCKED) and timeout rule: it is shown only when
 * it can act. Crossfeed additionally hides under Bit Perfect (it enforces BIT_PERFECT_MODE; EQ does not).
 *
 * TA1 (what tested): through a real [DspApplyOrchestrator] built with the default stage policies, the CROSSFEED
 *   button state is HIDDEN when the stage is dirty and there is no active session, HIDDEN when dirty under Bit Perfect,
 *   HIDDEN when dirty on a non-reservoir transport, VISIBLE_ENABLED when dirty with an active reservoir session that is
 *   not Bit Perfect, and HIDDEN when not dirty; and CROSSFEED's display mode equals EQ's.
 * TA2 (user-observable): with nothing playing (or any state that cannot take the apply) the Apply Now button is absent
 *   rather than shown greyed with a reason; it appears only when a press would land.
 * TA3 (semantics): the Regent's ask that crossfeed's Apply Now "work like the EQ one": the same display mode and
 *   timeout rule as EQ, plus crossfeed's own Bit Perfect hide.
 */
class CrossfeedApplyButtonStateTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun orchestrator() = DspApplyOrchestrator(scope, { })

    private fun session(
        active: Boolean = true,
        reservoir: Boolean = true,
        bitPerfect: Boolean = false,
    ) = DspApplySessionConditions(
        sessionActive = active,
        isReservoirStrategy = reservoir,
        isBitPerfect = bitPerfect,
        isDsdTransport = false,
    )

    private fun DspApplyOrchestrator.crossfeedState(session: DspApplySessionConditions) =
        buttonState(DspApplyStage.CROSSFEED, session, inChain = true)

    @Test
    fun `dirty crossfeed with no active session is hidden`() {
        val orch = orchestrator()
        orch.markDirty(DspApplyStage.CROSSFEED)
        assertEquals(DspApplyDecisions.ButtonState.HIDDEN, orch.crossfeedState(session(active = false)))
    }

    @Test
    fun `dirty crossfeed under Bit Perfect is hidden`() {
        val orch = orchestrator()
        orch.markDirty(DspApplyStage.CROSSFEED)
        assertEquals(DspApplyDecisions.ButtonState.HIDDEN, orch.crossfeedState(session(bitPerfect = true)))
    }

    @Test
    fun `dirty crossfeed on a non-reservoir transport is hidden`() {
        val orch = orchestrator()
        orch.markDirty(DspApplyStage.CROSSFEED)
        assertEquals(DspApplyDecisions.ButtonState.HIDDEN, orch.crossfeedState(session(reservoir = false)))
    }

    @Test
    fun `dirty crossfeed with an active reservoir session and no Bit Perfect is visible and enabled`() {
        val orch = orchestrator()
        orch.markDirty(DspApplyStage.CROSSFEED)
        assertEquals(DspApplyDecisions.ButtonState.VISIBLE_ENABLED, orch.crossfeedState(session()))
    }

    @Test
    fun `clean crossfeed is hidden in every session state`() {
        val orch = orchestrator()
        listOf(
            session(),
            session(active = false),
            session(bitPerfect = true),
            session(reservoir = false),
        ).forEach { assertEquals(DspApplyDecisions.ButtonState.HIDDEN, orch.crossfeedState(it)) }
    }

    @Test
    fun `crossfeed display mode equals EQ's`() {
        assertEquals(
            DefaultStagePolicies.getValue(DspApplyStage.EQ).displayMode,
            DefaultStagePolicies.getValue(DspApplyStage.CROSSFEED).displayMode,
        )
        assertEquals(DisplayMode.HIDE_WHEN_BLOCKED, DefaultStagePolicies.getValue(DspApplyStage.CROSSFEED).displayMode)
    }
}
