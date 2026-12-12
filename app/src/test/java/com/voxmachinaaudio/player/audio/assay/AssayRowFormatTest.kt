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

package com.voxmachinaaudio.player.audio.assay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Charta Unbound — Gate 3.
 *
 * Pure-function coverage for [AssayRowFormat] — row-value formatting from a
 * measured [AssayResult] only. Verifies:
 *  - PCM values format correctly.
 *  - DSD sources withhold the PCM-idiom rows (isDsd → null).
 *  - Degenerate inputs (silent file, no correlation on mono) format honestly.
 */
class AssayRowFormatTest {

    private fun pcmResult(
        sealed: Boolean = true,
        effectiveBitDepthFloor: Int? = 16,
        spectralEdgeHz: Double? = 20_000.0,
        noiseFloorDbfs: Double? = -92.3,
        peakLinear: Double = 0.7079457843841379, // -3.0 dBFS
        rmsLinear: Double = 0.11220184543,       // -19.0 dBFS
        crestFactor: Double = 6.309573444801932, // 16.0 dB
        integratedLoudnessLufs: Double? = -14.2,
        loudnessRangeLu: Double? = 6.8,
        truePeakDbtp: Double? = -0.8,
        dcOffsetPerChannel: List<Double> = listOf(0.0002, -0.0001),
        monoInStereo: Boolean? = false,
        outOfPhase: Boolean? = false,
        interChannelCorrelation: Double? = 0.94,
        clippedSampleCount: Long = 0L,
        leadingSilenceFrames: Long = 0L,
        trailingSilenceFrames: Long = 0L,
    ) = AssayResult(
        sealed = sealed,
        isDsd = false,
        effectiveBitDepthStrict = 20,
        effectiveBitDepthFloor = effectiveBitDepthFloor,
        monoInStereo = monoInStereo,
        outOfPhase = outOfPhase,
        clippedSampleCount = clippedSampleCount,
        dcOffsetPerChannel = dcOffsetPerChannel,
        peakLinear = peakLinear,
        rmsLinear = rmsLinear,
        crestFactor = crestFactor,
        leadingSilenceFrames = leadingSilenceFrames,
        trailingSilenceFrames = trailingSilenceFrames,
        interChannelCorrelation = interChannelCorrelation,
        spectralEdgeHz = spectralEdgeHz,
        spectralEdgeFloorDbfs = -130.0,
        noiseFloorDbfs = noiseFloorDbfs,
        integratedLoudnessLufs = integratedLoudnessLufs,
        loudnessRangeLu = loudnessRangeLu,
        truePeakDbtp = truePeakDbtp,
    )

    private fun dsdResult(sealed: Boolean = true) = AssayResult(
        sealed = sealed,
        isDsd = true,
        dsdFormatLabel = "DSD64 / 2.8224 MHz / 1-bit",
    )

    // ---- Resolution & Bandwidth ----

    @Test
    fun `effective bit depth row shows the practical floor figure only`() {
        assertEquals("16-bit effective", AssayRowFormat.effectiveBitDepthRowValue(pcmResult()))
    }

    @Test
    fun `effective bit depth row is null for DSD`() {
        assertNull(AssayRowFormat.effectiveBitDepthRowValue(dsdResult()))
    }

    @Test
    fun `effective bit depth row is null before decode completes`() {
        assertNull(AssayRowFormat.effectiveBitDepthRowValue(pcmResult(effectiveBitDepthFloor = null)))
    }

    @Test
    fun `bandwidth row reports the measured edge when below full-band threshold`() {
        assertEquals("Content to 18 kHz", AssayRowFormat.effectiveBandwidthRowValue(pcmResult(spectralEdgeHz = 18_000.0)))
    }

    @Test
    fun `bandwidth row reports full band when the edge is at or above the threshold`() {
        assertEquals("Content to full band", AssayRowFormat.effectiveBandwidthRowValue(pcmResult(spectralEdgeHz = 22_050.0)))
    }

    @Test
    fun `bandwidth row is null for DSD`() {
        assertNull(AssayRowFormat.effectiveBandwidthRowValue(dsdResult()))
    }

    @Test
    fun `spectral edge row states the frequency`() {
        assertEquals("Edge at 20 kHz", AssayRowFormat.spectralEdgeRowValue(pcmResult(spectralEdgeHz = 20_000.0)))
    }

    @Test
    fun `spectral edge row is null for DSD`() {
        assertNull(AssayRowFormat.spectralEdgeRowValue(dsdResult()))
    }

    @Test
    fun `noise floor row formats dBFS`() {
        assertEquals("\u221292.3 dBFS", AssayRowFormat.noiseFloorRowValue(pcmResult(noiseFloorDbfs = -92.3)))
    }

    @Test
    fun `noise floor row is null for DSD`() {
        // AssayRowFormat.noiseFloorRowValue withholds for isDsd the same way
        // as the other Resolution & Bandwidth rows (P2 rename — the prior
        // test name claimed the opposite of what the assertion checks).
        assertNull(AssayRowFormat.noiseFloorRowValue(dsdResult()))
    }

    // ---- Dynamics & Levels ----

    @Test
    fun `peak row formats dBFS`() {
        assertEquals("\u22123.0 dBFS", AssayRowFormat.peakRowValue(pcmResult(peakLinear = 0.7079457843841379)))
    }

    @Test
    fun `peak row reports Silent on a zero-peak file`() {
        assertEquals("Silent", AssayRowFormat.peakRowValue(pcmResult(peakLinear = 0.0)))
    }

    @Test
    fun `rms row reports Silent on a zero-rms file`() {
        assertEquals("Silent", AssayRowFormat.rmsRowValue(pcmResult(rmsLinear = 0.0)))
    }

    @Test
    fun `crest factor row formats as DR`() {
        assertEquals("DR 16.0", AssayRowFormat.crestFactorRowValue(pcmResult(crestFactor = 6.309573444801932)))
    }

    @Test
    fun `crest factor row is DR 0 dot 0 on a guarded zero crest`() {
        assertEquals("DR 0.0", AssayRowFormat.crestFactorRowValue(pcmResult(crestFactor = 0.0)))
    }

    @Test
    fun `loudness row is null for DSD`() {
        assertNull(AssayRowFormat.integratedLoudnessRowValue(dsdResult()))
    }

    @Test
    fun `loudness range row is null for DSD`() {
        assertNull(AssayRowFormat.loudnessRangeRowValue(dsdResult()))
    }

    @Test
    fun `true peak row is null for DSD`() {
        assertNull(AssayRowFormat.truePeakRowValue(dsdResult()))
    }

    @Test
    fun `dc offset row reports None found under the negligible threshold`() {
        assertEquals("None found", AssayRowFormat.dcOffsetRowValue(pcmResult(dcOffsetPerChannel = listOf(0.00001, -0.00002))))
    }

    @Test
    fun `dc offset row reports the worst-magnitude channel signed`() {
        assertEquals("+0.0050", AssayRowFormat.dcOffsetRowValue(pcmResult(dcOffsetPerChannel = listOf(0.005, -0.001))))
    }

    // ---- Channels ----

    @Test
    fun `mono row reports stereo content when false`() {
        assertEquals("Stereo content", AssayRowFormat.monoInStereoRowValue(pcmResult(monoInStereo = false)))
    }

    @Test
    fun `mono row reports monaural when true`() {
        assertEquals(
            "Monaural content, stereo container",
            AssayRowFormat.monoInStereoRowValue(pcmResult(monoInStereo = true)),
        )
    }

    @Test
    fun `mono row is null for mono sources (no stereo axis)`() {
        assertNull(AssayRowFormat.monoInStereoRowValue(pcmResult(monoInStereo = null)))
    }

    @Test
    fun `phase row reports in phase when false`() {
        assertEquals("In phase", AssayRowFormat.phaseRowValue(pcmResult(outOfPhase = false)))
    }

    @Test
    fun `phase row reports inverted when true`() {
        assertEquals("Channels inverted", AssayRowFormat.phaseRowValue(pcmResult(outOfPhase = true)))
    }

    @Test
    fun `correlation row formats to two decimals`() {
        assertEquals("0.94", AssayRowFormat.correlationRowValue(pcmResult(interChannelCorrelation = 0.94)))
    }

    @Test
    fun `correlation row is null for mono`() {
        assertNull(AssayRowFormat.correlationRowValue(pcmResult(interChannelCorrelation = null)))
    }

    // ---- Integrity ----

    @Test
    fun `clipping row reports no clipping found when zero`() {
        assertEquals("No clipping found", AssayRowFormat.clippingRowValue(pcmResult(clippedSampleCount = 0L)))
    }

    @Test
    fun `clipping row reports the count when nonzero`() {
        assertEquals("Clipped: 42 samples", AssayRowFormat.clippingRowValue(pcmResult(clippedSampleCount = 42L)))
    }

    @Test
    fun `silence padding row reports None found when both are zero`() {
        assertEquals(
            "None found",
            AssayRowFormat.silencePaddingRowValue(pcmResult(leadingSilenceFrames = 0L, trailingSilenceFrames = 0L), 44_100),
        )
    }

    @Test
    fun `silence padding row converts frames to seconds when sample rate is known`() {
        assertEquals(
            "0.5 s leading, 1.0 s trailing",
            AssayRowFormat.silencePaddingRowValue(
                pcmResult(leadingSilenceFrames = 22_050L, trailingSilenceFrames = 44_100L),
                44_100,
            ),
        )
    }

    @Test
    fun `silence padding row falls back to a frame count when sample rate is unknown`() {
        assertEquals(
            "22050 frames leading",
            AssayRowFormat.silencePaddingRowValue(
                pcmResult(leadingSilenceFrames = 22_050L, trailingSilenceFrames = 0L),
                null,
            ),
        )
    }
}
