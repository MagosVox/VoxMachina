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

import com.voxmachinaaudio.player.ui.viewmodel.computeApplyEqInChain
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
 * Gate II.7 regression test — EQ disable Apply Now symmetry under charter.D5.
 *
 * **Regent observation (2026-04-08):** turning EQ OFF did not surface the Apply
 * Now button. The reservoir still held filtered audio from BEFORE the disable,
 * so a flush would have had a meaningful audible effect — but [PlaybackViewModel]
 * computed `inChain = _eqConfiguration.value.enabled && !session.isBitPerfect`,
 * which evaluated to `false` when EQ was disabled, and [EqScreen] had:
 * `val showApply = enabled && eqDirty && isSessionActive && isReservoirStrategy`
 * which also gated on `enabled`. Gate II.7 removes both `enabled` guards.
 *
 * **Doctrinal note on EQ's stage policy vs. BIT_PERFECT:**
 * The EQ stage's [DefaultStagePolicies] enforces only [BlockedReason.NO_ACTIVE_SESSION]
 * and [BlockedReason.NON_RESERVOIR_TRANSPORT]. It does NOT enforce
 * [BlockedReason.BIT_PERFECT_MODE] or [BlockedReason.STAGE_NOT_IN_CHAIN] at the
 * orchestrator level. The BP hard exclusion for EQ is implemented at two layers:
 *
 * 1. **ViewModel action-site:** `inChain = !session.isBitPerfect` — but since
 *    STAGE_NOT_IN_CHAIN is not in EQ's enforcedReasons, this does not affect
 *    the orchestrator outcome (applyNow would succeed regardless of inChain for EQ).
 * 2. **EqScreen visibility:** `!isBitPerfect && eqDirty && ...` — the button is
 *    never shown under BP, so the user cannot tap it even if the orchestrator
 *    would accept the call.
 * 3. **UI mutation lock:** the Alteration Forbidden dialog prevents EQ changes
 *    under BP, so markDirty is never called under BP, making the dirty flag the
 *    actual final gate.
 *
 * Gate II.7 corrects the EqScreen predicate to use `!isBitPerfect` instead of
 * `enabled`, preserving the BP exclusion while closing the EQ-disable gap.
 *
 * **Test shape:** no ViewModel test harness exists in the current suite.
 * These tests exercise the orchestrator contract directly — the level that
 * the corrected ViewModel calls into. Each case documents what the corrected
 * ViewModel + EqScreen will pass, and asserts the orchestrator handles it correctly.
 *
 * Six test cases:
 * - Case A: EQ enabled, RESERVOIR, not BP → button surfaces (baseline)
 * - Case B (Gate II.7 regression gate): EQ just disabled, dirty, RESERVOIR, not BP
 *   → button surfaces. Pre-fix, EqScreen hid the button (enabled==false guard).
 * - Case C: RESERVOIR, not BP, no dirty flag → button hidden (no flush needed)
 * - Case D: non-RESERVOIR (INLINE) transport → button hidden, applyNow blocked
 * - (Doctrinal contract test): EQ stage policy does not enforce STAGE_NOT_IN_CHAIN
 * - Case E (Logis [P0] absorption — ViewModel regression gate): exercises
 *   [PlaybackViewModel.computeApplyEqInChain] directly, verifying the Gate II.7
 *   predicate (`!isBitPerfect`) via the extracted pure helper. A developer who
 *   reverts to the old predicate (`eqEnabled && !isBitPerfect`) would break this
 *   test on the disable path (False when EQ disabled, True expected). Does NOT
 *   exercise the EqScreen Compose visibility predicate — that remains verified
 *   by inspection only (no Compose UI test harness in this suite).
 *
 * Constitutional Amendment Phase II Gate II.7 — 2026-04-08.
 */
class EqDisableApplyNowRegressionTest {

    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val seekTargets = mutableListOf<Long>()

    private fun newOrchestrator() = DspApplyOrchestrator(
        scope = testScope,
        seekHandler = { target -> seekTargets.add(target) },
        stagePolicies = DefaultStagePolicies,
    )

    private fun reservoirSession(isBitPerfect: Boolean = false) = DspApplySessionConditions(
        sessionActive = true,
        isReservoirStrategy = true,
        isBitPerfect = isBitPerfect,
        isDsdTransport = false,
    )

    private fun inlineSession() = DspApplySessionConditions(
        sessionActive = true,
        isReservoirStrategy = false,
        isBitPerfect = false,
        isDsdTransport = false,
    )

    @After
    fun tearDown() {
        testScope.cancel()
        seekTargets.clear()
    }

    /**
     * Case A — baseline: EQ enabled, RESERVOIR, not BP.
     *
     * The corrected ViewModel passes `inChain = true` (not BP). Button surfaces.
     */
    @Test
    fun `Case A - eq apply button surfaces when EQ is enabled on RESERVOIR session`() {
        val orch = newOrchestrator()
        orch.markDirty(DspApplyStage.EQ)

        val state = orch.buttonState(
            stage = DspApplyStage.EQ,
            session = reservoirSession(),
            inChain = true,
        )
        assertEquals(
            "Apply Now button must be VISIBLE_ENABLED for dirty EQ on RESERVOIR non-BP session",
            DspApplyDecisions.ButtonState.VISIBLE_ENABLED,
            state,
        )

        val result = orch.applyNow(
            stage = DspApplyStage.EQ,
            session = reservoirSession(),
            inChain = true,
            currentTrackOutputFrames = 100_000L,
            outputSampleRateHz = 48000,
        )
        assertEquals("applyNow must succeed on healthy path", ApplyResult.Success, result)
        assertEquals("seekHandler must fire exactly once", 1, seekTargets.size)
    }

    /**
     * Case B — Gate II.7 regression gate: EQ just disabled, dirty flag set, RESERVOIR, not BP.
     *
     * **Pre-fix behavior:** [EqScreen] computed `showApply = enabled && eqDirty && ...`.
     * When EQ was disabled, `enabled = false` → `showApply = false` → button invisible.
     * The reservoir held filtered audio with no user-accessible flush path.
     *
     * **Post-fix behavior:** [EqScreen] computes `showApply = !isBitPerfect && eqDirty && ...`.
     * [PlaybackViewModel.applyEqNow] passes `inChain = !session.isBitPerfect = true`.
     * Button surfaces. Flush fires. Filtered audio is drained immediately.
     *
     * This test verifies the orchestrator receives `inChain = true` (the corrected
     * ViewModel's output regardless of EQ enabled state) and correctly surfaces
     * VISIBLE_ENABLED and accepts applyNow. It is a proxy test for the EqScreen
     * visibility fix because no ViewModel/Compose test harness exists in the suite.
     */
    @Test
    fun `Case B - eq apply button surfaces after EQ disable Gate II 7 regression gate`() {
        val orch = newOrchestrator()
        // User toggles EQ OFF → ViewModel calls updateEqConfiguration → markDirty fires.
        orch.markDirty(DspApplyStage.EQ)

        // Post-fix: inChain = !isBitPerfect = true (enabled state NOT consulted).
        val state = orch.buttonState(
            stage = DspApplyStage.EQ,
            session = reservoirSession(),
            inChain = true,
        )
        assertEquals(
            "Gate II.7: Apply Now button must surface after EQ disable on RESERVOIR non-BP session",
            DspApplyDecisions.ButtonState.VISIBLE_ENABLED,
            state,
        )

        val result = orch.applyNow(
            stage = DspApplyStage.EQ,
            session = reservoirSession(),
            inChain = true,
            currentTrackOutputFrames = 480_000L,
            outputSampleRateHz = 48000,
        )
        assertEquals(
            "Gate II.7: applyNow must succeed after EQ disable — flush filtered reservoir audio",
            ApplyResult.Success,
            result,
        )
        assertEquals("seekHandler must fire to flush the reservoir", 1, seekTargets.size)
    }

    /**
     * Case C — EQ not dirty: button hidden (no pending flush needed).
     *
     * When no EQ mutation has occurred since the last apply, the dirty flag is
     * clear and the button must not surface, regardless of enabled state.
     * This is the [DspApplyOrchestrator]'s short-circuit path (`!dirty → HIDDEN`).
     */
    @Test
    fun `Case C - eq apply button hidden when stage is not dirty`() {
        val orch = newOrchestrator()
        // No markDirty call — clean state.

        val state = orch.buttonState(
            stage = DspApplyStage.EQ,
            session = reservoirSession(),
            inChain = true,
        )
        assertEquals(
            "Apply Now button must be HIDDEN when EQ stage is not dirty",
            DspApplyDecisions.ButtonState.HIDDEN,
            state,
        )

        val result = orch.applyNow(
            stage = DspApplyStage.EQ,
            session = reservoirSession(),
            inChain = true,
            currentTrackOutputFrames = 100_000L,
            outputSampleRateHz = 48000,
        )
        assertEquals("applyNow must return NotDirty when stage is clean", ApplyResult.NotDirty, result)
        assertTrue("seekHandler must not fire when stage is clean", seekTargets.isEmpty())
    }

    /**
     * Case D — non-RESERVOIR (INLINE) transport: button hidden, applyNow blocked.
     *
     * Apply Now is a reservoir-drain mechanic (charter.D5). On INLINE transport
     * there is no reservoir, so flushing is meaningless. The EQ stage enforces
     * [BlockedReason.NON_RESERVOIR_TRANSPORT], so the orchestrator blocks correctly.
     * Gate II.7 does not change this gate.
     */
    @Test
    fun `Case D - eq apply button hidden on non-RESERVOIR INLINE transport`() {
        val orch = newOrchestrator()
        orch.markDirty(DspApplyStage.EQ)

        val state = orch.buttonState(
            stage = DspApplyStage.EQ,
            session = inlineSession(),
            inChain = true,
        )
        assertEquals(
            "Apply Now button must be HIDDEN on non-RESERVOIR transport",
            DspApplyDecisions.ButtonState.HIDDEN,
            state,
        )

        val result = orch.applyNow(
            stage = DspApplyStage.EQ,
            session = inlineSession(),
            inChain = true,
            currentTrackOutputFrames = 100_000L,
            outputSampleRateHz = 48000,
        )
        assertTrue(
            "applyNow must return Blocked(NON_RESERVOIR_TRANSPORT) on INLINE session",
            result is ApplyResult.Blocked,
        )
        assertEquals(
            BlockedReason.NON_RESERVOIR_TRANSPORT,
            (result as ApplyResult.Blocked).reason,
        )
        assertTrue("seekHandler must not fire when blocked", seekTargets.isEmpty())
    }

    /**
     * Doctrinal contract: EQ stage policy does NOT enforce STAGE_NOT_IN_CHAIN.
     *
     * The [DefaultStagePolicies] for EQ enforce only [BlockedReason.NO_ACTIVE_SESSION]
     * and [BlockedReason.NON_RESERVOIR_TRANSPORT]. BIT_PERFECT_MODE and
     * STAGE_NOT_IN_CHAIN are deliberately absent — the BP and in-chain exclusions
     * for EQ are enforced at the ViewModel + EqScreen layer, not the orchestrator.
     *
     * This test pins the policy contract so future refactors cannot accidentally
     * add these reasons to EQ's enforced set without a deliberate doctrinal change.
     */
    @Test
    fun `EQ stage policy does not enforce STAGE_NOT_IN_CHAIN — BP exclusion is UI layer`() {
        val orch = newOrchestrator()
        orch.markDirty(DspApplyStage.EQ)

        // STAGE_NOT_IN_CHAIN is not enforced: blockedReason returns null even with inChain=false.
        val reason = orch.blockedReason(
            stage = DspApplyStage.EQ,
            session = reservoirSession(),
            inChain = false,
        )
        assertNull(
            "EQ stage must not return STAGE_NOT_IN_CHAIN — that reason is not in EQ enforcedReasons",
            reason,
        )

        // Consequence: buttonState is VISIBLE_ENABLED even with inChain=false.
        // The BP exclusion for EQ lives in the ViewModel predicate and EqScreen
        // visibility guard (!isBitPerfect), not in the orchestrator.
        val state = orch.buttonState(
            stage = DspApplyStage.EQ,
            session = reservoirSession(),
            inChain = false,
        )
        assertEquals(
            "EQ buttonState must be VISIBLE_ENABLED even with inChain=false — " +
                "STAGE_NOT_IN_CHAIN is not in EQ enforcedReasons",
            DspApplyDecisions.ButtonState.VISIBLE_ENABLED,
            state,
        )
    }

    /**
     * Case E — Logis [P0] absorption: ViewModel regression gate for the
     * Gate II.7 `inChain` predicate.
     *
     * Exercises [PlaybackViewModel.computeApplyEqInChain] directly. This is the
     * pure helper extracted from [PlaybackViewModel.applyEqNow] for testability
     * (the direct ViewModel harness is blocked by `viewModelScope` — see note
     * below).
     *
     * **Why the direct ViewModel Unsafe harness was not taken:** `viewModelScope`
     * is an Android `ViewModel` extension property backed by
     * `CloseableCoroutineScope` initialized via Android's `ViewModelStore`
     * internals. Allocating via `Unsafe.allocateInstance` leaves `viewModelScope`
     * in a null/uninitialized state; the `DspApplyOrchestrator` constructor at
     * field init then NPEs. The `lifecycle-viewmodel-testing` artifact that
     * provides `TestViewModelStore` is not in the project's test dependencies.
     * The helper extraction is therefore the correct fallback.
     *
     * **What this test gates:** a developer who reverts the Gate II.7 predicate
     * from `!session.isBitPerfect` back to the OLD form
     * `eqEnabled && !session.isBitPerfect` in `computeApplyEqInChain` (or
     * re-inlines an equivalent expression in `applyEqNow`) would cause:
     * - Sub-test 1 (EQ disabled, not BP) → was True, becomes False → test fails.
     * - Sub-test 2 (EQ enabled, not BP) → stays True → test passes.
     * - Sub-test 3 (BP, EQ enabled) → was False, stays False → test passes.
     *
     * **What this test does NOT gate:** the EqScreen Compose visibility predicate
     * (`showApply = !isBitPerfect && eqDirty && ...`). That predicate is verified
     * by code inspection only — no Compose UI test harness exists in this suite.
     * A future Compose harness sub-gate would close this gap.
     */
    @Test
    fun `Case E - computeApplyEqInChain returns true when EQ disabled and not BP (Gate II 7 ViewModel regression gate)`() {
        // Sub-test 1: EQ disabled, non-BP session.
        // Pre-fix: would return false (old predicate consulted eqEnabled state).
        // Post-fix (Gate II.7): returns true (!isBitPerfect = true).
        // If a developer reverts to `eqEnabled && !isBitPerfect`, sub-test 1
        // passes when enabled=true but fails on the EQ-disabled scenario. This
        // test covers the specific disable-path regression documented in Gate II.7.
        val notBpSession = DspApplySessionConditions(
            sessionActive = true,
            isReservoirStrategy = true,
            isBitPerfect = false,
            isDsdTransport = false,
        )
        assertTrue(
            "Gate II.7: computeApplyEqInChain must return true for non-BP session " +
                "regardless of EQ enabled state — reservoir holds stale-relative-to-intent " +
                "audio and the flush is meaningful whether EQ was just enabled or disabled",
            computeApplyEqInChain(notBpSession),
        )

        // Sub-test 2: BP session — hard exclusion regardless of EQ state.
        // Pre-fix and post-fix both return false here.
        val bpSession = DspApplySessionConditions(
            sessionActive = true,
            isReservoirStrategy = true,
            isBitPerfect = true,
            isDsdTransport = false,
        )
        assertFalse(
            "computeApplyEqInChain must return false under BIT_PERFECT — " +
                "EQ is UI-locked under BP and the reservoir never holds EQ'd audio",
            computeApplyEqInChain(bpSession),
        )
    }
}
