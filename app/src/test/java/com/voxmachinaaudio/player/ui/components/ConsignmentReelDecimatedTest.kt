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
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Path-level proof for the DSD-decimated reel (D3) derivation — Rite of the Witnessed Descent,
 * slice 4. Traces the data path PlaybackDiagnostics (PcmRender carrying `dsdOutputRateHz`) →
 * [deriveConsignmentReel] → [ConsignmentReel]. This is the artifact the gate-close Logis audit
 * found missing for the D3 branch.
 *
 * TA1 — what these tests test: that [deriveConsignmentReel] maps a DSD→PCM fallback
 *       (`render.dsdOutputRateHz != null`) to a `DsdDecimated` reel, and reads one-stage vs
 *       two-stage truthfully from `dsdIntermediateRateHz` (collapsed to null when it equals output).
 * TA2 — user-observable behavior protected: a decimated DSD session shows the decimator reel
 *       (DECIMATE glass → FLOAT → levels) — including under BIT_PERFECT policy, because a DSD
 *       forced to PCM is not bit-perfect but IS what the engine did. A direct (one-stage)
 *       decimation must show exactly ONE glass, never a phantom no-op second resample.
 * TA3 — semantics preserved: one-stage ⇒ resample=false ∧ dsdIntermediateRateHz=null;
 *       two-stage ⇒ resample=true ∧ dsdIntermediateRateHz set; shear/pad always false (the PCM
 *       is freshly decimated at output depth — no source word to shear or pad).
 *
 * Governing document: memory/proposed/campaign_rite_of_the_witnessed_descent.md (Reel D3).
 */
class ConsignmentReelDecimatedTest {

    @Test
    fun `one-stage decimation -- DsdDecimated reel, resample false, no intermediate`() {
        // TA1/TA3: dsdIntermediateRateHz null ⇒ single-stage; reel.resample false, intermediate null.
        val reel = deriveConsignmentReel(
            diag = dsdDecimatedDiagnostics(
                dsdRateHz = 2_822_400,           // DSD64
                dsdOutputRateHz = 352_800,       // direct to 352.8 kHz PCM
                dsdIntermediateRateHz = null,
                outputBitDepth = 24,
            ),
            activePolicy = FidelityPolicy.WIDE,
        )
        requireNotNull(reel)
        assertEquals("DSD→PCM fallback ⇒ DsdDecimated reel", ReelKind.DsdDecimated, reel.kind)
        assertFalse("one-stage: no second resample level", reel.resample)
        assertNull("one-stage: intermediate rate is null", reel.dsdIntermediateRateHz)
        assertEquals("output rate is the decimator output", 352_800, reel.outputRateHz)
        assertEquals("output depth recorded", 24, reel.outputBits)
        assertEquals("DSD label sourced from the raw DSD bit rate", 2_822_400L, reel.dsdRateHz)
    }

    @Test
    fun `intermediate equal to output collapses to one-stage (no phantom resample)`() {
        // TA2/TA3: a populated intermediate that equals output is a direct decimation — collapse it,
        // so the witness shows ONE DECIMATE glass, not a no-op output→output resample.
        val reel = deriveConsignmentReel(
            diag = dsdDecimatedDiagnostics(
                dsdRateHz = 2_822_400,
                dsdOutputRateHz = 352_800,
                dsdIntermediateRateHz = 352_800,  // == output
                outputBitDepth = 24,
            ),
            activePolicy = FidelityPolicy.WIDE,
        )
        requireNotNull(reel)
        assertEquals(ReelKind.DsdDecimated, reel.kind)
        assertFalse("intermediate == output ⇒ one-stage (collapsed)", reel.resample)
        assertNull("collapsed to null", reel.dsdIntermediateRateHz)
    }

    @Test
    fun `two-stage decimation -- resample true, intermediate retained`() {
        // TA3: a genuine Iron Furnace second stage (intermediate != output) retains the resample level.
        val reel = deriveConsignmentReel(
            diag = dsdDecimatedDiagnostics(
                dsdRateHz = 2_822_400,
                dsdOutputRateHz = 48_000,        // final DAC rate
                dsdIntermediateRateHz = 88_200,  // decimator output, then resampled
                outputBitDepth = 24,
            ),
            activePolicy = FidelityPolicy.WIDE,
        )
        requireNotNull(reel)
        assertEquals(ReelKind.DsdDecimated, reel.kind)
        assertTrue("two-stage: a final resample level exists", reel.resample)
        assertEquals("intermediate rate retained", 88_200, reel.dsdIntermediateRateHz)
        assertEquals("final output rate", 48_000, reel.outputRateHz)
    }

    @Test
    fun `decimation captured regardless of policy -- BIT_PERFECT still yields DsdDecimated`() {
        // TA2: a DSD forced to PCM (e.g. under EQ/DVC) is not bit-perfect, but it IS what happened —
        // the witness must show the decimator reel even when the asked policy is BIT_PERFECT.
        val reel = deriveConsignmentReel(
            diag = dsdDecimatedDiagnostics(
                dsdRateHz = 2_822_400,
                dsdOutputRateHz = 352_800,
                dsdIntermediateRateHz = null,
                outputBitDepth = 24,
            ),
            activePolicy = FidelityPolicy.BIT_PERFECT,
        )
        requireNotNull(reel)
        assertEquals(
            "decimation reflects what the engine DID, not the asked policy",
            ReelKind.DsdDecimated, reel.kind,
        )
    }

    @Test
    fun `decimated reel never shears or pads -- freshly decimated at output depth`() {
        // TA3: DSD has no source PCM word, so shear/pad are structurally false regardless of depth.
        val reel = deriveConsignmentReel(
            diag = dsdDecimatedDiagnostics(
                dsdRateHz = 5_644_800,           // DSD128
                dsdOutputRateHz = 352_800,
                dsdIntermediateRateHz = null,
                outputBitDepth = 24,
            ),
            activePolicy = FidelityPolicy.WIDE,
        )
        requireNotNull(reel)
        assertFalse("no source PCM word to shear", reel.shear)
        assertFalse("no source PCM word to pad", reel.pad)
        assertEquals("DSD label from the source (DSD128)", 5_644_800L, reel.dsdRateHz)
    }

    // -------------------------------------------------------------------------
    // Fixture — a DSD-origin session forced to PCM (decimated). The render is a
    // PcmRender carrying dsdOutputRateHz (and optionally dsdIntermediateRateHz);
    // the source is the DSD file (sampleRateHz = the raw DSD bit rate, bitDepth = 1).
    // -------------------------------------------------------------------------
    private fun dsdDecimatedDiagnostics(
        dsdRateHz: Int,
        dsdOutputRateHz: Int,
        dsdIntermediateRateHz: Int?,
        outputBitDepth: Int,
    ): PlaybackDiagnostics = PlaybackDiagnostics(
        source = SourceMetadata(
            codec = "DSD",
            codecClass = CodecClass.LOSSLESS,
            sampleRateHz = dsdRateHz,   // raw DSD bit rate (DSD64 = 2_822_400, DSD128 = 5_644_800)
            bitDepth = 1,
            channelCount = 2,
            durationMs = 180_000L,
            decoderPath = DecoderPath.SOFTWARE_FLAC,
            bitrateKbps = null,
        ),
        render = RenderTruth.PcmRender(
            outputSampleRateHz = dsdOutputRateHz,
            outputBitDepth = outputBitDepth,
            outputChannelCount = 2,
            payloadFormat = PayloadFormat.S24_3LE,
            resamplerMode = null,
            resampleRatio = null,
            channelTransforms = emptyList(),
            headroomDb = null,
            fidelity = RenderFidelity.LOSSLESS_PROCESSING,
            dsdOutputRateHz = dsdOutputRateHz,
            dsdIntermediateRateHz = dsdIntermediateRateHz,
        ),
        resamplerConfig = null,
        eqStatus = EqStatus.ABSENT,
    )
}
