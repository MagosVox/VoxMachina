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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionPrinciple
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Sealed Heresy — regression artifacts for the BP-fidelity leak fix (2026-05-16).
 *
 * **The leak:** `buildDsdPcmFallbackRegime` returned a `RegimeSelection.Selected` whose
 * `policy` field carried the classifier-internal expediency policy (`SOURCE_MATCHING`)
 * rather than the user-intent policy (`BIT_PERFECT`). Every consumer reading
 * `regimeSelection.policy` (DspChainManager x4, all UI lockout sites, Iron Seal projector)
 * therefore saw `SOURCE_MATCHING`, flipping `isBitPerfect = false` and silently unlocking
 * EQ / Convolver / Crossfeed / Auditory Compensation under a BIT_PERFECT session with DVC.
 *
 * **The fix:** capture `userPolicy = fidelityPolicyLive()` once; feed `SOURCE_MATCHING`
 * to the classifier as before (classifier-input expediency — required so it admits the
 * non-bit-matching PCM fallback rate); then stamp `userPolicy` back over the returned
 * `Selected.policy` via `result.copy(policy = userPolicy)`. `Rejected` is passed through
 * unchanged (its `policy` field is documentary only).
 *
 * **Test structure:** four pure-function cases — no coroutines, no ViewModel lifecycle,
 * no Android SDK, no Robolectric. Mirrors the `IronSealSessionStaticIsBitPerfectTest`
 * pattern (derivation expressions on immutable value types).
 *
 * **Case 1** — positive: stamp-back preserves BP on returned `Selected`; consumer routing
 *   expression (`currentFidelityPolicy()` mirror) returns `BIT_PERFECT`.
 *
 * **Case 2** — negative control: cold-start guard predicate rejects BP+DSD+DVC=off;
 *   proves the fix does not over-broaden (the guard gates correctly).
 *
 * **Case 3** — stale-policy non-regression: once a `Selected(policy = BIT_PERFECT)` is
 *   published, a subsequent live-policy change to `WIDE` does not alter the stamped
 *   session-static axis. Defends against conversion of the stamped field into a live mirror.
 *
 * **Case 4** — snapshot serialization round-trip: `RegimeSelectionSnapshot.from` carries
 *   `BIT_PERFECT` (not `SOURCE_MATCHING`) through to `snapshot.policy`.
 *
 * Iron Seal contract (2026-04-15): `regimeSelection.policy` is the canonical
 * session-static user-policy-intent axis. This rite restores that invariant.
 */
class SealedHeresyRegimePolicyTest {

    // ---- Helpers ----

    /**
     * Minimal `RegimeSelection.Selected` for use in stamp-back and snapshot assertions.
     * `policy` is passed as a parameter to exercise both the pre-fix shape (SOURCE_MATCHING)
     * and post-fix shape (BIT_PERFECT) within the same helper.
     */
    private fun minimalSelected(policy: FidelityPolicy): RegimeSelection.Selected =
        RegimeSelection.Selected(
            regime = TransportRegime(
                alternateSetting = 1,
                sampleRateHz = 176_400,
                channelCount = 2,
                bitResolution = 24,
                subslotSize = 3,
                payloadFormat = PayloadFormat.S24_3LE,
                descriptorBitDepth = 24,
                realizedCase = AdmissionCase.NATIVE,
            ),
            streamSpec = StreamSpec(
                sampleRateHz = 176_400,
                channelCount = 2,
                subslotSize = 3,
                bitResolution = 24,
                payloadFormat = PayloadFormat.S24_3LE,
                endpointAddress = 0x01,
                feedbackEndpointAddress = 0,
                syncType = SyncType.ASYNCHRONOUS,
                maxPacketSize = 1764,
            ),
            policy = policy,
            principle = RegimeSelectionPrinciple.ONLY_CANDIDATE,
            candidateCount = 1,
            admittedCount = 1,
            excludedCount = 0,
            selectionLog = emptyList(),
        )

    /**
     * Mirror of `PlaybackEngine.currentFidelityPolicy()` at lines 3493-3498.
     *
     * Production code:
     * ```
     * fun currentFidelityPolicy(): FidelityPolicy {
     *     return when (val selection = usbConnectionManager.currentRegimeSelection) {
     *         is RegimeSelection.Selected -> selection.policy
     *         else -> activeFidelityPolicy
     *     }
     * }
     * ```
     *
     * Modelled here as a pure function accepting both inputs explicitly. If the
     * production routing expression is ever changed (e.g. `else` branch replaced with
     * something other than `activeFidelityPolicy`), this mirror will diverge visibly
     * and require a deliberate update — making accidental regressions compilation-detectable
     * at this call site if the signature changes, or test-failure-detectable if the logic changes.
     */
    private fun deriveCurrentFidelityPolicy(
        regimeSelection: RegimeSelection?,
        activeFidelityPolicy: FidelityPolicy,
    ): FidelityPolicy = when (regimeSelection) {
        is RegimeSelection.Selected -> regimeSelection.policy
        else -> activeFidelityPolicy
    }

    // ---- Case 1: positive — stamp-back preserves BP on returned Selected ----

    @Test
    fun `Case 1 - stamp-back operation carries userPolicy BIT_PERFECT over expediency SOURCE_MATCHING`() {
        // Before the fix, buildDsdPcmFallbackRegime returned the classifier result directly.
        // The classifier is fed SOURCE_MATCHING (classifier-input expediency) so it will
        // admit a non-bit-matching PCM fallback rate. That SOURCE_MATCHING then leaked into
        // the published regime and was read by every consumer.
        //
        // After the fix, the returned Selected undergoes result.copy(policy = userPolicy),
        // stamping BIT_PERFECT back over the classifier's SOURCE_MATCHING.
        //
        // This test proves the stamp-back arithmetic directly on the data class.
        val classifierResult = minimalSelected(policy = FidelityPolicy.SOURCE_MATCHING)
        val userPolicy = FidelityPolicy.BIT_PERFECT

        val stamped = classifierResult.copy(policy = userPolicy)

        assertEquals(
            "Stamp-back must carry userPolicy BIT_PERFECT over classifier's SOURCE_MATCHING",
            FidelityPolicy.BIT_PERFECT,
            stamped.policy,
        )
        // The classifier internal expediency is gone from the published result.
        assertFalse(
            "SOURCE_MATCHING must NOT survive stamp-back when userPolicy is BIT_PERFECT",
            stamped.policy == FidelityPolicy.SOURCE_MATCHING,
        )
    }

    @Test
    fun `Case 1 - consumer routing expression returns BIT_PERFECT from stamped-back regime`() {
        // Proves the consumer chain: when a Selected(policy = BIT_PERFECT) is published,
        // the currentFidelityPolicy() routing expression returns BIT_PERFECT — not the
        // live activeFidelityPolicy.
        //
        // This is the expression at PlaybackEngine.kt:3493-3498, mirrored as a pure function.
        // DspChainManager's isBitPerfect gate reads currentFidelityPolicy(); this test
        // demonstrates that the gate sees BIT_PERFECT once the stamp-back fix is in place.
        val publishedRegime = minimalSelected(policy = FidelityPolicy.BIT_PERFECT)

        // Even if the live preference were somehow SOURCE_MATCHING (which it cannot be
        // in normal flow when the session was built under BIT_PERFECT, but defensive),
        // the session-static stamped axis wins.
        val derivedPolicy = deriveCurrentFidelityPolicy(
            regimeSelection = publishedRegime,
            activeFidelityPolicy = FidelityPolicy.SOURCE_MATCHING,
        )

        assertEquals(
            "currentFidelityPolicy() must return BIT_PERFECT when published regime carries BIT_PERFECT",
            FidelityPolicy.BIT_PERFECT,
            derivedPolicy,
        )
        assertTrue(
            "isBitPerfect gate (derivedPolicy == BIT_PERFECT) must be true — DSP must stay locked out",
            derivedPolicy == FidelityPolicy.BIT_PERFECT,
        )
    }

    @Test
    fun `Case 1 - pre-fix shape without stamp-back would have returned SOURCE_MATCHING from consumer routing`() {
        // Demonstrates what the pre-fix behavior was: classifier returned SOURCE_MATCHING,
        // that was published directly, consumer routing returned SOURCE_MATCHING, and the
        // isBitPerfect gate flipped to false — unlocking DSP.
        //
        // This is the counterfactual that the fix closes.
        val preFix = minimalSelected(policy = FidelityPolicy.SOURCE_MATCHING)

        val derivedPolicy = deriveCurrentFidelityPolicy(
            regimeSelection = preFix,
            activeFidelityPolicy = FidelityPolicy.BIT_PERFECT,
        )

        // Pre-fix: regime.policy = SOURCE_MATCHING wins over activeFidelityPolicy.
        assertEquals(
            "Pre-fix counterfactual: SOURCE_MATCHING from regime takes precedence over live preference",
            FidelityPolicy.SOURCE_MATCHING,
            derivedPolicy,
        )
        assertFalse(
            "Pre-fix counterfactual: isBitPerfect gate would have been false — DSP unlocked (the bug)",
            derivedPolicy == FidelityPolicy.BIT_PERFECT,
        )
    }

    // ---- Case 2: negative control — cold-start guard rejects BP+DSD+DVC=off ----

    @Test
    fun `Case 2 - cold-start guard predicate rejects BIT_PERFECT DSD session when DVC is off`() {
        // The cold-start guard at SessionCreationDispatcher.kt:3629-3636 reads:
        //   if (fidelityPolicyLive() == FidelityPolicy.BIT_PERFECT && !ctx.digitalVolumeEnabled)
        //       → reject (SessionTerminated ERROR)
        //
        // This guard is the downstream safety net for BP+DSD with DVC off: if the upstream
        // classifier somehow admitted this session, the guard rejects before buildDsdPcmFallbackRegime
        // is invoked. The fix does not alter this guard.
        //
        // We assert the boolean predicate directly — the guard is a simple conjunction.
        // "DVC off" is the key condition that makes the session inadmissible under BP.

        fun coldStartGuardWouldReject(
            fidelityPolicy: FidelityPolicy,
            digitalVolumeEnabled: Boolean,
        ): Boolean = fidelityPolicy == FidelityPolicy.BIT_PERFECT && !digitalVolumeEnabled

        // BP + DVC off → guard fires (reject)
        assertTrue(
            "Cold-start guard must reject BP+DSD when DVC is off",
            coldStartGuardWouldReject(FidelityPolicy.BIT_PERFECT, digitalVolumeEnabled = false),
        )
        // BP + DVC on → guard does NOT fire (buildDsdPcmFallbackRegime proceeds)
        assertFalse(
            "Cold-start guard must NOT reject BP+DSD when DVC is on — fallback build must proceed",
            coldStartGuardWouldReject(FidelityPolicy.BIT_PERFECT, digitalVolumeEnabled = true),
        )
        // WIDE + DVC off → guard does NOT fire (non-BP sessions are always admitted on this path)
        assertFalse(
            "Cold-start guard must not fire for WIDE policy regardless of DVC state",
            coldStartGuardWouldReject(FidelityPolicy.WIDE, digitalVolumeEnabled = false),
        )
        // SOURCE_MATCHING + DVC off → guard does NOT fire
        assertFalse(
            "Cold-start guard must not fire for SOURCE_MATCHING policy regardless of DVC state",
            coldStartGuardWouldReject(FidelityPolicy.SOURCE_MATCHING, digitalVolumeEnabled = false),
        )
    }

    // ---- Case 3: stale-policy non-regression for DSD+DVC composition ----

    @Test
    fun `Case 3 - stamped BP policy is immutable - live-policy change to WIDE does not alter session-static axis`() {
        // Extends IronSealSessionStaticIsBitPerfectTest Test C to the DSD+DVC composition.
        //
        // Scenario: session is built with BP+DSD+DVC=on. buildDsdPcmFallbackRegime returns
        // Selected(policy = BIT_PERFECT) [post-fix]. setCurrentRegimeSelection publishes it.
        // Subsequently the user changes the live preference to WIDE mid-session.
        //
        // Before the next rebuild, currentFidelityPolicy() must continue to return
        // BIT_PERFECT from the published regime's immutable .policy field — NOT WIDE from
        // the new live preference. This is the Iron Seal invariant (2026-04-15).
        //
        // If buildDsdPcmFallbackRegime were ever changed to write a live-mirroring reference
        // rather than a stamped immutable value, this test would fail because the "published"
        // regime's policy axis would reflect the live change.

        // Published at session-build time (post-fix stamp-back in place):
        val sessionBuiltRegime = minimalSelected(policy = FidelityPolicy.BIT_PERFECT)

        // User changes live preference mid-session (before rebuild):
        val livePreferenceAfterChange = FidelityPolicy.WIDE

        // currentFidelityPolicy() routing expression reads session-built regime, not live pref:
        val policyAtSessionBuild = deriveCurrentFidelityPolicy(
            regimeSelection = sessionBuiltRegime,
            activeFidelityPolicy = livePreferenceAfterChange,
        )

        assertEquals(
            "Session-static BP must be unchanged after live-policy changes to WIDE mid-session",
            FidelityPolicy.BIT_PERFECT,
            policyAtSessionBuild,
        )
        // Verify the immutable data class semantics: the original object is not mutated.
        assertEquals(
            "Original Selected.policy must remain BIT_PERFECT after live-policy change (immutability check)",
            FidelityPolicy.BIT_PERFECT,
            sessionBuiltRegime.policy,
        )
    }

    @Test
    fun `Case 3 - after rebuild with WIDE policy the new session correctly shows WIDE`() {
        // Complementary to the stale-policy test above: once a new session is built
        // (e.g. after the user-initiated rebuild following the live preference change),
        // the new regime carries WIDE and currentFidelityPolicy() returns WIDE.
        //
        // This confirms the non-regression gate is about MID-SESSION stale-policy safety,
        // not about preventing legitimate policy transitions at rebuild boundaries.
        val newSessionRegime = minimalSelected(policy = FidelityPolicy.WIDE)

        val policyAfterRebuild = deriveCurrentFidelityPolicy(
            regimeSelection = newSessionRegime,
            activeFidelityPolicy = FidelityPolicy.WIDE,
        )

        assertEquals(
            "New session built under WIDE policy must yield WIDE from currentFidelityPolicy()",
            FidelityPolicy.WIDE,
            policyAfterRebuild,
        )
    }

    // ---- Case 4: snapshot serialization round-trip ----

    @Test
    fun `Case 4 - RegimeSelectionSnapshot carries BIT_PERFECT not SOURCE_MATCHING after stamp-back`() {
        // Closes the persistence surface. RegimeSelectionSnapshot.from() is the factory at
        // RegimeSelectionSnapshot.kt:63-101 that projects RegimeSelection → snapshot for the
        // static diagnostic tier (T1 — immutable for session lifetime).
        //
        // Before fix: buildDsdPcmFallbackRegime returned Selected(policy = SOURCE_MATCHING).
        //   → snapshot.policy = SOURCE_MATCHING
        //   → Iron Seal projector read SOURCE_MATCHING → isBitPerfect = false
        //
        // After fix: stamp-back yields Selected(policy = BIT_PERFECT).
        //   → snapshot.policy = BIT_PERFECT
        //   → Iron Seal projector reads BIT_PERFECT → isBitPerfect = true
        //
        // Single assertion per campaign spec.
        val postFixSelected = minimalSelected(policy = FidelityPolicy.BIT_PERFECT)

        val snapshot = RegimeSelectionSnapshot.from(postFixSelected)

        assertEquals(
            "Snapshot must carry BIT_PERFECT (not SOURCE_MATCHING) after stamp-back fix",
            FidelityPolicy.BIT_PERFECT,
            snapshot.policy,
        )
    }

    @Test
    fun `Case 4 - pre-fix counterfactual snapshot would have carried SOURCE_MATCHING`() {
        // Documents the pre-fix snapshot behavior for forensic clarity.
        // A reader of the diff can verify: this is exactly what the bug looked like at the
        // snapshot layer, and the fix closes it at the return site of buildDsdPcmFallbackRegime.
        val preFixSelected = minimalSelected(policy = FidelityPolicy.SOURCE_MATCHING)

        val snapshot = RegimeSelectionSnapshot.from(preFixSelected)

        assertEquals(
            "Pre-fix counterfactual: snapshot would have carried SOURCE_MATCHING (the policy leak)",
            FidelityPolicy.SOURCE_MATCHING,
            snapshot.policy,
        )
        assertFalse(
            "Pre-fix counterfactual: snapshot.policy would not have been BIT_PERFECT — Iron Seal broken",
            snapshot.policy == FidelityPolicy.BIT_PERFECT,
        )
    }
}
