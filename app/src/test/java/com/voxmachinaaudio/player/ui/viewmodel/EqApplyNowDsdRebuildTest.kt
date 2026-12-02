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

import com.voxmachinaaudio.player.engine.dsp.DspApplySessionConditions
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Rite of the Faithful Apply — Gate 1 + Gate 2 (EQ amendment) path-level proof.
 *
 * Exercises the pure routing helper [chooseApplyEqRoute] across the matrix the
 * campaign's invariants pin. Why the helper and not a direct ViewModel harness:
 * `viewModelScope` is an Android `ViewModel` extension property; allocating
 * via `Unsafe.allocateInstance` leaves it uninitialized and the
 * `DspApplyOrchestrator` field init then NPEs. The helper extraction follows
 * the precedent set by `EqDisableApplyNowRegressionTest` Case E.
 *
 * **What the matrix covers:**
 *
 * - **Dirty-state seam (Gate 1 post-commit P1).** EqScreen's shared bottom button
 *   fires both `onApplyEq` and `onApplyAuditoryComp`; the `eqDirty=false` cells
 *   pin `NOT_DIRTY_NOOP` as the regression gate against spurious cold rebuilds
 *   for an EQ that has nothing to apply.
 *
 * - **Live-config wantsContamination axis (Gate 2 rev2 absorption).**
 *   Toggle-back-off (`master ON → markDirty → master OFF → markDirty`) leaves
 *   `eqDirty=true && eqMasterEnabled=false`. The `NO_CONTAMINATION_NOOP` cells
 *   pin the rev2 closure — rebuild MUST NOT fire because the rebuild's
 *   downstream re-evaluation in SessionCreationDispatcher would observe
 *   `enabled=false` and produce no regime change; the ~500 ms rewind would
 *   pay no audible dividend.
 *
 * - **Transport symmetry under "mere instantiation = DSP".** With `eqDirty &&
 *   eqMasterEnabled` under DSD non-BP, the route is `DSD_REGIME_REBUILD`
 *   regardless of band content — `DspApplySessionConditions` carries no
 *   DoP/Native or band-state axis.
 *
 * - **BP defense-in-depth (I12).** BP-DSD routes to `ORCHESTRATOR_APPLY` even
 *   under `eqDirty=true && eqMasterEnabled=true`, where the orchestrator
 *   returns `Blocked(NON_RESERVOIR_TRANSPORT)` per existing policy.
 */
@RunWith(Parameterized::class)
internal class EqApplyNowDsdRebuildTest(
    private val caseName: String,
    private val session: DspApplySessionConditions,
    private val eqDirty: Boolean,
    private val eqMasterEnabled: Boolean,
    private val expected: ApplyEqRoute,
) {

    @Test
    fun `route matches expected for case`() {
        assertEquals(
            "Case '$caseName' must route to $expected",
            expected,
            chooseApplyEqRoute(session, eqDirty, eqMasterEnabled),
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
            // ───── Positive: DSD non-BP + dirty + masterEnabled → REGIME_REBUILD. ─────
            // Two cells pin transport symmetry (DoP vs Native).
            arrayOf(
                "DSD Native + dirty + masterEnabled → REGIME_REBUILD",
                session(isDsdTransport = true, isBitPerfect = false),
                true, true,
                ApplyEqRoute.DSD_REGIME_REBUILD,
            ),
            arrayOf(
                "DoP transport + dirty + masterEnabled → REGIME_REBUILD",
                session(isDsdTransport = true, isBitPerfect = false),
                true, true,
                ApplyEqRoute.DSD_REGIME_REBUILD,
            ),

            // ───── Gate 2 toggle-back-off: dirty + DSD non-BP + !masterEnabled. ─────
            // The rev2 P1 closure: without this gate, rebuild fires for nothing
            // (~500 ms rewind, no regime change because downstream re-eval sees
            // `enabled=false`). markClean + return is the doctrinally-clean path.
            arrayOf(
                "DSD Native + dirty + !masterEnabled (toggle-back-off) → NO_CONTAMINATION_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                true, false,
                ApplyEqRoute.NO_CONTAMINATION_NOOP,
            ),
            arrayOf(
                "DoP + dirty + !masterEnabled (toggle-back-off) → NO_CONTAMINATION_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                true, false,
                ApplyEqRoute.NO_CONTAMINATION_NOOP,
            ),

            // ───── BP defense-in-depth (I12). ─────
            // BP-DSD with masterEnabled is structurally unreachable in practice
            // (master toggle UI-locked under BP), but the route must fall through
            // to orchestrator, which returns Blocked(NON_RESERVOIR_TRANSPORT).
            arrayOf(
                "BP-DSD + dirty + masterEnabled (defense-in-depth I12) → ORCHESTRATOR_APPLY",
                session(isDsdTransport = true, isBitPerfect = true),
                true, true,
                ApplyEqRoute.ORCHESTRATOR_APPLY,
            ),
            arrayOf(
                "BP-DSD + dirty + !masterEnabled → ORCHESTRATOR_APPLY",
                session(isDsdTransport = true, isBitPerfect = true),
                true, false,
                ApplyEqRoute.ORCHESTRATOR_APPLY,
            ),

            // ───── Non-DSD reservoir + dirty: pre-existing orchestrator path. ─────
            arrayOf(
                "Non-DSD reservoir + dirty + masterEnabled → ORCHESTRATOR_APPLY",
                session(isDsdTransport = false, isBitPerfect = false),
                true, true,
                ApplyEqRoute.ORCHESTRATOR_APPLY,
            ),
            arrayOf(
                "Non-DSD reservoir + dirty + !masterEnabled → ORCHESTRATOR_APPLY",
                session(isDsdTransport = false, isBitPerfect = false),
                true, false,
                ApplyEqRoute.ORCHESTRATOR_APPLY,
            ),

            // ───── Not-dirty cells — regression gate for shared-button seam. ─────
            // master-state irrelevant when !dirty; verify the short-circuit
            // happens before the contamination check.
            arrayOf(
                "DSD non-BP + NOT dirty + masterEnabled → NOT_DIRTY_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                false, true,
                ApplyEqRoute.NOT_DIRTY_NOOP,
            ),
            arrayOf(
                "DSD non-BP + NOT dirty + !masterEnabled → NOT_DIRTY_NOOP",
                session(isDsdTransport = true, isBitPerfect = false),
                false, false,
                ApplyEqRoute.NOT_DIRTY_NOOP,
            ),
            arrayOf(
                "BP-DSD + NOT dirty → NOT_DIRTY_NOOP",
                session(isDsdTransport = true, isBitPerfect = true),
                false, false,
                ApplyEqRoute.NOT_DIRTY_NOOP,
            ),
            arrayOf(
                "Non-DSD reservoir + NOT dirty → NOT_DIRTY_NOOP",
                session(isDsdTransport = false, isBitPerfect = false),
                false, false,
                ApplyEqRoute.NOT_DIRTY_NOOP,
            ),
        )
    }
}
