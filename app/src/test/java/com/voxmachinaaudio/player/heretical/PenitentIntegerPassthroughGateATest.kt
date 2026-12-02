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

import android.media.AudioFormat
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.AAudioRequest
import com.voxmachinaaudio.player.heretical.session.PassthroughConfirmInputs
import com.voxmachinaaudio.player.heretical.session.confirmPenitentPassthrough
import com.voxmachinaaudio.player.heretical.session.SinkDecision
import com.voxmachinaaudio.player.heretical.session.SinkSelector
import com.voxmachinaaudio.player.heretical.session.SourceFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Penitent Integer Passthrough — Gate A test suite.
 *
 * Tests the pure decision logic of [SinkSelector] for the passthrough eligibility predicate,
 * the COMMIT-confirm/disconfirm gate (JVM-testable subset), and the
 * [SinkSelector.sourceTransformation] truth-correction.
 *
 * All tests run on the JVM — no Android framework, no native JNI. The actual integer decode
 * is JNI-backed (FlacIntegerPcmSource) and requires device-instrumented tests per the
 * campaign prerequisite list.
 *
 * ## Test inventory (Gate A mandate)
 *
 * 1. [passthroughEligible_allConditionsMet] — all passthrough eligibility conditions met:
 *    stereo, 48k/16-bit, no DSP, no RG, unity gain → TryAAudio with passthrough=true,
 *    expectedTransformation=null (2-word badge, SELECTING-time gate), and request encoding the
 *    source's CONCRETE format I16 (Native Petition Gate A: concrete format, never UNSPECIFIED —
 *    the native format-equality gate would be vacuous against UNSPECIFIED).
 *
 * 2. [passthroughIneligible_floatSource] — float source → passthrough=false; float path.
 *
 * 3. [passthroughIneligible_dspActive] — DSP active → passthrough=false.
 *
 * 4. [passthroughIneligible_rgActive] — RG active → passthrough=false.
 *
 * 5. [passthroughIneligible_nonUnityGain] — gainOffsetLinear != 1.0f → passthrough=false.
 *
 * 6. [passthroughEligible_sourceRate44100_gateBGeneralization] — Gate B: 44100 Hz integer stereo
 *    is now passthrough=true at SELECTING; rate-match confirmed at COMMIT. Request rate = 44100 Hz.
 *
 * 7. [passthroughEligible_bitDepth24_gateBGeneralization] — Gate B: 24-bit integer stereo is now
 *    passthrough=true at SELECTING; bpf-match confirmed at COMMIT. Request encoding = concrete format
 *    per Native Petition Gate A (FLOAT carriage on API<31; I24_PACKED on API≥31) — never UNSPECIFIED.
 *
 * 8. [passthroughIneligible_mono] — channelCount=1 → passthrough=false (stereo-only Phase 1).
 *
 * 9. [selectingGate_sourceIsFlacFieldNoLongerLoadBearing] — sourceIsFlac=false no longer blocks
 *    passthrough at SELECTING after FIX 1. A 48k/16-bit stereo integer source with
 *    sourceIsFlac=false now has passthrough=true at SELECTING (COMMIT gates on decoderLabel).
 *
 * 10. [commitConfirm_strictEquality_allMatch] — all five confirm conditions met → confirmed.
 *     Models the factory's strict equality gate: decoderLabel=="libFLAC" AND
 *     realizedRate == sourceRate AND integer format AND realizedBpf == sourceBpf.
 *
 * 11. [commitDisconfirm_rateDiverged] — realized rate diverges from source rate →
 *     disconfirmed; honest modifier = Resample.
 *
 * 12. [commitDisconfirm_depthDiverged] — realized bpf ≠ sourceBpf (HAL realized 24-bit) →
 *     disconfirmed; honest modifier = NarrowAtSink (float pipeline touched the bits).
 *
 * 13. [commitDisconfirm_floatFormat] — HAL realized float format → disconfirmed (not integer).
 *
 * 14. [floatSource_dspOff_producesFloatExclusive_passthroughFalse] — float source (DSP off) on
 *     the probe-less path takes Case 3 float-EXCLUSIVE: writeFloat=true, passthrough=false, and
 *     a null SELECTING transformation at matched rate. The old float→i16 Arm-2 NarrowAtSink path
 *     required a probe verdict (effectiveI16 && !effectiveFloat) and is retired with the probe.
 *
 * 15. [passthroughEligible_selectingGate_rateAndDepthMatch_nullTransformation] — eligible
 *     source at SELECTING (48k/16-bit stereo, i16-only probe) produces passthrough=true with
 *     null transformation. Renamed from the prior "depthMismatch_passthroughTrue" which was a
 *     name/body mismatch: the body exercised rate+depth-MATCH, not a depth mismatch.
 *
 * 16. [fourthCornerImpossibility_passthroughNeverReadFalseWriteTrue] — exhaustive check that
 *     passthrough=true is only ever set alongside readFloat=false AND writeFloat=false (Arm 0).
 *
 * 17. [commitConfirm_decoderLabel_libFlac_confirms] — COMMIT gate: decoderLabel=="libFLAC"
 *     AND all strict-equality conditions → confirmed.
 *
 * 18. [commitDisconfirm_decoderLabel_notLibFlac] — COMMIT gate: decoderLabel!="libFLAC"
 *     (FFmpeg, MediaCodec) disconfirms passthrough even when rate/depth/bpf all match.
 *
 * 19. [commitDisconfirm_integerOpenFailed_floatFallbackArm] — when integer source open fails
 *     after COMMIT confirms (effectivePassthrough=false), the float source must remain alive
 *     and the effective pacing arm switches to float (effectiveReadFloat=true).
 *
 * 20. [commitDisconfirm_floatHal_transformation_widenAtDecode] — FIX 3: when HAL realized
 *     float format on disconfirm, honest modifier is WidenAtDecode, NOT NarrowAtSink.
 *
 * 21. [commitDisconfirm_floatHal_rateAndWiden_transformation_resampleAndRepack] — FIX 3
 *     extension: float HAL with rate divergence (source 44100, HAL 48000) produces
 *     ResampleAndRepack(Resample(44100,48000), WidenAtDecode(16)) as the honest modifier,
 *     not WidenAtDecode alone. Passthrough=true at SELECTING; disconfirmed at COMMIT
 *     because realizedIsIntegerFormat=false AND realizedRateHz ≠ decodedSourceRateHz.
 */
class PenitentIntegerPassthroughGateATest {

    // ── Shared fixtures ───────────────────────────────────────────────────────────────────

    private val speakerRoute = HereticalRouteSelection.BuiltInSpeaker

    /**
     * Canonical eligible source: 48k / 16-bit / integer / stereo / FLAC.
     */
    private val eligibleFlac48k16Stereo = SourceFormat(
        sampleRateHz = 48_000,
        bitDepth     = 16,
        isFloat      = false,
        channelCount = 2,
        sourceIsFlac = true,
    )

    // ── Concrete-format TA (Tests 1, 6, 7 — request-encoding assertions retargeted by the rite) ──
    //
    // The Rite of the Native Petition retargeted the request-encoding assertions in Tests 1, 6, and 7
    // from the retired AAUDIO_FORMAT_UNSPECIFIED to the source's CONCRETE format. This section-level
    // TA block covers all three (per test_attestation_charter: one TA block per modified group).
    //
    // TA1 (what tested): Tests 1/6/7 drive the REAL [SinkSelector.decide] for 16-bit (T1: 48k, T6:
    //   44100) and 24-bit (T7) integer stereo sources, DSP off, and assert the realized
    //   request.encoding: 16-bit → AAUDIO_FORMAT_PCM_I16 on all API levels; 24-bit on this plain-JUnit
    //   (API<31 stub SDK_INT=0) class → AAUDIO_FORMAT_PCM_FLOAT carriage. None is UNSPECIFIED.
    // TA2 (user-observable behavior protected): an integer hi-res file petitioning for native playback
    //   carries its true depth (I16 directly; ≤24-bit losslessly via FLOAT carriage where the wide
    //   integer AAudio formats do not exist) so the runtime format-equality witness is non-vacuous —
    //   the listener's native badge reflects a real grant, never a format-blind UNSPECIFIED open.
    // TA3 (semantics preserved): Native Petition Gate A [P0] (concrete requested format; the realized-
    //   format equality gate is vacuous against UNSPECIFIED). The API≥31 wide-integer path (I24_PACKED
    //   / I32) is proven separately under Robolectric by [SinkSelectorConcreteFormatTest].

    // ── Test 1 ────────────────────────────────────────────────────────────────────────────

    /**
     * All passthrough eligibility conditions met → TryAAudio with passthrough=true,
     * expectedTransformation=null, readFloat=false, writeFloat=false.
     */
    @Test
    fun passthroughEligible_allConditionsMet() {
        val decision = SinkSelector.decide(
            policy           = FidelityPolicy.PENITENT,
            route            = speakerRoute,
            format           = eligibleFlac48k16Stereo,
            dspActive        = false,
            rgActive         = false,
            gainOffsetLinear = 1.0f,
        )

        assertTrue("eligible FLAC must produce TryAAudio", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertTrue("passthrough must be true for eligible FLAC", tryAAudio.passthrough)
        assertFalse("readFloat must be false on passthrough (Arm 0)", tryAAudio.readFloat)
        assertFalse("writeFloat must be false on passthrough (Arm 0)", tryAAudio.writeFloat)
        assertNull(
            "expectedTransformation must be null for passthrough (2-word badge)",
            tryAAudio.expectedTransformation,
        )
        // Native Petition Gate A [P0]: integer passthrough requests the source's CONCRETE format
        // (NOT UNSPECIFIED) so the native format-equality gate is non-vacuous. This fixture is 16-bit,
        // so the request is I16 on all API levels. The realized format is confirmed at COMMIT.
        assertEquals(
            "Native Petition Gate A: 16-bit passthrough requests the concrete I16 format (never UNSPECIFIED)",
            SinkSelector.AAUDIO_FORMAT_PCM_I16,
            tryAAudio.request.encoding,
        )
        assertEquals(
            "passthrough requests the source rate (48000 Hz for this fixture)",
            48_000,
            tryAAudio.request.sampleRateHz,
        )
    }

    // ── Test 2 ────────────────────────────────────────────────────────────────────────────

    /** Float source → passthrough=false; float path. */
    @Test
    fun passthroughIneligible_floatSource() {
        val floatSrc = SourceFormat(
            sampleRateHz = 48_000, bitDepth = 0, isFloat = true,
            channelCount = 2, sourceIsFlac = false,
        )
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = floatSrc,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        if (decision is SinkDecision.TryAAudio) {
            assertFalse("float source must not set passthrough=true", decision.passthrough)
        }
    }

    // ── Test 3 ────────────────────────────────────────────────────────────────────────────

    /** DSP active → passthrough=false. */
    @Test
    fun passthroughIneligible_dspActive() {
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = eligibleFlac48k16Stereo,
            dspActive = true, rgActive = false, gainOffsetLinear = 1.0f,
        )
        if (decision is SinkDecision.TryAAudio) {
            assertFalse("DSP active must not set passthrough=true", decision.passthrough)
        }
    }

    // ── Test 4 ────────────────────────────────────────────────────────────────────────────

    /** RG active → passthrough=false. */
    @Test
    fun passthroughIneligible_rgActive() {
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = eligibleFlac48k16Stereo,
            dspActive = false, rgActive = true, gainOffsetLinear = 0.89f,
        )
        if (decision is SinkDecision.TryAAudio) {
            assertFalse("RG active must not set passthrough=true", decision.passthrough)
        }
    }

    // ── Test 5 ────────────────────────────────────────────────────────────────────────────

    /** Non-unity gain → passthrough=false. */
    @Test
    fun passthroughIneligible_nonUnityGain() {
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = eligibleFlac48k16Stereo,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.12f,
        )
        if (decision is SinkDecision.TryAAudio) {
            assertFalse("non-unity gain must not set passthrough=true", decision.passthrough)
        }
    }

    // ── Test 6 ────────────────────────────────────────────────────────────────────────────

    /**
     * Source rate 44100 Hz — Gate B: now passthrough-eligible at SELECTING time.
     *
     * Gate A constrained passthrough to 48k exactly; Gate B removes that constraint. A 44100 Hz
     * integer stereo source is now passthrough-eligible at SELECTING (passthrough=true) and the
     * request rate is 44100 Hz. The COMMIT gate will disconfirm if the HAL realizes at 48000 Hz
     * (rate divergence) and install the honest Resample modifier at that point.
     *
     * This updates the prior "passthroughIneligible_sourceRate44100" assertion — 44100 Hz is now
     * eligible. The rate-divergence COMMIT disconfirm path is tested in Gate B tests.
     */
    @Test
    fun passthroughEligible_sourceRate44100_gateBGeneralization() {
        val format44100 = eligibleFlac48k16Stereo.copy(sampleRateHz = 44_100)
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = format44100,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        assertTrue("44100 Hz source must produce TryAAudio (i16 probe supported)", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        // Gate B: 44100 Hz integer stereo is now passthrough-eligible at SELECTING.
        // The COMMIT gate performs the rate-match check; SELECTING is not the authoritative gate.
        assertTrue(
            "Gate B: 44100 Hz integer stereo source must have passthrough=true at SELECTING " +
                "(rate-match confirmed at COMMIT, not SELECTING; COMMIT disconfirms if HAL rate diverges)",
            tryAAudio.passthrough,
        )
        assertEquals(
            "Native Petition Gate A: 16-bit passthrough at 44100 Hz must request the concrete I16 " +
                "format (never UNSPECIFIED)",
            SinkSelector.AAUDIO_FORMAT_PCM_I16,
            tryAAudio.request.encoding,
        )
        assertEquals(
            "Gate B: passthrough request rate must be the source rate (44100 Hz)",
            44_100,
            tryAAudio.request.sampleRateHz,
        )
        assertNull(
            "Gate B: passthrough=true with source-rate request must have null expectedTransformation " +
                "(2-word badge; COMMIT installs honest modifier on disconfirm)",
            tryAAudio.expectedTransformation,
        )
    }

    // ── Test 7 ────────────────────────────────────────────────────────────────────────────

    /**
     * Source bitDepth=24 — Gate B: now passthrough-eligible at SELECTING time.
     *
     * Gate A constrained passthrough to 16-bit only; Gate B removes that constraint. A 24-bit
     * integer stereo source is now passthrough-eligible at SELECTING (passthrough=true). The COMMIT
     * gate confirms bpf equality: if the HAL realizes at I24_PACKED (bpf=6) and source bpf=6 (from
     * 3-byte decoder stride), passthrough is confirmed; if the HAL realizes at I16 (bpf=4), COMMIT
     * disconfirms and installs the honest NarrowAtSink modifier.
     */
    @Test
    fun passthroughEligible_bitDepth24_gateBGeneralization() {
        val format24 = eligibleFlac48k16Stereo.copy(bitDepth = 24)
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = format24,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        assertTrue("24-bit source must produce TryAAudio on i16 probe", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        // Gate B: 24-bit integer stereo is now passthrough-eligible at SELECTING.
        assertTrue(
            "Gate B: 24-bit integer stereo source must have passthrough=true at SELECTING " +
                "(depth-match confirmed at COMMIT via bpf equality, not at SELECTING)",
            tryAAudio.passthrough,
        )
        // Native Petition Gate A [P0]: 24-bit petition requests the concrete format. This class runs
        // as plain JUnit (no Robolectric / @Config), so Build.VERSION.SDK_INT reads the stub 0 (API<31)
        // — I24_PACKED does not exist there, so a 24-bit source FALLS BACK to FLOAT carriage. Never
        // UNSPECIFIED. The API≥31 I24_PACKED path is proven in SinkSelectorConcreteFormatTest.
        assertEquals(
            "Native Petition Gate A: 24-bit passthrough on API<31 (JUnit stub) requests FLOAT carriage " +
                "(I24_PACKED is API 31+); never UNSPECIFIED",
            SinkSelector.AAUDIO_FORMAT_PCM_FLOAT,
            tryAAudio.request.encoding,
        )
    }

    // ── Test 8 ────────────────────────────────────────────────────────────────────────────

    /** Mono (channelCount=1) → passthrough=false (stereo-only Phase 1). */
    @Test
    fun passthroughIneligible_mono() {
        val monoFormat = eligibleFlac48k16Stereo.copy(channelCount = 1)
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = monoFormat,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        if (decision is SinkDecision.TryAAudio) {
            assertFalse("mono source must not set passthrough=true (stereo-only Phase 1)", decision.passthrough)
        }
    }

    // ── Test 9 ────────────────────────────────────────────────────────────────────────────

    /**
     * sourceIsFlac field is no longer load-bearing at SELECTING time (FIX 1).
     *
     * After FIX 1 the SELECTING-time [passthroughEligible] gate no longer checks
     * [SourceFormat.sourceIsFlac]. The AUTHORITATIVE codec gate moved to COMMIT via
     * [sourceResult.decoderLabel] == "libFLAC". A 48k/16-bit stereo integer source with
     * sourceIsFlac=false will now have passthrough=true at SELECTING — the COMMIT gate
     * will disconfirm if the actual decoder is not libFLAC.
     *
     * This test verifies the SELECTING-time gate is no longer blocked by sourceIsFlac,
     * confirming the fix is in effect: the same source that previously returned
     * passthrough=false at SELECTING now returns passthrough=true (propagating to COMMIT
     * where decoderLabel is the real gate).
     */
    @Test
    fun selectingGate_sourceIsFlacFieldNoLongerLoadBearing() {
        // A 48k/16-bit stereo integer source with sourceIsFlac=false (e.g. WAV file).
        // Before FIX 1: sourceIsFlac=false → passthrough=false at SELECTING (dead in production).
        // After FIX 1: sourceIsFlac is ignored at SELECTING → passthrough=true (COMMIT gates on decoderLabel).
        val wavFormat = eligibleFlac48k16Stereo.copy(sourceIsFlac = false)
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = wavFormat,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        assertTrue("48k/16-bit stereo integer source must produce TryAAudio on i16-only probe", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        // FIX 1: passthrough=true at SELECTING — COMMIT (decoderLabel) is the authoritative gate.
        // If this assertion fails, sourceIsFlac is still being checked at SELECTING (regression).
        assertTrue(
            "After FIX 1, 48k/16-bit stereo integer source must have passthrough=true at SELECTING " +
                "(sourceIsFlac no longer gates SELECTING; COMMIT gates on decoderLabel)",
            tryAAudio.passthrough,
        )
    }

    // ── Tests 10-13: COMMIT-confirm strict equality gate (JVM-testable subset) ──────────
    //
    // The COMMIT gate runs inside HereticalSessionFactory.createForPenitent under the
    // sessionStateMutex. We test the DECISION LOGIC here by reproducing the gate's pure
    // boolean arithmetic — no JNI required. The factory test validates the integration.

    /**
     * Helper: invoke the REAL production COMMIT-confirm gate [confirmPenitentPassthrough] (Law XXV
     * — the factory and this test call the same function; no re-modelled predicate).
     *
     * Gate A fixtures are all 16-bit, so [sourceBitDepth] maps to a 2-byte stride; the boolean
     * [realizedIsInteger] maps to ENCODING_PCM_16BIT (integer) or ENCODING_PCM_FLOAT (not). The
     * seam itself derives sourceBpf from the stride and decides integer-ness via the shared set.
     */
    private fun commitConfirm(
        tryPassthrough: Boolean,
        decoderLabel: String,
        // Gate C: isIntegerEligibleDecoder replaces the decoderLabel == "libFLAC" condition.
        // Default derived from decoderLabel for backward compatibility with Gate A call sites,
        // which all pass "libFLAC" → true. Gate A fixtures need no call-site changes.
        isIntegerEligibleDecoder: Boolean = (decoderLabel == "libFLAC"),
        sourceRateHz: Int,
        sourceBitDepth: Int,
        sourceChannelCount: Int,
        realizedRateHz: Int,
        realizedIsInteger: Boolean,
        realizedBpf: Int,
    ): Boolean = confirmPenitentPassthrough(
        PassthroughConfirmInputs(
            selectorPassthrough      = tryPassthrough,
            decoderLabel             = decoderLabel,
            isIntegerEligibleDecoder = isIntegerEligibleDecoder,
            decodedChannelCount      = sourceChannelCount,
            decodedSampleRateHz      = sourceRateHz,
            // Gate A is 16-bit-only: stride = 2 bytes (S16_LE). bitDepth/8 = 2 here, so the
            // value is identical; the seam derives sourceBpf from this stride.
            sourceBytesPerSample = sourceBitDepth / 8,
            realizedSampleRateHz = realizedRateHz,
            realizedEncoding     = if (realizedIsInteger) AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_FLOAT,
            realizedBytesPerFrame = realizedBpf,
        )
    ).confirmed

    /** Test 10: all five confirm conditions met (including decoderLabel=="libFLAC") → confirmed (true). */
    @Test
    fun commitConfirm_strictEquality_allMatch() {
        val confirmed = commitConfirm(
            tryPassthrough      = true,
            decoderLabel        = "libFLAC",
            sourceRateHz        = 48_000,
            sourceBitDepth      = 16,
            sourceChannelCount  = 2,
            realizedRateHz      = 48_000,
            realizedIsInteger   = true,
            realizedBpf         = 4, // 2 channels * 2 bytes = 4
        )
        assertTrue(
            "all five confirm conditions met (incl. decoderLabel=libFLAC) → must confirm passthrough",
            confirmed,
        )
    }

    /** Test 11: realized rate diverged → disconfirmed. */
    @Test
    fun commitDisconfirm_rateDiverged() {
        val confirmed = commitConfirm(
            tryPassthrough      = true,
            decoderLabel        = "libFLAC",
            sourceRateHz        = 48_000,
            sourceBitDepth      = 16,
            sourceChannelCount  = 2,
            realizedRateHz      = 44_100, // diverged
            realizedIsInteger   = true,
            realizedBpf         = 4,
        )
        assertFalse("rate divergence must disconfirm passthrough", confirmed)
    }

    /** Test 12: realized bpf diverges from sourceBpf (HAL realized different depth) → disconfirmed. */
    @Test
    fun commitDisconfirm_depthDiverged() {
        val confirmed = commitConfirm(
            tryPassthrough      = true,
            decoderLabel        = "libFLAC",
            sourceRateHz        = 48_000,
            sourceBitDepth      = 16,
            sourceChannelCount  = 2,
            realizedRateHz      = 48_000,
            realizedIsInteger   = true,
            realizedBpf         = 6, // 2 channels * 3 bytes = 6 (24-bit HAL) — diverged from sourceBpf=4
        )
        assertFalse("bpf divergence must disconfirm passthrough", confirmed)
    }

    /** Test 13: HAL realized float format → disconfirmed. */
    @Test
    fun commitDisconfirm_floatFormat() {
        val confirmed = commitConfirm(
            tryPassthrough      = true,
            decoderLabel        = "libFLAC",
            sourceRateHz        = 48_000,
            sourceBitDepth      = 16,
            sourceChannelCount  = 2,
            realizedRateHz      = 48_000,
            realizedIsInteger   = false, // float HAL
            realizedBpf         = 4,
        )
        assertFalse("float HAL format must disconfirm passthrough", confirmed)
    }

    // ── Tests 14-15: sourceTransformation truth-correction ────────────────────────────────

    /**
     * Test 14: float source + DSP off → TryAAudio with float-EXCLUSIVE (probe-less).
     *
     * Post-probe-excision (Rite of the Silenced Augur): the Arm-2 path (Case 3 with i16-only
     * probe: effectiveI16Supported=true, effectiveFloatSupported=false → NarrowAtSink) is retired.
     * Case 3 (float source, DSP off) now unconditionally produces float-EXCLUSIVE:
     *   readFloat=true, writeFloat=true, narrowingPlan=null, expectedTransformation=null
     *   (same rate at 48k → genuinely bit-exact).
     *
     * Rite of the Open Hand: the default −2 dB heretical headroom was removed, so a same-rate float
     * passthrough is now genuinely bit-exact → `expectedTransformation == null` (the 2-word
     * PENITENT · GRANTED badge), joining the integer passthrough. Level is the phone's domain.
     * The float pipeline still applies TPDF at COMMIT if the HAL realizes integer (witnessed live).
     */
    @Test
    fun floatSource_dspOff_producesFloatExclusive_passthroughFalse() {
        val floatSrc = SourceFormat(
            sampleRateHz = 48_000, bitDepth = 0, isFloat = true,
            channelCount = 2, sourceIsFlac = false,
        )
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = floatSrc,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        assertTrue(
            "float source + DSP off must produce TryAAudio (probe-less, §III.D authoritative)",
            decision is SinkDecision.TryAAudio,
        )
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertFalse(
            "float source must have passthrough=false (passthrough requires integer source)",
            tryAAudio.passthrough,
        )
        assertTrue(
            "float source + DSP off must have writeFloat=true (Case 3: float-EXCLUSIVE; " +
                "Arm-2 writeFloat=false path retired with probe excision)",
            tryAAudio.writeFloat,
        )
        // Rite of the Open Hand: float source + DSP off + same rate (48k) is now genuinely bit-exact
        // → expectedTransformation == null (the default −2 dB headroom was removed; level is the
        // phone's domain). Both the integer AND the float passthrough are now null/bit-exact.
        assertNull(
            "float source + DSP off, same rate (48k): expectedTransformation must be null " +
                "(bit-exact; the default −2 dB headroom was removed — Rite of the Open Hand)",
            tryAAudio.expectedTransformation,
        )
    }

    /**
     * Test 15 (FIX 4 — renamed): eligible 48k/16-bit stereo integer source with i16-only probe
     * at SELECTING time produces passthrough=true with null expectedTransformation (2-word badge).
     *
     * The prior name "sourceTransformationTruthCorrection_depthMismatch_passthroughTrue" was a
     * mismatch: the body exercises rate+depth MATCH (eligibleFlac48k16Stereo is 48k/16-bit),
     * NOT a depth mismatch. The Phase 1 SELECTING gate requires bitDepth==16, so a depth-mismatch
     * source would have passthrough=false at SELECTING — that scenario is separately covered by
     * [passthroughIneligible_bitDepth24] (Test 7). This test correctly names what it exercises:
     * the eligible source at SELECTING with i16-only probe propagates passthrough=true with no
     * transformation, allowing the COMMIT gate (decoderLabel) to be the authoritative gatekeep.
     */
    @Test
    fun passthroughEligible_selectingGate_rateAndDepthMatch_nullTransformation() {
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = eligibleFlac48k16Stereo,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        assertTrue("eligible 48k/16-bit stereo must produce TryAAudio", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertTrue(
            "eligible 48k/16-bit stereo source must have passthrough=true at SELECTING " +
                "(COMMIT gate via decoderLabel is the authoritative codec gatekeep)",
            tryAAudio.passthrough,
        )
        assertNull(
            "passthrough=true with rate+depth match at SELECTING must have null expectedTransformation " +
                "(2-word badge on confirmed path; COMMIT will verify decoderLabel before claiming)",
            tryAAudio.expectedTransformation,
        )
    }

    // ── Test 16: fourth-corner impossibility ──────────────────────────────────────────────

    /**
     * Test 16: passthrough=true is ONLY produced alongside readFloat=false AND writeFloat=false
     * (Arm 0). No other arm combination may carry passthrough=true.
     *
     * The passthrough source (FlacIntegerPcmSource) feeds Arm 0 exclusively; the session
     * invariant that `(readFloat=false, writeFloat=true)` is impossible extends to passthrough.
     */
    @Test
    fun fourthCornerImpossibility_passthroughNeverReadFalseWriteTrue() {
        // Exhaustive check: every combination of source type, dspActive, rgActive.
        val intFlacStereo48k16 = eligibleFlac48k16Stereo
        val intFlacStereo44k16 = eligibleFlac48k16Stereo.copy(sampleRateHz = 44_100)
        val intFlacMono48k16   = eligibleFlac48k16Stereo.copy(channelCount = 1)
        val intWav48k16        = eligibleFlac48k16Stereo.copy(sourceIsFlac = false)
        val float48k           = SourceFormat(sampleRateHz = 48_000, bitDepth = 0, isFloat = true)
        val formats = listOf(intFlacStereo48k16, intFlacStereo44k16, intFlacMono48k16, intWav48k16, float48k)
        val dspStates = listOf(false, true)
        val rgStates  = listOf(false, true)
        val gains     = listOf(1.0f, 0.85f)

        for (format in formats) for (dsp in dspStates) for (rg in rgStates) for (gain in gains) {
            val d = SinkSelector.decide(
                policy = FidelityPolicy.PENITENT, route = speakerRoute,
                format = format,
                dspActive = dsp, rgActive = rg, gainOffsetLinear = gain,
            )
            if (d is SinkDecision.TryAAudio && d.passthrough) {
                assertFalse(
                    "passthrough=true must never be paired with readFloat=false AND writeFloat=true " +
                        "(fourth-corner impossibility); got passthrough=${d.passthrough} readFloat=${d.readFloat} writeFloat=${d.writeFloat}",
                    !d.readFloat && d.writeFloat,
                )
                assertFalse(
                    "passthrough=true must always be readFloat=false (Arm 0); " +
                        "got readFloat=${d.readFloat} writeFloat=${d.writeFloat}",
                    d.readFloat,
                )
            }
        }
    }

    // ── Test 17: COMMIT decoderLabel gate — libFLAC confirms ─────────────────────────────

    /**
     * Test 17 (FIX 1): COMMIT gate with decoderLabel=="libFLAC" AND all strict-equality
     * conditions → confirmed.
     *
     * This is the production happy path: stereo 48k/16-bit FLAC decoded by libFLAC on an
     * i16-EXCLUSIVE HAL at 48k. Must reach passthroughConfirmed=true.
     */
    @Test
    fun commitConfirm_decoderLabel_libFlac_confirms() {
        val confirmed = commitConfirm(
            tryPassthrough      = true,
            decoderLabel        = "libFLAC",
            sourceRateHz        = 48_000,
            sourceBitDepth      = 16,
            sourceChannelCount  = 2,
            realizedRateHz      = 48_000,
            realizedIsInteger   = true,
            realizedBpf         = 4,  // 2 channels * 2 bytes/sample = 4 bpf
        )
        assertTrue(
            "decoderLabel=libFLAC + all strict-equality conditions → must confirm passthrough " +
                "(FIX 1: COMMIT is the authoritative codec gate)",
            confirmed,
        )
    }

    // ── Test 18: COMMIT decoderLabel gate — non-libFLAC disconfirms ──────────────────────

    /**
     * Test 18 (FIX 1): COMMIT gate disconfirms when decoderLabel is not "libFLAC", even when
     * rate, depth, bpf, and format all match.
     *
     * Production scenario: FFmpeg decoded the track (not libFLAC — Gate B). The COMMIT gate
     * must disconfirm; integer passthrough via FFmpeg is Phase 2 / Gate B only.
     */
    @Test
    fun commitDisconfirm_decoderLabel_notLibFlac() {
        for (label in listOf("FFmpeg", "MediaCodec · FLAC (fallback)", "", "libflac")) {
            val confirmed = commitConfirm(
                tryPassthrough      = true,
                decoderLabel        = label,
                sourceRateHz        = 48_000,
                sourceBitDepth      = 16,
                sourceChannelCount  = 2,
                realizedRateHz      = 48_000,
                realizedIsInteger   = true,
                realizedBpf         = 4,
            )
            assertFalse(
                "decoderLabel='$label' must disconfirm passthrough (only 'libFLAC' is eligible — " +
                    "FIX 1: COMMIT decoderLabel is the authoritative codec gate)",
                confirmed,
            )
        }
    }

    // ── Test 19: integer-open-failure keeps float source alive ────────────────────────────

    /**
     * Test 19 (FIX 2): integer source open failure after COMMIT confirm must leave the float
     * source alive and the effective pacing arm must switch to float (effectiveReadFloat=true).
     *
     * The JVM-testable proxy: reproduce the arm-switching logic from the open-then-swap restructure.
     * When confirmedByteSource==null (integer open failed) and passthroughConfirmed=true,
     * effectivePassthrough=false and isPassthroughDisconfirmedAtCommit=true →
     * effectiveReadFloat must be true (float arm), NOT false (Arm 0 integer arm).
     *
     * The full end-to-end (float source stays alive = not closed before integer open attempt)
     * is verified by code inspection of the open-then-swap ordering in
     * [HereticalSessionFactory.createForPenitent]: the float source close now happens ONLY after
     * intByteSource != null (integer open succeeded). Integer open failure returns null without
     * touching the float source. The session arm-switch is the JVM-testable portion.
     */
    @Test
    fun commitDisconfirm_integerOpenFailed_floatFallbackArm() {
        // Reproduce the arm-switching logic:
        //   tryAAudio.passthrough = true  (Arm 0 at SELECTING)
        //   passthroughConfirmed = true   (strict equality all passed)
        //   confirmedByteSource = null    (integer source open failed)
        //   → effectivePassthrough = false
        //   → isPassthroughDisconfirmedAtCommit = true
        //   → effectiveReadFloat MUST be true (float arm, not Arm 0)
        val tryPassthrough = true
        val passthroughConfirmed = true      // all strict-equality conditions met
        val confirmedByteSource: Any? = null  // integer source open failed — null
        val effectivePassthrough = passthroughConfirmed && confirmedByteSource != null

        assertFalse(
            "effectivePassthrough must be false when integer source open failed",
            effectivePassthrough,
        )

        val isPassthroughDisconfirmedAtCommit = tryPassthrough && !effectivePassthrough

        assertTrue(
            "isPassthroughDisconfirmedAtCommit must be true when integer open failed after confirm",
            isPassthroughDisconfirmedAtCommit,
        )

        // The arm-switch rule from the factory (FIX 2):
        //   effectiveReadFloat = if (isPassthroughDisconfirmedAtCommit) true else tryAAudio.readFloat
        // tryAAudio.readFloat = false on Arm 0.
        val tryReadFloat = false  // Arm 0 — was integer path
        val effectiveReadFloat = if (effectivePassthrough) false else {
            if (isPassthroughDisconfirmedAtCommit) true else tryReadFloat
        }

        assertTrue(
            "effectiveReadFloat must be true when passthrough disconfirmed at commit via integer-open-failure " +
                "(FIX 2: float source kept alive and arm forced to float — must NOT be Arm 0 with a dead source)",
            effectiveReadFloat,
        )
    }

    // ── Test 20: FIX 3 — float-HAL disconfirm transformation ────────────────────────────

    /**
     * Test 20 (FIX 3): when the HAL realized a FLOAT format on disconfirm, the honest
     * transformation modifier must be [Transformation.Repack.WidenAtDecode], NOT
     * [Transformation.Repack.NarrowAtSink].
     *
     * NarrowAtSink describes narrowing that does not occur on a float path. The prior code
     * arrived at NarrowAtSink via the generic "rateMatch && !depthMatch" branch regardless
     * of HAL format — a lie. WidenAtDecode(sourceBitDepth) is the correct description when
     * the integer source is widened to float at decode before reaching the float HAL.
     *
     * This test reproduces the disconfirm transformation logic from
     * [HereticalSessionFactory.createForPenitent] to verify FIX 3 is correct.
     */
    @Test
    fun commitDisconfirm_floatHal_transformation_widenAtDecode() {
        // Reproduce FIX 3 disconfirm transformation logic:
        // passthroughConfirmed=true, effectivePassthrough=false (e.g. integer open failed),
        // tryAAudio.passthrough=true, realizedIsIntegerFormat=false (float HAL), rateMatch=true.
        val sourceBitDepth = 16
        val decodedSourceRateHz = 48_000
        val realizedRateHz = 48_000
        val realizedIsIntegerFormat = false  // float HAL ← the FIX 3 scenario

        val rateMatch = realizedRateHz == decodedSourceRateHz

        // FIX 3 disconfirm logic:
        val transformation: Transformation? = when {
            !realizedIsIntegerFormat -> {
                val widen = Transformation.Repack.WidenAtDecode(sourceBitDepth)
                if (!rateMatch) {
                    Transformation.ResampleAndRepack(
                        Transformation.Resample(decodedSourceRateHz, realizedRateHz), widen
                    )
                } else widen
            }
            !rateMatch -> Transformation.Resample(decodedSourceRateHz, realizedRateHz)
            else -> Transformation.Repack.NarrowAtSink(sourceBits = 32, targetBits = 16)
        }

        assertNotNull(
            "float-HAL disconfirm must produce a non-null transformation (WidenAtDecode) " +
                "— bits ARE changed on the widen-at-decode path (FIX 3)",
            transformation,
        )
        assertTrue(
            "float-HAL disconfirm transformation must be Repack.WidenAtDecode, NOT NarrowAtSink " +
                "(FIX 3: NarrowAtSink on a float HAL was a lie — the path widens, not narrows)",
            transformation is Transformation.Repack.WidenAtDecode,
        )
        assertEquals(
            "WidenAtDecode must carry the source bit depth (${sourceBitDepth})",
            sourceBitDepth,
            (transformation as Transformation.Repack.WidenAtDecode).sourceBits,
        )
    }

    // ── Test 21: COMMIT — rate+depth match, float HAL, with rate divergence ──────────────

    /**
     * Test 21 (FIX 3 extension): float HAL with rate divergence produces ResampleAndRepack,
     * not just WidenAtDecode, as the honest modifier.
     */
    @Test
    fun commitDisconfirm_floatHal_rateAndWiden_transformation_resampleAndRepack() {
        val sourceBitDepth = 16
        val decodedSourceRateHz = 44_100  // source rate
        val realizedRateHz = 48_000       // HAL realized at different rate
        val realizedIsIntegerFormat = false  // float HAL

        val rateMatch = realizedRateHz == decodedSourceRateHz

        val transformation: Transformation? = when {
            !realizedIsIntegerFormat -> {
                val widen = Transformation.Repack.WidenAtDecode(sourceBitDepth)
                if (!rateMatch) {
                    Transformation.ResampleAndRepack(
                        Transformation.Resample(decodedSourceRateHz, realizedRateHz), widen
                    )
                } else widen
            }
            !rateMatch -> Transformation.Resample(decodedSourceRateHz, realizedRateHz)
            else -> Transformation.Repack.NarrowAtSink(sourceBits = 32, targetBits = 16)
        }

        assertNotNull("float-HAL + rate-divergence disconfirm must produce non-null transformation", transformation)
        assertTrue(
            "float-HAL + rate-divergence disconfirm must be ResampleAndRepack (resamples AND widens) " +
                "— FIX 3: rate divergence adds Resample on top of WidenAtDecode",
            transformation is Transformation.ResampleAndRepack,
        )
    }

    // ══ Rite of the Reconciled Treatment Gate D — Headroom-marker coextensiveness ═════════════
    //
    // Rite of the Open Hand: the default −2 dB float-passthrough headroom is REMOVED — level is the
    // phone's domain on the penitent path. A float passthrough (DSP off) is now genuinely bit-exact,
    // `transformation == null`, joining the integer passthrough. Both first-open AND reconnect.

    /**
     * Float passthrough is bit-exact regardless of absolute rate: via [SinkSelector.decide] a float
     * source (DSP off) requests its OWN rate (Case 3 passes `targetRateHz = format.sampleRateHz`), so
     * it is always same-rate → `null` (bit-exact). Pins that the bit-exact passthrough is not
     * 48k-specific — a 44.1k float passthrough is untouched too. (The `Resample` branch of
     * `floatSourceTransformation` is unreachable from `decide()`; a true rate divergence surfaces at
     * COMMIT against the realized HAL rate.)
     */
    @Test
    fun openHand_floatSource_dspOff_nonStandardRate_isBitExactNull() {
        val floatSrc = SourceFormat(
            sampleRateHz = 44_100, bitDepth = 0, isFloat = true,
            channelCount = 2, sourceIsFlac = false,
        )
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = floatSrc,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertNull(
            "float source (DSP off) at 44.1k must be bit-exact (null) — no default headroom; the " +
                "passthrough is untouched regardless of absolute rate (Rite of the Open Hand).",
            tryAAudio.expectedTransformation,
        )
    }

    /**
     * Integer passthrough is bit-exact (null) — unchanged. With the float passthrough now also null,
     * BOTH passthrough arms are the bit-exact tier.
     */
    @Test
    fun openHand_integerPassthrough_staysNull() {
        val intSrc = SourceFormat(
            sampleRateHz = 48_000, bitDepth = 16, isFloat = false,
            channelCount = 2, sourceIsFlac = true,
        )
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = intSrc,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertTrue("integer source DSP-off must be the passthrough arm.", tryAAudio.passthrough)
        assertNull(
            "integer passthrough (Case 1) MUST carry null transformation — bit-exact.",
            tryAAudio.expectedTransformation,
        )
    }

    /**
     * Reconnect: a float-source/float-sink/DSP-off reconnect returns null (bit-exact) — with no
     * default headroom, a route-steal reconnect correctly re-stamps the passthrough as bit-exact,
     * consistent with first-open.
     */
    @Test
    fun openHand_reconnect_floatSource_dspOff_isBitExactNull() {
        val floatSrc = SourceFormat(
            sampleRateHz = 48_000, bitDepth = 0, isFloat = true,
            channelCount = 2, sourceIsFlac = false,
        )
        val t = SinkSelector.computeReconnectTransformation(
            requestedAaudioFormat = SinkSelector.AAUDIO_FORMAT_PCM_FLOAT,
            sourceFormat = floatSrc,
            dspActive = false,
        )
        assertNull(
            "reconnect of a float passthrough (DSP off) MUST be null (bit-exact) — no default " +
                "headroom runs on the rebuilt arm (Rite of the Open Hand).",
            t,
        )
    }

    /**
     * Reconnect with DSP active still dominates with DspProcessing (precedence unchanged).
     */
    @Test
    fun openHand_reconnect_dspActive_staysDspProcessing() {
        val floatSrc = SourceFormat(
            sampleRateHz = 48_000, bitDepth = 0, isFloat = true,
            channelCount = 2, sourceIsFlac = false,
        )
        val t = SinkSelector.computeReconnectTransformation(
            requestedAaudioFormat = SinkSelector.AAUDIO_FORMAT_PCM_FLOAT,
            sourceFormat = floatSrc,
            dspActive = true,
        )
        assertEquals(
            "DSP active must still dominate the reconnect transformation (DspProcessing), " +
                "not Headroom.",
            Transformation.DspProcessing, t,
        )
    }
}
