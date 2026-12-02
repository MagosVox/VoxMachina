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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance
import com.voxmachinaaudio.player.engine.gain.NormalizationLimit
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Legible Gain — Gate B (§B1, §5). Side-effect-free row-render function tests.
 *
 * [formatMeasuredLoudnessRow], [legibleGainSinkLabel], and [formatLegibleGainRow] are
 * `internal fun`s in `AdvancedDiagnosticsScreen.kt`, reachable directly (no reflection
 * needed — the house's [formatResamplerFilter]/`RenderPipelineCardFormatResamplerFilterTest`
 * precedent uses reflection only because that function is `private`; these are `internal`
 * for direct test access, matching `normalizationStageTitle`'s own `internal` visibility
 * in the same house pattern).
 *
 * Compose UI tests are not available in unit scope (house ceiling) — this is the
 * house-precedent substitute: extract the render/format logic to a side-effect-free
 * function and pin its contract here.
 */
class AdvancedDiagnosticsScreenLegibleGainRowTest {

    // ---- formatMeasuredLoudnessRow — §B1 row 1 ----

    @Test
    fun `null integratedLufs renders Not measured (INV-LG-B1 absence not fabrication)`() {
        assertEquals("Not measured", formatMeasuredLoudnessRow(null))
    }

    @Test
    fun `populated integratedLufs renders one-decimal LUFS`() {
        assertEquals("-14.2 LUFS", formatMeasuredLoudnessRow(-14.2))
    }

    @Test
    fun `integratedLufs rounds to one decimal`() {
        assertEquals("-14.3 LUFS", formatMeasuredLoudnessRow(-14.25))
    }

    // ---- legibleGainSinkLabel ----

    @Test
    fun `sink labels map DIGITAL to Digital and HARDWARE to Hardware`() {
        assertEquals("Digital", legibleGainSinkLabel(RgSink.DIGITAL))
        assertEquals("Hardware", legibleGainSinkLabel(RgSink.HARDWARE))
    }

    // ---- formatLegibleGainRow — §B1 rows 2/3 (ReplayGain / Loudness Norm.) ----

    @Test
    fun `inactive row (source mismatch) renders Inactive regardless of gainDb`() {
        assertEquals(
            "Inactive",
            formatLegibleGainRow(active = false, sink = RgSink.HARDWARE, gainDb = -4.0f),
        )
    }

    @Test
    fun `active row with null gainDb renders Inactive (no re-derivation, INV-LG-B2)`() {
        assertEquals(
            "Inactive",
            formatLegibleGainRow(active = true, sink = RgSink.DIGITAL, gainDb = null),
        )
    }

    @Test
    fun `active Digital row renders sink dot dB`() {
        assertEquals(
            "Digital · -6.30 dB",
            formatLegibleGainRow(active = true, sink = RgSink.DIGITAL, gainDb = -6.3f),
        )
    }

    @Test
    fun `active Hardware row renders sink dot dB`() {
        assertEquals(
            "Hardware · -4.00 dB",
            formatLegibleGainRow(active = true, sink = RgSink.HARDWARE, gainDb = -4.0f),
        )
    }

    // Rite of the Returned Level (L5): the old single "boost refused" suffix (one cause for every limit) is replaced by one suffix
    // per limit; the assertions below state the new words, and the old suffix is asserted gone.
    @Test
    fun `NO_PEAK limit appends the no-valid-peak disclosure on the active row`() {
        assertEquals(
            "Digital · -4.00 dB · boost withheld, no valid peak",
            formatLegibleGainRow(active = true, sink = RgSink.DIGITAL, gainDb = -4.0f, limit = NormalizationLimit.NO_PEAK),
        )
    }

    @Test
    fun `PEAK_CEILING limit appends the held-at-peak disclosure`() {
        assertEquals(
            "Digital · 3.10 dB · held at the track's peak",
            formatLegibleGainRow(active = true, sink = RgSink.DIGITAL, gainDb = 3.1f, limit = NormalizationLimit.PEAK_CEILING),
        )
    }

    @Test
    fun `HARDWARE_BOUND limit appends the held-at-hardware-maximum disclosure`() {
        assertEquals(
            "Hardware · 0.00 dB · held at the hardware maximum",
            formatLegibleGainRow(active = true, sink = RgSink.HARDWARE, gainDb = 0f, limit = NormalizationLimit.HARDWARE_BOUND),
        )
    }

    @Test
    fun `NONE and null limits append nothing, and the retired boost refused suffix is gone`() {
        val plain = "Hardware · -4.00 dB"
        assertEquals(plain, formatLegibleGainRow(active = true, sink = RgSink.HARDWARE, gainDb = -4.0f, limit = NormalizationLimit.NONE))
        assertEquals(plain, formatLegibleGainRow(active = true, sink = RgSink.HARDWARE, gainDb = -4.0f, limit = null))
        for (l in NormalizationLimit.values()) {
            assertEquals(false, formatLegibleGainRow(active = true, sink = RgSink.DIGITAL, gainDb = -4.0f, limit = l).contains("boost refused"))
        }
    }

    @Test
    fun `a limit has no effect when the row is inactive`() {
        for (l in NormalizationLimit.values()) {
            assertEquals("Inactive", formatLegibleGainRow(active = false, sink = RgSink.HARDWARE, gainDb = -4.0f, limit = l))
        }
    }

    // ---- Gate B rework (INV-LG-B7, P0-alpha) — HARDWARE-active render ----
    // The first Gate B build gated `active` on the DIGITAL-only normalizationSource
    // field, so a HARDWARE-sink selection always rendered "Inactive" — the exact
    // opposite of Gate B's purpose. Callers now pass `active = gainDb != null`
    // (PacingDiagnostics.replayGainDb/loudnessDb are themselves source-gated at the
    // SLM projection site, on EITHER sink — see SessionLifecycleManagerLegibleGainPacingTest).
    // This function-level test pins that a HARDWARE sink with a non-null gainDb (i.e.
    // the caller passing `active = true` because gainDb != null) renders correctly,
    // not "Inactive".

    @Test
    fun `HARDWARE sink with active gain renders Hardware dot dB, not Inactive (P0-alpha fix)`() {
        assertEquals(
            "Hardware · -4.00 dB",
            formatLegibleGainRow(active = true, sink = RgSink.HARDWARE, gainDb = -4.0f),
        )
    }

    // ---- INV-LG-B3 fixture: raw stored LUFS is never the clamped/applied gain ----

    @Test
    fun `MeasuredSourceProvenance boostRefused does not affect Measured Loudness row (row1 is raw LUFS only)`() {
        // A clamped/boostRefused fixture: the applied gain was refused (clamped to
        // unity), but the STORED raw integratedLufs is untouched — row 1 must show
        // the raw value regardless of the boost-refused state (INV-LG-B3).
        val provenance = MeasuredSourceProvenance(
            normalizationSource = NormalizationSource.LOUDNESS,
            hasStoredMeasurement = true,
            isDsd = false,
            provenance = LoudnessProvenance.SCANNED,
            boostRefused = true,
            integratedLufs = -8.5,
        )
        assertEquals("-8.5 LUFS", formatMeasuredLoudnessRow(provenance.integratedLufs))
    }
}
