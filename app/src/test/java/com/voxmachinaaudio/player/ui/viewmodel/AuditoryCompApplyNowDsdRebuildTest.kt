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
 * Rite of the Faithful Apply — Gate 2 path-level proof for the Auditory
 * Compensation stage.
 *
 * Exercises [chooseApplyAuditoryCompRoute]. Single-input contamination
 * predicate (`wantsContamination = masterEnabled`). AUDITORY_COMP's policy
 * already excludes `DSD_TRANSPORT` (it was the "lurker" that orchestrator
 * silently passed-through under DSD — see campaign §"Problem statement
 * per-stage"). No policy change for this stage; the ViewModel-branch
 * adoption closes the lurker defect by replacing the silent pass-through
 * with explicit rebuild dispatch.
 */
@RunWith(Parameterized::class)
internal class AuditoryCompApplyNowDsdRebuildTest(
    private val caseName: String,
    private val session: DspApplySessionConditions,
    private val dirty: Boolean,
    private val masterEnabled: Boolean,
    private val expected: ApplyAuditoryCompRoute,
) {

    @Test
    fun `route matches expected for case`() {
        assertEquals(
            "Case '$caseName' must route to $expected",
            expected,
            chooseApplyAuditoryCompRoute(session, dirty, masterEnabled),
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
                ApplyAuditoryCompRoute.DSD_REGIME_REBUILD,
            ),
            arrayOf(
                "DSD non-BP + dirty + !masterEnabled (toggle-back-off) → NO_CONTAMINATION_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                true, false,
                ApplyAuditoryCompRoute.NO_CONTAMINATION_NOOP,
            ),
            arrayOf(
                "BP-DSD + dirty + masterEnabled (defense-in-depth I12) → ORCHESTRATOR_APPLY",
                session(isDsdTransport = true, isBitPerfect = true),
                true, true,
                ApplyAuditoryCompRoute.ORCHESTRATOR_APPLY,
            ),
            arrayOf(
                "Non-DSD reservoir + dirty + masterEnabled → ORCHESTRATOR_APPLY",
                session(isDsdTransport = false, isBitPerfect = false),
                true, true,
                ApplyAuditoryCompRoute.ORCHESTRATOR_APPLY,
            ),
            arrayOf(
                "DSD non-BP + NOT dirty (shared-button seam G2.I15) → NOT_DIRTY_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                false, true,
                ApplyAuditoryCompRoute.NOT_DIRTY_NOOP,
            ),
            arrayOf(
                "Non-DSD + NOT dirty → NOT_DIRTY_NOOP",
                session(isDsdTransport = false, isBitPerfect = false),
                false, false,
                ApplyAuditoryCompRoute.NOT_DIRTY_NOOP,
            ),
        )
    }
}

/**
 * Policy-contract pin for the AUDITORY_COMP stage — unchanged by Gate 2 (the
 * enforced-reasons set already excluded DSD_TRANSPORT before Gate 2; the
 * lurker defect was that orchestrator silently pass-through fired anyway).
 * Pin the set explicitly as a regression gate.
 */
internal class AuditoryCompApplyPolicyContractTest {
    @Test
    fun `AuditoryComp enforced reasons set is minimal (pre-existing, pinned post-Gate-2)`() {
        val policy = DefaultStagePolicies[DspApplyStage.AUDITORY_COMP]!!
        assertEquals(
            setOf(
                BlockedReason.NO_ACTIVE_SESSION,
                BlockedReason.NON_RESERVOIR_TRANSPORT,
            ),
            policy.enforcedReasons,
        )
    }
}
