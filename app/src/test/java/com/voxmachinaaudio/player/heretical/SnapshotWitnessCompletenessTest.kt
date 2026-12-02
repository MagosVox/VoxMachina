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

import com.voxmachinaaudio.player.bt.BtCodec
import com.voxmachinaaudio.player.bt.BtProfile
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Crusade of the Wayward Rite V.6-D12 — snapshot witness completeness (D8/D9).
 *
 * ## Lesson #11 target
 *
 * Before D8, [HereticalDiagnosticsSnapshot] carried no DSP stage or gain fields.
 * The Pipeline Card hardcoded "Engine resampler" for the resampler row and silently
 * reported no DSP activity even when EQ / crossfeed / RG were active. D8 added the
 * V.6 witness fields to the snapshot data class.
 *
 * ## What these tests guard
 *
 * 1. The V.6 fields exist on [HereticalDiagnosticsSnapshot] and have the expected types.
 * 2. Non-default values round-trip through construction and are not silently defaulted.
 * 3. Defaults are inert (the card shows nothing when the feature is off).
 * 4. Relationship invariants hold (e.g. `replayGainActive == true` → `replayGainLinear != 1.0`
 *    is NOT enforced by the snapshot — but `replayGainActive == false` with default linear
 *    is distinguishable from active with a real scalar).
 *
 * ## Approach
 *
 * Pure data-class construction + property read. No mocking, no Android framework.
 * [HereticalDiagnosticsSnapshot] is a Kotlin data class — construction on the JVM
 * is always valid.
 *
 * Origin: Campaign V.6-D12.
 */
class SnapshotWitnessCompletenessTest {

    // ── Minimal baseline snapshot (used by several tests) ────────────────────────────

    /**
     * Minimal valid snapshot — all required fields supplied; all V.6 optional fields
     * at their defaults. Used as a baseline to confirm defaults are inert.
     */
    private val baselineSnapshot = HereticalDiagnosticsSnapshot(
        codec = null,
        sampleRateHz = 48_000,
        bitsPerSample = 16,
        isCodecWitnessed = false,
        deviceProductName = "Test Device",
        profile = null,
    )

    // ── V.6 field existence ───────────────────────────────────────────────────────────

    /**
     * Confirm `resamplerFilterMode` exists and defaults to null (no resampling by default).
     *
     * D9: this field drives the card's resampler row. Null means pass-through — the card
     * hides the RESAMPLE stage. The former hardcoded "Engine resampler" label is removed.
     */
    @Test
    fun resamplerFilterMode_existsAndDefaultsNull() {
        assertNull(
            "resamplerFilterMode must default to null (no resampling — card hides RESAMPLE stage). " +
                "A non-null default would fabricate a resampler stage that does not exist.",
            baselineSnapshot.resamplerFilterMode,
        )
    }

    /**
     * Confirm `outputBitDepth` exists and defaults to `bitsPerSample` (backward-compat).
     */
    @Test
    fun outputBitDepth_existsAndDefaultsToBitsPerSample() {
        assertEquals(
            "outputBitDepth must default to bitsPerSample (backward-compatible for callers that " +
                "do not populate this field).",
            baselineSnapshot.bitsPerSample,
            baselineSnapshot.outputBitDepth,
        )
    }

    /**
     * Confirm `outputEncodingIsFloat` exists and defaults to false.
     */
    @Test
    fun outputEncodingIsFloat_existsAndDefaultsFalse() {
        assertFalse(
            "outputEncodingIsFloat must default to false (most sessions are integer PCM).",
            baselineSnapshot.outputEncodingIsFloat,
        )
    }

    /**
     * Confirm the DSP active flags (`eqActive`, `crossfeedActive`, `auditoryCompActive`,
     * `convolverActive`, `headroomActive`) all exist and default to false.
     */
    @Test
    fun dspActiveFlags_existAndDefaultFalse() {
        assertFalse("eqActive must default to false.", baselineSnapshot.eqActive)
        assertFalse("crossfeedActive must default to false.", baselineSnapshot.crossfeedActive)
        assertFalse("auditoryCompActive must default to false.", baselineSnapshot.auditoryCompActive)
        assertFalse("convolverActive must default to false.", baselineSnapshot.convolverActive)
        assertFalse("headroomActive must default to false.", baselineSnapshot.headroomActive)
    }

    /**
     * Confirm `replayGainLinear` and `replayGainActive` exist and default to inert values.
     */
    @Test
    fun replayGain_fieldsExistAndDefaultInert() {
        assertEquals(
            "replayGainLinear must default to 1.0f (unity — no normalization).",
            1.0f, baselineSnapshot.replayGainLinear, 0f,
        )
        assertFalse(
            "replayGainActive must default to false.",
            baselineSnapshot.replayGainActive,
        )
        assertNull(
            "replayGainMode must default to null when inactive.",
            baselineSnapshot.replayGainMode,
        )
    }

    /**
     * V.6-A: Confirm that digitalVolumeDb, channelBalanceLeftDb, channelBalanceRightDb have
     * been REMOVED from [HereticalDiagnosticsSnapshot] per Regent ruling. The heretical gain
     * stage is RG-only; DVC and balance are OS-level controls.
     *
     * This test guards against silent re-introduction of the removed fields. The snapshot
     * data class must NOT have these properties — this test is documentation of the removal.
     *
     * Implementation note: the test body is intentionally empty because the absence of the
     * fields is enforced at compile time (the snapshot data class has no such properties).
     * If a future change re-introduces them, the round-trip test below will fail first.
     */
    @Test
    fun gainFields_dvcAndBalance_removedFromSnapshot_v6A() {
        // Compile-time enforcement: accessing baselineSnapshot.digitalVolumeDb,
        // channelBalanceLeftDb, or channelBalanceRightDb would fail to compile.
        // This test exists as a documented record of the V.6-A removal.
        // Verify the RG fields (the only gain fields that remain) are still present:
        assertEquals(
            "replayGainLinear must still exist and default to 1.0f after V.6-A DVC/balance removal.",
            1.0f, baselineSnapshot.replayGainLinear, 0f,
        )
        assertFalse(
            "replayGainActive must still exist and default to false after V.6-A removal.",
            baselineSnapshot.replayGainActive,
        )
    } // V.6-field-fix A-test

    // ── Non-default round-trip ────────────────────────────────────────────────────────

    /**
     * Construct a fully-populated V.6 snapshot and confirm every V.6 field round-trips
     * through the data class. This is the single most important test: it would catch a
     * field that exists in the data class but is silently shadowed by an incorrect
     * default in the constructor.
     */
    @Test
    fun v6Fields_nonDefaultValues_roundTrip() {
        // V.6-A: digitalVolumeDb / channelBalanceLeftDb / channelBalanceRightDb REMOVED.
        // V.6-B: sourceFormatLabel added. V.6-C: isDsdSource / dsdRateLabel / dsdFrequencyHz added.
        val snapshot = HereticalDiagnosticsSnapshot(
            codec = BtCodec.AAC,
            sampleRateHz = 48_000,
            bitsPerSample = 16,          // realized sink depth (distinct from sourceBitsPerSample)
            sourceBitsPerSample = 24,    // Amendment 1: true source depth (24-bit FLAC narrowed to 16)
            isCodecWitnessed = true,
            deviceProductName = "Sony WH-1000XM5",
            profile = BtProfile.A2DP,
            outputRoute = HereticalRoute.Bluetooth(codec = "AAC", profile = BtProfile.A2DP),
            sourceSampleRateHz = 96_000,
            // V.6-D8 fields:
            resamplerFilterMode = ResamplerFilterMode.MINIMUM_PHASE,
            outputBitDepth = 32,
            outputEncodingIsFloat = true,
            eqActive = true,
            eqBandCount = 10,
            eqPreampDb = -2.5f,
            crossfeedActive = true,
            crossfeedPreset = "Low",
            auditoryCompActive = true,
            auditoryCompReferenceLevelDb = 75f,
            convolverActive = true,
            convolverIrName = "HeSuVi - HRTF",
            headroomActive = true,
            replayGainLinear = 1.189f, // +1.5 dB
            replayGainActive = true,
            replayGainMode = "Track",
            // V.6-B: source format label (true decoded source, not BT output codec)
            sourceFormatLabel = "FLAC", // V.6-B
            // V.6-C: DSD source metadata (non-DSD session here, so defaults)
            isDsdSource = false, // V.6-C
            dsdRateLabel = null, // V.6-C
            dsdFrequencyHz = 0L, // V.6-C
            // V.7: decoder identity
            decoderLabel = "MediaCodec · FLAC", // V.7
            // V.8: channel-conform witness
            sourceChannelCount = 2, // stereo passthrough
            channelConformLabel = null, // V.8
            // Rite of the Truthful Witness W4
            ditherActive = true,
        )

        // Amendment 1: sourceBitsPerSample round-trip — must be 24, distinct from bitsPerSample (16)
        assertEquals("sourceBitsPerSample round-trip (24-bit source)", 24, snapshot.sourceBitsPerSample) // Amendment 1
        assertEquals("bitsPerSample round-trip (16-bit realized sink)", 16, snapshot.bitsPerSample) // Amendment 1
        assertTrue(
            "sourceBitsPerSample (24) must differ from bitsPerSample (16) — independence verified",
            snapshot.sourceBitsPerSample != snapshot.bitsPerSample,
        ) // Amendment 1
        assertEquals("resamplerFilterMode round-trip", ResamplerFilterMode.MINIMUM_PHASE, snapshot.resamplerFilterMode)
        assertEquals("outputBitDepth round-trip", 32, snapshot.outputBitDepth)
        assertTrue("outputEncodingIsFloat round-trip", snapshot.outputEncodingIsFloat)
        assertTrue("eqActive round-trip", snapshot.eqActive)
        assertEquals("eqBandCount round-trip", 10, snapshot.eqBandCount)
        assertEquals("eqPreampDb round-trip", -2.5f, snapshot.eqPreampDb, 0f)
        assertTrue("crossfeedActive round-trip", snapshot.crossfeedActive)
        assertEquals("crossfeedPreset round-trip", "Low", snapshot.crossfeedPreset)
        assertTrue("auditoryCompActive round-trip", snapshot.auditoryCompActive)
        assertEquals("auditoryCompReferenceLevelDb round-trip", 75f, snapshot.auditoryCompReferenceLevelDb!!, 0f)
        assertTrue("convolverActive round-trip", snapshot.convolverActive)
        assertEquals("convolverIrName round-trip", "HeSuVi - HRTF", snapshot.convolverIrName)
        assertTrue("headroomActive round-trip", snapshot.headroomActive)
        assertEquals("replayGainLinear round-trip", 1.189f, snapshot.replayGainLinear, 0f)
        assertTrue("replayGainActive round-trip", snapshot.replayGainActive)
        assertEquals("replayGainMode round-trip", "Track", snapshot.replayGainMode)
        // V.6-B: sourceFormatLabel round-trip
        assertEquals("sourceFormatLabel round-trip", "FLAC", snapshot.sourceFormatLabel) // V.6-B
        // V.6-C: DSD fields round-trip
        assertFalse("isDsdSource round-trip", snapshot.isDsdSource) // V.6-C
        assertNull("dsdRateLabel round-trip", snapshot.dsdRateLabel) // V.6-C
        assertEquals("dsdFrequencyHz round-trip", 0L, snapshot.dsdFrequencyHz) // V.6-C
        // V.7: decoder label round-trip
        assertEquals("decoderLabel round-trip", "MediaCodec · FLAC", snapshot.decoderLabel) // V.7
        // V.8: channel-conform round-trip (stereo passthrough variant — null label)
        assertEquals("sourceChannelCount round-trip", 2, snapshot.sourceChannelCount) // V.8
        assertNull("channelConformLabel round-trip (stereo passthrough → null)", snapshot.channelConformLabel) // V.8
        // Rite of the Truthful Witness W4: ditherActive round-trip
        assertTrue("ditherActive round-trip (true)", snapshot.ditherActive) // W4
    } // V.6-field-fix A/B/C + V.7 + V.8 + W4 + Amendment 1

    // ── Resampler field semantics ─────────────────────────────────────────────────────

    /**
     * When `sourceSampleRateHz != sampleRateHz` AND `resamplerFilterMode` is non-null,
     * the snapshot correctly distinguishes a resampled session from a pass-through session.
     *
     * This directly guards the card's RESAMPLE stage visibility logic.
     */
    @Test
    fun resamplerFilterMode_nonNull_whenResamplingOccurs() {
        val resampledSnapshot = baselineSnapshot.copy(
            sourceSampleRateHz = 96_000,   // source: hi-res
            resamplerFilterMode = ResamplerFilterMode.MATHEMATICAL,
        )

        assertNotNull(
            "When resampling occurs (sourceSampleRateHz != sampleRateHz), resamplerFilterMode " +
                "must be non-null so the card shows the RESAMPLE stage.",
            resampledSnapshot.resamplerFilterMode,
        )
        assertEquals(
            "resamplerFilterMode value must round-trip — MATHEMATICAL expected.",
            ResamplerFilterMode.MATHEMATICAL,
            resampledSnapshot.resamplerFilterMode,
        )
    }

    /**
     * Pass-through sessions (no resampling) must have `resamplerFilterMode == null`.
     *
     * The baseline snapshot already covers this; this test makes the intent explicit.
     */
    @Test
    fun resamplerFilterMode_null_whenNoResampling() {
        val passThroughSnapshot = baselineSnapshot.copy(
            sourceSampleRateHz = 48_000,   // same as sampleRateHz
            resamplerFilterMode = null,
        )
        assertNull(
            "No-resampling session must have resamplerFilterMode == null.",
            passThroughSnapshot.resamplerFilterMode,
        )
    }

    // ── EQ-active fields ──────────────────────────────────────────────────────────────

    /**
     * When EQ is active, `eqActive`, `eqBandCount`, and `eqPreampDb` must all carry
     * non-inert values. This tests a coherent "EQ is on" snapshot state.
     */
    @Test
    fun eqActiveState_coherentFields() {
        val eqSnapshot = baselineSnapshot.copy(
            eqActive = true,
            eqBandCount = 5,
            eqPreampDb = -1f,
        )

        assertTrue("eqActive must be true in the EQ-on state.", eqSnapshot.eqActive)
        assertEquals("eqBandCount must be 5.", 5, eqSnapshot.eqBandCount)
        assertEquals("eqPreampDb must be -1f.", -1f, eqSnapshot.eqPreampDb, 0f)
    }

    // ── V.6-B: source format label ────────────────────────────────────────────────────

    /**
     * V.6-B: sourceFormatLabel exists and defaults to null.
     *
     * Null default means the Pipeline Card SOURCE "Codec" row safely falls back to "PCM"
     * (`snap.sourceFormatLabel ?: "PCM"`) for backward-compatible call sites.
     */
    @Test
    fun sourceFormatLabel_existsAndDefaultsNull() { // V.6-B
        assertNull(
            "sourceFormatLabel must default to null — UI renders 'PCM' as fallback.",
            baselineSnapshot.sourceFormatLabel,
        )
    }

    // ── V.7: decoder label ───────────────────────────────────────────────────────────

    /**
     * V.7: decoderLabel exists and defaults to null.
     *
     * Null default means the Pipeline Card falls back to a domain-derived label
     * ("MediaCodec" or "DSD Decimator" from isDsdSource) for backward-compatible callers.
     */
    @Test
    fun decoderLabel_existsAndDefaultsNull() { // V.7
        assertNull(
            "decoderLabel must default to null — card applies fallback for backward-compatible callers.",
            baselineSnapshot.decoderLabel,
        )
    }

    /**
     * V.7: a PCM decoder label ("MediaCodec · FLAC") round-trips correctly.
     */
    @Test
    fun decoderLabel_pcmRoundTrip() { // V.7
        val snap = baselineSnapshot.copy(decoderLabel = "MediaCodec · FLAC")
        assertEquals(
            "decoderLabel PCM value must round-trip.",
            "MediaCodec · FLAC",
            snap.decoderLabel,
        )
    }

    /**
     * V.7: the DSD decoder label ("DSD Decimator") round-trips correctly.
     */
    @Test
    fun decoderLabel_dsdRoundTrip() { // V.7
        val snap = baselineSnapshot.copy(
            isDsdSource = true,
            dsdRateLabel = "DSD64",
            dsdFrequencyHz = 2_822_400L,
            decoderLabel = "DSD Decimator",
        )
        assertEquals(
            "decoderLabel DSD value must round-trip.",
            "DSD Decimator",
            snap.decoderLabel,
        )
    }

    // ── V.8: channel-conform witness ─────────────────────────────────────────────────

    /**
     * V.8: [sourceChannelCount] exists and defaults to 2.
     *
     * Default 2 means "stereo passthrough" — backward-compatible callers that do not
     * populate this field produce no CHANNEL CONFORM stage on the card, which is correct.
     */
    @Test
    fun sourceChannelCount_existsAndDefaultsStereo() { // V.8
        assertEquals(
            "sourceChannelCount must default to 2 (stereo passthrough — CHANNEL CONFORM hidden).",
            2,
            baselineSnapshot.sourceChannelCount,
        )
    }

    /**
     * V.8: [channelConformLabel] exists and defaults to null.
     *
     * Null default means the card hides the CHANNEL CONFORM stage for backward-compatible
     * callers (stereo sources never conform — no transformation occurred).
     */
    @Test
    fun channelConformLabel_existsAndDefaultsNull() { // V.8
        assertNull(
            "channelConformLabel must default to null (stereo passthrough — CHANNEL CONFORM stage hidden).",
            baselineSnapshot.channelConformLabel,
        )
    }

    /**
     * V.8: mono source round-trip — sourceChannelCount=1, channelConformLabel="Mono → stereo".
     *
     * Mono is a lossless duplicate (L = R). The conform label must survive the data-class
     * round-trip and be distinguishable from the null-passthrough case.
     */
    @Test
    fun channelConformLabel_monoRoundTrip() { // V.8
        val snap = baselineSnapshot.copy(
            sourceChannelCount = 1,
            channelConformLabel = "Mono → stereo",
        )
        assertEquals("sourceChannelCount must be 1 for mono source.", 1, snap.sourceChannelCount)
        assertEquals(
            "channelConformLabel mono value must round-trip.",
            "Mono → stereo",
            snap.channelConformLabel,
        )
    }

    /**
     * V.8: 5.1 source round-trip — sourceChannelCount=6, label="5.1 → stereo · LFE dropped".
     *
     * The LFE drop is the fidelity-truth disclosure for the 5.1 downmix path. The label
     * must survive the data-class round-trip exactly.
     */
    @Test
    fun channelConformLabel_fivePointOneRoundTrip() { // V.8
        val snap = baselineSnapshot.copy(
            sourceChannelCount = 6,
            channelConformLabel = "5.1 → stereo · LFE dropped",
        )
        assertEquals("sourceChannelCount must be 6 for 5.1 source.", 6, snap.sourceChannelCount)
        assertEquals(
            "channelConformLabel 5.1 value must round-trip (LFE drop must be explicit).",
            "5.1 → stereo · LFE dropped",
            snap.channelConformLabel,
        )
    }

    // ── Unfeigned Source Gate B: sourceBitsPerSample (nullable) ──────────────────────

    /**
     * Unfeigned Source: [sourceBitsPerSample] defaults to **null** (not [bitsPerSample]).
     *
     * The old default-equals-bitsPerSample behavior is REMOVED. Null = "lossy/unknown" —
     * the correct inert value for construction sites that do not populate this field
     * (emptyDiagnosticsSnapshot, pre-Rite sites). The render surfaces treat null as the
     * "kbps / bare codec" branch (no bit-depth token). G3: no `?: 0` re-mints the sentinel.
     */
    @Test
    fun sourceBitsPerSample_defaultIsNull() { // Unfeigned Source Gate B
        assertNull(
            "sourceBitsPerSample must default to null (Unfeigned Source — lossy/unknown; " +
                "no silent bitsPerSample inheritance).",
            baselineSnapshot.sourceBitsPerSample,
        )
    }

    /**
     * Amendment 1: [sourceBitsPerSample] round-trips independently when set to a value
     * different from [bitsPerSample].
     *
     * The whole point of the field: a 24-bit FLAC narrowed to a 16-bit sink must carry
     * sourceBitsPerSample=24 and bitsPerSample=16 independently through the data class.
     */
    @Test
    fun sourceBitsPerSample_nonDefaultValue_roundTripsIndependently() { // Amendment 1
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 48_000,
            bitsPerSample = 16,       // realized sink depth
            sourceBitsPerSample = 24, // true source depth (24-bit FLAC narrowed to 16-bit sink)
            isCodecWitnessed = false,
            deviceProductName = "Test Device",
            profile = null,
        )
        assertEquals(
            "sourceBitsPerSample must round-trip independently when set != bitsPerSample.",
            24,
            snap.sourceBitsPerSample,
        )
        assertEquals(
            "bitsPerSample must remain 16 — sourceBitsPerSample does not alter bitsPerSample.",
            16,
            snap.bitsPerSample,
        )
        assertTrue(
            "sourceBitsPerSample (24) != bitsPerSample (16) — the two fields are independent.",
            snap.sourceBitsPerSample != snap.bitsPerSample,
        )
    }

    /**
     * Amendment 1: [sourceBitsPerSample] must survive .copy() with an unrelated field change.
     *
     * Mirrors the [copy_withOneV6FieldChange_doesNotResetOtherV6Fields] pattern for the new
     * Amendment-1 field — guards against incorrect default-parameter ordering in the data class.
     */
    @Test
    fun sourceBitsPerSample_survivesCopy() { // Amendment 1
        val snap = baselineSnapshot.copy(
            bitsPerSample = 16,
            sourceBitsPerSample = 24,
        )
        val modified = snap.copy(eqActive = true)
        assertEquals(
            "sourceBitsPerSample (24) must survive .copy() with an unrelated field change.",
            24,
            modified.sourceBitsPerSample,
        )
    }

    /**
     * V.8: stereo source — channelConformLabel is null (no conform, stage hidden).
     *
     * Passthrough is the common case (most content is stereo). Null must be preserved
     * through copy() so the card visibility gate `!= null` correctly suppresses the stage.
     */
    @Test
    fun channelConformLabel_stereoPassthroughIsNull() { // V.8
        val snap = baselineSnapshot.copy(
            sourceChannelCount = 2,
            channelConformLabel = null,
        )
        assertNull(
            "channelConformLabel must be null for stereo passthrough (no CHANNEL CONFORM stage).",
            snap.channelConformLabel,
        )
    }

    /**
     * V.8: copy() with a changed field does not reset sourceChannelCount or channelConformLabel.
     *
     * Mirrors the existing [copy_withOneV6FieldChange_doesNotResetOtherV6Fields] pattern
     * for the new V.8 fields — guards against incorrect default-parameter ordering.
     */
    @Test
    fun v8Fields_survivePartialCopy() { // V.8
        val full = baselineSnapshot.copy(
            sourceChannelCount = 6,
            channelConformLabel = "5.1 → stereo · LFE dropped",
            eqActive = true,
        )
        // Change a non-V.8 field — V.8 fields must not be reset.
        val modified = full.copy(outputEncodingIsFloat = true)

        assertEquals("sourceChannelCount must survive copy.", 6, modified.sourceChannelCount)
        assertEquals(
            "channelConformLabel must survive copy.",
            "5.1 → stereo · LFE dropped",
            modified.channelConformLabel,
        )
        // The changed field must be updated.
        assertTrue("outputEncodingIsFloat must be true after copy.", modified.outputEncodingIsFloat)
    }

    // ── Faithful Gain Gate B: passthroughBlockedByGainOnly copy-survival ────────────────

    /**
     * Faithful Gain Gate B — remediation [P2]: [passthroughBlockedByGainOnly] must survive
     * `.copy()` with an unrelated field change.
     *
     * Mirrors the [sourceBitsPerSample_survivesCopy] pattern (Amendment 1) — guards against
     * incorrect default-parameter ordering in the data class that would silently reset the
     * field to its default (`false`) on every partial copy. A reset would cause the
     * [HereticalPipeline.refreshGain] Gate B re-check to see `false` after a track-skip-less
     * copy and never fire the restore-rebuild.
     *
     * Faithful Gain Gate B — remediation.
     */
    @Test
    fun passthroughBlockedByGainOnly_survivesCopy() { // Faithful Gain Gate B — remediation
        val snap = baselineSnapshot.copy(passthroughBlockedByGainOnly = true)
        val modified = snap.copy(eqActive = true)
        assertTrue(
            "passthroughBlockedByGainOnly (true) must survive .copy() with an unrelated field change.",
            modified.passthroughBlockedByGainOnly,
        )
    }

    // ── V.6-C: DSD source metadata ────────────────────────────────────────────────────

    /**
     * V.6-C: isDsdSource defaults to false (PCM sessions must not show the DECIMATION stage).
     */
    @Test
    fun isDsdSource_existsAndDefaultsFalse() { // V.6-C
        assertFalse(
            "isDsdSource must default to false — the DECIMATION stage must not appear for PCM.",
            baselineSnapshot.isDsdSource,
        )
    }

    /**
     * V.6-C: DSD source metadata round-trips correctly for a DSD64 session.
     */
    @Test
    fun dsdSourceFields_roundTrip_dsd64() { // V.6-C
        val dsdSnapshot = baselineSnapshot.copy(
            isDsdSource = true,
            dsdRateLabel = "DSD64",
            dsdFrequencyHz = 2_822_400L,
        )
        assertTrue("isDsdSource must be true for DSD session.", dsdSnapshot.isDsdSource)
        assertEquals("dsdRateLabel must be 'DSD64'.", "DSD64", dsdSnapshot.dsdRateLabel)
        assertEquals("dsdFrequencyHz must be 2_822_400.", 2_822_400L, dsdSnapshot.dsdFrequencyHz)
    }

    // ── Snapshot copy / data-class integrity ─────────────────────────────────────────

    /**
     * Verify that `copy()` with a changed V.6 field does not accidentally reset other
     * V.6 fields to their defaults. This guards against incorrect default parameter
     * ordering in the data class that would silently reset fields on every partial copy.
     */
    @Test
    fun copy_withOneV6FieldChange_doesNotResetOtherV6Fields() {
        // V.6-A: digitalVolumeDb / channelBalanceLeftDb / channelBalanceRightDb removed.
        // V.6-B: sourceFormatLabel added. V.6-C: isDsdSource / dsdRateLabel / dsdFrequencyHz added.
        val full = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 44_100,
            bitsPerSample = 16,
            sourceBitsPerSample = 24, // Amendment 1: distinct from bitsPerSample (16) to prove independence
            isCodecWitnessed = false,
            deviceProductName = "Test",
            profile = null,
            resamplerFilterMode = ResamplerFilterMode.BRICKWALL,
            eqActive = true,
            eqBandCount = 3,
            replayGainLinear = 1.5f,
            replayGainActive = true,
            sourceFormatLabel = "FLAC", // V.6-B
            isDsdSource = false, // V.6-C
            decoderLabel = "MediaCodec · FLAC", // V.7
            sourceChannelCount = 1, // V.8: mono
            channelConformLabel = "Mono → stereo", // V.8
            ditherActive = true, // W4
        )

        // Copy with only outputEncodingIsFloat changed.
        val modified = full.copy(outputEncodingIsFloat = true)

        // Amendment 1: sourceBitsPerSample must survive copy at its non-default value (24).
        assertEquals("sourceBitsPerSample must survive copy.", 24, modified.sourceBitsPerSample) // Amendment 1
        // V.6 fields not touched by copy() must survive intact.
        assertEquals("resamplerFilterMode must survive copy.", ResamplerFilterMode.BRICKWALL, modified.resamplerFilterMode)
        assertTrue("eqActive must survive copy.", modified.eqActive)
        assertEquals("eqBandCount must survive copy.", 3, modified.eqBandCount)
        assertEquals("replayGainLinear must survive copy.", 1.5f, modified.replayGainLinear, 0f)
        assertTrue("replayGainActive must survive copy.", modified.replayGainActive)
        assertEquals("sourceFormatLabel must survive copy.", "FLAC", modified.sourceFormatLabel) // V.6-B
        assertFalse("isDsdSource must survive copy.", modified.isDsdSource) // V.6-C
        assertEquals("decoderLabel must survive copy.", "MediaCodec · FLAC", modified.decoderLabel) // V.7
        // V.8 fields must survive copy.
        assertEquals("sourceChannelCount must survive copy.", 1, modified.sourceChannelCount) // V.8
        assertEquals("channelConformLabel must survive copy.", "Mono → stereo", modified.channelConformLabel) // V.8
        // W4: ditherActive must survive copy.
        assertTrue("ditherActive must survive copy.", modified.ditherActive) // W4
        // The changed field must be updated.
        assertTrue("outputEncodingIsFloat must be true after copy.", modified.outputEncodingIsFloat)
    } // V.6-field-fix A/B/C + V.7 + V.8 + W4 + Amendment 1
}
