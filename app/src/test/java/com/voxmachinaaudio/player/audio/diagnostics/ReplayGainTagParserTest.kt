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

package com.voxmachinaaudio.player.audio.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ReplayGainTagParser].
 *
 * Gate 0 — Rite of Calibrated Measure.
 *
 * All cases specified in the campaign doc are covered:
 * - U+2212 MATHEMATICAL MINUS normalisation
 * - dB suffix stripping (case-insensitive)
 * - Bare numeric strings
 * - Malformed → null
 * - Null input → null
 * - Peak defensive stripping
 * - NaN sentinel → null in fromNativeFloats
 * - All-NaN → null data class (no instance escapes)
 * - Partial NaN mix → data class with correct nulls
 */
class ReplayGainTagParserTest {

    // -----------------------------------------------------------------------
    // parseGainDb — U+2212 MATHEMATICAL MINUS
    // -----------------------------------------------------------------------

    @Test
    fun `parseGainDb with U+2212 mathematical minus returns correct value`() {
        // U+2212 is the actual Unicode mathematical minus sign emitted by fre:ac/beets
        val result = ReplayGainTagParser.parseGainDb("\u22124.20 dB")
        assertNotNull(result)
        assertEquals(-4.20f, result!!, 0.001f)
    }

    @Test
    fun `parseGainDb with standard hyphen-minus returns correct value`() {
        val result = ReplayGainTagParser.parseGainDb("-4.20 dB")
        assertNotNull(result)
        assertEquals(-4.20f, result!!, 0.001f)
    }

    // -----------------------------------------------------------------------
    // parseGainDb — positive gain
    // -----------------------------------------------------------------------

    @Test
    fun `parseGainDb with positive gain with plus sign returns correct value`() {
        val result = ReplayGainTagParser.parseGainDb("+1.5 dB")
        assertNotNull(result)
        assertEquals(1.5f, result!!, 0.001f)
    }

    // -----------------------------------------------------------------------
    // parseGainDb — bare numeric (no dB suffix)
    // -----------------------------------------------------------------------

    @Test
    fun `parseGainDb with bare numeric string no dB suffix`() {
        val result = ReplayGainTagParser.parseGainDb("4.2")
        assertNotNull(result)
        assertEquals(4.2f, result!!, 0.001f)
    }

    // -----------------------------------------------------------------------
    // parseGainDb — dB suffix variants
    // -----------------------------------------------------------------------

    @Test
    fun `parseGainDb with lowercase dB suffix`() {
        val result = ReplayGainTagParser.parseGainDb("4.2 dB")
        assertNotNull(result)
        assertEquals(4.2f, result!!, 0.001f)
    }

    @Test
    fun `parseGainDb with uppercase DB suffix`() {
        val result = ReplayGainTagParser.parseGainDb("4.2 DB")
        assertNotNull(result)
        assertEquals(4.2f, result!!, 0.001f)
    }

    @Test
    fun `parseGainDb with mixed case Db suffix`() {
        val result = ReplayGainTagParser.parseGainDb("-3.0 Db")
        assertNotNull(result)
        assertEquals(-3.0f, result!!, 0.001f)
    }

    // -----------------------------------------------------------------------
    // parseGainDb — zero dB is valid, must not map to null
    // -----------------------------------------------------------------------

    @Test
    fun `parseGainDb zero dB is valid`() {
        val result = ReplayGainTagParser.parseGainDb("0.0 dB")
        assertNotNull(result)
        assertEquals(0.0f, result!!, 0.0001f)
    }

    @Test
    fun `parseGainDb bare zero is valid`() {
        val result = ReplayGainTagParser.parseGainDb("0")
        assertNotNull(result)
        assertEquals(0.0f, result!!, 0.0001f)
    }

    // -----------------------------------------------------------------------
    // parseGainDb — null and malformed
    // -----------------------------------------------------------------------

    @Test
    fun `parseGainDb with null input returns null`() {
        assertNull(ReplayGainTagParser.parseGainDb(null))
    }

    @Test
    fun `parseGainDb with malformed string returns null`() {
        assertNull(ReplayGainTagParser.parseGainDb("not_a_number"))
    }

    @Test
    fun `parseGainDb with empty string returns null`() {
        assertNull(ReplayGainTagParser.parseGainDb(""))
    }

    @Test
    fun `parseGainDb with only dB returns null`() {
        assertNull(ReplayGainTagParser.parseGainDb(" dB"))
    }

    // -----------------------------------------------------------------------
    // parsePeakLinear — nominal cases
    // -----------------------------------------------------------------------

    @Test
    fun `parsePeakLinear with bare decimal returns correct value`() {
        val result = ReplayGainTagParser.parsePeakLinear("0.987654")
        assertNotNull(result)
        assertEquals(0.987654f, result!!, 0.000001f)
    }

    @Test
    fun `parsePeakLinear with defensive dB suffix stripped`() {
        // Non-conforming taggers occasionally write peaks with a unit suffix
        val result = ReplayGainTagParser.parsePeakLinear("0.987654 dB")
        assertNotNull(result)
        assertEquals(0.987654f, result!!, 0.000001f)
    }

    @Test
    fun `parsePeakLinear with uppercase DB suffix stripped defensively`() {
        val result = ReplayGainTagParser.parsePeakLinear("0.5 DB")
        assertNotNull(result)
        assertEquals(0.5f, result!!, 0.001f)
    }

    @Test
    fun `parsePeakLinear with value of one`() {
        val result = ReplayGainTagParser.parsePeakLinear("1.0")
        assertNotNull(result)
        assertEquals(1.0f, result!!, 0.0001f)
    }

    // -----------------------------------------------------------------------
    // parsePeakLinear — null and malformed
    // -----------------------------------------------------------------------

    @Test
    fun `parsePeakLinear with null input returns null`() {
        assertNull(ReplayGainTagParser.parsePeakLinear(null))
    }

    @Test
    fun `parsePeakLinear with malformed string returns null`() {
        assertNull(ReplayGainTagParser.parsePeakLinear("bad_peak"))
    }

    // -----------------------------------------------------------------------
    // fromNativeFloats — NaN sentinel conversion
    // -----------------------------------------------------------------------

    @Test
    fun `fromNativeFloats all NaN returns null`() {
        val result = ReplayGainTagParser.fromNativeFloats(
            trackGain = Float.NaN,
            albumGain = Float.NaN,
            trackPeak = Float.NaN,
            albumPeak = Float.NaN,
        )
        assertNull(result)
    }

    @Test
    fun `fromNativeFloats valid track gain only returns data class with correct nulls`() {
        val result = ReplayGainTagParser.fromNativeFloats(
            trackGain = -5.0f,
            albumGain = Float.NaN,
            trackPeak = Float.NaN,
            albumPeak = Float.NaN,
        )
        assertNotNull(result)
        assertEquals(-5.0f, result!!.trackGainDb!!, 0.001f)
        assertNull(result.albumGainDb)
        assertNull(result.trackPeakLinear)
        assertNull(result.albumPeakLinear)
    }

    @Test
    fun `fromNativeFloats all fields present returns fully populated data class`() {
        val result = ReplayGainTagParser.fromNativeFloats(
            trackGain = -4.2f,
            albumGain = -3.8f,
            trackPeak = 0.987654f,
            albumPeak = 0.999f,
        )
        assertNotNull(result)
        assertEquals(-4.2f, result!!.trackGainDb!!, 0.001f)
        assertEquals(-3.8f, result.albumGainDb!!, 0.001f)
        assertEquals(0.987654f, result.trackPeakLinear!!, 0.000001f)
        assertEquals(0.999f, result.albumPeakLinear!!, 0.001f)
    }

    @Test
    fun `fromNativeFloats zero dB track gain is not treated as NaN`() {
        val result = ReplayGainTagParser.fromNativeFloats(
            trackGain = 0.0f,
            albumGain = Float.NaN,
            trackPeak = Float.NaN,
            albumPeak = Float.NaN,
        )
        assertNotNull(result)
        assertEquals(0.0f, result!!.trackGainDb!!, 0.0001f)
    }

    @Test
    fun `fromNativeFloats NaN track gain maps to null field`() {
        val result = ReplayGainTagParser.fromNativeFloats(
            trackGain = Float.NaN,
            albumGain = -3.0f,
            trackPeak = Float.NaN,
            albumPeak = Float.NaN,
        )
        assertNotNull(result)
        assertNull(result!!.trackGainDb)
        assertEquals(-3.0f, result.albumGainDb!!, 0.001f)
    }

    @Test
    fun `fromNativeFloats only peak present returns data class with peak non-null`() {
        val result = ReplayGainTagParser.fromNativeFloats(
            trackGain = Float.NaN,
            albumGain = Float.NaN,
            trackPeak = 0.95f,
            albumPeak = Float.NaN,
        )
        assertNotNull(result)
        assertNull(result!!.trackGainDb)
        assertNull(result.albumGainDb)
        assertEquals(0.95f, result.trackPeakLinear!!, 0.001f)
        assertNull(result.albumPeakLinear)
    }

    // -----------------------------------------------------------------------
    // parseGainDb — additional edge cases (audit P2)
    // -----------------------------------------------------------------------

    @Test
    fun `parseGainDb with whitespace-only string returns null`() {
        assertNull(ReplayGainTagParser.parseGainDb("   "))
    }

    @Test
    fun `parseGainDb with trailing whitespace after dB suffix returns correct value`() {
        val result = ReplayGainTagParser.parseGainDb("4.2 dB   ")
        assertNotNull(result)
        assertEquals(4.2f, result!!, 0.001f)
    }

    @Test
    fun `parseGainDb with U+2212 bare no dB suffix returns correct negative value`() {
        // Some taggers emit U+2212 without a dB suffix at all.
        val result = ReplayGainTagParser.parseGainDb("\u22124.20")
        assertNotNull(result)
        assertEquals(-4.2f, result!!, 0.001f)
    }

    // -----------------------------------------------------------------------
    // ReplayGainTags data class structural checks
    // -----------------------------------------------------------------------

    @Test
    fun `ReplayGainTags equals and copy work correctly`() {
        val a = ReplayGainTags(
            trackGainDb = -4.2f,
            albumGainDb = null,
            trackPeakLinear = 0.987f,
            albumPeakLinear = null,
        )
        val b = a.copy()
        assertEquals(a, b)
        assertTrue(a == b)
    }
}
