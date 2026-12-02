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

// Faithful Gain Gate A — remediation: JVM path-level proof for shouldRebuildForRg().
// No Android framework, no JNI, no instrumentation required.
package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.RefusalPhase
import com.voxmachinaaudio.player.heretical.diagnostics.RouteKind
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation
import com.voxmachinaaudio.player.heretical.session.computePenitentPassthroughBlockedByGainOnly // Faithful Gain Gate B — remediation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Faithful Gain Gate A — remediation: exhaustive JVM proof for the rebuild-decision predicate
 * [shouldRebuildForRg] (package-level function in [HereticalPipeline.kt]).
 *
 * ## Why extraction, not faking
 *
 * [HereticalPipeline]'s constructor requires a live [android.content.Context], a
 * [HereticalLifecycleManager] (which requires AAudio/AudioTrack sinks), and a
 * [HereticalSessionFactory] (which requires MediaExtractor-backed sources). None of those are
 * instantiable on a pure JVM host without a device. Faking the full constructor would require
 * MockK / Mockito infrastructure absent from the heretical test package, and would couple the
 * test to constructor wiring details orthogonal to the decision logic.
 *
 * Extracting [shouldRebuildForRg] as a package-level `internal` function gives a clean
 * JVM-testable seam: the function is the SOLE bottleneck between [HereticalPipeline.refreshGain]'s
 * passthrough predicate and the rebuild branch. This test calls it directly — no receiver, no
 * reflection, no fakes.
 *
 * ## Coverage
 *
 * The function has exactly TWO combinations that return true:
 *   `PenitentGranted(transformation=null)` × `rgActive=true`, and
 *   `PenitentNative(transformation=null)` × `rgActive=true`
 * The PenitentGranted case is covered by Tests 1–14; the PenitentNative (SHARED-native tier) case
 * is covered by Tests 26–28 (added in Rite of the Native Petition Gate C).
 *
 * Every other input must return false. This test exhaustively covers:
 *
 * - The single true case (Test 1)
 * - `PenitentGranted` with non-null transformation variants × both `rgActive` values (Tests 2-4, 8)
 * - Null posture (no active session) × both `rgActive` values (Tests 5-6)
 * - `PenitentGranted(null)` with `rgActive=false` — the OFF direction / debounce re-check (Test 7)
 * - All remaining [HereticalPosture] variants × `rgActive=true` (Tests 9-13)
 * - Exhaustive sweep of all non-passthrough postures × `rgActive=false` (Test 14)
 */
class FaithfulGainRebuildDecisionTest {

    // ── True case: the PenitentGranted combination that must return true ──────────────────

    /**
     * Test 1: PenitentGranted(transformation=null) + rgActive=true → MUST rebuild.
     *
     * This is a production trigger: Arm 0 (integer passthrough, gainStage=null,
     * readFloat=false) + RG enabled. Pushing a GainState here would be a silent no-op on the
     * null gainStage; the re-emit with replayGainActive=true would be a §C2 truth-witness lie.
     * The rebuild is the only truthful action — re-runs SELECTING+COMMIT with rgActive=true,
     * disconfirms passthrough, lands on the float arm where gainStage IS wired.
     */
    @Test
    fun passthroughGranted_nullTransformation_rgActive_mustRebuild() {
        val posture = HereticalPosture.PenitentGranted(transformation = null)
        assertTrue(
            "PenitentGranted(null) + rgActive=true MUST trigger rebuild " +
                "(Arm 0 has no gain stage; emitting replayGainActive=true without rebuild is a §C2 lie)",
            shouldRebuildForRg(posture = posture, rgActive = true),
        )
    }

    // ── False cases: PenitentGranted with non-null transformation ─────────────────────────
    //
    // A non-null transformation means the session is already on the float arm (Resample,
    // NarrowAtSink, WidenAtDecode, DSP, etc.) — gainStage IS wired. No rebuild needed; the
    // live AtomicReference push in the non-rebuild branch applies the gain correctly.

    /**
     * Test 2: PenitentGranted(Resample) + rgActive=true → no rebuild.
     *
     * Float arm with resampling — gainStage is present; the live push applies.
     */
    @Test
    fun passthroughGranted_resampleTransformation_rgActive_noRebuild() {
        val posture = HereticalPosture.PenitentGranted(
            transformation = Transformation.Resample(sourceRate = 44_100, targetRate = 48_000)
        )
        assertFalse(
            "PenitentGranted(Resample) + rgActive=true must NOT trigger rebuild " +
                "(float arm; gainStage is wired; live AtomicReference push applies)",
            shouldRebuildForRg(posture = posture, rgActive = true),
        )
    }

    /**
     * Test 3: PenitentGranted(NarrowAtSink) + rgActive=true → no rebuild.
     */
    @Test
    fun passthroughGranted_narrowAtSinkTransformation_rgActive_noRebuild() {
        val posture = HereticalPosture.PenitentGranted(
            transformation = Transformation.Repack.NarrowAtSink(sourceBits = 32, targetBits = 16)
        )
        assertFalse(
            "PenitentGranted(NarrowAtSink) + rgActive=true must NOT trigger rebuild",
            shouldRebuildForRg(posture = posture, rgActive = true),
        )
    }

    /**
     * Test 4: PenitentGranted(WidenAtDecode) + rgActive=true → no rebuild.
     */
    @Test
    fun passthroughGranted_widenAtDecodeTransformation_rgActive_noRebuild() {
        val posture = HereticalPosture.PenitentGranted(
            transformation = Transformation.Repack.WidenAtDecode(sourceBits = 16)
        )
        assertFalse(
            "PenitentGranted(WidenAtDecode) + rgActive=true must NOT trigger rebuild",
            shouldRebuildForRg(posture = posture, rgActive = true),
        )
    }

    // ── False cases: null posture (no active session) ─────────────────────────────────────

    /**
     * Test 5: null posture + rgActive=true → no rebuild.
     *
     * No active session — there is nothing to rebuild. currentDiagSnapshotOrNull() returned
     * null; this is the explicit no-op case.
     */
    @Test
    fun nullPosture_rgActive_noRebuild() {
        assertFalse(
            "null posture + rgActive=true must NOT trigger rebuild (no active session)",
            shouldRebuildForRg(posture = null, rgActive = true),
        )
    }

    /**
     * Test 6: null posture + rgActive=false → no rebuild.
     */
    @Test
    fun nullPosture_rgInactive_noRebuild() {
        assertFalse(
            "null posture + rgActive=false must NOT trigger rebuild",
            shouldRebuildForRg(posture = null, rgActive = false),
        )
    }

    // ── False case: rgActive=false (the OFF direction and debounce re-check) ──────────────
    //
    // When RG is toggled off on a passthrough session, no rebuild is needed — passthrough is
    // already the correct arm for unity/inactive RG. The non-rebuild branch handles this with a
    // live GainState push (rgLinear=freshRg.linear ≈ 1.0f).
    //
    // Critically: this is also the shape exercised by the debounce re-check inside the rebuild
    // job (delay(250L) then shouldRebuildForRg again). A rapid RG on→off toggle within 250 ms
    // cancels the pending rebuild job via rgRebuildDebounceJob?.cancel() and the next
    // refreshGain() for the OFF direction returns false here — so no stale rebuild fires.

    /**
     * Test 7: PenitentGranted(transformation=null) + rgActive=false → no rebuild.
     *
     * The passthrough session is ALREADY on the correct arm when RG is off. No rebuild.
     * Also: the rapid-toggle OFF direction hits this branch in the debounce re-check —
     * confirming the cancel-and-skip path fires without unnecessary session teardown.
     */
    @Test
    fun passthroughGranted_nullTransformation_rgInactive_noRebuild() {
        val posture = HereticalPosture.PenitentGranted(transformation = null)
        assertFalse(
            "PenitentGranted(null) + rgActive=false must NOT trigger rebuild " +
                "(passthrough is correct arm when RG is off; rapid-toggle OFF hits this in re-check)",
            shouldRebuildForRg(posture = posture, rgActive = false),
        )
    }

    /**
     * Test 8: PenitentGranted(Resample) + rgActive=false → no rebuild.
     */
    @Test
    fun passthroughGranted_resampleTransformation_rgInactive_noRebuild() {
        val posture = HereticalPosture.PenitentGranted(
            transformation = Transformation.Resample(sourceRate = 96_000, targetRate = 48_000)
        )
        assertFalse(
            "PenitentGranted(Resample) + rgActive=false must NOT trigger rebuild",
            shouldRebuildForRg(posture = posture, rgActive = false),
        )
    }

    // ── False cases: non-PenitentGranted postures × rgActive=true ────────────────────────
    //
    // None of these postures correspond to an active passthrough session with a gainStage gap —
    // they are either pre-session (Selecting), non-exclusive (Resigned/PenitentDenied),
    // in-flight (Reconnecting), or terminal (Closed).

    /**
     * Test 9: Selecting + rgActive=true → no rebuild.
     *
     * Pre-bind — no session yet; no rebuild possible or needed.
     */
    @Test
    fun selecting_rgActive_noRebuild() {
        assertFalse(
            "Selecting + rgActive=true must NOT trigger rebuild (pre-bind; no session yet)",
            shouldRebuildForRg(posture = HereticalPosture.Selecting, rgActive = true),
        )
    }

    /**
     * Test 10: Resigned(Speaker) + rgActive=true → no rebuild.
     *
     * HERETICAL policy AudioTrack arm — gainStage is wired on the HERETICAL float arm.
     * No passthrough gap to close.
     */
    @Test
    fun resigned_speaker_rgActive_noRebuild() {
        assertFalse(
            "Resigned(Speaker) + rgActive=true must NOT trigger rebuild (HERETICAL arm; no passthrough gap)",
            shouldRebuildForRg(posture = HereticalPosture.Resigned(RouteKind.Speaker), rgActive = true),
        )
    }

    /**
     * Test 11: Reconnecting + rgActive=true → no rebuild.
     *
     * Disconnect-recovery in flight — the reconnect worker re-runs SELECTING+COMMIT with
     * current rgActive; the rebuilt session lands on the correct arm. Launching an additional
     * rebuild on top of reconnect is incorrect and unnecessary.
     */
    @Test
    fun reconnecting_rgActive_noRebuild() {
        assertFalse(
            "Reconnecting + rgActive=true must NOT trigger rebuild " +
                "(reconnect itself re-runs SELECTING+COMMIT; no additional rebuild needed)",
            shouldRebuildForRg(posture = HereticalPosture.Reconnecting, rgActive = true),
        )
    }

    /**
     * Test 12: PenitentDenied + rgActive=true → no rebuild.
     *
     * Exclusive was denied — the session fell back to AudioTrack or has no active MMAP session.
     * HLM.rebuildForConfigChange() would take the no-active-session early-return anyway.
     */
    @Test
    fun penitentDenied_openTime_rgActive_noRebuild() {
        val denied = HereticalPosture.PenitentDenied(
            reason = AAudioRefusalReason.RATE_NOT_HONORED,
            phase  = RefusalPhase.OPEN_TIME,
        )
        assertFalse(
            "PenitentDenied + rgActive=true must NOT trigger rebuild (no exclusive session)",
            shouldRebuildForRg(posture = denied, rgActive = true),
        )
    }

    /**
     * Test 13: Closed + rgActive=true → no rebuild.
     *
     * Terminal posture — session ended; no active session to rebuild.
     */
    @Test
    fun closed_rgActive_noRebuild() {
        assertFalse(
            "Closed + rgActive=true must NOT trigger rebuild (terminal; session ended)",
            shouldRebuildForRg(posture = HereticalPosture.Closed, rgActive = true),
        )
    }

    // ── Exhaustive sweep: all non-passthrough postures × rgActive=false ──────────────────

    /**
     * Test 14: all non-passthrough postures and passthrough-with-transformation × rgActive=false.
     *
     * Belt-and-suspenders sweep: confirms all negative cases remain stable regardless of
     * rgActive=false, including the debounce-re-check OFF-direction shape.
     */
    @Test
    fun allNonPassthroughPostures_rgInactive_neverRebuild() {
        val postures = listOf(
            null,
            HereticalPosture.Selecting,
            HereticalPosture.Resigned(RouteKind.Speaker),
            HereticalPosture.Resigned(RouteKind.WiredHeadset),
            HereticalPosture.Resigned(RouteKind.Bluetooth),
            HereticalPosture.Resigned(RouteKind.UsbShared),
            HereticalPosture.Reconnecting,
            HereticalPosture.PenitentDenied(AAudioRefusalReason.UNAVAILABLE, RefusalPhase.MID_SESSION),
            HereticalPosture.PenitentDenied(AAudioRefusalReason.ROUTE_INELIGIBLE, RefusalPhase.OPEN_TIME),
            HereticalPosture.Closed,
            HereticalPosture.PenitentGranted(Transformation.Resample(44_100, 48_000)),
            HereticalPosture.PenitentGranted(Transformation.Repack.NarrowAtSink(32, 16)),
            HereticalPosture.PenitentGranted(Transformation.Repack.WidenAtDecode(16)),
        )
        for (posture in postures) {
            assertFalse(
                "posture=$posture + rgActive=false must NEVER trigger rebuild",
                shouldRebuildForRg(posture = posture, rgActive = false),
            )
        }
    }

    // ════════════════════════════════════════════════════════════════════════════════════════
    // Faithful Gain Gate B — shouldRestorePassthroughOnGainOff exhaustive proof
    // ════════════════════════════════════════════════════════════════════════════════════════
    //
    // [shouldRestorePassthroughOnGainOff] has exactly ONE combination that returns true:
    //   blockedByGainOnly=true × rgActive=false
    //
    // Every other input must return false. This section covers all 4 combinations of the
    // two boolean parameters exhaustively (Tests 15–18).
    //
    // Design rationale (mirrors Gate A's extraction):
    // [shouldRestorePassthroughOnGainOff] is a package-level `internal` function called from
    // [HereticalPipeline.refreshGain]'s unified rebuild decision. Extracting it makes it
    // directly JVM-testable without needing a live pipeline or lifecycle manager instance.

    /**
     * Test 15: blockedByGainOnly=true + rgActive=false → MUST restore (the single true case).
     *
     * This is the production trigger: the float-arm session was disconfirmed at COMMIT
     * solely because RG was active. The listener has now disabled RG. A rebuild toward
     * the integer-passthrough arm restores bit-exactness and reinstates the bit-exact badge.
     */
    @Test
    fun blockedByGainOnly_true_rgInactive_mustRestore() { // Faithful Gain Gate B
        assertTrue(
            "blockedByGainOnly=true + rgActive=false MUST trigger restore-rebuild " +
                "(sole reason for float arm was active RG; disabling RG warrants passthrough restoration)",
            shouldRestorePassthroughOnGainOff(blockedByGainOnly = true, rgActive = false),
        )
    }

    /**
     * Test 16: blockedByGainOnly=true + rgActive=true → no restore.
     *
     * RG is still active — the float arm is still required. No restore applicable.
     * (This is the steady-state shape while a track with RG is playing on the float arm.)
     */
    @Test
    fun blockedByGainOnly_true_rgActive_noRestore() { // Faithful Gain Gate B
        assertFalse(
            "blockedByGainOnly=true + rgActive=true must NOT trigger restore-rebuild " +
                "(RG still active; float arm is still required)",
            shouldRestorePassthroughOnGainOff(blockedByGainOnly = true, rgActive = true),
        )
    }

    /**
     * Test 17: blockedByGainOnly=false + rgActive=false → no restore.
     *
     * The float arm is required for structural reasons independent of RG (resampling, DSP,
     * mono source, codec ineligible, or depth/format mismatch at COMMIT). Disabling RG does
     * NOT make passthrough achievable — a rebuild would simply re-land on the float arm,
     * causing an audible gap for no fidelity gain. No restore applicable.
     *
     * This is also the shape for a session that is already on the INTEGER arm (Arm 0):
     * [passthroughBlockedByGainOnly] is false on a confirmed-passthrough session (it is only
     * populated on disconfirmed sessions). The debounce re-check must NOT launch a spurious
     * rebuild on an already-passthrough session.
     */
    @Test
    fun blockedByGainOnly_false_rgInactive_noRestore() { // Faithful Gain Gate B
        assertFalse(
            "blockedByGainOnly=false + rgActive=false must NOT trigger restore-rebuild " +
                "(float arm required for structural reasons, or session already on integer arm; " +
                "RG-off does not enable passthrough)",
            shouldRestorePassthroughOnGainOff(blockedByGainOnly = false, rgActive = false),
        )
    }

    /**
     * Test 18: blockedByGainOnly=false + rgActive=true → no restore.
     *
     * The float arm is required for structural reasons AND RG is active. No restore
     * applicable regardless. Belt-and-suspenders: this must never trigger a rebuild.
     */
    @Test
    fun blockedByGainOnly_false_rgActive_noRestore() { // Faithful Gain Gate B
        assertFalse(
            "blockedByGainOnly=false + rgActive=true must NOT trigger restore-rebuild",
            shouldRestorePassthroughOnGainOff(blockedByGainOnly = false, rgActive = true),
        )
    }

    // ════════════════════════════════════════════════════════════════════════════════════════
    // Faithful Gain Gate B — passthroughBlockedByGainOnly flag semantics proof
    // ════════════════════════════════════════════════════════════════════════════════════════
    //
    // Faithful Gain Gate B — remediation [P1]: Tests 19–25 previously called a LOCAL re-modelled
    // helper `computeBlockedByGainOnly`. Per Law XXV ("no re-modelled predicate"), that local
    // copy has been REMOVED. Tests now call the REAL extracted package-level function
    // [computePenitentPassthroughBlockedByGainOnly] (ResolvePassthroughSource.kt), which is
    // also the exact function [HereticalSessionFactory.createForPenitent] calls at COMMIT.
    // Any divergence between factory and test is now structurally impossible.

    /**
     * Test 19: RG-active, otherwise-eligible stereo 16-bit integer source → flag MUST be true.
     *
     * The canonical Gate B trigger: libFLAC 44.1k/16-bit stereo, HAL realized 44.1k/S16_LE,
     * RG is active. All structural conditions hold; RG is the sole failing condition.
     * [passthroughBlockedByGainOnly] must be true so Gate B's restore-rebuild fires on RG-off.
     */
    @Test
    fun rgActive_eligibleStereoIntegerSource_flagTrue() { // Faithful Gain Gate B
        val result = computePenitentPassthroughBlockedByGainOnly(
            effectivePassthrough     = false,   // disconfirmed (RG blocked it)
            rgActive                 = true,    // the sole blocker
            dspActive                = false,
            selectorPassthrough      = true,    // selector pre-qualified
            isIntegerEligibleDecoder = true,    // libFLAC or FFmpeg integer-eligible
            decodedChannelCount      = 2,       // stereo
            realizedSampleRateHz     = 44_100,  // HAL honored the source rate
            decodedSampleRateHz      = 44_100,
            realizedIsIntegerFormat  = true,    // HAL is integer (S16_LE)
            realizedBpf              = 4,       // 2 ch × 2 bytes/sample = 4
            sourceBpf                = 4,       // libFLAC: 2 ch × 2 bytes/sample
        )
        assertTrue(
            "RG-active + all other conditions met must set passthroughBlockedByGainOnly=true " +
                "(Gate B restore-rebuild must fire when RG is subsequently disabled)",
            result,
        )
    }

    /**
     * Test 20: confirmed-passthrough session → flag MUST be false.
     *
     * On a confirmed-passthrough (Arm 0) session, effectivePassthrough=true. The flag is
     * false by definition — no restore needed (already on the integer arm).
     */
    @Test
    fun confirmedPassthrough_flagFalse() { // Faithful Gain Gate B
        val result = computePenitentPassthroughBlockedByGainOnly(
            effectivePassthrough     = true,    // already passthrough — no float arm
            rgActive                 = false,   // RG inactive on passthrough session
            dspActive                = false,
            selectorPassthrough      = true,
            isIntegerEligibleDecoder = true,
            decodedChannelCount      = 2,
            realizedSampleRateHz     = 48_000,
            decodedSampleRateHz      = 48_000,
            realizedIsIntegerFormat  = true,
            realizedBpf              = 4,
            sourceBpf                = 4,
        )
        assertFalse(
            "confirmed-passthrough session must NOT set passthroughBlockedByGainOnly " +
                "(already on Arm 0; no restore needed)",
            result,
        )
    }

    /**
     * Test 21: DSP active → flag MUST be false.
     *
     * DSP compels the float arm regardless of RG. Disabling RG would NOT restore passthrough
     * (DSP is still structurally required). A rebuild would re-land on the float arm.
     */
    @Test
    fun dspActive_flagFalse() { // Faithful Gain Gate B
        val result = computePenitentPassthroughBlockedByGainOnly(
            effectivePassthrough     = false,
            rgActive                 = true,
            dspActive                = true,    // DSP is a structural blocker
            selectorPassthrough      = false,   // SinkSelector chose float for DSP
            isIntegerEligibleDecoder = true,
            decodedChannelCount      = 2,
            realizedSampleRateHz     = 48_000,
            decodedSampleRateHz      = 48_000,
            realizedIsIntegerFormat  = true,
            realizedBpf              = 4,
            sourceBpf                = 4,
        )
        assertFalse(
            "DSP-active session must NOT set passthroughBlockedByGainOnly " +
                "(DSP is a structural blocker; RG-off does NOT restore passthrough)",
            result,
        )
    }

    /**
     * Test 22: mono source (decodedChannelCount != 2) → flag MUST be false.
     *
     * Mono needs duplication (channel conform). Passthrough requires stereo. Disabling RG
     * does NOT enable passthrough for a mono source.
     */
    @Test
    fun monoSource_flagFalse() { // Faithful Gain Gate B
        val result = computePenitentPassthroughBlockedByGainOnly(
            effectivePassthrough     = false,
            rgActive                 = true,
            dspActive                = false,
            selectorPassthrough      = false,   // SinkSelector: channelCount==1 is not passthrough-eligible
            isIntegerEligibleDecoder = true,
            decodedChannelCount      = 1,       // mono — structural blocker
            realizedSampleRateHz     = 48_000,
            decodedSampleRateHz      = 48_000,
            realizedIsIntegerFormat  = true,
            realizedBpf              = 4,
            sourceBpf                = 4,
        )
        assertFalse(
            "mono source (decodedChannelCount=1) must NOT set passthroughBlockedByGainOnly " +
                "(mono needs channel conform; RG-off does NOT restore passthrough)",
            result,
        )
    }

    /**
     * Test 23: rate mismatch (HAL realized a different rate) → flag MUST be false.
     *
     * Resampling is a structural blocker. Disabling RG does NOT restore passthrough when
     * the HAL cannot serve the source rate.
     */
    @Test
    fun rateMismatch_flagFalse() { // Faithful Gain Gate B
        val result = computePenitentPassthroughBlockedByGainOnly(
            effectivePassthrough     = false,
            rgActive                 = true,
            dspActive                = false,
            selectorPassthrough      = true,    // selector was willing; HAL diverged at COMMIT
            isIntegerEligibleDecoder = true,
            decodedChannelCount      = 2,
            realizedSampleRateHz     = 48_000,  // HAL reported 48k
            decodedSampleRateHz      = 44_100,  // source is 44.1k — MISMATCH → resampling required
            realizedIsIntegerFormat  = true,
            realizedBpf              = 4,
            sourceBpf                = 4,
        )
        assertFalse(
            "rate mismatch must NOT set passthroughBlockedByGainOnly " +
                "(resampling is required regardless of RG; restoring passthrough is impossible)",
            result,
        )
    }

    /**
     * Test 24: float HAL realization (realizedIsIntegerFormat=false) → flag MUST be false.
     *
     * HAL realized a float format. The session is on the float arm for an HAL-architecture
     * reason. Disabling RG does NOT change the HAL's realized format.
     */
    @Test
    fun floatHalRealization_flagFalse() { // Faithful Gain Gate B
        val result = computePenitentPassthroughBlockedByGainOnly(
            effectivePassthrough     = false,
            rgActive                 = true,
            dspActive                = false,
            selectorPassthrough      = true,
            isIntegerEligibleDecoder = true,
            decodedChannelCount      = 2,
            realizedSampleRateHz     = 48_000,
            decodedSampleRateHz      = 48_000,
            realizedIsIntegerFormat  = false,   // HAL realized PCM_FLOAT — structural blocker
            realizedBpf              = 8,       // 2ch × 4 bytes (float)
            sourceBpf                = 4,
        )
        assertFalse(
            "float HAL realization must NOT set passthroughBlockedByGainOnly " +
                "(HAL format is structural; RG-off does NOT change realized format)",
            result,
        )
    }

    /**
     * Test 25: RG inactive at COMMIT on an otherwise-eligible source → flag MUST be false.
     *
     * If RG was NOT active at COMMIT, the COMMIT gate would have CONFIRMED passthrough
     * (effectivePassthrough=true). So a session with rgActive=false AND effectivePassthrough=false
     * has a different structural blocker (or was disconfirmed for a codec/rate/depth reason).
     * This combination cannot arise from the "solely RG" path — the flag must be false.
     */
    @Test
    fun rgInactiveAtCommit_flagFalse() { // Faithful Gain Gate B
        val result = computePenitentPassthroughBlockedByGainOnly(
            effectivePassthrough     = false,
            rgActive                 = false,   // RG was NOT the blocker; some other condition failed
            dspActive                = false,
            selectorPassthrough      = true,
            isIntegerEligibleDecoder = true,
            decodedChannelCount      = 2,
            realizedSampleRateHz     = 48_000,
            decodedSampleRateHz      = 48_000,
            realizedIsIntegerFormat  = true,
            realizedBpf              = 4,
            sourceBpf                = 4,
        )
        assertFalse(
            "rgActive=false at COMMIT must NOT set passthroughBlockedByGainOnly " +
                "(RG was not the blocker; other condition caused disconfirm)",
            result,
        )
    }

    // ════════════════════════════════════════════════════════════════════════════════════════
    // Rite of the Native Petition Gate C — shouldRebuildForRg PenitentNative (SHARED-native) arm
    // ════════════════════════════════════════════════════════════════════════════════════════
    //
    // TA1 (what tested): calls the REAL package-level [shouldRebuildForRg] with the new
    //   [HereticalPosture.PenitentNative] variant (the SHARED-native tier the Native Petition
    //   added) across the three decisive combinations.
    // TA2 (user-observable behavior protected): when a track plays natively on a SHARED stream
    //   (PenitentNative, no Engine transform) and the listener enables ReplayGain mid-session, the
    //   gain must actually apply — a SHARED-native passthrough wires no gain stage at construction,
    //   so without this rebuild the listener would enable RG and hear NO loudness change (a silent
    //   no-op). The rebuild relands on the float arm where the gain stage is wired.
    // TA3 (semantics preserved): both PENITENT passthrough tiers (PenitentGranted EXCLUSIVE,
    //   PenitentNative SHARED) are Arm-0 markers when transformation==null; the §C2 truth-witness
    //   rule (do not re-emit replayGainActive=true on a session whose gain stage is unwired)
    //   applies identically to both. Native Petition campaign §III Gate B (RG-rebuild coverage).

    /**
     * Test 26: PenitentNative(transformation=null) + rgActive=true → MUST rebuild (SHARED-native Arm 0).
     *
     * The SHARED-native sibling of Test 1. A native-rate SHARED passthrough has no gain stage; pushing
     * a null no-op gain + re-emitting replayGainActive=true would be a §C2 lie. Rebuild is the only
     * truthful action.
     */
    @Test
    fun penitentNative_nullTransformation_rgActive_mustRebuild() {
        val posture = HereticalPosture.PenitentNative(transformation = null)
        assertTrue(
            "PenitentNative(null) + rgActive=true MUST trigger rebuild " +
                "(SHARED-native Arm 0 has no gain stage; emitting replayGainActive=true without rebuild " +
                "drops the gain silently — a §C2 lie)",
            shouldRebuildForRg(posture = posture, rgActive = true),
        )
    }

    /**
     * Test 27: PenitentNative(transformation=null) + rgActive=false → no rebuild.
     *
     * The SHARED-native passthrough is already the correct arm when RG is off. No rebuild; the OFF
     * direction / debounce re-check returns false here (mirrors Test 7 for the EXCLUSIVE tier).
     */
    @Test
    fun penitentNative_nullTransformation_rgInactive_noRebuild() {
        val posture = HereticalPosture.PenitentNative(transformation = null)
        assertFalse(
            "PenitentNative(null) + rgActive=false must NOT trigger rebuild " +
                "(SHARED-native passthrough is the correct arm when RG is off)",
            shouldRebuildForRg(posture = posture, rgActive = false),
        )
    }

    /**
     * Test 28: PenitentNative(non-null transformation) + rgActive=true → no rebuild.
     *
     * A non-null transformation means the SHARED-native session is already on the float arm
     * (Resample / Repack / DSP) — the gain stage IS wired; the live AtomicReference push applies.
     * No rebuild needed (mirrors Tests 2–4 for the EXCLUSIVE tier).
     */
    @Test
    fun penitentNative_nonNullTransformation_rgActive_noRebuild() {
        val posture = HereticalPosture.PenitentNative(
            transformation = Transformation.Resample(sourceRate = 96_000, targetRate = 48_000)
        )
        assertFalse(
            "PenitentNative(Resample) + rgActive=true must NOT trigger rebuild " +
                "(float arm; gain stage is wired; live push applies)",
            shouldRebuildForRg(posture = posture, rgActive = true),
        )
    }
}
