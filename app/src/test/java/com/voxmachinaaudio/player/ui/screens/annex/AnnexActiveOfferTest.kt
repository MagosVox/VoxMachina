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

package com.voxmachinaaudio.player.ui.screens.annex

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Concordant Postures, G2 (C4): the Whetstone's one offer decision, [annexActive], over its three source/render
 * states. Pure JVM: real `PlaybackDiagnostics` / `RenderTruth` values go into the production function. The rows are built so
 * that the capability heuristic ([whetstoneEnabled]) and the render DISAGREE wherever the render must decide, so a row cannot
 * pass by the heuristic's luck. Attestation standard: `Doctrine/test_attestation_charter.md`.
 *
 * Declared, not tested here: `ArtificersAnnexScreen` passing `intentPolicy` (the configured policy) and `dacReady` into this
 * function is a composable seam, covered by the source pin in `SessionPolicyWitnessSourcePinTest`.
 */
class AnnexActiveOfferTest {

    private fun alt(alt: Int, depth: Int): DescriptorProfile =
        TestProfiles.alt2S24().copy(
            alternateSetting = alt, bitResolution = depth,
            subslotSize = if (depth == 16) 2 else if (depth == 24) 3 else 4, sampleRates = setOf(44_100),
        )

    /** A DAC that advertises sub-32 alternates: the heuristic says OFFER wherever it is consulted. */
    private val subThirtyTwo = computeAdmittedPairs(listOf(alt(1, 16), alt(2, 24)))

    /** A 32-bit-only DAC: the heuristic says HIDE wherever it is consulted. */
    private val thirtyTwoOnly = computeAdmittedPairs(listOf(alt(1, 32)))

    private fun source(path: DecoderPath, bitDepth: Int?) = SourceMetadata(
        codec = if (path == DecoderPath.SOFTWARE_FLAC) "FLAC" else "DSD", codecClass = CodecClass.LOSSLESS,
        sampleRateHz = if (path == DecoderPath.SOFTWARE_FLAC) 44_100 else 2_822_400, bitDepth = bitDepth,
        channelCount = 2, durationMs = 180_000L, decoderPath = path, bitrateKbps = null,
    )

    private val flac16 = source(DecoderPath.SOFTWARE_FLAC, 16)
    private val dsf = source(DecoderPath.DSD_DSF_PARSER, 1)

    private fun pcm(
        bits: Int = 24, packer: Boolean, program: Boolean = false, dsdOutRate: Int? = null,
    ) = RenderTruth.PcmRender(
        outputSampleRateHz = 44_100, outputBitDepth = bits, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
        resamplerMode = null, resampleRatio = null, channelTransforms = emptyList(), headroomDb = null,
        fidelity = RenderFidelity.LOSSLESS_PROCESSING, packerDitherActive = packer, programDitherApplied = program,
        dsdOutputRateHz = dsdOutRate,
    )

    private fun offered(
        policy: FidelityPolicy?, source: SourceMetadata?, render: RenderTruth?,
        admitted: AdmittedPairs = subThirtyTwo, wideDepth: Int? = null, dacReady: Boolean = true,
        built: FidelityPolicy? = FidelityPolicy.SOURCE_MATCHING,
    ) = annexActive(
        diag = PlaybackDiagnostics(source = source, render = render),
        intentPolicy = policy, sessionPolicy = built, dacReady = dacReady, wideOutputDepthBits = wideDepth, admitted = admitted,
    )

    private val sm = FidelityPolicy.SOURCE_MATCHING
    private val wide = FidelityPolicy.WIDE

    /**
     * TA1 (what tested): `annexActive` under SOURCE_MATCHING with a DECIMATED `PcmRender` (`dsdOutputRateHz` set) from a DSD
     *   source: at 24 bits with the Burr on (`programDitherApplied` false, `packerDitherActive` true), at 24 bits with
     *   `packerDitherActive` false, and at 32 bits (packer flag true, then false), on a DAC whose heuristic says offer; and under a WIDE intent, a 32-bit decimated playing render with Wide depth 24
     *   (offered: Wide's depth decides) and an SM-built decimated 24-bit render with Wide depth 32 (hidden).
     * TA2 (user-observable): a DSD track decimated to PCM below 32 bits offers the Whetstone even with the Burr selected (the
     *   offer survives the Burr, so the listener can switch back to Honed); a decimated track at 32-bit output greys it (the
     *   packer never dithers at S32, so the chip would promise a dither that cannot act).
     * TA3 (semantics): G-7 widened ("Offer where it dithers", supersedes the `!sourceIsDsd` exclusion); P-1(b) "Hidden at 32-bit";
     *   I5 (offered iff the NEXT session would pack PCM below 32 bits); the decimated branch reads the render's depth, never the
     *   source-depth heuristic (the DSD source depth is 1).
     */
    @Test
    fun `decimated render is offered below 32 bits and hidden at 32`() {
        assertTrue("SM + decimated 24-bit + Burr", offered(sm, dsf, pcm(24, packer = true, program = false, dsdOutRate = 352_800)))
        assertTrue("SM + decimated 24-bit + Honed", offered(sm, dsf, pcm(24, packer = true, program = true, dsdOutRate = 352_800)))
        assertTrue("decimated branch reads the depth, not the flag", offered(sm, dsf, pcm(24, packer = false, dsdOutRate = 352_800)))
        assertFalse("SM + decimated at 32-bit", offered(sm, dsf, pcm(32, packer = false, dsdOutRate = 352_800)))
        assertFalse("32-bit hides whatever the flag says", offered(sm, dsf, pcm(32, packer = true, dsdOutRate = 352_800)))
        assertFalse("32-bit decimated on a sub-32 DAC the heuristic would offer: still hidden", offered(sm, dsf, pcm(32, packer = false, dsdOutRate = 352_800), admitted = subThirtyTwo))
        assertTrue("16-bit decimated", offered(sm, dsf, pcm(16, packer = true, dsdOutRate = 88_200)))
        // Under a WIDE intent the Wide target's depth decides, whatever the playing (SM-built) decimated render is.
        assertTrue("Wide intent: a decimated 32-bit playing render does not hide the next Wide session (depth 24)", offered(wide, dsf, pcm(32, packer = false, dsdOutRate = 352_800), wideDepth = 24))
        assertFalse("Wide intent, Wide depth 32: an SM-built decimated 24-bit render does not offer", offered(wide, dsf, pcm(24, packer = true, dsdOutRate = 352_800), wideDepth = 32))
    }

    /**
     * TA1 (what tested): `annexActive` under SOURCE_MATCHING with a native-DSD, a DoP and a Modulated `DsdRender`-family render
     *   (DSD source), on a DAC whose heuristic says offer.
     * TA2 (user-observable): a DSD stream that reaches the DAC as DSD has no packer and no dither, so no Whetstone is offered
     *   for it; a chip that cannot act is never shown as available.
     * TA3 (semantics): I-BP-at-UI / PK1 (the packer is absent on the native and DoP wires); G2 "A `DsdRender` is hidden", and the
     *   Modulated render is its fail-closed sibling (`ModulatedDsdRender` is not a `PcmRender`).
     */
    @Test
    fun `native, DoP and modulated DSD renders are hidden under source matching`() {
        val native = ModulatedRenderFixtures.nativeDsd(DsdRate.DSD64)
        val dop = native.copy(transportMode = DsdTransportMode.DOP, fidelity = RenderFidelity.LOSSLESS_PROCESSING, pipelineDomain = PipelineDomain.DOP)
        assertFalse("SM + native DSD render", offered(sm, dsf, native))
        assertFalse("SM + DoP render", offered(sm, dsf, dop))
        assertFalse("SM + modulated render", offered(sm, dsf, ModulatedRenderFixtures.modulated(source = dsf)))
    }

    /**
     * TA1 (what tested): `annexActive` under SOURCE_MATCHING with a PCM render and a source, the packer flag False then True, on
     *   a DAC and source (16-bit FLAC, sub-32 DAC) whose heuristic would say OFFER; and the DSD-source variants: a DSD source
     *   over a stale `PcmRender` (the previous gapless track's), packer flag True then False.
     * TA2 (user-observable): the Whetstone follows what the Engine actually does: a session whose packer does not dither (an
     *   integer-bypass or S32 shape) is not offered, even where the DAC would in principle allow it; during a gapless swap onto
     *   a DSD file, the chip reads the render still playing rather than the incoming source.
     * TA3 (semantics): C4 ("read, not recomputed"); I5; the Gapless-swap rule (a swap leaves the previous render in place, so a
     *   DSD source over a stale PcmRender reads by the render).
     */
    @Test
    fun `source matching with a render reads the packer fact, and a stale PCM render decides over a DSD source`() {
        assertFalse("SM + PcmRender, packerDitherActive false", offered(sm, flac16, pcm(24, packer = false)))
        assertTrue("SM + PcmRender, packerDitherActive true", offered(sm, flac16, pcm(24, packer = true)))
        assertFalse("DSD source + stale PcmRender (no dither)", offered(sm, dsf, pcm(24, packer = false)))
        assertTrue("DSD source + stale PcmRender (dithers)", offered(sm, dsf, pcm(24, packer = true)))
    }

    /**
     * TA1 (what tested): `annexActive` under SOURCE_MATCHING for a render whose `programDitherApplied` is FALSE (the Burr) while
     *   `packerDitherActive` is TRUE (offered), and the converse (`programDitherApplied` TRUE, `packerDitherActive` FALSE:
     *   hidden), with a 24-bit non-decimated PCM render.
     * TA2 (user-observable): choosing the Burr never makes the Whetstone disappear from under the listener's hand (that would
     *   strand them on the Burr); the offer follows where the packer quantizes, not whether TPDF is currently injected.
     * TA3 (semantics): C4 "Never key on `programDitherApplied` (it is Burr-suppressed)"; I5 "The offer survives the Burr";
     *   the control that switches dither off stays reachable under the Burr; `PcmRender.packerDitherActive` KDoc.
     */
    @Test
    fun `the offer keys on packerDitherActive and never on programDitherApplied`() {
        assertTrue("Burr: program dither false, packer true", offered(sm, flac16, pcm(24, packer = true, program = false)))
        assertFalse("converse: program dither true, packer false", offered(sm, flac16, pcm(24, packer = false, program = true)))
        assertTrue("Honed: both true", offered(sm, flac16, pcm(24, packer = true, program = true)))
    }

    /**
     * TA1 (what tested): `annexActive` for a DSD source with NO render (a source published, the render not yet): SOURCE_MATCHING
     *   on a sub-32 DAC (the heuristic would say offer), and the PCM-source contrast (defers to the heuristic: offered on a
     *   sub-32 DAC, hidden on a 32-bit-only DAC); then no source and no render: the capability heuristic on a sub-32 DAC
     *   (offered), on a 32-bit-only DAC (hidden), and under Wide by the Wide depth (24 offered, 32 and null hidden); and a DSD source
     *   with no render under WIDE, which returns the heuristic (24 offered, 32 hidden), P-1(a) being SM-only.
     * TA2 (user-observable): between the start of a DSD track and its render, the Whetstone is not offered on a guess; with
     *   nothing loaded it follows what the DAC can do.
     * TA3 (semantics): P-1(a) "Hidden until the render" (fails CLOSED); C4 states 1 and 2 (the capability heuristic is the one
     *   UI-side rule, labelled); Chosen Measure H5 for the Wide depth.
     */
    @Test
    fun `a DSD source with no render is hidden, and with no source the heuristic stands`() {
        assertFalse("SM + DSD source, no render", offered(sm, dsf, null))
        assertTrue("Wide + DSD source, no render: the heuristic (Wide converts DSD to PCM), depth 24", offered(wide, dsf, null, wideDepth = 24))
        assertFalse("Wide + DSD source, no render: the heuristic, depth 32", offered(wide, dsf, null, wideDepth = 32))
        assertTrue("contrast: PCM source, no render, sub-32 DAC", offered(sm, flac16, null))
        assertFalse("contrast: PCM source, no render, 32-bit-only DAC", offered(sm, flac16, null, admitted = thirtyTwoOnly))

        assertTrue("SM, nothing loaded, sub-32 DAC", offered(sm, null, null))
        assertFalse("SM, nothing loaded, 32-bit-only DAC", offered(sm, null, null, admitted = thirtyTwoOnly))
        assertTrue("Wide, nothing loaded, Wide depth 24", offered(wide, null, null, wideDepth = 24))
        assertFalse("Wide, nothing loaded, Wide depth 32", offered(wide, null, null, wideDepth = 32))
        assertFalse("Wide, nothing loaded, no Wide witness", offered(wide, null, null, wideDepth = null))
    }

    /**
     * TA1 (what tested): `annexActive` under WIDE intent with a PCM render (packer flag False, so the render alone would hide),
     *   at Wide depth 24 (offered) and 32 (hidden); and under SOURCE_MATCHING the same render and DAC, for contrast.
     * TA2 (user-observable): under Wide the Whetstone is offered where Wide's one output dithers (below 32 bits) and follows the
     *   Wide target the listener set, not the previous track's packer.
     * TA3 (semantics): G-7 widened; Chosen Measure H5/F-I-5 (Wide's depth is the Wide target's); "WIDE with a render: offered".
     */
    @Test
    fun `wide with a render is offered by the wide depth`() {
        assertTrue("Wide + render, depth 24", offered(wide, flac16, pcm(24, packer = false), wideDepth = 24))
        assertTrue("Wide + DSD source + stale PCM render, depth 24", offered(wide, dsf, pcm(24, packer = true), wideDepth = 24))
        assertFalse("Wide + render, depth 32", offered(wide, flac16, pcm(24, packer = true), wideDepth = 32))
        assertFalse("contrast: Source Matching + the same render", offered(sm, flac16, pcm(24, packer = false), wideDepth = 24))
    }

    /**
     * TA1 (what tested): the I-BP-at-UI gate of `annexActive`: BIT_PERFECT, MODULATED_DSD, HERETICAL, PENITENT and a null intent
     *   with a render whose packer flag is true; and `dacReady` false under WIDE and SOURCE_MATCHING.
     * TA2 (user-observable): a Bit Perfect or wayward-route listener is never offered the dither control, and a disconnected or
     *   rate-less DAC offers nothing.
     * TA3 (semantics): I-BP-at-UI (PARAMOUNT); Chosen Measure (the wayward routes are not the Annex bench); the gate keys on the
     *   INTENT policy, which is the next session's, not the witness.
     */
    @Test
    fun `the gate admits only wide and source matching with a DAC ready`() {
        val dithering = pcm(24, packer = true)
        for (p in listOf(FidelityPolicy.BIT_PERFECT, FidelityPolicy.MODULATED_DSD, FidelityPolicy.HERETICAL, FidelityPolicy.PENITENT, null)) {
            assertFalse("intent $p", offered(p, flac16, dithering, wideDepth = 24))
            assertFalse("intent $p, nothing loaded", offered(p, null, null, wideDepth = 24))
        }
        assertFalse("SM, DAC not ready", offered(sm, flac16, dithering, dacReady = false))
        assertFalse("Wide, DAC not ready", offered(wide, flac16, dithering, wideDepth = 24, dacReady = false))
    }

    /**
     * TA1 (what tested): `annexActive` under a SOURCE_MATCHING intent when the playing render was built under ANOTHER policy
     *   (a BIT_PERFECT-built PcmRender with `packerDitherActive` false; a WIDE-built one), or when the witness is null: with a
     *   16-bit FLAC source on a sub-32 DAC (offered), on a 32-bit-only DAC (hidden), with a DSD source (hidden), and with no
     *   source (the heuristic); plus the SM-built control and a WIDE intent over an SM-built decimated render.
     * TA2 (user-observable): after a flip from Bit Perfect (or Wide) to Source Matching with the Annex open mid-track, the
     *   Whetstone is offered by what the NEXT session will do, not by the dither flag of the session still sounding under the
     *   old policy (which would grey the chip for exactly the listener who just left Bit Perfect to dither).
     * TA3 (semantics): I5 (offered iff the NEXT session would pack PCM below 32 bits; the render is the best witness only of a
     *   session built under the same policy); P-1(a) for a DSD source; C4 (the capability heuristic is the sole UI-side rule);
     *   `sessionPolicyOf` as the witness (Concordant Postures C1).
     */
    @Test
    fun `a render built under another policy defers to the pre-render rules`() {
        val bp = FidelityPolicy.BIT_PERFECT
        val bpRender = pcm(24, packer = false)
        assertTrue("BP-built render, SM intent, sub-32 DAC", offered(sm, flac16, bpRender, built = bp))
        assertFalse("BP-built render, SM intent, 32-bit-only DAC", offered(sm, flac16, bpRender, built = bp, admitted = thirtyTwoOnly))
        assertFalse("BP-built render, SM intent, DSD source", offered(sm, dsf, bpRender, built = bp))
        assertTrue("BP-built render, SM intent, no source: the heuristic", offered(sm, null, bpRender, built = bp))
        assertFalse("BP-built render, SM intent, no source, 32-bit-only DAC", offered(sm, null, bpRender, built = bp, admitted = thirtyTwoOnly))
        assertTrue("WIDE-built render, SM intent", offered(sm, flac16, bpRender, built = wide))
        // Same render, built under SM: the render's own fact speaks (control).
        assertFalse("control: SM-built, packer false", offered(sm, flac16, bpRender, built = sm))
        // Null witness with a render: the pre-render rules.
        assertTrue("null witness, SM intent, PCM source", offered(sm, flac16, bpRender, built = null))
        assertFalse("null witness, SM intent, DSD source", offered(sm, dsf, bpRender, built = null))
        assertFalse("null witness, SM intent, 32-bit-only DAC", offered(sm, flac16, bpRender, built = null, admitted = thirtyTwoOnly))
        // A BP-built decimated render is not read for its depth either.
        assertTrue("BP-built decimated 32-bit render, SM intent, sub-32 DAC: the heuristic", offered(sm, flac16, pcm(32, packer = false, dsdOutRate = 352_800), built = bp))
    }
}
