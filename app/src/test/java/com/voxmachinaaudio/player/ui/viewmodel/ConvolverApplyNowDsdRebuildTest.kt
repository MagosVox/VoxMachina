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
 * Rite of the Faithful Apply — Gate 2 path-level proof for the Convolver stage.
 *
 * Exercises the pure routing helper [chooseApplyConvolverRoute] across the
 * matrix the campaign's Gate 2 invariants pin. Mirrors
 * [EqApplyNowDsdRebuildTest] Case E precedent (pure helper test rather than
 * direct ViewModel construction — `viewModelScope` initialization blocks JVM
 * construction via `Unsafe.allocateInstance`).
 *
 * **What the matrix covers:**
 *
 * - **Live-config wantsContamination axis (G2.I14).** Convolver's predicate
 *   is two-input — `wantsContamination = masterEnabled && irLoaded`. The
 *   rev3 collapse folds master-off and IR-not-loaded into the shared
 *   [ApplyConvolverRoute.NO_CONTAMINATION_NOOP] arm. Three cells exercise
 *   the union: (true, false), (false, true), (false, false). The (true,
 *   true) cell is the positive REGIME_REBUILD path.
 *
 * - **Dirty-state seam.** `!dirty` cells short-circuit before contamination
 *   check.
 *
 * - **BP defense-in-depth (I12).** BP-DSD falls through to ORCHESTRATOR_APPLY.
 *
 * - **Policy-contract pin** (separate non-parameterized test). Mirrors
 *   [com.voxmachinaaudio.player.engine.dsp.DspApplyDecisionsTest]'s
 *   "Resampler enforced reasons set is the full inventory" — pins the
 *   post-Gate-2 CONVOLVER `enforcedReasons` set so any future re-introduction
 *   of `DSD_TRANSPORT` is caught as a regression.
 */
@RunWith(Parameterized::class)
internal class ConvolverApplyNowDsdRebuildTest(
    private val caseName: String,
    private val session: DspApplySessionConditions,
    private val dirty: Boolean,
    private val masterEnabled: Boolean,
    private val irLoaded: Boolean,
    private val expected: ApplyConvolverRoute,
) {

    @Test
    fun `route matches expected for case`() {
        assertEquals(
            "Case '$caseName' must route to $expected",
            expected,
            chooseApplyConvolverRoute(session, dirty, masterEnabled, irLoaded),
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
            // ───── Positive: DSD non-BP + dirty + masterEnabled + irLoaded. ─────
            arrayOf(
                "DSD non-BP + dirty + masterEnabled + irLoaded → REGIME_REBUILD",
                session(isDsdTransport = true, isBitPerfect = false),
                true, true, true,
                ApplyConvolverRoute.DSD_REGIME_REBUILD,
            ),

            // ───── Union predicate collapse: wantsContamination=false →
            //       NO_CONTAMINATION_NOOP regardless of which prerequisite failed. ─────
            arrayOf(
                "DSD non-BP + dirty + masterEnabled + !irLoaded → NO_CONTAMINATION_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                true, true, false,
                ApplyConvolverRoute.NO_CONTAMINATION_NOOP,
            ),
            arrayOf(
                "DSD non-BP + dirty + !masterEnabled + irLoaded (toggle-back-off) → NO_CONTAMINATION_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                true, false, true,
                ApplyConvolverRoute.NO_CONTAMINATION_NOOP,
            ),
            arrayOf(
                "DSD non-BP + dirty + !masterEnabled + !irLoaded → NO_CONTAMINATION_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                true, false, false,
                ApplyConvolverRoute.NO_CONTAMINATION_NOOP,
            ),

            // ───── BP defense-in-depth (I12). ─────
            arrayOf(
                "BP-DSD + dirty + masterEnabled + irLoaded → ORCHESTRATOR_APPLY",
                session(isDsdTransport = true, isBitPerfect = true),
                true, true, true,
                ApplyConvolverRoute.ORCHESTRATOR_APPLY,
            ),

            // ───── Non-DSD reservoir → pre-existing orchestrator path. ─────
            arrayOf(
                "Non-DSD reservoir + dirty + masterEnabled + irLoaded → ORCHESTRATOR_APPLY",
                session(isDsdTransport = false, isBitPerfect = false),
                true, true, true,
                ApplyConvolverRoute.ORCHESTRATOR_APPLY,
            ),
            arrayOf(
                "Non-DSD reservoir + dirty + !masterEnabled + irLoaded → ORCHESTRATOR_APPLY",
                session(isDsdTransport = false, isBitPerfect = false),
                true, false, true,
                ApplyConvolverRoute.ORCHESTRATOR_APPLY,
            ),

            // ───── Not-dirty cells — short-circuit ahead of contamination check. ─────
            arrayOf(
                "DSD non-BP + NOT dirty (any master/IR) → NOT_DIRTY_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                false, true, true,
                ApplyConvolverRoute.NOT_DIRTY_NOOP,
            ),
            arrayOf(
                "Non-DSD + NOT dirty → NOT_DIRTY_NOOP",
                session(isDsdTransport = false, isBitPerfect = false),
                false, false, false,
                ApplyConvolverRoute.NOT_DIRTY_NOOP,
            ),
        )
    }
}

/**
 * Policy-contract pin for the Convolver stage post-Gate-2.
 *
 * Mirrors [com.voxmachinaaudio.player.engine.dsp.DspApplyDecisionsTest]'s
 * `Resampler enforced reasons set is the full inventory` regression gate. Any
 * future re-introduction of [BlockedReason.DSD_TRANSPORT] to the
 * CONVOLVER policy is caught here — the post-Gate-2 set explicitly excludes
 * `DSD_TRANSPORT` (and `STAGE_NOT_IN_CHAIN`, per pre-Gate-2 doctrine).
 */
internal class ConvolverApplyPolicyContractTest {
    @Test
    fun `Convolver enforced reasons set excludes DSD_TRANSPORT post-Gate-2`() {
        val policy = DefaultStagePolicies[DspApplyStage.CONVOLVER]!!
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
