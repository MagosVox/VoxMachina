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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.EqStatus
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.shouldDitherProgramAudio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity proof: the S32 `programDitherApplied` truth-gap fix (Rite of the Whetstone Unbound
 * Gate A) propagates correctly through [deriveConsignmentReel] to the [ConsignmentReel] that
 * drives the quantization stage-card in The Witnessed Consignment.
 *
 * Each case computes [shouldDitherProgramAudio] and feeds the result into a [RenderTruth.PcmRender]
 * fixture — making this a DATA-PATH test, not a hand-set boolean test. The test traces the
 * engine predicate → PcmRender field → ConsignmentReel field → UI card choice chain.
 *
 * TA1 — what these tests test: that [deriveConsignmentReel] maps `render.programDitherApplied`
 *       truthfully to `reel.dither`, and that the resulting quant-card branch (dither / shear /
 *       pad) matches the engine truth for each relevant session archetype.
 *
 * TA2 — user-observable behavior protected: an S32 WIDE session (24-bit source, 32-bit output,
 *       Honed) must no longer display "DITHER · TPDF" on the Consignment reel; it resolves to
 *       "ZERO-PAD · 32-BIT CONTAINER" (the truthful card). This is the regression the Gate A
 *       fix introduced and Gate C must lock in.
 *
 * TA3 — semantics preserved: `reel.dither == false` for every case where [shouldDitherProgramAudio]
 *       returns false; `reel.dither == true` only where the engine genuinely injects TPDF noise;
 *       sub-32 Honed (dither), sub-32 Burr (no dither), and the policy null-guard each verified.
 *
 * Governing document: Rite of the Whetstone Unbound campaign §Gate C.
 * Audit isolation §8.B: S32 truth-gap rows (Cases 1–2) are labelled separately from the
 * Burr-broadening row (Case 4) and the contrast row (Case 3).
 */
class ConsignmentReelDitherParityTest {

    // -------------------------------------------------------------------------
    // Case 1 — S32 Honed truth-gap (THE HEADLINE FIX)
    //
    // Pre-Gate-A: shouldDitherProgramAudio returned true for S32 Honed (output=32, Honed),
    // so programDitherApplied=true → reel.dither=true → "DITHER · TPDF" card.
    // Post-Gate-A: returns false → reel.dither=false → "ZERO-PAD · 32-BIT CONTAINER".
    // -------------------------------------------------------------------------

    @Test
    fun `S32 Honed truth-gap -- reel dither is false, pad is true, resolves to ZERO-PAD card`() {
        // TA1 (tests): deriveConsignmentReel maps programDitherApplied (= shouldDitherProgramAudio(false,false,32))
        //              to reel.dither for an S32 Honed WIDE session, and sets pad from out>src.
        // TA2 (protects): an S32 WIDE session (24-bit source) must render "ZERO-PAD · 32-BIT CONTAINER",
        //              NEVER "DITHER · TPDF" — the live pre-Gate-A lie cannot silently return.
        // TA3 (semantics): reel.dither==false ∧ pad==true ∧ shear==false whenever output==32.
        // output 32-bit, source 24-bit, WIDE, Honed (whetstoneRawTruncation=false)
        val dither = shouldDitherProgramAudio(
            bitPerfect = false,
            whetstoneRawTruncation = false,
            outputBitDepthBits = 32,
        )
        // Gate A invariant: S32 must never dither
        assertFalse(
            "shouldDitherProgramAudio(false, false, 32) must be false — §PK1 truth-gap fix",
            dither,
        )

        val reel = deriveConsignmentReel(
            diag = widePlaybackDiagnostics(
                srcBitDepth = 24,
                srcRateHz = 44_100,
                outputBitDepth = 32,
                payloadFormat = PayloadFormat.S32_LE,
                programDitherApplied = dither,
                packerDitherActive = false,
            ),
            activePolicy = FidelityPolicy.WIDE,
        )

        assertNotNull("WIDE PCM session must produce a non-null reel", reel)
        requireNotNull(reel)

        // The headline assertion: the lie is gone
        assertFalse(
            "reel.dither must be false for S32 Honed — 'DITHER · TPDF' must NOT appear",
            reel.dither,
        )
        // 32 > 24 → zero-pad is the truthful card
        assertTrue("reel.pad must be true (32 > 24 — spare bits zero-padded)", reel.pad)
        assertFalse("reel.shear must be false (output not narrower than source)", reel.shear)
        // Card resolution proof: dither checked first, then shear, then pad
        // dither=false → skip DITHER·TPDF; shear=false → skip QUANTIZE·NO DITHER; pad=true → ZERO-PAD
        assertEquals("Source depth recorded correctly", 24, reel.sourceBits)
        assertEquals("Output depth recorded correctly", 32, reel.outputBits)
    }

    // -------------------------------------------------------------------------
    // Case 2 — S32 equal-depth (clean repack — no quant card at all)
    //
    // Source 32-bit, output 32-bit, WIDE, Honed. No narrowing, no widening.
    // dither=false, shear=false, pad=false → no quantization stage-card.
    // -------------------------------------------------------------------------

    @Test
    fun `S32 equal-depth -- reel has no quant flags set (clean repack)`() {
        // TA1 (tests): reel flags for an equal-depth S32 session (src 32 / out 32).
        // TA2 (protects): an equal-depth 32-bit session shows NO quantization stage-card at all.
        // TA3 (semantics): reel.dither==false ∧ shear==false ∧ pad==false when output==source==32.
        val dither = shouldDitherProgramAudio(
            bitPerfect = false,
            whetstoneRawTruncation = false,
            outputBitDepthBits = 32,
        )
        assertFalse(
            "shouldDitherProgramAudio(false, false, 32) must be false",
            dither,
        )

        val reel = deriveConsignmentReel(
            diag = widePlaybackDiagnostics(
                srcBitDepth = 32,
                srcRateHz = 96_000,
                outputBitDepth = 32,
                payloadFormat = PayloadFormat.S32_LE,
                programDitherApplied = dither,
                packerDitherActive = false,
            ),
            activePolicy = FidelityPolicy.WIDE,
        )

        assertNotNull("WIDE PCM session must produce a non-null reel", reel)
        requireNotNull(reel)

        assertFalse("reel.dither must be false (S32, no TPDF)", reel.dither)
        assertFalse("reel.shear must be false (32 == 32, no narrowing)", reel.shear)
        assertFalse("reel.pad must be false (32 == 32, no widening)", reel.pad)
        // No quant card emitted — the stage-card `when` block falls through all three branches
    }

    // -------------------------------------------------------------------------
    // Case 3 — Sub-32 Honed (contrast: DITHER is CORRECT here)
    //
    // Output 16-bit, source 24-bit, WIDE, Honed. TPDF is genuinely applied →
    // programDitherApplied=true → reel.dither=true → "DITHER · TPDF" card correct.
    // -------------------------------------------------------------------------

    @Test
    fun `sub-32 Honed -- reel dither is true, DITHER-TPDF card correctly shown`() {
        // TA1 (tests): reel.dither for a genuinely-dithered sub-32 Honed session (out 16 / src 24).
        // TA2 (protects): a 16-bit Honed session must STILL show "DITHER · TPDF" — the fix must not over-suppress.
        // TA3 (semantics): reel.dither==true ∧ shear==true when output<32 under Honed (TPDF genuinely injected).
        val dither = shouldDitherProgramAudio(
            bitPerfect = false,
            whetstoneRawTruncation = false,
            outputBitDepthBits = 16,
        )
        assertTrue(
            "shouldDitherProgramAudio(false, false, 16) must be true — TPDF genuinely applied",
            dither,
        )

        val reel = deriveConsignmentReel(
            diag = widePlaybackDiagnostics(
                srcBitDepth = 24,
                srcRateHz = 44_100,
                outputBitDepth = 16,
                payloadFormat = PayloadFormat.S16_LE,
                programDitherApplied = dither,
                packerDitherActive = true,
            ),
            activePolicy = FidelityPolicy.WIDE,
        )

        assertNotNull("WIDE PCM session must produce a non-null reel", reel)
        requireNotNull(reel)

        // dither=true → "DITHER · TPDF" is the first branch; shear/pad checked but superseded
        assertTrue("reel.dither must be true for sub-32 Honed — TPDF injected", reel.dither)
        // shear is also true (16 < 24), but dither takes priority in the card selection
        assertTrue("reel.shear must be true (16 < 24 — bits sheared)", reel.shear)
        assertFalse("reel.pad must be false (16 < 24 — not widening)", reel.pad)
    }

    // -------------------------------------------------------------------------
    // Case 4 — Sub-32 Burr broadening (Whetstone Unbound Gate B)
    //
    // Output 24-bit, source 24-bit, WIDE, The Burr (whetstoneRawTruncation=true).
    // Under the old gate, same-depth sub-32 returned true (Honed fallback).
    // After Gate A broadening: false → reel.dither=false → no DITHER card.
    // -------------------------------------------------------------------------

    @Test
    fun `sub-32 Burr broadened -- reel dither is false, Burr suppresses dither card on same-depth`() {
        // TA1 (tests): reel.dither for a same-depth sub-32 Burr session (out 24 / src 24, The Burr).
        // TA2 (protects): selecting The Burr on a same-depth 24-bit session suppresses the DITHER card —
        //              the Gate-B Burr broadening reaches the rendered reel.
        // TA3 (semantics): reel.dither==false under The Burr wherever output<32, regardless of narrowing.
        val dither = shouldDitherProgramAudio(
            bitPerfect = false,
            whetstoneRawTruncation = true,
            outputBitDepthBits = 24,
        )
        assertFalse(
            "shouldDitherProgramAudio(false, true, 24) must be false — Burr broadening (narrowing gate removed)",
            dither,
        )

        val reel = deriveConsignmentReel(
            diag = widePlaybackDiagnostics(
                srcBitDepth = 24,
                srcRateHz = 44_100,
                outputBitDepth = 24,
                payloadFormat = PayloadFormat.S24_3LE,
                programDitherApplied = dither,
                packerDitherActive = true, // a quantization step exists, but no TPDF injected
            ),
            activePolicy = FidelityPolicy.WIDE,
        )

        assertNotNull("WIDE PCM session must produce a non-null reel", reel)
        requireNotNull(reel)

        // dither=false → DITHER·TPDF card suppressed
        assertFalse(
            "reel.dither must be false under The Burr — no DITHER card for same-depth Burr session",
            reel.dither,
        )
        // 24 == 24 → neither shear nor pad
        assertFalse("reel.shear must be false (24 == 24)", reel.shear)
        assertFalse("reel.pad must be false (24 == 24)", reel.pad)
        // All three quant flags false → no quant stage-card emitted (clean repack at this depth)
    }

    // -------------------------------------------------------------------------
    // Case 5 — BIT_PERFECT PCM → the Bypass reel (Reel B)
    //
    // Post Witnessed-Descent slice 4: BIT_PERFECT PCM no longer yields a null reel — it
    // yields the BYPASS reel (the bits-pass-as-witnessed bridge), source == output. No
    // transform flags. (A DSD-decimated BIT_PERFECT session is a different path — see
    // ConsignmentReelDecimatedTest.)
    // -------------------------------------------------------------------------

    @Test
    fun `BIT_PERFECT PCM -- deriveConsignmentReel returns the Bypass reel (bits pass as witnessed)`() {
        // TA1 (tests): deriveConsignmentReel under FidelityPolicy.BIT_PERFECT for a non-DSD PCM session.
        // TA2 (protects): a Bit Perfect PCM session renders Reel B (Bypass) — source == output, the
        //              bit-perfect identity — NOT a transform reel and NOT null.
        // TA3 (semantics): kind == Bypass, sourceBits == outputBits, no dither / resample / shear / pad.
        val reel = deriveConsignmentReel(
            diag = widePlaybackDiagnostics(
                srcBitDepth = 24,
                srcRateHz = 44_100,
                outputBitDepth = 24,
                payloadFormat = PayloadFormat.S24_3LE,
                programDitherApplied = false,
                packerDitherActive = false,
            ),
            activePolicy = FidelityPolicy.BIT_PERFECT,
        )
        assertNotNull("BIT_PERFECT PCM session must produce the Bypass reel", reel)
        requireNotNull(reel)
        assertEquals("BIT_PERFECT PCM → Bypass reel", ReelKind.Bypass, reel.kind)
        assertEquals("Bypass source depth recorded", 24, reel.sourceBits)
        assertEquals("Bypass output == source (bit-perfect identity)", 24, reel.outputBits)
        assertFalse("Bypass has no dither", reel.dither)
        assertFalse("Bypass has no resample", reel.resample)
        assertFalse("Bypass has no shear", reel.shear)
        assertFalse("Bypass has no pad", reel.pad)
    }

    // -------------------------------------------------------------------------
    // Fixtures
    // -------------------------------------------------------------------------

    /**
     * Minimal [PlaybackDiagnostics] for a non-resampling, non-EQ, non-DSD WIDE PCM session.
     * [resamplerConfig] is null (no resample card). [eqStatus] is ABSENT (EQ does not own headroom).
     * [dsdOutputRateHz] is null on the render (not a DSD-origin fallback) so the DSD guard passes.
     */
    private fun widePlaybackDiagnostics(
        srcBitDepth: Int,
        srcRateHz: Int,
        outputBitDepth: Int,
        payloadFormat: PayloadFormat,
        programDitherApplied: Boolean,
        packerDitherActive: Boolean,
        outRateHz: Int = srcRateHz,
        resamplerConfig: ResamplerConfiguration? = null,
    ): PlaybackDiagnostics = PlaybackDiagnostics(
        source = SourceMetadata(
            codec = "FLAC",
            codecClass = CodecClass.LOSSLESS,
            sampleRateHz = srcRateHz,
            bitDepth = srcBitDepth,
            channelCount = 2,
            durationMs = 180_000L,
            decoderPath = DecoderPath.SOFTWARE_FLAC,
            bitrateKbps = null,
        ),
        render = RenderTruth.PcmRender(
            outputSampleRateHz = outRateHz,
            outputBitDepth = outputBitDepth,
            outputChannelCount = 2,
            payloadFormat = payloadFormat,
            resamplerMode = null,
            resampleRatio = null,
            channelTransforms = emptyList(),
            headroomDb = -4f,
            fidelity = RenderFidelity.LOSSLESS_PROCESSING,
            packerDitherActive = packerDitherActive,
            programDitherApplied = programDitherApplied,
        ),
        resamplerConfig = resamplerConfig,
        eqStatus = EqStatus.ABSENT,
    )

    private fun resamplerCfg(sourceRateHz: Int, targetRateHz: Int) = ResamplerConfiguration(
        mode = ResampleMode.POLYPHASE_WINDOWED_SINC,
        sourceRateHz = sourceRateHz, targetRateHz = targetRateHz,
    )

    // -------------------------------------------------------------------------
    // Case 6 — matched-rate resampler is a NO-OP → no RESAMPLE stage
    //
    // SOURCE_MATCHING can instantiate a resampler at matched rates (44.1→44.1).
    // The witness must NOT draw a RESAMPLE level for a rate that does not change.
    // -------------------------------------------------------------------------
    @Test
    fun `matched-rate resampler -- reel resample is false (no-op skipped)`() {
        // TA1: deriveConsignmentReel gates reel.resample on a genuine rate change, not on resamplerConfig presence.
        // TA2: a SOURCE_MATCHING 44.1→44.1 session shows NO resample stage — no transform that did not happen.
        // TA3: reel.resample == false when sourceRateHz == outputRateHz even with a non-null resamplerConfig.
        val reel = deriveConsignmentReel(
            diag = widePlaybackDiagnostics(
                srcBitDepth = 24, srcRateHz = 44_100, outputBitDepth = 24,
                payloadFormat = PayloadFormat.S24_3LE,
                programDitherApplied = false, packerDitherActive = false,
                outRateHz = 44_100,
                resamplerConfig = resamplerCfg(44_100, 44_100),
            ),
            activePolicy = FidelityPolicy.SOURCE_MATCHING,
        )
        assertNotNull(reel); requireNotNull(reel)
        assertFalse("44.1→44.1 must NOT register a resample stage", reel.resample)
    }

    // -------------------------------------------------------------------------
    // Case 7 — rate-changing resampler → RESAMPLE stage present (contrast)
    // -------------------------------------------------------------------------
    @Test
    fun `rate-changing resampler -- reel resample is true`() {
        // TA3: reel.resample == true when the rate genuinely changes (44.1 → 48).
        val reel = deriveConsignmentReel(
            diag = widePlaybackDiagnostics(
                srcBitDepth = 24, srcRateHz = 44_100, outputBitDepth = 24,
                payloadFormat = PayloadFormat.S24_3LE,
                programDitherApplied = false, packerDitherActive = false,
                outRateHz = 48_000,
                resamplerConfig = resamplerCfg(44_100, 48_000),
            ),
            activePolicy = FidelityPolicy.SOURCE_MATCHING,
        )
        assertNotNull(reel); requireNotNull(reel)
        assertTrue("44.1 → 48 must register a resample stage", reel.resample)
    }

    // ---- Even Interval G2, G-CLIP / I13b: the CLAMPED confession on the reel ----

    /** The stage-card line the reel draws: " CLAMPED" text from `clampedLine` (null when nothing clamped). */
    private fun clampedSuffix(reel: ConsignmentReel): String {
        val m = Class.forName("com.voxmachinaaudio.player.ui.components.TheConsignmentKt")
            .getDeclaredMethod("clampedLine", ConsignmentReel::class.java).also { it.isAccessible = true }
        return (m.invoke(null, reel) as String?)?.let { " · $it" } ?: ""
    }

    private fun reelWith(clips: com.voxmachinaaudio.player.common.SessionClipCounts?): ConsignmentReel {
        val diag = widePlaybackDiagnostics(
            srcBitDepth = 24, srcRateHz = 44_100, outputBitDepth = 24, payloadFormat = PayloadFormat.S24_3LE,
            programDitherApplied = false, packerDitherActive = false,
        ).copy(clipCounts = clips)
        return requireNotNull(deriveConsignmentReel(diag, FidelityPolicy.WIDE))
    }

    // TA1: the reel's `clamped` is DERIVED from the carrier's total, not from any one site: a carrier with dvc 9, packer 2, hereticalPacker 1 gives reel.clamped = 12 and the suffix " · 12 CLAMPED";
    //   thousands group (" · 1,234 CLAMPED"); a null carrier and an all-zero carrier give clamped 0 and the empty suffix (the confession appears ONLY when nonzero). The tier fields of the reel are the same
    //   with and without the carrier (dither, shear, pad, resample): a count moves no tier.
    // TA2: a clipped play says so on the reel; a clean one is not accused.
    // TA3: deriveConsignmentReel(clamped = diag.clipCounts?.total) / clampedSuffix; "a confession, not a tier".
    @Test
    fun `the reel carries the clip total, the suffix appears only when nonzero, and no tier field moves`() {
        val clean = reelWith(null)
        assertEquals(0L, clean.clamped); assertEquals("", clampedSuffix(clean))
        val zero = reelWith(com.voxmachinaaudio.player.common.SessionClipCounts())
        assertEquals(0L, zero.clamped); assertEquals("", clampedSuffix(zero))
        val hot = reelWith(com.voxmachinaaudio.player.common.SessionClipCounts(dvcClamps = 9, packerClamps = 2, hereticalPackerClamps = 1))
        assertEquals(12L, hot.clamped)
        assertEquals(" \u00B7 12 CLAMPED", clampedSuffix(hot))
        assertEquals(" \u00B7 1,234 CLAMPED", clampedSuffix(reelWith(com.voxmachinaaudio.player.common.SessionClipCounts(dvcClamps = 1_234))))
        assertEquals(clean, hot.copy(clamped = 0L))
    }
}
