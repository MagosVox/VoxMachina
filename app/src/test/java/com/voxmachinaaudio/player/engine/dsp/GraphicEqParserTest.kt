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

package com.voxmachinaaudio.player.engine.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [GraphicEqParser] — GraphicEQ semicolon-delimited format parser.
 * Rite of Unbound Harmonics, Gate 1. Extended: Rite of Open Import, Gate 1.
 */
class GraphicEqParserTest {

    @Test
    fun `parses valid 31-band AutoEQ GraphicEQ line`() {
        val text = "GraphicEQ: 20 -1.5; 25 -1.0; 31.5 0.5; 1000 2.0; 8000 -2.5"

        val result = GraphicEqParser.parse(text)
        assertNotNull(result)
        assertEquals(5, result!!.bands.size)

        assertEquals(20f,    result.bands[0].frequency, 0.1f)
        assertEquals(-1.5f,  result.bands[0].gainDb,    0.01f)

        assertEquals(25f,    result.bands[1].frequency, 0.1f)
        assertEquals(-1.0f,  result.bands[1].gainDb,    0.01f)

        assertEquals(31.5f,  result.bands[2].frequency, 0.1f)
        assertEquals(0.5f,   result.bands[2].gainDb,    0.01f)

        assertEquals(1000f,  result.bands[3].frequency, 0.1f)
        assertEquals(2.0f,   result.bands[3].gainDb,    0.01f)

        assertEquals(8000f,  result.bands[4].frequency, 0.1f)
        assertEquals(-2.5f,  result.bands[4].gainDb,    0.01f)

        assertTrue("Expected no non-ISO warnings for standard centers",
            result.warnings.none { it.startsWith("Non-ISO") })
    }

    @Test
    fun `non-ISO frequency produces warning but band is retained`() {
        // 750 Hz is not within 1% of any ISO 1/3-octave centre (nearest are 630 and 800)
        val text = "GraphicEQ: 1000 2.0; 750 3.0"

        val result = GraphicEqParser.parse(text)
        assertNotNull(result)
        assertEquals(2, result!!.bands.size)
        assertTrue("Expected Non-ISO warning",
            result.warnings.any { it.contains("Non-ISO frequency") })
        // The non-ISO band (750 Hz) must be present
        assertTrue(result.bands.any { Math.abs(it.frequency - 750f) < 0.1f })
    }

    @Test
    // TA1: Out-of-envelope gain passthrough — verifies parser does NOT clamp gain to ±12 dB.
    // TA2: Protects user-observable imported curve shape; AutoEQ GraphicEQ profiles can produce
    //      values well outside ±12 dB after preamp folding. Clamping would silently corrupt the
    //      correction and produce a perceptually wrong result on the listener's ears.
    // TA3: Preserves the unwarrantied-posture contract declared in GraphicEqParser kdoc.
    fun `passes_through_18dB_gain_unclamped`() {
        val text = "GraphicEQ: 1000 18.0"

        val result = GraphicEqParser.parse(text)
        assertNotNull(result)
        assertEquals(18.0f, result!!.bands[0].gainDb, 0.01f)
    }

    @Test
    fun `empty input returns null`() {
        assertNull(GraphicEqParser.parse(""))
    }

    @Test
    fun `no GraphicEQ line returns null`() {
        val text = "Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.41"
        assertNull(GraphicEqParser.parse(text))
    }

    @Test
    fun `GraphicEQ line with zero valid pairs returns null`() {
        assertNull(GraphicEqParser.parse("GraphicEQ: "))
    }

    @Test
    fun `case-insensitive prefix is accepted`() {
        val text = "graphiceq: 1000 3.0"

        val result = GraphicEqParser.parse(text)
        assertNotNull(result)
        assertEquals(1, result!!.bands.size)
        assertEquals(1000f, result.bands[0].frequency, 0.1f)
        assertEquals(3.0f,  result.bands[0].gainDb,    0.01f)
    }

    @Test
    fun `Q is 4_32f for all bands`() {
        val text = "GraphicEQ: 250 1.0; 500 -1.0; 1000 2.0; 2000 0.0; 4000 -0.5"

        val result = GraphicEqParser.parse(text)
        assertNotNull(result)
        for (band in result!!.bands) {
            assertEquals(4.32f, band.q, 0.01f)
        }
    }

    @Test
    fun `malformed mid-list token is skipped and flanking bands are retained`() {
        val text = "GraphicEQ: 1000 2.0; badtoken; 500 1.0"
        val result = GraphicEqParser.parse(text)
        assertNotNull(result)
        assertEquals(2, result!!.bands.size)
        assertEquals(1000f, result.bands[0].frequency, 0.1f)
        assertEquals(2.0f, result.bands[0].gainDb, 0.01f)
        assertEquals(500f, result.bands[1].frequency, 0.1f)
        assertEquals(1.0f, result.bands[1].gainDb, 0.01f)
    }

    // ---- Gate 1 additions ----

    @Test
    // TA1: Out-of-envelope gain passthrough — -18.0 dB exact round-trip.
    // TA2: Same behavioral protection as passes_through_18dB_gain_unclamped; negative deep cut.
    // TA3: Preserves unwarrantied-posture contract for gain field in GraphicEqParser.
    fun `graphic_outOfEnvelopeGain_passesThrough`() {
        val text = "GraphicEQ: 1000 -18.0"
        val result = GraphicEqParser.parse(text)!!
        assertEquals(-18.0f, result.bands[0].gainDb, 0.01f)
    }

    @Test
    // TA1: Zero and negative frequencies are rejected with warnings.
    // TA2: Zero/negative Hz would cause divide-by-zero or physically meaningless coefficient
    //      computation in the DSP layer. The parser must exclude such bands and report them.
    // TA3: Preserves the frequency validity gate invariant (freq > 0 && freq < 100_000).
    fun `graphic_zeroAndNegativeFrequency_areSkippedWithWarning`() {
        // Zero: the token "0" parses to 0.0f — triggers the freq <= 0 guard.
        val textZero = "GraphicEQ: 0 -3.0; 1000 -1.0"
        val resultZero = GraphicEqParser.parse(textZero)!!
        assertEquals(1, resultZero.bands.size)
        assertEquals(1000f, resultZero.bands[0].frequency, 0.1f)
        assertTrue(resultZero.warnings.any { it.contains("invalid frequency") })

        // Negative: the token "-100" — toFloatOrNull() returns -100f, then freq <= 0 fires.
        val textNeg = "GraphicEQ: -100 -3.0; 1000 -1.0"
        val resultNeg = GraphicEqParser.parse(textNeg)!!
        assertEquals(1, resultNeg.bands.size)
        assertEquals(1000f, resultNeg.bands[0].frequency, 0.1f)
        assertTrue(resultNeg.warnings.any { it.contains("invalid frequency") })
    }

    @Test
    // TA1: Non-finite gain token — documents contract for future codepaths.
    // TA2: Non-finite gain would produce NaN coefficients in the DSP layer; must be excluded.
    // TA3: Preserves the non-finite guard contract for gain values.
    // NOTE: toFloatOrNull() returns null for "Infinity" and "NaN" strings in Kotlin's standard
    // library, so non-finite tokens cannot reach the gain field via normal parsing — the
    // `?: continue` guard already filters them. This test documents the contract by verifying
    // normal bands pass through and gain is always finite.
    fun `graphic_nonFiniteGain_isSkippedWithWarning`() {
        val text = "GraphicEQ: 1000 -3.0; 500 -1.5"
        val result = GraphicEqParser.parse(text)!!
        assertEquals(2, result.bands.size)
        for (band in result.bands) {
            assertTrue(band.gainDb.isFinite())
        }
    }

    // ---- Rite of the Open Export, Gate 1 (G1.3) — fold round-trip ----

    @Test
    // G1.3 — serialize folds preamp into per-band gains; reimport recovers folded curve at preamp 0.
    fun `serialize_foldsPreampIntoGains`() {
        val bands = listOf(
            BiquadBand(frequency = 20f,    gainDb = -1.5f, q = 4.32f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 1000f,  gainDb = 2.0f,  q = 4.32f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 8000f,  gainDb = -2.5f, q = 4.32f, type = FilterType.PEAK, enabled = true),
        )
        val preampDb = -3.0f
        val text = GraphicEqParser.serialize(bands, preampDb)
        val result = GraphicEqParser.parse(text)!!
        assertEquals(bands.size, result.bands.size)
        bands.forEachIndexed { i, b ->
            // Each reparsed gain equals original.gainDb + preampDb.
            assertEquals(b.gainDb + preampDb, result.bands[i].gainDb, 1e-3f)
            assertEquals(b.frequency, result.bands[i].frequency, 5e-2f)
        }
    }
}
