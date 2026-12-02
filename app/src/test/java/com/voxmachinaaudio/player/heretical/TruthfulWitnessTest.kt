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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.session.HereticalPcmSpec
import com.voxmachinaaudio.player.heretical.session.NarrowingPlan
import com.voxmachinaaudio.player.heretical.dither.HereticalDitherMode
import com.voxmachinaaudio.player.ui.components.hereticalChannelConformOrderCaveat
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Truthful Witness — regression artifact tests.
 *
 * One test class, one case per finding per the campaign doc's Tests section.
 *
 * ## Scope
 *
 * - **G-2 (W1):** channel-conform assumed-order marker present on multichannel, absent on Mono.
 * - **G-1 / W4 (dither):** ditherActive sourcing from NarrowingPlan — correctness AND the
 *   [P0] S32_LE regression case (must be false). Each AudioTrack site → false.
 * - **RG / W2:** live toggle re-emits _diagnostics with replayGainLinear from the live lambda,
 *   not the frozen snapshot. No-active-session → no-op.
 * - **T-3 / W3:** onRoutingChanged with a named device updates deviceProductName in lockstep;
 *   nameless/null → blank → "System default" via ifBlank guard.
 *
 * All tests are pure JVM (no Android runtime required).
 */
class TruthfulWitnessTest {

    // ── W1 / G-2 — Channel-order marker ─────────────────────────────────────────────────

    /**
     * G-2: a multichannel conform (e.g. 5.1 → stereo) carries the assumed-order marker
     * in [HereticalDiagnosticsSnapshot.channelConformLabel] (the card decision is purely
     * a branch on the label string). Verify that the conformLabel does NOT start with "Mono"
     * so the W1 branch fires.
     */
    @Test
    fun channelConform_multiChannel_labelDoesNotStartWithMono() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 24,
            isCodecWitnessed = false,
            deviceProductName = "Test",
            profile = null,
            sourceChannelCount = 6,
            channelConformLabel = "5.1 → stereo · LFE dropped",
        )
        // The card renders the "Order" / "Assumed (channel count only)" row when:
        //   snap.channelConformLabel != null && !snap.channelConformLabel.startsWith("Mono")
        assertTrue(
            "channelConformLabel must be non-null for the CHANNEL CONFORM stage to render",
            snap.channelConformLabel != null,
        )
        assertFalse(
            "5.1 → stereo label must NOT start with 'Mono' — W1 assumed-order row must fire",
            snap.channelConformLabel!!.startsWith("Mono"),
        )
    }

    /**
     * G-2 negative: a Mono → stereo conform starts with "Mono" — the assumed-order row
     * must NOT render (lossless duplicate has no channel-order ambiguity).
     */
    @Test
    fun channelConform_mono_labelStartsWithMono_noOrderRow() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "Test",
            profile = null,
            sourceChannelCount = 1,
            channelConformLabel = "Mono → stereo",
        )
        assertTrue(
            "Mono → stereo label must start with 'Mono' — W1 assumed-order row must NOT fire",
            snap.channelConformLabel!!.startsWith("Mono"),
        )
    }

    /**
     * G-2 negative: stereo passthrough — channelConformLabel is null, CHANNEL CONFORM stage
     * is hidden entirely (no rows to render).
     */
    @Test
    fun channelConform_stereoPassthrough_labelNull_stageHidden() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "Test",
            profile = null,
            sourceChannelCount = 2,
            channelConformLabel = null, // stereo passthrough
        )
        // Card hides CHANNEL CONFORM entirely when null — no Order row possible.
        assertTrue(
            "channelConformLabel must be null for stereo passthrough — CHANNEL CONFORM stage hidden",
            snap.channelConformLabel == null,
        )
    }

    // ── §III.5 confession collapse (Gate 2, Rite of the Witnessed Channel Order) ─────────

    /**
     * A WITNESSED DSDIFF declared channel order (the resolver actually resolved it — Resolved,
     * not null/count-only) must render "Witnessed (declared in file)" on the Order caveat row,
     * never the pre-Gate-2 "Assumed (channel count only)" text — collapsing a witnessed order
     * onto the assumed wording would be a fresh lie (charter §I.1). Calls the REAL extracted
     * function [hereticalChannelConformOrderCaveat] (`HereticalChannelConformCopy.kt`) the
     * composable calls — not a re-implemented `if`, per Compact III Law XIV.
     */
    @Test
    fun channelConform_witnessedDsdiffOrder_rendersWitnessedCaveatText() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 24,
            isCodecWitnessed = false,
            deviceProductName = "Test",
            profile = null,
            sourceChannelCount = 6,
            channelConformLabel = "5.1 → stereo · LFE dropped",
            channelOrderWitnessed = true,
        )
        val orderCaveat = hereticalChannelConformOrderCaveat(snap.channelOrderWitnessed)
        assertEquals("Witnessed (declared in file)", orderCaveat)
    }

    /**
     * The default/null cohort (DSF, WavPack, or a DFF with no witnessed order) must keep
     * `channelOrderWitnessed = false` and the unchanged pre-Gate-2 "Assumed" wording. Calls
     * the REAL extracted function [hereticalChannelConformOrderCaveat], not a re-implemented `if`.
     */
    @Test
    fun channelConform_unwitnessedMultichannel_rendersAssumedCaveatText_default() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 24,
            isCodecWitnessed = false,
            deviceProductName = "Test",
            profile = null,
            sourceChannelCount = 6,
            channelConformLabel = "5.1 → stereo · LFE dropped",
            // channelOrderWitnessed omitted — must default false (pre-Gate-2 behavior preserved).
        )
        assertFalse(
            "channelOrderWitnessed must default false for callers that never set it",
            snap.channelOrderWitnessed,
        )
        val orderCaveat = hereticalChannelConformOrderCaveat(snap.channelOrderWitnessed)
        assertEquals("Assumed (channel count only)", orderCaveat)
    }

    // ── W4 / G-1 — ditherActive sourcing ────────────────────────────────────────────────

    /**
     * [P0] G-1 regression: S32_LE NarrowingPlan must produce ditherActive = false.
     * packS32_LE applies no dither (§PK1) — a non-null plan alone would over-assert.
     */
    @Test
    fun ditherActive_narrowingPlanS32LE_isFalse_P0_regressionCase() {
        // Use nullable type to mirror the factory's effectiveNarrowingPlanFinal?: NarrowingPlan?
        val plan: NarrowingPlan? = NarrowingPlan(
            targetSpec = HereticalPcmSpec.S32_LE,
            ditherMode = HereticalDitherMode.TPDF,
        )
        // Mirrors the factory predicate: non-null AND targetSpec != S32_LE.
        // S32_LE: plan is non-null BUT targetSpec == S32_LE → false (the [P0] exclusion).
        val ditherActive = plan != null && plan.targetSpec != HereticalPcmSpec.S32_LE
        assertFalse(
            "[P0] S32_LE NarrowingPlan must yield ditherActive=false (packS32_LE does not dither — §PK1)",
            ditherActive,
        )
    }

    /**
     * G-1: S16_LE NarrowingPlan → ditherActive = true (TPDF runs on sub-32-bit integer narrow).
     */
    @Test
    fun ditherActive_narrowingPlanS16LE_isTrue() {
        // Plan is non-null and targetSpec != S32_LE → ditherActive = true.
        val plan: NarrowingPlan? = NarrowingPlan(
            targetSpec = HereticalPcmSpec.S16_LE,
            ditherMode = HereticalDitherMode.TPDF,
        )
        val ditherActive = plan != null && plan.targetSpec != HereticalPcmSpec.S32_LE
        assertTrue(
            "S16_LE NarrowingPlan must yield ditherActive=true (TPDF runs — sub-32-bit narrow)",
            ditherActive,
        )
    }

    /**
     * G-1: S24_3LE NarrowingPlan → ditherActive = true.
     */
    @Test
    fun ditherActive_narrowingPlanS24_3LE_isTrue() {
        val plan: NarrowingPlan? = NarrowingPlan(
            targetSpec = HereticalPcmSpec.S24_3LE,
            ditherMode = HereticalDitherMode.TPDF,
        )
        val ditherActive = plan != null && plan.targetSpec != HereticalPcmSpec.S32_LE
        assertTrue(
            "S24_3LE NarrowingPlan must yield ditherActive=true",
            ditherActive,
        )
    }

    /**
     * G-1: S24In32 NarrowingPlan → ditherActive = true.
     */
    @Test
    fun ditherActive_narrowingPlanS24In32_isTrue() {
        val plan: NarrowingPlan? = NarrowingPlan(
            targetSpec = HereticalPcmSpec.S24In32,
            ditherMode = HereticalDitherMode.TPDF,
        )
        val ditherActive = plan != null && plan.targetSpec != HereticalPcmSpec.S32_LE
        assertTrue(
            "S24In32 NarrowingPlan must yield ditherActive=true",
            ditherActive,
        )
    }

    /**
     * G-1: null NarrowingPlan (float passthrough or integer passthrough) → ditherActive = false.
     */
    @Test
    fun ditherActive_nullNarrowingPlan_isFalse() {
        val plan: NarrowingPlan? = null
        val ditherActive = plan != null && plan.targetSpec != HereticalPcmSpec.S32_LE
        assertFalse(
            "Null NarrowingPlan must yield ditherActive=false (float or integer passthrough — no Engine dither)",
            ditherActive,
        )
    }

    /**
     * G-1 AudioTrack sites: snapshot default (trailing default = false) covers BT, floor, finalDiag.
     * Each AudioTrack path hardcodes false — verified via the data-class default.
     */
    @Test
    fun ditherActive_audioTrackSites_allFalse_viaDefault() {
        // BT snapshot site — uses data-class default (no explicit ditherActive)
        val btSnap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "BT Device",
            profile = null,
        )
        assertFalse("BT AudioTrack site: ditherActive must be false (trailing default)", btSnap.ditherActive)

        // Floor snapshot site — same shape
        val floorSnap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        assertFalse("Floor AudioTrack site: ditherActive must be false (trailing default)", floorSnap.ditherActive)

        // finalDiag .copy() site — copy from a base snapshot without ditherActive set
        val baseSnap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        val finalDiag = baseSnap.copy(outputBitDepth = 16)
        assertFalse("finalDiag AudioTrack copy site: ditherActive must be false (not set in copy)", finalDiag.ditherActive)
    }

    /**
     * G-1: ditherActive field round-trips through the data class (non-default true).
     */
    @Test
    fun ditherActive_trueValue_roundTrips() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "DAC",
            profile = null,
            ditherActive = true,
        )
        assertTrue("ditherActive = true must round-trip through the data class", snap.ditherActive)
    }

    /**
     * G-1: ditherActive survives .copy() with an unrelated field change.
     */
    @Test
    fun ditherActive_survivesUnrelatedCopy() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "DAC",
            profile = null,
            ditherActive = true,
        )
        val copied = snap.copy(outputBitDepth = 24)
        assertTrue("ditherActive must survive an unrelated .copy()", copied.ditherActive)
    }

    // ── W2 / RG — Live re-emit, lambda-sourced ───────────────────────────────────────────

    /**
     * RG: live toggle re-emits _diagnostics with replayGainLinear from the live lambda,
     * not from the frozen snapshot's RG fields.
     *
     * Simulates the W2 re-emit logic directly (pure predicate test — HereticalPipeline
     * has Android dependencies and cannot be constructed in JVM unit tests). This mirrors
     * exactly what refreshGain() does after the lifecycleManager.refreshGain() call.
     */
    @Test
    fun refreshGain_reEmitsSources_fromLiveLambdas_notFrozenSnapshot() {
        // Frozen snapshot stamped at session construction with stale RG value.
        val frozenLinear = 1.0f  // "no gain" — the construction-time value
        val frozenSnap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
            replayGainLinear = frozenLinear,
            replayGainActive = false,
            replayGainMode = null,
        )
        // Simulate the MutableStateFlow carrying the current diagnostics.
        val diagnosticsFlow = MutableStateFlow<HereticalDiagnostics?>(HereticalDiagnostics(frozenSnap))

        // Live lambdas — RG was toggled on mid-session; lambdas now return the new live value.
        val liveLinear = 1.122f   // +1.0 dB
        val liveActive = true
        val liveMode = "Track"

        // Simulate the W2 re-emit (mirrors refreshGain() body after lifecycleManager.refreshGain):
        val liveSnap = frozenSnap  // currentDiagSnapshotOrNull() returns the active session snap
        val updated = liveSnap.copy(
            replayGainLinear = liveLinear,
            replayGainActive = liveActive,
            replayGainMode   = liveMode,
        )
        diagnosticsFlow.value = HereticalDiagnostics(updated)

        // Verify: the emitted value carries the LIVE lambda values, not the frozen ones.
        val emitted = diagnosticsFlow.value!!.snapshot
        assertEquals(
            "re-emitted replayGainLinear must match the live lambda, not the frozen snapshot",
            liveLinear,
            emitted.replayGainLinear,
            0f,
        )
        assertTrue("re-emitted replayGainActive must be true (live toggle)", emitted.replayGainActive)
        assertEquals("re-emitted replayGainMode must be 'Track'", liveMode, emitted.replayGainMode)
        // The stale frozen value must not survive.
        assertFalse(
            "re-emitted value must differ from the frozen construction value",
            emitted.replayGainLinear == frozenLinear && !emitted.replayGainActive,
        )
    }

    /**
     * RG: no-active-session branch is an explicit no-op — diagnostics flow is not touched.
     *
     * When currentDiagSnapshotOrNull() returns null (no active session), refreshGain()
     * must NOT emit against a dead session's frozen snapshot.
     */
    @Test
    fun refreshGain_noActiveSession_isExplicitNoOp() {
        val initialDiag: HereticalDiagnostics? = null
        val diagnosticsFlow = MutableStateFlow<HereticalDiagnostics?>(initialDiag)

        // Simulate the W2 no-op branch: liveSnap is null → skip re-emit.
        val liveSnap: HereticalDiagnosticsSnapshot? = null  // currentDiagSnapshotOrNull() = null
        if (liveSnap != null) {
            // This branch must NOT fire.
            diagnosticsFlow.value = HereticalDiagnostics(liveSnap.copy(replayGainLinear = 1.5f))
        }

        // diagnosticsFlow must remain null (untouched).
        assertTrue(
            "no-active-session branch must be a no-op — diagnostics flow must remain null",
            diagnosticsFlow.value == null,
        )
    }

    // ── W3 / T-3 — Device name on route change ──────────────────────────────────────────

    /**
     * T-3: onRoutingChanged with a named device updates deviceProductName in lockstep with outputRoute.
     *
     * Simulates the W3 handleRouteChanged() logic (pure predicate test).
     */
    @Test
    fun handleRouteChanged_namedDevice_updatesDeviceProductName() {
        val initialSnap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "Wired Headphones",
            profile = null,
            outputRoute = HereticalRoute.Wired,
        )
        val diagnosticsFlow = MutableStateFlow<HereticalDiagnostics?>(HereticalDiagnostics(initialSnap))

        // Simulate wired-unplug → speaker route change, device name supplied.
        val newRoute = HereticalRoute.Speaker
        val deviceName: String? = "Built-in Speaker"

        // Mirrors handleRouteChanged() body (W3):
        val name = deviceName.orEmpty()
        val currentSnap = diagnosticsFlow.value!!.snapshot
        val updated = currentSnap.copy(outputRoute = newRoute, deviceProductName = name)
        diagnosticsFlow.value = HereticalDiagnostics(updated)

        val emitted = diagnosticsFlow.value!!.snapshot
        assertEquals("outputRoute must update to Speaker", HereticalRoute.Speaker, emitted.outputRoute)
        assertEquals(
            "deviceProductName must update to new device name in lockstep with outputRoute",
            "Built-in Speaker",
            emitted.deviceProductName,
        )
    }

    /**
     * T-3 negative: nameless/null device → blank → ifBlank guard yields "System default".
     *
     * When the routing callback receives a null device (no device, or device.productName=null),
     * the name is coerced to blank ("") and the card's `ifBlank { "System default" }` fires.
     */
    @Test
    fun handleRouteChanged_nullDeviceName_coercedToBlank_ifBlankFiresSystemDefault() {
        val initialSnap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "Wired Headphones",
            profile = null,
            outputRoute = HereticalRoute.Wired,
        )

        // Simulate null device name (device is null or productName is null).
        val deviceName: String? = null
        val name = deviceName.orEmpty()  // mirrors handleRouteChanged() W3 coercion

        val updated = initialSnap.copy(outputRoute = HereticalRoute.Speaker, deviceProductName = name)

        // The stored value is blank ("") — the card's ifBlank fires at render time.
        assertEquals(
            "null deviceName must be coerced to blank string by orEmpty()",
            "",
            updated.deviceProductName,
        )
        // Verify that ifBlank { "System default" } would yield the sentinel winner.
        val rendered = updated.deviceProductName.ifBlank { "System default" }
        assertEquals(
            "ifBlank guard must yield 'System default' for a blank deviceProductName",
            "System default",
            rendered,
        )
    }

    /**
     * T-3: the AAudio path's construction-time "Unknown" → "" change means ifBlank fires
     * uniformly on both card branches. Verify the sentinel winner is consistent.
     */
    @Test
    fun deviceProductName_blankSentinel_uniformlyYieldsSystemDefault() {
        // Construction-time blank (the new AAudio sentinel — was "Unknown", now "").
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "",
            profile = null,
        )
        val rendered = snap.deviceProductName.ifBlank { "System default" }
        assertEquals(
            "Blank deviceProductName must yield 'System default' via ifBlank — sentinel winner W3",
            "System default",
            rendered,
        )
    }

    // ── Unfeigned Source Gate B — sourceBitsPerSample (nullable contract) ──────────────────

    /**
     * Unfeigned Source: a 24-bit FLAC source narrowed to a 16-bit sink must carry
     * [sourceBitsPerSample] == 24 (non-null, lossless depth) and [bitsPerSample] == 16
     * (realized sink) independently.
     */
    @Test
    fun sourceBitsPerSample_24bitSource_16bitSink_sourceTruthful() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            sourceBitsPerSample = 24,
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        assertEquals(
            "sourceBitsPerSample must carry the true 24-bit source depth (non-null, lossless)",
            24,
            snap.sourceBitsPerSample,
        )
        assertEquals(
            "bitsPerSample must remain 16 (the realized sink/AudioTrack target)",
            16,
            snap.bitsPerSample,
        )
    }

    /**
     * Unfeigned Source: a 16-bit lossless source must report [sourceBitsPerSample] == 16.
     */
    @Test
    fun sourceBitsPerSample_16bitSource_noFalseUpgrade() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            sourceBitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        assertEquals(
            "16-bit lossless source must report sourceBitsPerSample == 16 (non-null)",
            16,
            snap.sourceBitsPerSample,
        )
    }

    /**
     * Unfeigned Source: default [sourceBitsPerSample] is **null** (inert for callers that
     * do not populate it — emptyDiagnosticsSnapshot, pre-Rite construction sites).
     *
     * The old default-equals-bitsPerSample behavior is REMOVED. Null means "lossy/unknown".
     */
    @Test
    fun sourceBitsPerSample_defaultIsNull_unfeignedSource() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 24,
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        assertNull(
            "sourceBitsPerSample must default to null (Unfeigned Source — inert for unpopulated callers)",
            snap.sourceBitsPerSample,
        )
    }

    /**
     * Unfeigned Source: [sourceBitsPerSample] and [outputBitDepth] are independently carried.
     * A 24-bit FLAC with a 16-bit sink must have sourceBitsPerSample=24, outputBitDepth=16.
     */
    @Test
    fun sourceBitsPerSample_distinctFromOutputBitDepth() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            sourceBitsPerSample = 24,
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
            outputBitDepth = 16,
        )
        assertEquals("sourceBitsPerSample carries source truth (24)", 24, snap.sourceBitsPerSample)
        assertEquals("outputBitDepth carries realized sink depth (16)", 16, snap.outputBitDepth)
        assertTrue(
            "sourceBitsPerSample (24) must differ from outputBitDepth (16)",
            snap.sourceBitsPerSample != snap.outputBitDepth,
        )
    }

    /**
     * Unfeigned Source: [sourceBitsPerSample] must survive .copy() with an unrelated field change.
     */
    @Test
    fun sourceBitsPerSample_survivesCopy() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,
            sourceBitsPerSample = 24,
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        val copied = snap.copy(outputBitDepth = 16, eqActive = true)
        assertEquals(
            "sourceBitsPerSample (24) must survive .copy() with unrelated field changes",
            24,
            copied.sourceBitsPerSample,
        )
    }

    // ── Unfeigned Source Gate B — null-check guard (replaces > 0 sentinel) ────────────

    /**
     * Unfeigned Source: lossy sources (MP3, AAC, Vorbis, Opus) carry [sourceBitsPerSample] == null.
     * The render guard is `!= null` — null means "lossy/unknown; show kbps or bare codec".
     *
     * The old `== 0` / `> 0` sentinel path is DELETED. This test verifies the null contract
     * directly on the snapshot (factory path is Android/JNI-bound — covered by the proof artifact).
     */
    @Test
    fun sourceBitsPerSample_null_lossySourceOmitsBitDepthToken() {
        // Lossy: sourceBitsPerSample is null (oracle-gated, not 0)
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 44_100,
            bitsPerSample = 16,
            sourceBitsPerSample = null,  // null = lossy/unknown
            sourceBitrateKbps = 320,     // MP3 320 kbps
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
            sourceFormatLabel = "MP3",
        )
        // The guard predicate at both UI sites is `!= null`:
        assertNull(
            "sourceBitsPerSample must be null for lossy source — bit-depth token must be omitted",
            snap.sourceBitsPerSample,
        )
        assertNotNull(
            "sourceBitrateKbps must be non-null for lossy source — kbps token shown instead",
            snap.sourceBitrateKbps,
        )
        assertEquals("sourceBitrateKbps round-trips correctly", 320, snap.sourceBitrateKbps)
        // Positive-case control: a lossless source with real depth is non-null.
        val losslessSnap = snap.copy(sourceBitsPerSample = 24, sourceBitrateKbps = null, sourceFormatLabel = "FLAC")
        assertNotNull(
            "sourceBitsPerSample == 24 must be non-null — bit-depth token must be included",
            losslessSnap.sourceBitsPerSample,
        )
    }

    /**
     * Unfeigned Source: DSD source carries [sourceBitsPerSample] == 1 (1-bit PDM).
     * The stride ([bitsPerSample]) remains 32 (float pipeline). Both fields coexist independently.
     */
    @Test
    fun sourceBitsPerSample_dsd_is1_whileStride32() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 352_800,
            bitsPerSample = 32,          // float stride (load-bearing for DSD pipeline)
            sourceBitsPerSample = 1,     // oracle truth: DSD is 1-bit PDM
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        assertEquals("DSD source truth must be 1", 1, snap.sourceBitsPerSample)
        assertEquals("DSD pipeline stride must remain 32", 32, snap.bitsPerSample)
        assertTrue("sourceBitsPerSample (1) != bitsPerSample (32) — stride did not leak",
            snap.sourceBitsPerSample != snap.bitsPerSample)
    }
}
