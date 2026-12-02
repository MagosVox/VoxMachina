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
import com.voxmachinaaudio.player.heretical.session.PENITENT_INTEGER_ENCODINGS
import com.voxmachinaaudio.player.heretical.session.PassthroughConfirmInputs
import com.voxmachinaaudio.player.heretical.session.confirmPenitentPassthrough
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Penitent Integer Passthrough — Gate C test suite.
 *
 * Gate C extends the COMMIT decoder gate beyond `"libFLAC"` to the FFmpeg-integer path
 * (WAV, ALAC, AIFF, WavPack). The authoritative codec condition is now
 * [PassthroughConfirmInputs.isIntegerEligibleDecoder] — a boolean settled at open time by
 * [FfmpegNativeBridge.isIntegerEligible] (for the FFmpeg path) or always-true (libFLAC).
 * Float-native FFmpeg codecs (MP3, AAC, Vorbis, Opus) return false.
 *
 * All tests call the REAL production gate [confirmPenitentPassthrough] (Law XXV — no
 * re-modelled predicate). JNI-bound decode is device-instrumented (noted as carry).
 *
 * ## Test inventory
 *
 * **COMMIT-gate generalization (Gate C §IV):**
 *
 * 1. [commitGateC_ffmpegInteger_matchingGeometry_confirms] — FFmpeg decoder,
 *    isIntegerEligibleDecoder=true, stereo, matching rate and bpf → confirmed.
 *
 * 2. [commitGateC_ffmpegFloat_ineligible_disconfirms] — FFmpeg decoder,
 *    isIntegerEligibleDecoder=false (float-native codec MP3/AAC/Opus) → disconfirmed
 *    regardless of geometry. This is the fidelity guard: a wrong true here is a silent lie.
 *
 * 3. [commitGateC_ffmpegInteger_rateDivergence_disconfirms] — FFmpeg-integer decoder,
 *    isIntegerEligibleDecoder=true, but HAL realized a different rate → disconfirmed.
 *
 * 4. [commitGateC_ffmpegInteger_bpfMismatch_disconfirms] — FFmpeg-integer decoder,
 *    geometry divergence (sourceBpf ≠ realizedBpf) → disconfirmed.
 *
 * 5. [commitGateC_ffmpegInteger_floatHal_disconfirms] — FFmpeg-integer decoder,
 *    isIntegerEligibleDecoder=true, but HAL realized FLOAT → disconfirmed (not an integer
 *    format; the float packer would transform the bits).
 *
 * 6. [commitGateC_libFlac_stillConfirms_viaIsIntegerEligible] — libFLAC path still confirms
 *    with isIntegerEligibleDecoder=true. Gate C must not break Gate A/B behaviour.
 *
 * 7. [commitGateC_mediaCodecFallback_ineligible_disconfirms] — MediaCodec fallback decoder,
 *    isIntegerEligibleDecoder=false → disconfirmed (MediaCodec is not integer-passthrough-eligible).
 *
 * 8. [commitGateC_dsdDecimator_ineligible_disconfirms] — DSD Decimator path,
 *    isIntegerEligibleDecoder=false → disconfirmed.
 *
 * **WAV/ALAC specific geometry (Gate C §IV):**
 *
 * 9. [commitGateC_wav16bit_stereo_I16Hal_confirms] — WAV 16-bit stereo, HAL I16: confirms.
 *    sourceBpf = 2*2 = 4; realizedBpf = 4.
 *
 * 10. [commitGateC_alac24bit_stereo_I24PackedHal_confirms] — ALAC 24-bit stereo, HAL
 *     I24_PACKED: confirms. sourceBpf = 2*3 = 6; realizedBpf = 6.
 *
 * 11. [commitGateC_wav32bit_stereo_I32Hal_confirms] — WAV 32-bit stereo, HAL I32: confirms.
 *     sourceBpf = 2*4 = 8; realizedBpf = 8.
 *
 * 12. [commitGateC_mono_ffmpegInteger_disconfirms] — FFmpeg-integer decoder, mono source
 *     (channelCount=1) → disconfirmed (stereo-only constraint unchanged in Gate C).
 */
class PenitentIntegerPassthroughGateCTest {

    /**
     * Call the REAL production COMMIT-confirm gate [confirmPenitentPassthrough] (Law XXV).
     */
    private fun commitConfirmGateC(
        tryPassthrough: Boolean = true,
        decoderLabel: String,
        isIntegerEligibleDecoder: Boolean,
        sourceRateHz: Int,
        sourceBytesPerSample: Int,
        sourceChannelCount: Int = 2,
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
     * Test 1: FFmpeg-integer decoder, isIntegerEligibleDecoder=true, stereo, matching geometry
     * → confirmed. This is the WAV/ALAC happy path.
     *
     * sourceBpf = 2 * 3 = 6 (24-bit, S24_3LE stride); realizedBpf = 6 (I24_PACKED stereo).
     */
    @Test
    fun commitGateC_ffmpegInteger_matchingGeometry_confirms() {
        val confirmed = commitConfirmGateC(
            decoderLabel             = "FFmpeg",
            isIntegerEligibleDecoder = true,
            sourceRateHz             = 96_000,
            sourceBytesPerSample     = 3,  // 24-bit ALAC / WAV S24_3LE stride
            realizedRateHz           = 96_000,
            realizedEncoding         = AudioFormat.ENCODING_PCM_24BIT_PACKED,
            realizedBpf              = 6,  // 2 channels × 3 bytes
        )
        assertTrue(
            "FFmpeg-integer (isIntegerEligible=true) + matching geometry: all conditions met → must confirm",
            confirmed,
        )
    }

    /**
     * Test 2: FFmpeg decoder, isIntegerEligibleDecoder=false (float-native codec).
     *
     * This is the critical fidelity guard: MP3/AAC/Vorbis/Opus are float-native in FFmpeg.
     * Even with otherwise matching geometry, disconfirm is mandatory — delivering float bytes
     * as integer passthrough is a silent corruption.
     */
    @Test
    fun commitGateC_ffmpegFloat_ineligible_disconfirms() {
        val confirmed = commitConfirmGateC(
            decoderLabel             = "FFmpeg",
            isIntegerEligibleDecoder = false,  // float-native codec: MP3, AAC, Vorbis, Opus
            sourceRateHz             = 48_000,
            sourceBytesPerSample     = 4,      // float source reports 4 (float32)
            realizedRateHz           = 48_000,
            realizedEncoding         = AudioFormat.ENCODING_PCM_16BIT,
            realizedBpf              = 4,
        )
        assertFalse(
            "FFmpeg float-native (isIntegerEligible=false): must disconfirm — integer passthrough " +
                "of float-native bytes is a silent fidelity lie",
            confirmed,
        )
    }

    /**
     * Test 3: FFmpeg-integer decoder, isIntegerEligibleDecoder=true, but HAL realized a
     * different rate (96k source → 48k HAL) → disconfirmed. Rate divergence is always fatal.
     */
    @Test
    fun commitGateC_ffmpegInteger_rateDivergence_disconfirms() {
        val confirmed = commitConfirmGateC(
            decoderLabel             = "FFmpeg",
            isIntegerEligibleDecoder = true,
            sourceRateHz             = 96_000,
            sourceBytesPerSample     = 3,
            realizedRateHz           = 48_000,  // HAL downsampled — passthrough impossible
            realizedEncoding         = AudioFormat.ENCODING_PCM_24BIT_PACKED,
            realizedBpf              = 6,
        )
        assertFalse(
            "FFmpeg-integer + rate divergence (96k→48k): rate mismatch → must disconfirm",
            confirmed,
        )
    }

    /**
     * Test 4: FFmpeg-integer decoder, bpf mismatch (HAL realized a different depth).
     *
     * Source is 24-bit (sourceBpf = 6), but HAL realized I16 (realizedBpf = 4).
     * The byte geometry identity fails → disconfirmed.
     */
    @Test
    fun commitGateC_ffmpegInteger_bpfMismatch_disconfirms() {
        val confirmed = commitConfirmGateC(
            decoderLabel             = "FFmpeg",
            isIntegerEligibleDecoder = true,
            sourceRateHz             = 44_100,
            sourceBytesPerSample     = 3,  // 24-bit ALAC; sourceBpf = 2*3 = 6
            realizedRateHz           = 44_100,
            realizedEncoding         = AudioFormat.ENCODING_PCM_16BIT,
            realizedBpf              = 4,  // HAL realized 16-bit; 4 ≠ 6 → depth mismatch
        )
        assertFalse(
            "FFmpeg-integer 24-bit source + I16 HAL: bpf mismatch (6≠4) → must disconfirm",
            confirmed,
        )
    }

    /**
     * Test 5: FFmpeg-integer decoder, isIntegerEligibleDecoder=true, but HAL realized FLOAT.
     *
     * realizedIsIntegerFormat=false → disconfirmed. A float HAL means bits ARE changed at
     * the packer (integer source widened to float32), making passthrough semantically false.
     */
    @Test
    fun commitGateC_ffmpegInteger_floatHal_disconfirms() {
        val confirmed = commitConfirmGateC(
            decoderLabel             = "FFmpeg",
            isIntegerEligibleDecoder = true,
            sourceRateHz             = 48_000,
            sourceBytesPerSample     = 2,  // 16-bit WAV
            realizedRateHz           = 48_000,
            realizedEncoding         = AudioFormat.ENCODING_PCM_FLOAT,  // float HAL
            realizedBpf              = 8,
        )
        assertFalse(
            "FFmpeg-integer + float HAL: not integer format → must disconfirm (float HAL transforms bits)",
            confirmed,
        )
    }

    /**
     * Test 6: libFLAC path still confirms with isIntegerEligibleDecoder=true.
     *
     * Gate C must not break Gate A / Gate B libFLAC behaviour. The condition change from
     * `decoderLabel == "libFLAC"` to `isIntegerEligibleDecoder` must be backward-compatible
     * when the caller correctly populates isIntegerEligibleDecoder=true for libFLAC.
     */
    @Test
    fun commitGateC_libFlac_stillConfirms_viaIsIntegerEligible() {
        val confirmed = commitConfirmGateC(
            decoderLabel             = "libFLAC",
            isIntegerEligibleDecoder = true,   // libFLAC is always integer-native
            sourceRateHz             = 96_000,
            sourceBytesPerSample     = 3,
            realizedRateHz           = 96_000,
            realizedEncoding         = AudioFormat.ENCODING_PCM_24BIT_PACKED,
            realizedBpf              = 6,
        )
        assertTrue(
            "libFLAC + isIntegerEligibleDecoder=true + matching geometry: Gate C must not break " +
                "Gate A/B libFLAC confirmation",
            confirmed,
        )
    }

    /**
     * Test 7: MediaCodec fallback decoder, isIntegerEligibleDecoder=false → disconfirmed.
     *
     * The fallback path is never integer-passthrough-eligible — it goes through MediaCodec
     * which may resample, remix, or convert. The `isIntegerEligibleDecoder=false` guard
     * catches this before any geometry check.
     */
    @Test
    fun commitGateC_mediaCodecFallback_ineligible_disconfirms() {
        val confirmed = commitConfirmGateC(
            decoderLabel             = "MediaCodec · FLAC (fallback)",
            isIntegerEligibleDecoder = false,  // MediaCodec fallback is not integer-eligible
            sourceRateHz             = 48_000,
            sourceBytesPerSample     = 2,
            realizedRateHz           = 48_000,
            realizedEncoding         = AudioFormat.ENCODING_PCM_16BIT,
            realizedBpf              = 4,
        )
        assertFalse(
            "MediaCodec fallback (isIntegerEligible=false): must disconfirm regardless of geometry",
            confirmed,
        )
    }

    /**
     * Test 8: DSD Decimator path, isIntegerEligibleDecoder=false → disconfirmed.
     *
     * DSD→PCM produces float32 internally; the DSD path is never integer-passthrough-eligible.
     */
    @Test
    fun commitGateC_dsdDecimator_ineligible_disconfirms() {
        val confirmed = commitConfirmGateC(
            decoderLabel             = "DSD Decimator",
            isIntegerEligibleDecoder = false,  // DSD produces float32 internally
            sourceRateHz             = 48_000,
            sourceBytesPerSample     = 4,      // float32 = 4 bytes
            realizedRateHz           = 48_000,
            realizedEncoding         = AudioFormat.ENCODING_PCM_32BIT,
            realizedBpf              = 8,
        )
        assertFalse(
            "DSD Decimator (isIntegerEligible=false): must disconfirm — DSD→PCM is float-domain",
            confirmed,
        )
    }

    /**
     * Test 9: WAV 16-bit stereo, HAL I16 → confirmed.
     *
     * The archetypal CD-quality WAV case (44.1k or 48k / 16-bit). sourceBpf = 2*2 = 4;
     * realizedBpf = 4. All conditions met.
     */
    @Test
    fun commitGateC_wav16bit_stereo_I16Hal_confirms() {
        for (rateHz in listOf(44_100, 48_000)) {
            val confirmed = commitConfirmGateC(
                decoderLabel             = "FFmpeg",
                isIntegerEligibleDecoder = true,
                sourceRateHz             = rateHz,
                sourceBytesPerSample     = 2,  // 16-bit WAV S16_LE stride
                realizedRateHz           = rateHz,
                realizedEncoding         = AudioFormat.ENCODING_PCM_16BIT,
                realizedBpf              = 4,  // 2 channels × 2 bytes
            )
            assertTrue(
                "WAV 16-bit stereo at ${rateHz}Hz with I16 HAL: all conditions met → must confirm",
                confirmed,
            )
        }
    }

    /**
     * Test 10: ALAC 24-bit stereo, HAL I24_PACKED → confirmed.
     *
     * sourceBpf = 2 * 3 = 6 (S24_3LE stride); realizedBpf = 6 (I24_PACKED, 2 channels × 3 bytes).
     */
    @Test
    fun commitGateC_alac24bit_stereo_I24PackedHal_confirms() {
        for (rateHz in listOf(44_100, 48_000, 88_200, 96_000)) {
            val confirmed = commitConfirmGateC(
                decoderLabel             = "FFmpeg",
                isIntegerEligibleDecoder = true,
                sourceRateHz             = rateHz,
                sourceBytesPerSample     = 3,  // 24-bit ALAC S24_3LE stride
                realizedRateHz           = rateHz,
                realizedEncoding         = AudioFormat.ENCODING_PCM_24BIT_PACKED,
                realizedBpf              = 6,  // 2 channels × 3 bytes
            )
            assertTrue(
                "ALAC 24-bit stereo at ${rateHz}Hz with I24_PACKED HAL: must confirm",
                confirmed,
            )
        }
    }

    /**
     * Test 11: WAV 32-bit stereo, HAL I32 → confirmed.
     *
     * sourceBpf = 2 * 4 = 8 (S32_LE stride); realizedBpf = 8 (I32, 2 channels × 4 bytes).
     */
    @Test
    fun commitGateC_wav32bit_stereo_I32Hal_confirms() {
        val confirmed = commitConfirmGateC(
            decoderLabel             = "FFmpeg",
            isIntegerEligibleDecoder = true,
            sourceRateHz             = 192_000,
            sourceBytesPerSample     = 4,  // 32-bit WAV S32_LE stride
            realizedRateHz           = 192_000,
            realizedEncoding         = AudioFormat.ENCODING_PCM_32BIT,
            realizedBpf              = 8,  // 2 channels × 4 bytes
        )
        assertTrue(
            "WAV 32-bit stereo at 192kHz with I32 HAL: all conditions met → must confirm",
            confirmed,
        )
    }

    /**
     * Test 12: FFmpeg-integer decoder, mono source (channelCount=1) → disconfirmed.
     *
     * The stereo-only constraint is unchanged in Gate C. Mono sources cannot pass through
     * the passthrough path regardless of the decoder or bit depth.
     */
    @Test
    fun commitGateC_mono_ffmpegInteger_disconfirms() {
        val confirmed = commitConfirmGateC(
            decoderLabel             = "FFmpeg",
            isIntegerEligibleDecoder = true,
            sourceRateHz             = 48_000,
            sourceBytesPerSample     = 2,
            sourceChannelCount       = 1,  // mono
            realizedRateHz           = 48_000,
            realizedEncoding         = AudioFormat.ENCODING_PCM_16BIT,
            realizedBpf              = 2,  // 1 channel × 2 bytes
        )
        assertFalse(
            "FFmpeg-integer mono source: stereo-only constraint → must disconfirm",
            confirmed,
        )
    }

    /**
     * Test 13: selector passthrough=false → disconfirmed even when all other conditions hold.
     *
     * Gate C cannot confirm passthrough if SinkSelector did not pre-qualify the session.
     * This guards the overall FSM: the selector SELECTING decision gates the COMMIT decision.
     */
    @Test
    fun commitGateC_selectorFalse_disconfirms_regardless() {
        val confirmed = commitConfirmGateC(
            tryPassthrough           = false,  // selector did not pre-qualify
            decoderLabel             = "FFmpeg",
            isIntegerEligibleDecoder = true,
            sourceRateHz             = 48_000,
            sourceBytesPerSample     = 2,
            realizedRateHz           = 48_000,
            realizedEncoding         = AudioFormat.ENCODING_PCM_16BIT,
            realizedBpf              = 4,
        )
        assertFalse(
            "selectorPassthrough=false: must disconfirm regardless of decoder eligibility",
            confirmed,
        )
    }

    // ── Sovereign Measure FIX 1: rgActive disconfirms passthrough at COMMIT ────────────────
    // Tests 15–17: the new rgActive condition in [confirmPenitentPassthrough].

    /**
     * Test 15 (Sovereign Measure FIX 1): rgActive=true → passthrough DISCONFIRMED even when
     * all decoder/rate/format/geometry conditions hold.
     *
     * An RG-active track carries a non-unity gain scalar that MUST be applied in the float
     * gain stage ([HereticalGainStage]). Integer passthrough bypasses the gain stage entirely;
     * allowing it silently drops the RG scalar — a §C2 fidelity lie.
     *
     * This tests the exact scenario described in the Veritas BLOCKED finding: a cold PENITENT
     * first track (FLAC, RG-tagged, HAL-rate-matched, integer-eligible) where the prior
     * SELECTING-time `selectingRg.active` was false (cold-NaN cache) but `commitRg.active`
     * is true (track has RG tags). The COMMIT gate must catch this.
     */
    @Test
    fun sovereignMeasureFix1_rgActive_disconfirmsPassthrough_whenAllOtherConditionsMatch() {
        val confirmed = confirmPenitentPassthrough(
            PassthroughConfirmInputs(
                selectorPassthrough      = true,
                decoderLabel             = "libFLAC",
                isIntegerEligibleDecoder = true,
                decodedChannelCount      = 2,
                decodedSampleRateHz      = 96_000,
                sourceBytesPerSample     = 3,    // 24-bit FLAC: sourceBpf = 6
                realizedSampleRateHz     = 96_000,
                realizedEncoding         = AudioFormat.ENCODING_PCM_24BIT_PACKED,
                realizedBytesPerFrame    = 6,    // 2 ch × 3 bytes: geometry match
                rgActive                 = true, // RG is active — MUST disconfirm
            )
        ).confirmed
        assertFalse(
            "rgActive=true: integer passthrough would bypass the gain stage and silently drop " +
                "the RG scalar — COMMIT must disconfirm even when all geometry conditions hold",
            confirmed,
        )
    }

    /**
     * Test 16 (Sovereign Measure FIX 1): rgActive=false + all conditions hold → CONFIRMED.
     *
     * Verifies that the rgActive guard does not break normal passthrough when RG is off (unity).
     * This is the happy path for a bit-perfect integer track without RG.
     */
    @Test
    fun sovereignMeasureFix1_rgInactive_confirmsPassthrough_whenAllOtherConditionsMatch() {
        val confirmed = confirmPenitentPassthrough(
            PassthroughConfirmInputs(
                selectorPassthrough      = true,
                decoderLabel             = "libFLAC",
                isIntegerEligibleDecoder = true,
                decodedChannelCount      = 2,
                decodedSampleRateHz      = 96_000,
                sourceBytesPerSample     = 3,
                realizedSampleRateHz     = 96_000,
                realizedEncoding         = AudioFormat.ENCODING_PCM_24BIT_PACKED,
                realizedBytesPerFrame    = 6,
                rgActive                 = false, // RG off — passthrough allowed
            )
        ).confirmed
        assertTrue(
            "rgActive=false + all geometry conditions met: passthrough must be confirmed (normal bit-perfect path)",
            confirmed,
        )
    }

    /**
     * Test 17 (Sovereign Measure FIX 1): rgActive=true on the FFmpeg-integer path (WAV) also
     * disconfirms. The RG guard applies regardless of the decoder that delivered the integer bytes.
     *
     * Same scenario as Test 15 but with FFmpeg/WAV. Confirms the fix is not keyed on decoderLabel.
     */
    @Test
    fun sovereignMeasureFix1_rgActive_disconfirms_onFfmpegIntegerPath() {
        val confirmed = confirmPenitentPassthrough(
            PassthroughConfirmInputs(
                selectorPassthrough      = true,
                decoderLabel             = "FFmpeg",
                isIntegerEligibleDecoder = true,
                decodedChannelCount      = 2,
                decodedSampleRateHz      = 48_000,
                sourceBytesPerSample     = 2,    // 16-bit WAV: sourceBpf = 4
                realizedSampleRateHz     = 48_000,
                realizedEncoding         = AudioFormat.ENCODING_PCM_16BIT,
                realizedBytesPerFrame    = 4,
                rgActive                 = true, // RG active — must disconfirm
            )
        ).confirmed
        assertFalse(
            "rgActive=true on FFmpeg-integer (WAV) path: float gain stage must handle this track",
            confirmed,
        )
    }

    /**
     * Test 14: verify [PENITENT_INTEGER_ENCODINGS] includes the formats relevant for Gate C.
     *
     * Gate C's WAV/ALAC passthrough uses I16, I24_PACKED, and I32 HAL formats. All three must
     * be in the integer-encodings set, or the realizedIsIntegerFormat condition would misfires.
     */
    @Test
    fun gateCIntegerEncodings_allFormatsPresent() {
        assertTrue(
            "ENCODING_PCM_16BIT must be in PENITENT_INTEGER_ENCODINGS (WAV 16-bit passthrough)",
            AudioFormat.ENCODING_PCM_16BIT in PENITENT_INTEGER_ENCODINGS,
        )
        assertTrue(
            "ENCODING_PCM_24BIT_PACKED must be in PENITENT_INTEGER_ENCODINGS (ALAC/WAV 24-bit passthrough)",
            AudioFormat.ENCODING_PCM_24BIT_PACKED in PENITENT_INTEGER_ENCODINGS,
        )
        assertTrue(
            "ENCODING_PCM_32BIT must be in PENITENT_INTEGER_ENCODINGS (WAV 32-bit passthrough)",
            AudioFormat.ENCODING_PCM_32BIT in PENITENT_INTEGER_ENCODINGS,
        )
        assertFalse(
            "ENCODING_PCM_FLOAT must NOT be in PENITENT_INTEGER_ENCODINGS (float path transforms bits)",
            AudioFormat.ENCODING_PCM_FLOAT in PENITENT_INTEGER_ENCODINGS,
        )
    }
}
