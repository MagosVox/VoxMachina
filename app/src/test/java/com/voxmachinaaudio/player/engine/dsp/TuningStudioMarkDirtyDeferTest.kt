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

import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Tuning Studio Gate G1 — proof artifact for the §4.3 markDirty-defer fork
 * against the REAL [DspApplyOrchestrator] (not a mock): a paint stroke's
 * mid-stroke frames must NOT assert `markDirty(EQ)`, and the stroke-end/
 * cancel commit MUST assert it exactly once.
 *
 * `PlaybackViewModel.updateEqConfiguration(config, immediate, deferMarkDirty)`
 * is a thin, ViewModel-scoped wrapper whose ENTIRE dirty-state-affecting
 * contribution is the one-line `if (!deferMarkDirty) dspApplyOrchestrator.markDirty(EQ)`
 * gate — see that function's KDoc (`PlaybackViewModel.kt`). Unit-testing the
 * ViewModel class itself would require constructing its full dependency
 * graph (engine, session, DataStore, orchestrator, ...); this test instead
 * proves the CONTRACT the wrapper delegates to, directly against the same
 * [DspApplyOrchestrator] class [DspApplyOrchestratorTest] already exercises
 * — the identical test-scope-construction idiom (`Dispatchers.Unconfined`,
 * no mocking framework) is reused verbatim from that file's KDoc rationale.
 *
 * This class proves the ORCHESTRATOR half of the contract. The ViewModel-level
 * wiring (`if (!deferMarkDirty) markDirty(...)`) is proven directly against the
 * real [PlaybackViewModel] by the sibling class
 * [PlaybackViewModelUpdateEqConfigurationDeferMarkDirtyTest] appended below
 * (G1 fix-pass, Logis P0) — the earlier inspection-only gap is now closed.
 */
class TuningStudioMarkDirtyDeferTest {

    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun newOrchestrator() = DspApplyOrchestrator(
        scope = testScope,
        seekHandler = { },
        stagePolicies = DefaultStagePolicies,
    )

    @After
    fun tearDown() {
        testScope.cancel()
    }

    /** Mirrors `updateEqConfiguration`'s one-line gate exactly. */
    private fun pushEqConfig(orch: DspApplyOrchestrator, deferMarkDirty: Boolean) {
        if (!deferMarkDirty) {
            orch.markDirty(DspApplyStage.EQ)
        }
    }

    @Test
    fun `mid-stroke pushes with deferMarkDirty=true never mark EQ dirty`() {
        val orch = newOrchestrator()
        assertFalse(orch.isDirty(DspApplyStage.EQ))

        // Simulate a multi-frame paint stroke — many pushes, all deferred.
        repeat(20) { pushEqConfig(orch, deferMarkDirty = true) }

        assertFalse(
            "A deferred stroke must not mark EQ dirty on any mid-stroke frame",
            orch.isDirty(DspApplyStage.EQ),
        )
    }

    @Test
    fun `stroke-end commit with deferMarkDirty=false marks EQ dirty exactly once`() {
        val orch = newOrchestrator()
        repeat(20) { pushEqConfig(orch, deferMarkDirty = true) }
        assertFalse(orch.isDirty(DspApplyStage.EQ))

        // Pointer-up: the final commit push asserts markDirty.
        pushEqConfig(orch, deferMarkDirty = false)

        assertTrue(
            "The stroke-end commit must assert markDirty(EQ)",
            orch.isDirty(DspApplyStage.EQ),
        )
    }

    @Test
    fun `deferred stroke over an ALREADY-dirty stage leaves it dirty (defer does not clear)`() {
        val orch = newOrchestrator()
        orch.markDirty(DspApplyStage.EQ) // e.g. a prior slider edit, pre-paint
        assertTrue(orch.isDirty(DspApplyStage.EQ))

        repeat(5) { pushEqConfig(orch, deferMarkDirty = true) }

        // deferMarkDirty=true means "skip the markDirty CALL," not "force clean" —
        // a stage that was already dirty stays dirty throughout the deferred stroke.
        assertTrue(orch.isDirty(DspApplyStage.EQ))
    }

    @Test
    fun `non-deferred (structural-mutation-style) pushes mark dirty on every call, pre-G1 behavior preserved`() {
        val orch = newOrchestrator()
        orch.markClean(DspApplyStage.EQ)
        assertFalse(orch.isDirty(DspApplyStage.EQ))

        pushEqConfig(orch, deferMarkDirty = false)
        assertTrue(orch.isDirty(DspApplyStage.EQ))

        orch.markClean(DspApplyStage.EQ)
        pushEqConfig(orch, deferMarkDirty = false)
        assertTrue(orch.isDirty(DspApplyStage.EQ))
    }
}

/**
 * Fix-pass (Logis P0) — closes the gap this file's own KDoc surfaced
 * explicitly: [TuningStudioMarkDirtyDeferTest] above proves the
 * ORCHESTRATOR half of the §4.3 markDirty-defer contract against a
 * hand-mirrored [pushEqConfig] one-liner, NOT the real
 * [PlaybackViewModel.updateEqConfiguration] wrapper. This suite instantiates
 * the REAL, no-arg [PlaybackViewModel] — the same bare-VM idiom
 * [PlaybackViewModelAssaySlotLeakTest] already uses (that file's own KDoc:
 * "no background Thread needed... this is the actual code path... runs, not
 * a shape-alike duplicate") — and calls the production
 * `updateEqConfiguration` directly, asserting against the PUBLIC
 * [PlaybackViewModel.eqDirty] StateFlow rather than an orchestrator instance
 * this test constructs itself.
 *
 * A bare `PlaybackViewModel()` has `engine`, `eqConfigStore`, and the
 * heretical-notify path all null/no-op-safe (`updateEqConfiguration`'s own
 * body: `engine?.updateEqConfiguration(...)`, `notifyHereticalDspConfigChanged()`
 * degrades to a no-op with no session, `eqConfigStore?.save(config)`) — the
 * ONLY non-null collaborator the function touches is `dspApplyOrchestrator`,
 * which the ViewModel constructs eagerly as a property initializer
 * (`PlaybackViewModel.kt:914`), so it is never null on a bare VM. `viewModelScope.launch`
 * requires `Dispatchers.Main` to be set — mirrors
 * [PlaybackViewModelAssaySlotLeakTest]'s `Dispatchers.setMain(UnconfinedTestDispatcher())`
 * `@Before`/`@After` idiom verbatim.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelUpdateEqConfigurationDeferMarkDirtyTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun flatConfig(preampDb: Float) = EqConfiguration(
        mode = EqMode.GRAPHIC,
        bands = emptyList(),
        enabled = true,
        preampDb = preampDb,
    )

    @Test
    fun `updateEqConfiguration with deferMarkDirty=true does not mark eqDirty, deferMarkDirty=false then does`() {
        val vm = PlaybackViewModel()
        assertFalse("precondition: a fresh VM's EQ stage starts clean", vm.eqDirty.value)

        // Mid-stroke pushes — deferred, must NOT flip eqDirty.
        repeat(5) {
            vm.updateEqConfiguration(flatConfig(preampDb = it.toFloat()), immediate = false, deferMarkDirty = true)
        }
        assertFalse(
            "deferMarkDirty=true must not assert eqDirty on the REAL production wrapper, " +
                "not just the hand-mirrored orchestrator half proven above",
            vm.eqDirty.value,
        )

        // Stroke-end commit — asserts markDirty exactly as emitConfigImmediate() does.
        vm.updateEqConfiguration(flatConfig(preampDb = 5f), immediate = true, deferMarkDirty = false)
        assertTrue(
            "the asserting (deferMarkDirty=false) call must flip eqDirty true on the real VM",
            vm.eqDirty.value,
        )
    }

    @Test
    fun `updateEqConfiguration default two-arg call (inline editor contract) still marks eqDirty`() {
        val vm = PlaybackViewModel()
        assertFalse(vm.eqDirty.value)

        // The pre-G1 two-arg call site (EqScreen's emitConfig/emitConfigImmediate,
        // TuningStudioShell's structural mutations) must be unaffected: deferMarkDirty
        // defaults to false, so a bare (config, immediate) call still marks dirty.
        vm.updateEqConfiguration(flatConfig(preampDb = 1f), immediate = true)

        assertTrue(
            "the default (no deferMarkDirty arg) call path must preserve pre-G1 markDirty behavior",
            vm.eqDirty.value,
        )
    }
}
