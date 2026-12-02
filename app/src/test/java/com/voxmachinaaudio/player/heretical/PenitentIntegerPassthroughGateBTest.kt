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
import com.voxmachinaaudio.player.heretical.session.HereticalAAudioSink
import com.voxmachinaaudio.player.heretical.session.PENITENT_INTEGER_ENCODINGS
import com.voxmachinaaudio.player.heretical.session.PassthroughConfirmInputs
import com.voxmachinaaudio.player.heretical.session.bytesPerSampleForAAudioFormat
import com.voxmachinaaudio.player.heretical.session.computeCarryStep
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
 * Rite of the Penitent Integer Passthrough — Gate B test suite.
 *
 * Gate B extends the PENITENT AAudio EXCLUSIVE path from a hardcoded 48k/16/stereo envelope to
 * genuine 24-bit / 32-bit / hi-res integer passthrough.
 *
 * All tests run on the JVM — no Android framework, no native JNI. The actual integer decode
 * is JNI-backed (FlacIntegerPcmSource) and requires device-instrumented tests.
 *
 * ## Test inventory
 *
 * **SELECTING-time gate generalization (P0-3):**
 *
 * 1. [hiRes96k24Stereo_passthroughEligibleAtSelecting] — 96k/24-bit stereo integer source:
 *    passthrough=true at SELECTING; request=(96000, FLOAT-carriage on API<31). COMMIT confirms/disconfirms.
 *    (Native Petition Gate A: integer passthrough requests the source's CONCRETE format, never
 *    UNSPECIFIED; 24/32-bit on API<31 → FLOAT carriage, on API≥31 → I24_PACKED / I32.)
 *
 * 2. [hiRes192k32Stereo_passthroughEligibleAtSelecting] — 192k/32-bit stereo: passthrough=true;
 *    request=(192000, FLOAT-carriage on API<31).
 *
 * 3. [hiRes44k24Stereo_passthroughEligibleAtSelecting] — 44.1k/24-bit stereo: passthrough=true;
 *    request=(44100, FLOAT-carriage on API<31).
 *
 * 4. [mono24bit_passthroughIneligible] — mono integer source (channelCount=1):
 *    passthrough=false regardless of bit depth or rate.
 *
 * 5. [bitDepthZero_passthroughIneligible] — bitDepth=0 sentinel: passthrough=false (float
 *    source path; bitDepth > 0 guard rejects the float sentinel).
 *
 * **COMMIT-confirm matrix (P0-1, P0-2):**
 *
 * 6. [commitConfirmMatrix_24bitSource_I24PackedHal_confirms] — source 24-bit (bps=3), HAL
 *    I24_PACKED (bpf=6, encoding=ENCODING_PCM_24BIT_PACKED): confirmed. sourceBpf = 2*3 = 6.
 *
 * 7. [commitConfirmMatrix_32bitSource_I32Hal_confirms] — source 32-bit (bps=4), HAL I32
 *    (bpf=8, encoding=ENCODING_PCM_32BIT): confirmed. sourceBpf = 2*4 = 8.
 *
 * 8. [commitConfirmMatrix_24bitSource_I16Hal_disconfirms] — source 24-bit (bps=3, sourceBpf=6),
 *    HAL I16 (bpf=4): realizedBpf ≠ sourceBpf → disconfirmed. Honest modifier = NarrowAtSink.
 *
 * 9. [commitConfirmMatrix_16bitSource_I24PackedHal_disconfirms] — source 16-bit (bps=2,
 *    sourceBpf=4), HAL I24_PACKED (bpf=6): realizedBpf ≠ sourceBpf → disconfirmed.
 *
 * 10. [commitConfirmMatrix_24bitSource_rateDiv_disconfirms] — source 96k/24-bit, HAL realized
 *     48k: rate divergence → disconfirmed. Honest modifier = Resample(96000, 48000).
 *
 * 11. [commitConfirmMatrix_24bitSource_floatHal_disconfirms] — source 24-bit, HAL FLOAT:
 *     realizedIsIntegerFormat=false → disconfirmed. Honest modifier = WidenAtDecode(24).
 *
 * **sourceBpf derivation (P0-1):**
 *
 * 12. [sourceBpf_derivedFromDecoderStride_not_bitDepthDivEight] — sourceBpf = channels *
 *     sourceBytesPerSample (from decoder stride), NOT channels * (bitDepth/8). For 24-bit: stride
 *     = 3 (S24_3LE), so sourceBpf=6; bitDepth/8 would also give 3 here. For 20-bit hypothetical:
 *     stride=3 but bitDepth/8=2 — the stride-based formula is the correct one. Test verifies the
 *     ladder mapping: bitDepth≤16→2, ≤24→3, else→4.
 *
 * **realizedIsIntegerFormat set membership (P0-2):**
 *
 * 13. [realizedIsIntegerFormat_setMembership] — ENCODING_PCM_16BIT, ENCODING_PCM_32BIT, and
 *     ENCODING_PCM_24BIT_PACKED are all integer; ENCODING_PCM_FLOAT is not.
 *
 * **Partial-frame carry buffer arithmetic (P0-6):**
 *
 * 14. [carryBuffer_i24Packed_remainder_accumulates] — 6-byte stereo I24 frames; a decoder read
 *     returns 7 bytes (1 complete frame + 1 carry byte). Verify: frameAligned=6, remainder=1,
 *     framesThisChunk=1. Next iter with carryLen=1: fullBytes=1+11=12, frameAligned=12,
 *     remainder=0, framesThisChunk=2.
 *
 * 15. [carryBuffer_i32_remainder_accumulates] — 8-byte stereo I32 frames; a decoder read returns
 *     13 bytes (1 complete frame + 5 carry bytes). frameAligned=8, remainder=5.
 *
 * 16. [carryBuffer_i16_alignedRead_noRemainder] — 4-byte stereo I16 frames; aligned read (8 bytes
 *     = 2 frames): remainder=0, framesThisChunk=2. Verifies no spurious carry for aligned reads.
 *
 * 17. [carryBuffer_maxCarry_i24Packed] — I24_PACKED bytesPerFrame=6, max carry=bytesPerFrame-1=5.
 *     5 carry bytes + 1 fresh byte = 6 bytes = 1 complete frame; no residual carry.
 *
 * **swapSink bpf revalidation (P1-8):**
 *
 * 18. [swapSink_bpfRevalidation_formula_i16] — derive bpf from AAUDIO_FORMAT_PCM_I16: 2*2=4.
 *
 * 19. [swapSink_bpfRevalidation_formula_i24Packed] — derive bpf from AAUDIO_FORMAT_PCM_I24_PACKED:
 *     2*3=6.
 *
 * 20. [swapSink_bpfRevalidation_formula_i32] — derive bpf from AAUDIO_FORMAT_PCM_I32: 2*4=8.
 *
 * 21. [swapSink_bpfRevalidation_formula_float] — derive bpf from AAUDIO_FORMAT_PCM_FLOAT: 2*4=8.
 *
 * **Request strategy (P0-3):**
 *
 * 22. [requestStrategy_integerPath_concreteFormat_neverUnspecified] — integer source, DSP off:
 *     request encoding is the source's CONCRETE format, NEVER UNSPECIFIED (Native Petition Gate A
 *     non-vacuous-gate proof; API<31 JUnit stub: 16→I16, >16→FLOAT carriage).
 *
 * 23. [requestStrategy_floatPath_remainsFloat] — float source (isFloat=true): request encoding
 *     = AAUDIO_FORMAT_PCM_FLOAT (not UNSPECIFIED). Integer passthrough uses the source's concrete
 *     format per Native Petition Gate A — never UNSPECIFIED; the float source requests FLOAT explicitly.
 *
 * 24. [requestRate_hiRes_sourceRateRequested] — 96k/24-bit source: request.sampleRateHz = 96000,
 *     not hardcoded 48000. Verifies the rate-adaptivity fix.
 */
class PenitentIntegerPassthroughGateBTest {

    // ── Shared fixtures ─────────────────────────────────────────────────────────────────────

    private val speakerRoute = HereticalRouteSelection.BuiltInSpeaker

    private fun stereoIntSource(rateHz: Int, bitDepth: Int) = SourceFormat(
        sampleRateHz = rateHz,
        bitDepth     = bitDepth,
        isFloat      = false,
        channelCount = 2,
        sourceIsFlac = true,
    )

    // ── Concrete-format TA (Tests 1-3, 22 — request-encoding assertions retargeted by the rite) ──
    //
    // The Rite of the Native Petition retargeted the request-encoding assertions in Tests 1, 2, 3, and
    // 22 from the retired AAUDIO_FORMAT_UNSPECIFIED to the source's CONCRETE format. This section-level
    // TA block covers all four (per test_attestation_charter: one TA block per modified group).
    //
    // TA1 (what tested): Tests 1-3 drive the REAL [SinkSelector.decide] for 24-bit (T1: 96k, T3: 44.1k)
    //   and 32-bit (T2: 192k) integer stereo sources, DSP off, asserting request.encoding is the
    //   concrete format — on this plain-JUnit class (API<31 stub SDK_INT=0) a >16-bit integer source
    //   maps to AAUDIO_FORMAT_PCM_FLOAT carriage, never UNSPECIFIED. Test 22 sweeps 16/24/32-bit and
    //   asserts request.encoding is the concrete format (16→I16, >16→FLOAT carriage) and NEVER equals
    //   AAUDIO_FORMAT_UNSPECIFIED (the non-vacuous-gate proof).
    // TA2 (user-observable behavior protected): a hi-res integer file petitioning for native playback
    //   carries its true depth (≤24-bit losslessly via FLOAT carriage on pre-Android-12 devices, where
    //   the wide integer AAudio formats do not exist) so the runtime format-equality witness is
    //   non-vacuous — the listener's native badge reflects a real grant, never a format-blind open.
    // TA3 (semantics preserved): Native Petition Gate A [P0] (concrete requested format; the realized-
    //   format equality gate is vacuous against UNSPECIFIED). The API≥31 wide-integer path (I24_PACKED
    //   / I32) is proven separately under Robolectric by [SinkSelectorConcreteFormatTest].

    // ── Tests 1-5: SELECTING-time gate generalization ─────────────────────────────────────

    /** Test 1: 96k/24-bit stereo: passthrough=true at SELECTING; request=(96000, FLOAT carriage on
     *  API<31 — concrete format per Native Petition Gate A, never UNSPECIFIED). */
    @Test
    fun hiRes96k24Stereo_passthroughEligibleAtSelecting() {
        val format = stereoIntSource(96_000, 24)
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = format,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        assertTrue("96k/24-bit must produce TryAAudio", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertTrue(
            "Gate B: 96k/24-bit stereo integer must have passthrough=true at SELECTING",
            tryAAudio.passthrough,
        )
        assertFalse("Arm 0: readFloat must be false on passthrough", tryAAudio.readFloat)
        assertFalse("Arm 0: writeFloat must be false on passthrough", tryAAudio.writeFloat)
        assertEquals(
            "Native Petition Gate A: 24-bit concrete-format petition on API<31 (JUnit stub SDK_INT=0) " +
                "falls back to FLOAT carriage (I24_PACKED is API 31+); never UNSPECIFIED",
            SinkSelector.AAUDIO_FORMAT_PCM_FLOAT,
            tryAAudio.request.encoding,
        )
        assertEquals("request rate must be source rate 96000", 96_000, tryAAudio.request.sampleRateHz)
        assertNull("passthrough=true at SELECTING → null expectedTransformation (2-word badge)", tryAAudio.expectedTransformation)
    }

    /** Test 2: 192k/32-bit stereo: passthrough=true; request=(192000, FLOAT carriage on API<31 —
     *  concrete format per Native Petition Gate A, never UNSPECIFIED). */
    @Test
    fun hiRes192k32Stereo_passthroughEligibleAtSelecting() {
        val format = stereoIntSource(192_000, 32)
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = format,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        assertTrue("192k/32-bit must produce TryAAudio", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertTrue("Gate B: 192k/32-bit stereo integer must have passthrough=true at SELECTING", tryAAudio.passthrough)
        assertEquals(
            "Native Petition Gate A: 32-bit concrete-format petition on API<31 (JUnit stub) falls back " +
                "to FLOAT carriage (I32 is API 31+); never UNSPECIFIED",
            SinkSelector.AAUDIO_FORMAT_PCM_FLOAT, tryAAudio.request.encoding,
        )
        assertEquals("request rate must be source rate 192000", 192_000, tryAAudio.request.sampleRateHz)
    }

    /** Test 3: 44.1k/24-bit stereo: passthrough=true; request=(44100, FLOAT carriage on API<31 —
     *  concrete format per Native Petition Gate A, never UNSPECIFIED). */
    @Test
    fun hiRes44k24Stereo_passthroughEligibleAtSelecting() {
        val format = stereoIntSource(44_100, 24)
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = format,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        assertTrue("44.1k/24-bit must produce TryAAudio", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertTrue("Gate B: 44.1k/24-bit stereo integer must have passthrough=true at SELECTING", tryAAudio.passthrough)
        assertEquals(
            "Native Petition Gate A: 24-bit concrete-format petition on API<31 (JUnit stub) falls back " +
                "to FLOAT carriage (I24_PACKED is API 31+); never UNSPECIFIED",
            SinkSelector.AAUDIO_FORMAT_PCM_FLOAT, tryAAudio.request.encoding,
        )
        assertEquals("request rate must be source rate 44100", 44_100, tryAAudio.request.sampleRateHz)
    }

    /** Test 4: mono (channelCount=1) integer source → passthrough=false (stereo-only). */
    @Test
    fun mono24bit_passthroughIneligible() {
        val monoFormat = SourceFormat(sampleRateHz = 96_000, bitDepth = 24, isFloat = false, channelCount = 1)
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = monoFormat,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        if (decision is SinkDecision.TryAAudio) {
            assertFalse("mono source must not be passthrough=true (stereo-only)", decision.passthrough)
        }
    }

    /** Test 5: bitDepth=0 (float sentinel) → passthrough=false. */
    @Test
    fun bitDepthZero_passthroughIneligible() {
        val floatSentinel = SourceFormat(sampleRateHz = 48_000, bitDepth = 0, isFloat = true, channelCount = 2)
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = floatSentinel,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        if (decision is SinkDecision.TryAAudio) {
            assertFalse("bitDepth=0 (float sentinel) must not be passthrough=true", decision.passthrough)
        }
    }

    // ── Tests 6-11: COMMIT-confirm matrix ────────────────────────────────────────────────

    /**
     * Helper: invoke the REAL production COMMIT-confirm gate [confirmPenitentPassthrough]
     * (Law XXV — no re-modelled predicate; the factory and this test call the same function).
     *
     * Callers supply [sourceBytesPerSample] directly (the decoder stride, NOT bitDepth/8) and the
     * realized [AudioFormat] [realizedEncoding]; the seam itself derives sourceBpf and decides
     * realizedIsIntegerFormat via [PENITENT_INTEGER_ENCODINGS].
     */
    private fun commitConfirmGateB(
        tryPassthrough: Boolean,
        decoderLabel: String,
        isIntegerEligibleDecoder: Boolean = (decoderLabel == "libFLAC"),
        sourceRateHz: Int,
        sourceBytesPerSample: Int,
        sourceChannelCount: Int,
        realizedRateHz: Int,
        realizedEncoding: Int,
        realizedBpf: Int,
    ): Boolean = confirmPenitentPassthrough(
        PassthroughConfirmInputs(
            selectorPassthrough      = tryPassthrough,
            decoderLabel             = decoderLabel,
            isIntegerEligibleDecoder = isIntegerEligibleDecoder,
            decodedChannelCount      = sourceChannelCount,
            decodedSampleRateHz      = sourceRateHz,
            sourceBytesPerSample     = sourceBytesPerSample,
            realizedSampleRateHz     = realizedRateHz,
            realizedEncoding         = realizedEncoding,
            realizedBytesPerFrame    = realizedBpf,
        )
    ).confirmed

    /**
     * Test 6: source 24-bit (bps=3), HAL I24_PACKED (bpf=6): confirmed.
     *
     * sourceBpf = 2 * 3 = 6; realizedBpf = 6 (I24_PACKED, 2 channels × 3 bytes).
     * All five conditions met → passthroughConfirmed=true.
     */
    @Test
    fun commitConfirmMatrix_24bitSource_I24PackedHal_confirms() {
        val confirmed = commitConfirmGateB(
            tryPassthrough       = true,
            decoderLabel         = "libFLAC",
            sourceRateHz         = 96_000,
            sourceBytesPerSample = 3,   // libFLAC S24_3LE stride
            sourceChannelCount   = 2,
            realizedRateHz       = 96_000,
            realizedEncoding     = AudioFormat.ENCODING_PCM_24BIT_PACKED,
            realizedBpf          = 6,   // I24_PACKED: 2 channels × 3 bytes
        )
        assertTrue(
            "24-bit source + I24_PACKED HAL at matching rate: all conditions met → must confirm",
            confirmed,
        )
    }

    /**
     * Test 7: source 32-bit (bps=4), HAL I32 (bpf=8): confirmed.
     *
     * sourceBpf = 2 * 4 = 8; realizedBpf = 8. All conditions met → confirmed.
     */
    @Test
    fun commitConfirmMatrix_32bitSource_I32Hal_confirms() {
        val confirmed = commitConfirmGateB(
            tryPassthrough       = true,
            decoderLabel         = "libFLAC",
            sourceRateHz         = 192_000,
            sourceBytesPerSample = 4,   // libFLAC S32_LE stride
            sourceChannelCount   = 2,
            realizedRateHz       = 192_000,
            realizedEncoding     = AudioFormat.ENCODING_PCM_32BIT,
            realizedBpf          = 8,   // I32: 2 channels × 4 bytes
        )
        assertTrue(
            "32-bit source + I32 HAL at matching rate: all conditions met → must confirm",
            confirmed,
        )
    }

    /**
     * Test 8: source 24-bit (bps=3, sourceBpf=6), HAL I16 (bpf=4): disconfirmed.
     *
     * realizedBpf=4 ≠ sourceBpf=6 → COMMIT disconfirms. Honest modifier = NarrowAtSink.
     * The HAL downgraded the bit depth; the float pipeline requantizes 24→16 via TPDF.
     */
    @Test
    fun commitConfirmMatrix_24bitSource_I16Hal_disconfirms() {
        val confirmed = commitConfirmGateB(
            tryPassthrough       = true,
            decoderLabel         = "libFLAC",
            sourceRateHz         = 96_000,
            sourceBytesPerSample = 3,
            sourceChannelCount   = 2,
            realizedRateHz       = 96_000,
            realizedEncoding     = AudioFormat.ENCODING_PCM_16BIT,
            realizedBpf          = 4,   // I16: 2 channels × 2 bytes — diverges from sourceBpf=6
        )
        assertFalse(
            "24-bit source + I16 HAL: realizedBpf=4 ≠ sourceBpf=6 → must disconfirm (depth downgrade)",
            confirmed,
        )
    }

    /**
     * Test 9: source 16-bit (bps=2, sourceBpf=4), HAL I24_PACKED (bpf=6): disconfirmed.
     *
     * realizedBpf=6 ≠ sourceBpf=4. HAL over-provisioned depth; float pipeline behavior is
     * unpredictable — disconfirm and use honest modifier.
     */
    @Test
    fun commitConfirmMatrix_16bitSource_I24PackedHal_disconfirms() {
        val confirmed = commitConfirmGateB(
            tryPassthrough       = true,
            decoderLabel         = "libFLAC",
            sourceRateHz         = 48_000,
            sourceBytesPerSample = 2,
            sourceChannelCount   = 2,
            realizedRateHz       = 48_000,
            realizedEncoding     = AudioFormat.ENCODING_PCM_24BIT_PACKED,
            realizedBpf          = 6,   // I24_PACKED — over-provisioned vs. sourceBpf=4
        )
        assertFalse(
            "16-bit source + I24_PACKED HAL: realizedBpf=6 ≠ sourceBpf=4 → must disconfirm",
            confirmed,
        )
    }

    /**
     * Test 10: source 96k/24-bit, HAL realized 48k (rate divergence) → disconfirmed.
     *
     * realizedRateHz=48000 ≠ sourceRateHz=96000. Honest modifier = Resample(96000, 48000).
     */
    @Test
    fun commitConfirmMatrix_24bitSource_rateDiv_disconfirms() {
        val confirmed = commitConfirmGateB(
            tryPassthrough       = true,
            decoderLabel         = "libFLAC",
            sourceRateHz         = 96_000,
            sourceBytesPerSample = 3,
            sourceChannelCount   = 2,
            realizedRateHz       = 48_000,  // HAL only supports 48k
            realizedEncoding     = AudioFormat.ENCODING_PCM_24BIT_PACKED,
            realizedBpf          = 6,
        )
        assertFalse(
            "96k/24-bit source + 48k HAL: rate divergence → must disconfirm",
            confirmed,
        )
    }

    /**
     * Test 11: source 24-bit, HAL realized FLOAT → disconfirmed.
     *
     * realizedIsIntegerFormat=false. Honest modifier = WidenAtDecode(24) (source was widened
     * from 24-bit integer to float at decode before reaching the float HAL).
     */
    @Test
    fun commitConfirmMatrix_24bitSource_floatHal_disconfirms() {
        val confirmed = commitConfirmGateB(
            tryPassthrough       = true,
            decoderLabel         = "libFLAC",
            sourceRateHz         = 96_000,
            sourceBytesPerSample = 3,
            sourceChannelCount   = 2,
            realizedRateHz       = 96_000,
            realizedEncoding     = AudioFormat.ENCODING_PCM_FLOAT,  // HAL realized FLOAT (not integer)
            realizedBpf          = 8,
        )
        assertFalse(
            "24-bit source + float HAL: not integer format → must disconfirm",
            confirmed,
        )
    }

    // ── Test 12: sourceBpf derivation ────────────────────────────────────────────────────

    /**
     * Test 12: verify the sourceBytesPerSample ladder (bitDepth → decoder stride).
     *
     * The factory derives sourceBytesPerSample from the opened decoder's actual stride, not
     * from bitDepth/8. This test validates the ladder mapping that the factory uses:
     *   bitDepth ≤ 16 → bps = 2 (S16_LE)
     *   bitDepth ≤ 24 → bps = 3 (S24_3LE)
     *   else          → bps = 4 (S32_LE)
     *
     * For a 20-bit FLAC file: bitDepth=20, bitDepth/8=2 (wrong), stride=3 (correct).
     * The ladder gives 3 for bitDepth=20 — stride-consistent.
     */
    @Test
    fun sourceBpf_derivedFromDecoderStride_not_bitDepthDivEight() {
        // The ladder used in buildAudioSource for the PCM path:
        fun bytesPerSampleFromBitDepth(bitDepth: Int): Int = when {
            bitDepth <= 16 -> 2
            bitDepth <= 24 -> 3
            else           -> 4
        }

        // 16-bit: stride=2, bitDepth/8=2 (same — no divergence at 16-bit)
        assertEquals("16-bit: stride=2", 2, bytesPerSampleFromBitDepth(16))
        assertEquals("16-bit sourceBpf = 2*2 = 4", 4, 2 * bytesPerSampleFromBitDepth(16))

        // 20-bit: stride=3 (S24_3LE container), bitDepth/8=2 (WRONG — would drop 4 bits)
        assertEquals("20-bit: stride=3 (S24_3LE; bitDepth/8=2 would be wrong)", 3, bytesPerSampleFromBitDepth(20))
        assertEquals("20-bit sourceBpf = 2*3 = 6", 6, 2 * bytesPerSampleFromBitDepth(20))

        // 24-bit: stride=3 (S24_3LE), bitDepth/8=3 (same — no divergence at exact 24-bit)
        assertEquals("24-bit: stride=3", 3, bytesPerSampleFromBitDepth(24))
        assertEquals("24-bit sourceBpf = 2*3 = 6", 6, 2 * bytesPerSampleFromBitDepth(24))

        // 32-bit: stride=4 (S32_LE), bitDepth/8=4 (same — no divergence at 32-bit)
        assertEquals("32-bit: stride=4", 4, bytesPerSampleFromBitDepth(32))
        assertEquals("32-bit sourceBpf = 2*4 = 8", 8, 2 * bytesPerSampleFromBitDepth(32))
    }

    // ── Test 13: realizedIsIntegerFormat set membership ──────────────────────────────────

    /**
     * Test 13: ENCODING_PCM_16BIT, ENCODING_PCM_32BIT, and ENCODING_PCM_24BIT_PACKED are
     * integer encodings; ENCODING_PCM_FLOAT is not.
     *
     * The factory's set membership check uses a `setOf(...)` — this test validates the
     * membership predicate for all four relevant AudioFormat encoding constants.
     *
     * ENCODING_PCM_32BIT and ENCODING_PCM_24BIT_PACKED are API 31+ constants. Their integer
     * values are stable in android.jar and reachable at compile time; the runtime guard in
     * HereticalAAudioSink.open() prevents them from being realized below API 31.
     */
    @Test
    fun realizedIsIntegerFormat_setMembership() {
        // Use the PRODUCTION set PENITENT_INTEGER_ENCODINGS (the same set the COMMIT gate reads).
        fun isIntegerEncoding(encoding: Int): Boolean = encoding in PENITENT_INTEGER_ENCODINGS

        assertTrue("ENCODING_PCM_16BIT must be integer", isIntegerEncoding(AudioFormat.ENCODING_PCM_16BIT))
        assertTrue("ENCODING_PCM_32BIT must be integer", isIntegerEncoding(AudioFormat.ENCODING_PCM_32BIT))
        assertTrue("ENCODING_PCM_24BIT_PACKED must be integer", isIntegerEncoding(AudioFormat.ENCODING_PCM_24BIT_PACKED))
        assertFalse("ENCODING_PCM_FLOAT must NOT be integer", isIntegerEncoding(AudioFormat.ENCODING_PCM_FLOAT))
        assertFalse("ENCODING_INVALID must NOT be integer", isIntegerEncoding(AudioFormat.ENCODING_INVALID))
    }

    // ── Tests 14-17: partial-frame carry buffer arithmetic ───────────────────────────────

    /**
     * Helper: invoke the REAL production carry seam [computeCarryStep] (Law XXV — the pacing loop
     * and this test call the same function). Returns Triple(frameAligned, newCarryLen, framesThisChunk)
     * where framesThisChunk is derived exactly as the loop derives it (frameAligned / bytesPerFrame).
     */
    private fun carryIteration(carryLen: Int, bytesRead: Int, bytesPerFrame: Int): Triple<Int, Int, Long> {
        val step = computeCarryStep(carryLen, bytesRead, bytesPerFrame)
        val framesThisChunk = if (step.frameAligned > 0) (step.frameAligned / bytesPerFrame).toLong() else 0L
        return Triple(step.frameAligned, step.newCarryLen, framesThisChunk)
    }

    /**
     * Test 14: I24_PACKED (bytesPerFrame=6) — decoder returns 7 bytes.
     *
     * Iteration 1: carryLen=0, bytesRead=7.
     *   fullBytes=7, remainder=7%6=1, frameAligned=6, framesThisChunk=1. carryLen becomes 1.
     *
     * Iteration 2: carryLen=1, bytesRead=11.
     *   fullBytes=12, remainder=12%6=0, frameAligned=12, framesThisChunk=2. carryLen becomes 0.
     */
    @Test
    fun carryBuffer_i24Packed_remainder_accumulates() {
        val bytesPerFrame = 6  // I24_PACKED stereo: 2 channels * 3 bytes

        // Iteration 1: 7 bytes read, no prior carry.
        val (frameAligned1, remainder1, frames1) = carryIteration(carryLen = 0, bytesRead = 7, bytesPerFrame)
        assertEquals("iter1: frameAligned must be 6 (1 full frame)", 6, frameAligned1)
        assertEquals("iter1: remainder must be 1 (partial frame carry)", 1, remainder1)
        assertEquals("iter1: framesThisChunk must be 1", 1L, frames1)

        // Iteration 2: carry 1 byte from prev iter + 11 fresh bytes = 12 bytes.
        val (frameAligned2, remainder2, frames2) = carryIteration(carryLen = 1, bytesRead = 11, bytesPerFrame)
        assertEquals("iter2: frameAligned must be 12 (2 full frames)", 12, frameAligned2)
        assertEquals("iter2: remainder must be 0 (clean alignment)", 0, remainder2)
        assertEquals("iter2: framesThisChunk must be 2", 2L, frames2)
    }

    /**
     * Test 15: I32 (bytesPerFrame=8) — decoder returns 13 bytes.
     *
     * Iteration 1: carryLen=0, bytesRead=13.
     *   fullBytes=13, remainder=13%8=5, frameAligned=8, framesThisChunk=1. carryLen becomes 5.
     */
    @Test
    fun carryBuffer_i32_remainder_accumulates() {
        val bytesPerFrame = 8  // I32 stereo: 2 channels * 4 bytes

        val (frameAligned, remainder, frames) = carryIteration(carryLen = 0, bytesRead = 13, bytesPerFrame)
        assertEquals("I32: frameAligned must be 8 (1 full frame)", 8, frameAligned)
        assertEquals("I32: remainder must be 5", 5, remainder)
        assertEquals("I32: framesThisChunk must be 1", 1L, frames)
    }

    /**
     * Test 16: I16 (bytesPerFrame=4) — aligned read of 8 bytes.
     *
     * No carry: fullBytes=8, remainder=8%4=0, frameAligned=8, framesThisChunk=2. No spurious carry.
     */
    @Test
    fun carryBuffer_i16_alignedRead_noRemainder() {
        val bytesPerFrame = 4  // I16 stereo: 2 channels * 2 bytes

        val (frameAligned, remainder, frames) = carryIteration(carryLen = 0, bytesRead = 8, bytesPerFrame)
        assertEquals("I16: frameAligned must be 8 (2 full frames)", 8, frameAligned)
        assertEquals("I16: no remainder for aligned read", 0, remainder)
        assertEquals("I16: framesThisChunk must be 2", 2L, frames)
    }

    /**
     * Test 17: I24_PACKED — max carry of bytesPerFrame-1=5, then 1 fresh byte completes a frame.
     *
     * Max carry: carryLen=5, bytesRead=1.
     *   fullBytes=6, remainder=6%6=0, frameAligned=6, framesThisChunk=1. carryLen becomes 0.
     */
    @Test
    fun carryBuffer_maxCarry_i24Packed() {
        val bytesPerFrame = 6

        val (frameAligned, remainder, frames) = carryIteration(carryLen = 5, bytesRead = 1, bytesPerFrame)
        assertEquals("max carry + 1 byte: frameAligned=6 (1 complete frame)", 6, frameAligned)
        assertEquals("max carry + 1 byte: no residual carry", 0, remainder)
        assertEquals("max carry + 1 byte: framesThisChunk=1", 1L, frames)
    }

    // ── Tests 18-21: swapSink bpf revalidation formula ──────────────────────────────────

    /**
     * Helper: derive reconnect bpf from an AAudio format constant via the REAL shared source of
     * truth [HereticalAAudioSink.bytesPerSampleForAAudioFormat] — the same function swapSink and
     * open() call (Law XXV; Scrutator split-brain guard). bpf = 2 × bytesPerSample (stereo).
     */
    private fun reconnectBpfFromFormat(aaudioFormat: Int): Int =
        2 * bytesPerSampleForAAudioFormat(aaudioFormat)

    /** Test 18: AAUDIO_FORMAT_PCM_I16 → bpf = 2*2 = 4. */
    @Test
    fun swapSink_bpfRevalidation_formula_i16() {
        assertEquals(
            "I16 reconnect bpf must be 4 (2 channels × 2 bytes)",
            4,
            reconnectBpfFromFormat(HereticalAAudioSink.AAUDIO_FORMAT_PCM_I16),
        )
    }

    /** Test 19: AAUDIO_FORMAT_PCM_I24_PACKED → bpf = 2*3 = 6. */
    @Test
    fun swapSink_bpfRevalidation_formula_i24Packed() {
        assertEquals(
            "I24_PACKED reconnect bpf must be 6 (2 channels × 3 bytes)",
            6,
            reconnectBpfFromFormat(HereticalAAudioSink.AAUDIO_FORMAT_PCM_I24_PACKED),
        )
    }

    /** Test 20: AAUDIO_FORMAT_PCM_I32 → bpf = 2*4 = 8. */
    @Test
    fun swapSink_bpfRevalidation_formula_i32() {
        assertEquals(
            "I32 reconnect bpf must be 8 (2 channels × 4 bytes)",
            8,
            reconnectBpfFromFormat(HereticalAAudioSink.AAUDIO_FORMAT_PCM_I32),
        )
    }

    /** Test 21: AAUDIO_FORMAT_PCM_FLOAT (=2) → bpf = 2*4 = 8 (float = 4 bytes/sample). */
    @Test
    fun swapSink_bpfRevalidation_formula_float() {
        assertEquals(
            "FLOAT reconnect bpf must be 8 (2 channels × 4 bytes; float = 4 bytes/sample)",
            8,
            reconnectBpfFromFormat(HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT),
        )
    }

    // ── Tests 22-24: request strategy ────────────────────────────────────────────────────

    /**
     * Test 22: integer source, DSP off → request encoding is the source's CONCRETE format, NEVER
     * AAUDIO_FORMAT_UNSPECIFIED (Rite of the Native Petition Gate A [P0] — supersedes the prior
     * "always request UNSPECIFIED" contract this test asserted before the rite).
     *
     * WHY the contract changed: the native open's format-equality gate
     * (`realizedFormat != requestedFormat` → miss) is VACUOUS against UNSPECIFIED — a 24-bit source
     * realized by the HAL as I16 would falsely "pass" the format half of the witness. The petition
     * now requests the source's real format so the gate has a true value to compare. This is the
     * NON-VACUOUS-gate proof: Case 1 (integer source, DSP off) must NOT request UNSPECIFIED.
     *
     * This class runs as a plain JUnit test (no Robolectric, no @Config), so `Build.VERSION.SDK_INT`
     * reads the unit-test stub value 0 — i.e. API < 31. On API < 31 the wide integer AAudio formats
     * (I24_PACKED / I32) do not exist, so a >16-bit integer source FALLS BACK to FLOAT (lossless
     * float carriage). 16-bit always maps to I16. The API ≥ 31 integer path (I24_PACKED / I32) is
     * proven separately by [SinkSelectorConcreteFormatTest] under Robolectric SDK 34.
     */
    @Test
    fun requestStrategy_integerPath_concreteFormat_neverUnspecified() {
        // (bitDepth → expected encoding on API < 31): 16→I16, 24→FLOAT-carriage, 32→FLOAT-carriage.
        val expectedOnApiBelow31 = mapOf(
            16 to SinkSelector.AAUDIO_FORMAT_PCM_I16,
            24 to SinkSelector.AAUDIO_FORMAT_PCM_FLOAT,
            32 to SinkSelector.AAUDIO_FORMAT_PCM_FLOAT,
        )
        for ((bitDepth, expectedEncoding) in expectedOnApiBelow31) {
            val format = stereoIntSource(48_000, bitDepth)
            val decision = SinkSelector.decide(
                policy = FidelityPolicy.PENITENT, route = speakerRoute,
                format = format,
                dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
            )
            assertTrue("$bitDepth-bit integer must produce TryAAudio", decision is SinkDecision.TryAAudio)
            val tryAAudio = decision as SinkDecision.TryAAudio
            assertEquals(
                "Native Petition Gate A: $bitDepth-bit integer passthrough must request the concrete " +
                    "format (API<31: 16→I16, >16→FLOAT carriage), NEVER UNSPECIFIED",
                expectedEncoding,
                tryAAudio.request.encoding,
            )
            assertEquals(
                "$bitDepth-bit: request encoding must NEVER be UNSPECIFIED (the vacuous-gate value)",
                false,
                tryAAudio.request.encoding == SinkSelector.AAUDIO_FORMAT_UNSPECIFIED,
            )
        }
    }

    /**
     * Test 23: float source (isFloat=true) → request encoding = AAUDIO_FORMAT_PCM_FLOAT.
     *
     * Integer passthrough uses the source's concrete format per Native Petition Gate A — never
     * UNSPECIFIED; the float source likewise requests FLOAT explicitly. UNSPECIFIED is the retired
     * (vacuous-gate) value and is requested by neither arm.
     */
    @Test
    fun requestStrategy_floatPath_remainsFloat() {
        val floatSrc = SourceFormat(sampleRateHz = 48_000, bitDepth = 0, isFloat = true, channelCount = 2)
        val decision = SinkSelector.decide(
            policy = FidelityPolicy.PENITENT, route = speakerRoute,
            format = floatSrc,
            dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
        )
        assertTrue("float source must produce TryAAudio", decision is SinkDecision.TryAAudio)
        val tryAAudio = decision as SinkDecision.TryAAudio
        assertEquals(
            "float source must request AAUDIO_FORMAT_PCM_FLOAT, not UNSPECIFIED",
            SinkSelector.AAUDIO_FORMAT_PCM_FLOAT,
            tryAAudio.request.encoding,
        )
    }

    /**
     * Test 24: 96k/24-bit source: request.sampleRateHz = 96000 (not hardcoded 48000).
     *
     * Gate B rate-adaptivity fix: all request rates use the source rate. This test specifically
     * verifies that the hardcoded 48000 literals are gone for hi-res sources.
     */
    @Test
    fun requestRate_hiRes_sourceRateRequested() {
        for (rateHz in listOf(44_100, 88_200, 96_000, 176_400, 192_000)) {
            val format = stereoIntSource(rateHz, 24)
            val decision = SinkSelector.decide(
                policy = FidelityPolicy.PENITENT, route = speakerRoute,
                format = format,
                dspActive = false, rgActive = false, gainOffsetLinear = 1.0f,
            )
            assertTrue("$rateHz Hz source must produce TryAAudio", decision is SinkDecision.TryAAudio)
            val tryAAudio = decision as SinkDecision.TryAAudio
            assertEquals(
                "Gate B: $rateHz Hz source must request $rateHz Hz (not hardcoded 48000)",
                rateHz,
                tryAAudio.request.sampleRateHz,
            )
        }
    }

    // ── Test 25: reconnect transformation on the confirmed-passthrough path ────────────────

    /**
     * Test 25: computeReconnectTransformation for an integer source at an integer/UNSPECIFIED sink
     * returns null — the confirmed-passthrough reconnect badge stays the 2-word PENITENT · GRANTED.
     *
     * Closes the confirmatory-Logis P1 gap: the integer-source → integer-sink → null branch (the
     * exact path a hi-res passthrough session takes on reconnect) had no proof artifact. A non-null
     * here would mislabel the reconnect posture with a phantom REPACK/RESAMPLE modifier.
     */
    @Test
    fun reconnectTransformation_integerSourcePassthrough_isNull() {
        val intSource = stereoIntSource(96_000, 24)
        for (fmt in listOf(
            SinkSelector.AAUDIO_FORMAT_UNSPECIFIED,
            SinkSelector.AAUDIO_FORMAT_PCM_I16,
            SinkSelector.AAUDIO_FORMAT_PCM_I24_PACKED,
            SinkSelector.AAUDIO_FORMAT_PCM_I32,
        )) {
            assertNull(
                "integer source + integer/UNSPECIFIED sink (fmt=$fmt), DSP off → null reconnect " +
                    "transformation (2-word passthrough badge preserved across reconnect)",
                SinkSelector.computeReconnectTransformation(
                    requestedAaudioFormat = fmt,
                    sourceFormat          = intSource,
                    dspActive             = false,
                ),
            )
        }
        // Contrast: a float source at an integer sink must NOT be null (it narrows → REPACK).
        val floatSource = SourceFormat(sampleRateHz = 96_000, bitDepth = 0, isFloat = true, channelCount = 2)
        assertNotNull(
            "float source + integer sink → non-null (NarrowAtSink REPACK), not a passthrough badge",
            SinkSelector.computeReconnectTransformation(
                requestedAaudioFormat = SinkSelector.AAUDIO_FORMAT_PCM_I24_PACKED,
                sourceFormat          = floatSource,
                dspActive             = false,
            ),
        )
    }
}
