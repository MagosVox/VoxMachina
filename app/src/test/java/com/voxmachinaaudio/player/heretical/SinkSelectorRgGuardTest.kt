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

// Faithful Gain Gate C — C-2: SELECTING-time RG guard test.
// No Android framework, no JNI, no instrumentation required.
package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.SinkDecision
import com.voxmachinaaudio.player.heretical.session.SinkSelector
import com.voxmachinaaudio.player.heretical.session.SourceFormat
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Faithful Gain Gate C — C-2: SELECTING-time RG guard.
 *
 * Proves that [SinkSelector.decide] gates [SinkDecision.TryAAudio.passthrough] on `!rgActive`
 * (the `passthroughEligible` conjunction in [SinkSelector.decide]). This gate was previously
 * UNTESTED — no test called `decide(rgActive=true)` and asserted `passthrough=false`.
 *
 * The SELECTING-time guard is NOT the authoritative passthrough fidelity gate (the COMMIT
 * gate in [ResolvePassthroughSource.confirmPenitentPassthrough] is the backstop). However,
 * the SELECTING-time guard is load-bearing for:
 *
 * 1. **Faithful Gain Gate A correctness**: [HereticalPipeline.refreshGain] evaluates
 *    [shouldRebuildForRg] on the active posture (passthrough = `PenitentGranted(null)`).
 *    If SELECTING allowed `passthrough=true` when `rgActive=true`, the COMMIT gate would still
 *    catch it, but a session started with `rgActive=true` would be immediately in the wrong
 *    arm — SELECTING must not mark it as tentatively eligible.
 *
 * 2. **Guard-completeness audit target**: Logis and Juris cannot verify this invariant without
 *    a test calling `decide` with `rgActive=true`. This test is the proof artifact for that axis.
 *
 * ## Test axes
 *
 * RG1: rgActive=true, otherwise-eligible stereo 16-bit integer source → passthrough=false.
 * RG2: rgActive=false, otherwise-eligible stereo 16-bit integer source → passthrough=true.
 * RG3: non-unity gainOffsetLinear, rgActive=false → passthrough=false (gain scalar blocks).
 * RG4: rgActive=true, 24-bit hi-res source (confirms gate applies at any bit depth).
 * RG5: rgActive=true, dspActive=true → TryAAudio readFloat=true (DSP path, passthrough=false by default).
 * RG6: rgActive=true on HERETICAL policy → UseAudioTrack (HERETICAL does not attempt passthrough).
 *
 * All tests call the REAL [SinkSelector.decide] production function (Law XXV — no re-modelled
 * predicate, no shadow copy of the eligibility condition).
 */
class SinkSelectorRgGuardTest {

    // ── Fixtures ─────────────────────────────────────────────────────────────────────────────

    private val stereoI16at48k = SourceFormat(
        sampleRateHz = 48_000, bitDepth = 16, isFloat = false, channelCount = 2,
    )
    private val stereoI24at96k = SourceFormat(
        sampleRateHz = 96_000, bitDepth = 24, isFloat = false, channelCount = 2,
    )
    private val speaker = HereticalRouteSelection.BuiltInSpeaker

    // ── RG1: rgActive=true → passthrough=false (the untested guard) ──────────────────────────

    /**
     * RG1: rgActive=true on an otherwise-eligible stereo integer source (16-bit, 48k, DSP off,
     * speaker route, PENITENT policy) → [SinkDecision.TryAAudio.passthrough] must be false.
     *
     * This is the exact test gap identified in the Rite of the Faithful Gain campaign §3 P1:
     * "no test calls decide(rgActive=true) asserting passthrough=false."
     *
     * The RG scalar touches bits in the float gain stage — allowing integer passthrough while
     * an active RG gain is configured would silently drop the gain scalar, a §C2 lie.
     * [SinkSelector.decide] must set `passthrough=false` at SELECTING time so the COMMIT gate
     * has the correct input AND so [HereticalPipeline.shouldRebuildForRg] sees a non-passthrough
     * posture after a rebuild (confirming no re-entrancy on the rebuilt session).
     */ // Faithful Gain Gate C
    @Test
    fun rg1_rgActive_true_passthroughFalse_onEligibleSource() {
        val decision = SinkSelector.decide(
            policy         = FidelityPolicy.PENITENT,
            route          = speaker,
            format         = stereoI16at48k,
            dspActive      = false,
            rgActive       = true,     // RG is active — must block passthrough
            gainOffsetLinear = 1.0f,   // unity gain (RG flag alone is the blocker)
        )

        assertTrue("rgActive=true must still produce TryAAudio (AAudio attempt is unaffected)", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertFalse(
            "rgActive=true: TryAAudio.passthrough MUST be false — " +
                "integer passthrough bypasses gainStage; emitting replayGainActive=true without " +
                "a rebuild is a §C2 truth-witness lie (Faithful Gain campaign §1)",
            tryAAudio.passthrough,
        )
    }

    // ── RG2: rgActive=false → passthrough=true (positive confirmation) ──────────────────────

    /**
     * RG2: rgActive=false + unity gain on an otherwise-eligible stereo integer source →
     * [SinkDecision.TryAAudio.passthrough] must be true.
     *
     * Verifies the guard does not block passthrough when RG is genuinely off.
     * This is the normal bit-exact badge path (PENITENT · GRANTED, 2-word badge).
     *
     * Paired with RG1: the asymmetry between rgActive=true → passthrough=false and
     * rgActive=false → passthrough=true proves the guard fires ONLY on the active case.
     */ // Faithful Gain Gate C
    @Test
    fun rg2_rgActive_false_passthroughTrue_onEligibleSource() {
        val decision = SinkSelector.decide(
            policy         = FidelityPolicy.PENITENT,
            route          = speaker,
            format         = stereoI16at48k,
            dspActive      = false,
            rgActive       = false,    // RG is off — passthrough allowed
            gainOffsetLinear = 1.0f,
        )

        assertTrue("rgActive=false must produce TryAAudio", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertTrue(
            "rgActive=false + unity gain + eligible source: TryAAudio.passthrough MUST be true " +
                "(normal bit-exact path; no gain stage required)",
            tryAAudio.passthrough,
        )
    }

    // ── RG3: non-unity gainOffsetLinear → passthrough=false (gain scalar blocks independently) ─

    /**
     * RG3: gainOffsetLinear ≠ 1.0f (non-unity) with rgActive=false → passthrough=false.
     *
     * Proves that the `unityGain` condition in [SinkSelector.decide] independently blocks
     * passthrough even when `rgActive=false`. This guards against a "RG enabled but 0 dB
     * adjusted" state where the scalar is active but the flag reports inactive.
     *
     * The `unityGain = (gainOffsetLinear == 1.0f)` check is a distinct load-bearing condition
     * in the `passthroughEligible` conjunction (SinkSelector.kt:167–173).
     */ // Faithful Gain Gate C
    @Test
    fun rg3_nonUnityGain_rgInactive_passthroughFalse() {
        val decision = SinkSelector.decide(
            policy         = FidelityPolicy.PENITENT,
            route          = speaker,
            format         = stereoI16at48k,
            dspActive      = false,
            rgActive       = false,
            gainOffsetLinear = 0.89f,  // -1 dB — non-unity
        )

        assertTrue("non-unity gain must still produce TryAAudio", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertFalse(
            "gainOffsetLinear=0.89f (non-unity): passthrough must be false " +
                "(any non-identity gain scalar touches bits — not bit-exact)",
            tryAAudio.passthrough,
        )
    }

    // ── RG4: rgActive=true on 24-bit hi-res source ───────────────────────────────────────────

    /**
     * RG4: rgActive=true on a 24-bit / 96 kHz stereo source → passthrough=false.
     *
     * Confirms the rgActive guard applies regardless of bit depth or sample rate. Gate B
     * removed the 48k/16-bit constraint from SELECTING-time eligibility; the RG guard must
     * remain active across all hi-res integer sources.
     */ // Faithful Gain Gate C
    @Test
    fun rg4_rgActive_true_hiRes24bit_passthroughFalse() {
        val decision = SinkSelector.decide(
            policy         = FidelityPolicy.PENITENT,
            route          = speaker,
            format         = stereoI24at96k,
            dspActive      = false,
            rgActive       = true,
            gainOffsetLinear = 1.0f,
        )

        assertTrue("24-bit/96k + rgActive=true must produce TryAAudio", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertFalse(
            "rgActive=true on 24-bit/96kHz source: passthrough must be false " +
                "(Gate B removed rate/depth constraint, but rgActive guard remains load-bearing)",
            tryAAudio.passthrough,
        )
    }

    // ── RG5: rgActive=true + dspActive=true → TryAAudio on float path (not passthrough) ─────

    /**
     * RG5: rgActive=true with dspActive=true → TryAAudio readFloat=true (the DSP/float path).
     *
     * When DSP is also active, [SinkSelector.decide] routes to Case 2 (integer source, DSP on):
     * `readFloat=true, writeFloat=true, passthrough=false`. The RG flag alone would also block
     * passthrough, but in this case DSP is the primary reason the float path is chosen.
     *
     * This test confirms that the combined case (both blockers present) does not produce any
     * integer-passthrough annotation.
     */ // Faithful Gain Gate C
    @Test
    fun rg5_rgActive_and_dspActive_producesFloatPath_noPassthrough() {
        val decision = SinkSelector.decide(
            policy         = FidelityPolicy.PENITENT,
            route          = speaker,
            format         = stereoI16at48k,
            dspActive      = true,     // DSP compels float domain
            rgActive       = true,     // RG also active
            gainOffsetLinear = 1.0f,
        )

        assertTrue("DSP+RG active must produce TryAAudio", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertTrue("DSP active: readFloat must be true (float-domain pipeline)", tryAAudio.readFloat)
        assertFalse("DSP+RG: passthrough must be false", tryAAudio.passthrough)
    }

    // ── RG6: HERETICAL policy with rgActive=true → UseAudioTrack (no passthrough attempt) ───

    /**
     * RG6: HERETICAL policy with rgActive=true → [SinkDecision.UseAudioTrack] (Resigned posture).
     *
     * HERETICAL always routes to AudioTrack regardless of rgActive or any other condition.
     * This test confirms the HERETICAL early-exit (SinkSelector.kt:111–113) precedes all
     * passthrough logic — no passthrough flag is meaningful for HERETICAL.
     *
     * Belt-and-suspenders: confirms the RG guard tests (RG1–RG5) are strictly PENITENT-path
     * artifacts and cannot be accidentally triggered for HERETICAL.
     */ // Faithful Gain Gate C
    @Test
    fun rg6_hereticalPolicy_rgActive_producesUseAudioTrack() {
        val decision = SinkSelector.decide(
            policy         = FidelityPolicy.HERETICAL,
            route          = speaker,
            format         = stereoI16at48k,
            dspActive      = false,
            rgActive       = true,
            gainOffsetLinear = 1.0f,
        )

        assertTrue(
            "HERETICAL policy + rgActive=true must produce UseAudioTrack (Resigned posture — " +
                "HERETICAL always AudioTrack regardless of RG)",
            decision is SinkDecision.UseAudioTrack,
        )
    }
}
