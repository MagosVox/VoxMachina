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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.engine.dsp.BlockedReason
import com.voxmachinaaudio.player.engine.dsp.DefaultStagePolicies
import com.voxmachinaaudio.player.engine.dsp.DspApplySessionConditions
import com.voxmachinaaudio.player.engine.dsp.DspApplyStage
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Rite of the Faithful Apply — Gate 2 path-level proof for the Crossfeed stage.
 *
 * Exercises [chooseApplyCrossfeedRoute]. Single-input contamination predicate
 * (`wantsContamination = masterEnabled`); same 4-state enum shape as the
 * other stages. Mirrors [ConvolverApplyNowDsdRebuildTest] structure.
 */
@RunWith(Parameterized::class)
internal class CrossfeedApplyNowDsdRebuildTest(
    private val caseName: String,
    private val session: DspApplySessionConditions,
    private val dirty: Boolean,
    private val masterEnabled: Boolean,
    private val expected: ApplyCrossfeedRoute,
) {

    @Test
    fun `route matches expected for case`() {
        assertEquals(
            "Case '$caseName' must route to $expected",
            expected,
            chooseApplyCrossfeedRoute(session, dirty, masterEnabled),
        )
    }

    companion object {
        private fun session(
            isDsdTransport: Boolean,
            isBitPerfect: Boolean,
            isReservoirStrategy: Boolean = true,
        ) = DspApplySessionConditions(
            sessionActive = true,
            isReservoirStrategy = isReservoirStrategy,
            isBitPerfect = isBitPerfect,
            isDsdTransport = isDsdTransport,
        )

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): Collection<Array<Any>> = listOf(
            arrayOf(
                "DSD non-BP + dirty + masterEnabled → REGIME_REBUILD",
                session(isDsdTransport = true, isBitPerfect = false),
                true, true,
                ApplyCrossfeedRoute.DSD_REGIME_REBUILD,
            ),
            arrayOf(
                "DSD non-BP + dirty + !masterEnabled (toggle-back-off) → NO_CONTAMINATION_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                true, false,
                ApplyCrossfeedRoute.NO_CONTAMINATION_NOOP,
            ),
            arrayOf(
                "BP-DSD + dirty + masterEnabled (defense-in-depth I12) → ORCHESTRATOR_APPLY",
                session(isDsdTransport = true, isBitPerfect = true),
                true, true,
                ApplyCrossfeedRoute.ORCHESTRATOR_APPLY,
            ),
            arrayOf(
                "Non-DSD reservoir + dirty + masterEnabled → ORCHESTRATOR_APPLY",
                session(isDsdTransport = false, isBitPerfect = false),
                true, true,
                ApplyCrossfeedRoute.ORCHESTRATOR_APPLY,
            ),
            arrayOf(
                "DSD non-BP + NOT dirty → NOT_DIRTY_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                false, true,
                ApplyCrossfeedRoute.NOT_DIRTY_NOOP,
            ),
            arrayOf(
                "Non-DSD + NOT dirty → NOT_DIRTY_NOOP",
                session(isDsdTransport = false, isBitPerfect = false),
                false, false,
                ApplyCrossfeedRoute.NOT_DIRTY_NOOP,
            ),
        )
    }
}

/**
 * Policy-contract pin for the Crossfeed stage post-Gate-2 follow-up.
 *
 * Two reasons absent from the enforced set, both for the same root cause
 * (`*InChain` session-truth is DSD-render-blind, wrong gate for Apply Now):
 *  - DSD_TRANSPORT removed by Gate 2 — ViewModel branch dispatches rebuild
 *    instead.
 *  - STAGE_NOT_IN_CHAIN removed by Gate 2 follow-up (Regent field report
 *    2026-05-14): `crossfeedInChain` short-circuits to false under any
 *    DSD render via PlaybackViewModel.kt:1641, which under post-Gate-2
 *    policy silently greyed the Apply Now button as "Not active in
 *    current session." Mirrors CONVOLVER's pre-existing Gate II.7
 *    doctrine on the same axis.
 */
internal class CrossfeedApplyPolicyContractTest {
    @Test
    fun `Crossfeed enforced reasons set excludes DSD_TRANSPORT and STAGE_NOT_IN_CHAIN`() {
        val policy = DefaultStagePolicies[DspApplyStage.CROSSFEED]!!
        assertEquals(
            setOf(
                BlockedReason.NO_ACTIVE_SESSION,
                BlockedReason.BIT_PERFECT_MODE,
                BlockedReason.NON_RESERVOIR_TRANSPORT,
            ),
            policy.enforcedReasons,
        )
    }
}
