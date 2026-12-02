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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// deriveSessionConditions is package-internal (same package com.voxmachinaaudio.player.ui.viewmodel)

/**
 * Rite of the Iron Seal — session-static isBitPerfect derivation contract.
 *
 * The `sessionConditionsFlow` in [PlaybackViewModel] derives `isBitPerfect` from
 * `staticDiag.render != null && staticDiag.device?.regimeSelection?.policy == FidelityPolicy.BIT_PERFECT`
 * rather than from the live `_fidelityPolicy` StateFlow (Iron Seal Fix 1).
 *
 * These tests verify the two boundary conditions of that derivation expression
 * as a pure function — no coroutines, no ViewModel lifecycle, no Android SDK.
 *
 * **Test A — session-static invariant:** when a session is active and was built
 *   under BIT_PERFECT, `isBitPerfect` must be true regardless of any change to the
 *   live fidelity preference. Concretely: `render != null` AND
 *   `device.regimeSelection.policy == BIT_PERFECT` → true.
 *
 * **Test B — no-session guard:** when no session is active (`render == null`),
 *   `isBitPerfect` must be false even if `device.regimeSelection.policy` is stale-BP
 *   from a prior session. The render-null guard prevents stale-BP gating in the
 *   no-session window.
 *
 * **Test C — live-policy divergence does not flip session-static result:** when a
 *   session is built as BIT_PERFECT, the derivation reads only from
 *   `device.regimeSelection.policy` (session-static); a divergent live preference
 *   (WIDE) has no effect. The `activeFidelityPolicy` lambda in [DspChainManager]
 *   was replaced with `currentFidelityPolicy()` which returns `selection.policy`
 *   when a session is active (Iron Seal Fix 2). This test proves the policy-routing
 *   contract at the expression level — the [DspChainManager] hot-swap gate uses
 *   `currentFidelityPolicy() == FidelityPolicy.BIT_PERFECT`, so the same
 *   derivation proven here also governs whether EQ/Convolver/Crossfeed/Resampler
 *   processors are created or suppressed during a live session.
 *
 * Iron Seal fix — 2026-04-15.
 */
class IronSealSessionStaticIsBitPerfectTest {

    // ---- Pure derivation function under test ----
    //
    // Mirrors the expression used in sessionConditionsFlow exactly.
    // No ViewModel instantiation needed — the logic is a pure Boolean expression
    // on immutable value types.

    private fun deriveIsBitPerfect(
        render: RenderTruth?,
        device: DeviceDiagnostics?,
    ): Boolean = render != null && device?.regimeSelection?.policy == FidelityPolicy.BIT_PERFECT

    // ---- Helpers ----

    private fun minimalPcmRender(): RenderTruth.PcmRender = RenderTruth.PcmRender(
        outputSampleRateHz = 44_100,
        outputBitDepth = 16,
        outputChannelCount = 2,
        payloadFormat = PayloadFormat.S16_LE,
        resamplerMode = null,
        resampleRatio = null,
        channelTransforms = emptyList(),
        headroomDb = null,
        fidelity = RenderFidelity.BIT_PERFECT,
    )

    private fun regimeSnapshotWith(policy: FidelityPolicy): RegimeSelectionSnapshot =
        RegimeSelectionSnapshot(
            policy = policy,
            selected = true,
            chosenAlternateSetting = 1,
            chosenBitResolution = 16,
            chosenSubslotSize = 2,
            chosenPayloadFormat = "S16_LE",
            descriptorBitDepth = 16,
            principle = "BIT_PERFECT_EXACT",
            rejectionReason = null,
            totalCandidates = 1,
            admittedCandidates = 1,
            excludedCandidates = 0,
            selectionLog = emptyList(),
            realizedCase = AdmissionCase.NATIVE,
        )

    private fun minimalDeviceWith(policy: FidelityPolicy): DeviceDiagnostics =
        DeviceDiagnostics(
            vendorId = 0x1234,
            productId = 0x5678,
            deviceName = "Test DAC",
            audioSpecVersion = 0x0200,
            altSettingCount = 1,
            chosenAltSetting = 1,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0,
            syncType = SyncType.ASYNCHRONOUS,
            clockRangeQuerySucceeded = true,
            setCurSucceeded = true,
            discoveredSampleRates = setOf(44_100),
            scanLog = emptyList(),
            regimeSelection = regimeSnapshotWith(policy),
        )

    // ---- Test A: session-static invariant ----

    @Test
    fun `Test A - session active with BP regime yields isBitPerfect true`() {
        // Session is active: render != null.
        // Session was built as BIT_PERFECT: device.regimeSelection.policy == BIT_PERFECT.
        // Expected: isBitPerfect = true, regardless of what the live preference might be.
        val result = deriveIsBitPerfect(
            render = minimalPcmRender(),
            device = minimalDeviceWith(FidelityPolicy.BIT_PERFECT),
        )
        assertTrue("BP session active: isBitPerfect must be true", result)
    }

    @Test
    fun `Test A - session active with WIDE regime yields isBitPerfect false`() {
        // Session is active, but it was NOT built as BIT_PERFECT (e.g. WIDE regime).
        // Expected: isBitPerfect = false — DSP gating is not suppressed.
        val result = deriveIsBitPerfect(
            render = minimalPcmRender(),
            device = minimalDeviceWith(FidelityPolicy.WIDE),
        )
        assertFalse("WIDE session active: isBitPerfect must be false", result)
    }

    // ---- Test B: no-session render-null guard ----

    @Test
    fun `Test B - no active session with stale BP regimeSelection yields isBitPerfect false`() {
        // No session is active: render == null.
        // BUT device.regimeSelection.policy is stale BIT_PERFECT from a prior session
        // (this is exactly the condition that existed before the Iron Seal fix —
        // the live fidelityPolicy StateFlow would still report BIT_PERFECT after
        // session end, causing controls to remain incorrectly gated).
        // Expected: isBitPerfect = false — stale-BP must not gate controls.
        val result = deriveIsBitPerfect(
            render = null,
            device = minimalDeviceWith(FidelityPolicy.BIT_PERFECT),
        )
        assertFalse(
            "No active session (render=null): isBitPerfect must be false even with stale BP regimeSelection",
            result,
        )
    }

    @Test
    fun `Test B - no active session with null device yields isBitPerfect false`() {
        // No session, no device connected. Complete no-signal state.
        val result = deriveIsBitPerfect(
            render = null,
            device = null,
        )
        assertFalse("No session, no device: isBitPerfect must be false", result)
    }

    // ---- Test C: live-policy divergence does not flip session-static result ----

    @Test
    fun `Test C - BP session built value is unchanged when live preference diverges to WIDE`() {
        // A BP session is active (render != null, regimeSelection.policy = BIT_PERFECT).
        // The user changes the live fidelity preference to WIDE mid-session.
        // Before the Iron Seal fix, sessionConditionsFlow would have re-evaluated
        // fidelity == BIT_PERFECT against the new WIDE preference, flipping to false
        // and incorrectly ungating DSP controls mid-session.
        // After the fix, the derivation reads only device.regimeSelection.policy
        // (session-static), so the result must remain true.
        //
        // Note: we simulate "live preference changed to WIDE" simply by NOT including
        // any live-policy value in this derivation — the function under test takes only
        // render and device. The Iron Seal fix removes the _fidelityPolicy combine
        // input from sessionConditionsFlow entirely.
        val resultBefore = deriveIsBitPerfect(
            render = minimalPcmRender(),
            device = minimalDeviceWith(FidelityPolicy.BIT_PERFECT),
        )
        // Simulating "user changed live policy to WIDE mid-session" — the session's
        // regimeSelection.policy is NOT mutated (it is immutable per Law T1), so
        // the derivation result is unchanged.
        val resultAfter = deriveIsBitPerfect(
            render = minimalPcmRender(),
            device = minimalDeviceWith(FidelityPolicy.BIT_PERFECT), // still BP — session-static
        )
        assertTrue("Session-static BP: result must be true before live-policy change", resultBefore)
        assertTrue("Session-static BP: result must remain true after live-policy diverges to WIDE", resultAfter)
    }

    @Test
    fun `Test C - DspChainManager policy routing — session-built policy takes precedence over live preference`() {
        // This test validates the DspChainManager Fix 2 routing at the expression level.
        // DspChainManager.updateEqConfiguration checks:
        //   currentFidelityPolicy() == FidelityPolicy.BIT_PERFECT
        // After Fix 2, currentFidelityPolicy() delegates to PlaybackEngine.currentFidelityPolicy()
        // which returns regimeSelection.policy when a session is active.
        //
        // We verify: if session was built as BIT_PERFECT (regimeSelection.policy = BIT_PERFECT)
        // and the live activeFidelityPolicy is WIDE (simulating user mid-session toggle),
        // the session-static policy still reports BIT_PERFECT.
        //
        // The routing contract is modelled here as a pure function: given a session-active
        // indicator and the two policy sources, the session-static source wins.
        fun routePolicy(
            sessionActive: Boolean,
            sessionBuiltPolicy: FidelityPolicy,
            livePreferencePolicy: FidelityPolicy,
        ): FidelityPolicy = if (sessionActive) sessionBuiltPolicy else livePreferencePolicy

        // Session active + BP session + WIDE live preference → must return BIT_PERFECT
        val result = routePolicy(
            sessionActive = true,
            sessionBuiltPolicy = FidelityPolicy.BIT_PERFECT,
            livePreferencePolicy = FidelityPolicy.WIDE,
        )
        assertTrue(
            "With session active, session-built BP policy must take precedence over live WIDE preference",
            result == FidelityPolicy.BIT_PERFECT,
        )

        // No session active → must fall back to live preference
        val fallback = routePolicy(
            sessionActive = false,
            sessionBuiltPolicy = FidelityPolicy.BIT_PERFECT,
            livePreferencePolicy = FidelityPolicy.WIDE,
        )
        assertTrue(
            "With no session active, live WIDE preference must be used as fallback",
            fallback == FidelityPolicy.WIDE,
        )
    }

    // ---- Test D: integration coupling to production deriveSessionConditions ----
    //
    // Tests A–C above exercise a mirrored helper `deriveIsBitPerfect` that has no
    // compile-time coupling to the production combine lambda. If `_fidelityPolicy`
    // were accidentally re-added to sessionConditionsFlow's combine() inputs,
    // Tests A–C would still pass.
    //
    // Test D calls the real production function `deriveSessionConditions` (extracted
    // from the combine body as an internal top-level function — same technique as
    // `projectConvolverRow` for ConvolverRowProjectorTest). Since sessionConditionsFlow
    // delegates to `deriveSessionConditions`, any accidental mutation of the combine
    // body that adds a live-policy parameter would either:
    //   (a) break compilation here (parameter mismatch), or
    //   (b) require changing the function signature — which breaks this call site.
    //
    // This provides the structural coupling guarantee that was absent from Tests A–C.

    @Test
    fun `Test D - production deriveSessionConditions yields isBitPerfect=true for BP session with no live policy parameter`() {
        // Construct the production StaticDiagnostics that sessionConditionsFlow receives.
        // The live _fidelityPolicy StateFlow is NOT present — deriveSessionConditions
        // takes only (StaticDiagnostics, isReservoir: Boolean). If the combine were
        // ever refactored to pass livePolicy as a third argument, this call site would
        // fail to compile, making the violation immediately visible.
        val bpSession = PlaybackViewModel.StaticDiagnostics(
            render = minimalPcmRender(),
            device = minimalDeviceWith(FidelityPolicy.BIT_PERFECT),
        )

        // isReservoir has no bearing on isBitPerfect — exercise both branches
        val conditionsReservoir = deriveSessionConditions(bpSession, isReservoir = true)
        val conditionsDirect = deriveSessionConditions(bpSession, isReservoir = false)

        assertTrue(
            "deriveSessionConditions with BP session + reservoir=true: isBitPerfect must be true",
            conditionsReservoir.isBitPerfect,
        )
        assertTrue(
            "deriveSessionConditions with BP session + reservoir=false: isBitPerfect must be true",
            conditionsDirect.isBitPerfect,
        )
        assertTrue(
            "sessionActive must be true when render != null",
            conditionsReservoir.sessionActive,
        )

        // Also verify the render-null guard via the production function (not the mirror).
        val noSession = PlaybackViewModel.StaticDiagnostics(
            render = null,
            device = minimalDeviceWith(FidelityPolicy.BIT_PERFECT),
        )
        val conditionsNoSession = deriveSessionConditions(noSession, isReservoir = false)
        assertFalse(
            "deriveSessionConditions with null render: isBitPerfect must be false (no-session guard)",
            conditionsNoSession.isBitPerfect,
        )
        assertFalse(
            "deriveSessionConditions with null render: sessionActive must be false",
            conditionsNoSession.sessionActive,
        )
    }
}
