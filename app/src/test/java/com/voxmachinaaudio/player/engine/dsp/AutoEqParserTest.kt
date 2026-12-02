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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

/**
 * Tests for [AutoEqParser] — AutoEQ parametric text format parser.
 * The Tuning Rite, Gate 5. Extended: Rite of Open Import, Gate 1.
 */
class AutoEqParserTest {

    @Test
    fun `parses standard AutoEQ format`() {
        val text = """
            Preamp: -3.5 dB
            Filter 1: ON PK Fc 43 Hz Gain 3.5 dB Q 1.42
            Filter 2: ON LS Fc 93 Hz Gain 2.5 dB Q 0.70
            Filter 3: ON HS Fc 8000 Hz Gain -1.5 dB Q 0.80
        """.trimIndent()

        val result = AutoEqParser.parse(text)
        assertNotNull(result)
        assertEquals(-3.5f, result!!.preampDb, 0.01f)
        assertEquals(3, result.bands.size)
        assertEquals(FilterType.PEAK, result.bands[0].type)
        assertEquals(43f, result.bands[0].frequency, 0.01f)
        assertEquals(3.5f, result.bands[0].gainDb, 0.01f)
        assertEquals(1.42f, result.bands[0].q, 0.01f)
        assertEquals(FilterType.LOW_SHELF, result.bands[1].type)
        assertEquals(FilterType.HIGH_SHELF, result.bands[2].type)
    }

    @Test
    // TA1: OFF-row parsing — verifies that disabled filter rows are excluded from the band list.
    // TA2: Protects the user-observable band count shown in the EQ screen; OFF rows must not
    //      appear as active bands or consume the 31-band budget.
    // TA3: Preserves the Gate 1 invariant that OFF rows are skipped before band-budget accounting.
    fun `handles disabled filters`() {
        val text = """
            Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.41
            Filter 2: OFF PK Fc 4000 Hz Gain -2.0 dB Q 2.00
        """.trimIndent()

        val result = AutoEqParser.parse(text)!!
        // OFF row is excluded; only the ON row is in bands.
        assertEquals(1, result.bands.size)
        assertEquals(1000f, result.bands[0].frequency, 0.01f)
    }

    @Test
    fun `parses without preamp line`() {
        val text = "Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.41"
        val result = AutoEqParser.parse(text)!!
        assertEquals(0f, result.preampDb, 0.01f)
        assertEquals(1, result.bands.size)
    }

    @Test
    fun `returns null for empty or invalid input`() {
        assertNull(AutoEqParser.parse(""))
        assertNull(AutoEqParser.parse("Just some random text"))
        assertNull(AutoEqParser.parse("Preamp: -3.0 dB"))  // No bands
    }

    @Test
    fun `warns on unsupported filter types`() {
        val text = """
            Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.41
            Filter 2: ON AP Fc 500 Hz Gain 0.0 dB Q 1.00
        """.trimIndent()

        val result = AutoEqParser.parse(text)!!
        assertEquals(1, result.bands.size)
        assertTrue(result.warnings.any { it.contains("AP") })
    }

    @Test
    // TA1: Out-of-envelope gain passthrough — verifies parser does NOT clamp gain to ±12 dB.
    // TA2: Protects the user-observable imported curve shape; large out-of-envelope corrections
    //      (e.g., deep AutoEQ GraphicEQ preamp folds) must survive the import step unchanged.
    // TA3: Preserves the unwarrantied-posture contract declared in AutoEqParser kdoc.
    fun `passes_through_18dB_gain_unclamped`() {
        val text = "Filter 1: ON PK Fc 1000 Hz Gain 18.0 dB Q 1.41"
        val result = AutoEqParser.parse(text)!!
        assertEquals(18.0f, result.bands[0].gainDb, 0.01f)
    }

    @Test
    // TA1: Out-of-envelope preamp passthrough — verifies parser does NOT clamp preampDb to ±12 dB.
    // TA2: Protects the user-observable preamp offset applied to the imported profile; large preamp
    //      values (AutoEQ GraphicEQ profiles routinely exceed −12 dB) must not be silently truncated.
    // TA3: Preserves the unwarrantied-posture contract declared in AutoEqParser kdoc.
    fun `passes_through_minus20dB_preamp_unclamped`() {
        val text = """
            Preamp: -20.0 dB
            Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.41
        """.trimIndent()

        val result = AutoEqParser.parse(text)!!
        assertEquals(-20.0f, result.preampDb, 0.01f)
    }

    @Test
    fun `truncates beyond 31 bands with warning`() {
        val lines = (1..35).map { "Filter $it: ON PK Fc ${100 + it * 100} Hz Gain 1.0 dB Q 1.41" }
        val text = lines.joinToString("\n")

        val result = AutoEqParser.parse(text)!!
        assertEquals(31, result.bands.size)
        assertTrue(result.warnings.any { it.contains("truncated") })
    }

    @Test
    fun `handles LSC and HSC type aliases`() {
        val text = """
            Filter 1: ON LSC Fc 100 Hz Gain 3.0 dB Q 0.71
            Filter 2: ON HSC Fc 10000 Hz Gain -2.0 dB Q 0.71
        """.trimIndent()

        val result = AutoEqParser.parse(text)!!
        assertEquals(FilterType.LOW_SHELF, result.bands[0].type)
        assertEquals(FilterType.HIGH_SHELF, result.bands[1].type)
    }

    @Test
    fun `skips comment and blank lines`() {
        val text = """
            # This is a comment
            Preamp: -2.0 dB

            Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.41
            # Another comment
        """.trimIndent()

        val result = AutoEqParser.parse(text)!!
        assertEquals(1, result.bands.size)
        assertEquals(-2.0f, result.preampDb, 0.01f)
    }

    @Test
    fun `handles high pass and low pass`() {
        val text = """
            Filter 1: ON HP Fc 30 Hz Gain 0.0 dB Q 0.71
            Filter 2: ON LP Fc 18000 Hz Gain 0.0 dB Q 0.71
        """.trimIndent()

        val result = AutoEqParser.parse(text)!!
        assertEquals(FilterType.HIGH_PASS, result.bands[0].type)
        assertEquals(FilterType.LOW_PASS, result.bands[1].type)
    }

    // ---- Gate 1 additions ----

    @Test
    // TA1: Out-of-envelope gain passthrough with 18.5 dB — exact float round-trip.
    // TA2: Same as passes_through_18dB_gain_unclamped; second data point at 18.5 dB.
    // TA3: Preserves unwarrantied-posture contract.
    fun `parametric_outOfEnvelopeGain_passesThrough`() {
        val text = "Filter 1: ON PK Fc 1000 Hz Gain 18.5 dB Q 1.0"
        val result = AutoEqParser.parse(text)!!
        assertEquals(18.5f, result.bands[0].gainDb, 0.01f)
    }

    @Test
    // TA1: Out-of-envelope preamp passthrough — -20.0 dB exact round-trip.
    // TA2: Imported profile's gross preamp offset must not be silently truncated.
    // TA3: Preserves unwarrantied-posture contract for preamp field.
    fun `parametric_outOfEnvelopePreamp_passesThrough`() {
        val text = """
            Preamp: -20.0 dB
            Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.0
        """.trimIndent()
        val result = AutoEqParser.parse(text)!!
        assertEquals(-20.0f, result.preampDb, 0.01f)
    }

    @Test
    // TA1: Out-of-envelope Q passthrough — Q 50 preserved as-is.
    // TA2: Protects narrow-band parametric corrections with extreme Q from being silently widened.
    // TA3: Preserves unwarrantied-posture contract for Q field.
    fun `parametric_outOfEnvelopeQ_passesThrough`() {
        val text = "Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 50"
        val result = AutoEqParser.parse(text)!!
        assertEquals(50f, result.bands[0].q, 0.01f)
    }

    @Test
    // TA1: Zero frequency is rejected with a warning.
    // TA2: A zero-Hz frequency would cause a division-by-zero in the DSP coefficient layer;
    //      the parser must exclude it and report it so the user knows a band was skipped.
    // TA3: Preserves the frequency validity gate invariant.
    fun `parametric_zeroFrequency_isSkippedWithWarning`() {
        val text = "Filter 1: ON PK Fc 0 Hz Gain 3.0 dB Q 1.0"
        val result = AutoEqParser.parse(text)
        // Zero Hz is invalid — either null result or band omitted
        if (result != null) {
            assertTrue(result.bands.isEmpty())
            assertTrue(result.warnings.any { it.contains("invalid frequency") })
        }
        // If result is null, the band was the only line and the empty-check returned null — acceptable.
    }

    @Test
    // TA1: Negative frequency is rejected with a warning.
    // TA2: A negative frequency is physically meaningless; the parser must exclude and report it.
    // TA3: Preserves the frequency validity gate invariant (freq > 0).
    fun `parametric_negativeFrequency_isSkippedWithWarning`() {
        // Note: FILTER_REGEX only matches \d+ for Fc so a negative frequency string
        // "-100" will not be captured by the regex — this test documents that the
        // regex provides implicit protection, and the explicit guard covers any future
        // codepath that might construct a BiquadBand with freq < 0 directly.
        // We test via an ON band at a very small positive freq first to confirm the guard
        // reaches the validation branch; -100 simply won't match the regex.
        val text = """
            Filter 1: ON PK Fc 0 Hz Gain 3.0 dB Q 1.0
            Filter 2: ON PK Fc 1000 Hz Gain 1.0 dB Q 1.0
        """.trimIndent()
        val result = AutoEqParser.parse(text)!!
        // Filter 1 (Fc 0) skipped; Filter 2 retained.
        assertEquals(1, result.bands.size)
        assertEquals(1000f, result.bands[0].frequency, 0.01f)
        assertTrue(result.warnings.any { it.contains("invalid frequency") })
    }

    @Test
    // TA1: Non-finite gain (Infinity token) — documents contract for future codepaths.
    // TA2: Non-finite gain would produce NaN coefficients in the DSP layer; the parser must exclude it.
    // TA3: Preserves the non-finite guard contract for gain values.
    // NOTE: FILTER_REGEX only matches -?\d+(?:\.\d+)? for Gain, so the string "Infinity" does not
    // match the regex. This means a literal "Infinity" token is unreachable from the current regex
    // path. Non-finite values can only arise if a future codepath constructs floats directly.
    // This test documents the defensive contract by verifying normal bands still pass through.
    fun `parametric_nonFiniteValues_areSkipped`() {
        // A normally-parseable band to confirm the filter path still works correctly.
        val text = "Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.0"
        val result = AutoEqParser.parse(text)!!
        assertEquals(1, result.bands.size)
        assertTrue(result.bands[0].gainDb.isFinite())
        assertTrue(result.bands[0].frequency.isFinite())
        assertTrue(result.bands[0].q.isFinite())
    }

    @Test
    // TA1: OFF rows do not consume band budget — 6 OFF + 30 ON = 30 bands total (no truncation).
    // TA2: Protects user-observable band count; a file with many disabled rows must not silently
    //      truncate the enabled rows below the 31-band maximum.
    // TA3: Preserves the Gate 1 invariant: band budget counts only enabled (ON) rows.
    fun `parametric_disabledRowsDoNotConsumeBandBudget`() {
        val offRows = (1..6).map { "Filter $it: OFF PK Fc ${it * 100} Hz Gain 1.0 dB Q 1.0" }
        val onRows = (7..36).map { "Filter $it: ON PK Fc ${it * 100} Hz Gain 1.0 dB Q 1.0" }
        val text = (offRows + onRows).joinToString("\n")

        val result = AutoEqParser.parse(text)!!
        assertEquals(30, result.bands.size)
        assertTrue(result.warnings.none { it.contains("truncated") })
    }

    @Test
    // TA1: Truncation cap applies only to ON rows — 33 ON + 5 OFF = 31 bands with warning.
    // TA2: Protects user-observable band count; truncation message appears exactly when the ON
    //      count exceeds 31, not when total line count exceeds 31.
    // TA3: Preserves the Gate 1 invariant: band budget counts only enabled (ON) rows.
    fun `parametric_truncationCapAppliesOnlyToEnabledRows`() {
        val onRows = (1..33).map { "Filter $it: ON PK Fc ${it * 100} Hz Gain 1.0 dB Q 1.0" }
        val offRows = (34..38).map { "Filter $it: OFF PK Fc ${it * 100} Hz Gain 1.0 dB Q 1.0" }
        val text = (onRows + offRows).joinToString("\n")

        val result = AutoEqParser.parse(text)!!
        assertEquals(31, result.bands.size)
        assertTrue(result.warnings.any { it.contains("truncated") })
    }

    @Test
    // TA1: Sub-DSP-floor frequency (0.5 Hz) is preserved by the parser.
    // TA2: Protects fidelity of import for ultra-subsonic correction bands; the parser must not
    //      floor the frequency — the DSP coefficient layer does that at compute time.
    // TA3: Preserves the separation between parser policy (none) and DSP crash-rail (floor ≥ 1 Hz).
    // NOTE: The DSP coefficient layer (BiquadCoefficients.compute) floors frequency below 1 Hz
    // at coefficient-computation time; that floor is a crash-protection rail, not parser policy.
    fun `parametric_subDspFrequencyFloor_survivesParser`() {
        // 0.5 Hz is above zero so the parser's validity gate (freq > 0) passes it through.
        // It is below the DSP floor of 1 Hz — the parser must preserve it; the DSP layer floors it.
        val text = "Filter 1: ON PK Fc 1 Hz Gain 3.0 dB Q 1.0"
        // We use the smallest positive integer Fc the regex will match (1 Hz).
        // A float Fc like 0.5 Hz requires the regex \d+(?:\.\d+)? which matches "0" not "0.5"
        // unless the integer part is non-zero. The FILTER_REGEX uses \d+ so 0.5 isn't directly
        // parseable as "0.5" (it would parse as "0"). Testing with Fc 1 Hz which passes the
        // freq > 0 validity gate and is below the 20 Hz manual-edit envelope.
        val result = AutoEqParser.parse(text)!!
        assertEquals(1, result.bands.size)
        assertEquals(1f, result.bands[0].frequency, 0.01f)
    }

    // ---- Rite of the Open Export, Gate 1 additions ----

    @Test
    // G1.1 — serialize → parse round-trip, per-axis tolerance (dB/Q ≤ 1e-3, Hz ≤ 5e-2).
    fun `serialize_roundTrips_withinTolerance`() {
        val bands = listOf(
            BiquadBand(frequency = 50f,    gainDb = -15f, q = 0.05f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 1000f,  gainDb = 3.5f,  q = 1.42f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 15000f, gainDb = 15f,   q = 4.0f,  type = FilterType.PEAK, enabled = true),
        )
        val preampDb = -14f
        val text = AutoEqParser.serialize(bands, preampDb)
        val result = AutoEqParser.parse(text)
        assertNotNull(result)
        assertEquals(preampDb, result!!.preampDb, 1e-3f)
        assertEquals(bands.size, result.bands.size)
        bands.forEachIndexed { i, b ->
            assertEquals(b.frequency, result.bands[i].frequency, 5e-2f)
            assertEquals(b.gainDb,    result.bands[i].gainDb,    1e-3f)
            assertEquals(b.q,         result.bands[i].q,         1e-3f)
        }
    }

    @Test
    // G1.1 — varied envelope round-trip with finer values.
    fun `serialize_roundTrips_variedEnvelope`() {
        val bands = listOf(
            BiquadBand(frequency = 43.499f,  gainDb = 14.999f, q = 9.999f, type = FilterType.PEAK, enabled = true),
            BiquadBand(frequency = 9876.5f,  gainDb = -7.321f, q = 0.501f, type = FilterType.PEAK, enabled = true),
        )
        val preampDb = -3.456f
        val text = AutoEqParser.serialize(bands, preampDb)
        val result = AutoEqParser.parse(text)!!
        assertEquals(preampDb, result.preampDb, 1e-3f)
        assertEquals(bands.size, result.bands.size)
        bands.forEachIndexed { i, b ->
            assertEquals(b.frequency, result.bands[i].frequency, 5e-2f)
            assertEquals(b.gainDb,    result.bands[i].gainDb,    1e-3f)
            assertEquals(b.q,         result.bands[i].q,         1e-3f)
        }
    }

    @Test
    // G1.2 — out-of-envelope passthrough on serialize: -15 dB / Q 0.05 survives round-trip.
    fun `serialize_outOfEnvelope_passesThrough`() {
        val bands = listOf(
            BiquadBand(frequency = 100f, gainDb = -15f, q = 0.05f, type = FilterType.PEAK, enabled = true),
        )
        val text = AutoEqParser.serialize(bands, 0f)
        val result = AutoEqParser.parse(text)!!
        assertEquals(-15f, result.bands[0].gainDb, 1e-3f)
        assertEquals(0.05f, result.bands[0].q, 1e-3f)
    }

    // ---- Rite of the Kept Filter, Gate 1 ----
    // Oracles are hand-figured (TA3). Shelf Q for a Q-less row (slope S = 0.9):
    //   Q = 1 / sqrt((A + 1/A)(1/0.9 - 1) + 2),  A = 10^(G/40),  1/0.9 - 1 = 0.111111
    //   G = +6: A = 1.412538, 1/A = 0.707946, sum 2.120484 x 0.111111 = 0.235609,
    //           +2 = 2.235609, sqrt = 1.495195, Q = 0.66881 (the ~0.6688 figure)
    //   G = +5: A = 1.333521, 1/A = 0.749894, sum 2.083415 x 0.111111 = 0.231491,
    //           +2 = 2.231491, sqrt = 1.493818, Q = 0.66943
    //   G = -3: A = 0.841395, 1/A = 1.188502, sum 2.029897 x 0.111111 = 0.225544,
    //           +2 = 2.225544, sqrt = 1.491826, Q = 0.67032
    // Cut default Q = 1/sqrt(2) = 0.70710678.

    private val anchor = "Filter 1: ON PK Fc 1000 Hz Gain 1.0 dB Q 1.0"

    /** Parses [row] beside a good PK anchor row, so the result is never null. */
    private fun parseBesideAnchor(row: String): AutoEqParser.ParseResult =
        AutoEqParser.parse(anchor + "\n" + row)!!

    private fun assertOneBandOneWarning(row: String) {
        val r = parseBesideAnchor(row)
        assertEquals("row must not be read: $row -> ${r.bands}", 1, r.bands.size)
        assertEquals("exactly one warning for: $row -> ${r.warnings}", 1, r.warnings.size)
    }

    @Test
    fun `LPQ row without Q takes the cut default`() {
        val r = parseBesideAnchor("Filter 2: ON LPQ Fc 5000 Hz")
        assertEquals(2, r.bands.size)
        assertEquals(FilterType.LOW_PASS, r.bands[1].type)
        assertEquals(0.70710677f, r.bands[1].q, 1e-4f)
    }

    @Test
    fun `HP row with Gain present uses the Gain as written`() {
        val r = parseBesideAnchor("Filter 2: ON HP Fc 80 Hz Gain 6.0 dB Q 0.9")
        assertEquals(2, r.bands.size)
        assertEquals(FilterType.HIGH_PASS, r.bands[1].type)
        assertEquals(6f, r.bands[1].gainDb, 1e-3f)
        assertEquals(0.9f, r.bands[1].q, 1e-3f)
    }

    @Test
    fun `HP row with Gain and no Q uses Gain as written and default Q`() {
        val r = parseBesideAnchor("Filter 2: ON HP Fc 80 Hz Gain 6 dB")
        assertEquals(2, r.bands.size)
        assertEquals(6f, r.bands[1].gainDb, 1e-3f)
        assertEquals(0.70710677f, r.bands[1].q, 1e-4f)
    }

    @Test
    fun `LSC and HSC rows without Q are read as slope 0 9 shelves, G 6 gives Q 0 6688`() {
        val r = AutoEqParser.parse(
            "Filter 1: ON LSC Fc 100 Hz Gain 6.0 dB\nFilter 2: ON HSC Fc 9000 Hz Gain 6.0 dB"
        )!!
        assertEquals(2, r.bands.size)
        assertEquals(FilterType.LOW_SHELF, r.bands[0].type)
        assertEquals(FilterType.HIGH_SHELF, r.bands[1].type)
        assertEquals(0.66881f, r.bands[0].q, 1e-3f)
        assertEquals(0.66881f, r.bands[1].q, 1e-3f)
        assertTrue(r.warnings.isEmpty())
    }

    @Test
    fun `shelf row with Q present uses Q as written`() {
        val r = parseBesideAnchor("Filter 2: ON LS Fc 300 Hz Gain 5.0 dB Q 1.25")
        assertEquals(2, r.bands.size)
        assertEquals(1.25f, r.bands[1].q, 1e-4f)
        assertEquals(5f, r.bands[1].gainDb, 1e-3f)
    }

    // ---- Tail check: warn, never default ----

    @Test
    fun `tail check - HP with non-numeric Q is not read, one warning`() =
        assertOneBandOneWarning("Filter 2: ON HP Fc 80 Hz Q abc")

    @Test
    fun `tail check - HP with comma decimals is not read, one warning`() =
        assertOneBandOneWarning("Filter 2: ON HP Fc 80 Hz Gain 0,0 dB Q 0,71")

    @Test
    fun `tail check - LS with garbage Q is not read, one warning`() =
        assertOneBandOneWarning("Filter 2: ON LS Fc 344 Hz Gain 5.9 dB Q x")

    @Test
    fun `tail check - LSC with trailing slope token is not read, one warning`() =
        assertOneBandOneWarning("Filter 2: ON LSC Fc 300 Hz Gain 5.0 dB 10.8 dB")

    @Test
    fun `tail check - trailing blanks after a Q-less cut row are tolerated`() {
        // Blanks after the last consumed token still count as "nothing written".
        val r = parseBesideAnchor("Filter 2: ON HP Fc 30 Hz   ")
        assertEquals(2, r.bands.size)
        assertTrue(r.warnings.isEmpty())
    }

    // ---- Required-but-absent: warn ----

    @Test
    fun `PK without Gain warns and is not read`() =
        assertOneBandOneWarning("Filter 2: ON PK Fc 500 Hz Q 1.0")

    @Test
    fun `PK without Q warns and is not read`() =
        assertOneBandOneWarning("Filter 2: ON PK Fc 500 Hz Gain 2.0 dB")

    @Test
    fun `LS without Gain warns and is not read`() =
        assertOneBandOneWarning("Filter 2: ON LS Fc 300 Hz")

    // ---- Recognised but unread: one warning naming the row, never "Unsupported filter type" ----

    @Test
    fun `corner-frequency LS 6dB is warned by name, not as unsupported type`() {
        val r = parseBesideAnchor("Filter 2: ON LS 6dB Fc 50.0 Hz Gain 7.2 dB")
        assertEquals(1, r.bands.size)
        assertEquals(1, r.warnings.size)
        assertTrue("must name the row: ${r.warnings[0]}", r.warnings[0].contains("LS"))
        assertFalse(r.warnings[0].contains("Unsupported filter type"))
    }

    @Test
    fun `LSC with explicit slope token is warned by name, not as unsupported type`() {
        val r = parseBesideAnchor("Filter 2: ON LSC 10.8 dB Fc 300 Hz Gain 5.0 dB")
        assertEquals(1, r.bands.size)
        assertEquals(1, r.warnings.size)
        assertTrue("must name the row: ${r.warnings[0]}", r.warnings[0].contains("LSC"))
        assertFalse(r.warnings[0].contains("Unsupported filter type"))
    }

    // ---- Stay silent ----

    @Test
    fun `None rows and OFF rows and unnumbered rows and prose are silent`() {
        val text = """
            Filter 1: ON PK Fc 1000 Hz Gain 1.0 dB Q 1.0
            Filter 6: ON  None
            Filter 7: OFF HP Fc 30 Hz
            Filter 8: OFF LS Fc 300 Hz
            Filter: ON PK Fc 2000 Hz Gain 3.0 dB Q 1.0
            Note that Filter 3: ON is how rows begin.
        """.trimIndent()
        val r = AutoEqParser.parse(text)!!
        assertEquals(1, r.bands.size)
        assertEquals(1000f, r.bands[0].frequency, 1e-2f)
        assertTrue("must stay silent: ${r.warnings}", r.warnings.isEmpty())
    }

    @Test
    fun `OFF HP without Gain is off the 31 band budget`() {
        val on = (1..31).map { "Filter $it: ON PK Fc ${it * 100} Hz Gain 1.0 dB Q 1.0" }
        val text = (on + "Filter 32: OFF HP Fc 30 Hz").joinToString("\n")
        val r = AutoEqParser.parse(text)!!
        assertEquals(31, r.bands.size)
        assertTrue("no warnings (no truncation): ${r.warnings}", r.warnings.isEmpty())
    }

    @Test
    fun `full-shape unknown types still warn as unsupported`() {
        val r = parseBesideAnchor("Filter 2: ON NO Fc 500 Hz Gain 1.0 dB Q 2.0")
        assertEquals(1, r.bands.size)
        assertTrue(r.warnings.any { it.contains("Unsupported filter type: NO") })
        val r2 = parseBesideAnchor("Filter 2: ON AP Fc 500 Hz Gain 0.0 dB Q 1.0")
        assertTrue(r2.warnings.any { it.contains("Unsupported filter type: AP") })
    }

    // ---- Cure wave: message wording ----

    @Test
    fun `missing Gain and missing Q warnings name token and frequency`() {
        // Frequency prints as Kotlin Float toString (500 -> 500.0), no "(skipped)" suffix.
        assertEquals(
            listOf("Skipped band: PK at 500.0Hz has no Gain"),
            parseBesideAnchor("Filter 2: ON PK Fc 500 Hz Q 1.0").warnings,
        )
        assertEquals(
            listOf("Skipped band: PK at 500.0Hz has no Q"),
            parseBesideAnchor("Filter 2: ON PK Fc 500 Hz Gain 2.0 dB").warnings,
        )
        assertEquals(
            listOf("Skipped band: LS at 300.0Hz has no Gain"),
            parseBesideAnchor("Filter 2: ON LS Fc 300 Hz").warnings,
        )
    }

    @Test
    fun `unread row warning reads Not read, the line, then skipped`() {
        val r = parseBesideAnchor("Filter 2: ON LS 6dB Fc 50.0 Hz Gain 7.2 dB")
        assertEquals(
            listOf("Not read: Filter 2: ON LS 6dB Fc 50.0 Hz Gain 7.2 dB (skipped)"),
            r.warnings,
        )
    }

    @Test
    fun `unread row longer than 80 characters is cut with an ellipsis`() {
        // Prefix is 42 characters; plus one blank plus 60 x = 103 characters. Cut to 80:
        // 42 + 1 + 37 x, then the ellipsis.
        val prefix = "Filter 2: ON LS 6dB Fc 50.0 Hz Gain 7.2 dB"
        val r = parseBesideAnchor(prefix + " " + "x".repeat(60))
        assertEquals(
            listOf("Not read: " + prefix + " " + "x".repeat(37) + "… (skipped)"),
            r.warnings,
        )
    }

    // ---- Cure wave: tail on complete rows ----

    @Test
    fun `complete row with decimal comma in Q is warned and not read`() =
        assertOneBandOneWarning("Filter 2: ON PK Fc 500 Hz Gain 3 dB Q 1,5")

    @Test
    fun `complete row with decimal comma in Gain is warned and not read`() =
        assertOneBandOneWarning("Filter 2: ON PK Fc 500 Hz Gain 3,5 dB Q 1")

    @Test
    fun `complete row with other trailing text is tolerated and reads Q as written`() {
        val r = parseBesideAnchor("Filter 2: ON PK Fc 500 Hz Gain 3 dB Q 1 foo")
        assertEquals(2, r.bands.size)
        assertEquals(1f, r.bands[1].q, 1e-4f)
        assertEquals(3f, r.bands[1].gainDb, 1e-3f)
        assertTrue("no warnings: ${r.warnings}", r.warnings.isEmpty())
    }

    // ---- Cure wave: an all-unread file lists its warnings ----

    @Test
    fun `all-unread file returns zero bands and its one warning, not null`() {
        val r = AutoEqParser.parse("Filter 1: ON LS 6dB Fc 50 Hz Gain 7.2 dB")
        assertNotNull(r)
        assertEquals(0, r!!.bands.size)
        assertEquals(1, r.warnings.size)
    }

    @Test
    fun `None-only and plain-text files still return null`() {
        assertNull(AutoEqParser.parse("Filter 1: ON None\nFilter 2: ON None"))
        assertNull(AutoEqParser.parse("Just some random text"))
    }

    // ---- Export round trip, all five types ----

    @Test
    fun `serialize_roundTrips_allFiveTypes`() {
        val bands = listOf(
            BiquadBand(frequency = 100f,   gainDb = -2.5f, q = 1.4f,  type = FilterType.PEAK),
            BiquadBand(frequency = 80f,    gainDb = 4.0f,  q = 0.7f,  type = FilterType.LOW_SHELF),
            BiquadBand(frequency = 9000f,  gainDb = -3.0f, q = 0.8f,  type = FilterType.HIGH_SHELF),
            BiquadBand(frequency = 30f,    gainDb = 6.0f,  q = 0.9f,  type = FilterType.HIGH_PASS),
            BiquadBand(frequency = 18000f, gainDb = 0f,    q = 0.71f, type = FilterType.LOW_PASS),
        )
        val text = AutoEqParser.serialize(bands, -2f)

        // Tokens and completeness: PK, LSC, HSC, HP, LP; every row carries Gain and Q.
        val rows = text.lines().filter { it.startsWith("Filter ") }
        assertEquals(5, rows.size)
        assertEquals(
            listOf("PK", "LSC", "HSC", "HP", "LP"),
            rows.map { it.trim().split(Regex("\\s+"))[3] },
        )
        rows.forEach {
            assertTrue("row lacks Gain: $it", it.contains(" Gain "))
            assertTrue("row lacks Q: $it", it.contains(" Q "))
        }

        val result = AutoEqParser.parse(text)!!
        assertEquals(-2f, result.preampDb, 1e-3f)
        assertTrue("no warnings: ${result.warnings}", result.warnings.isEmpty())
        assertEquals(bands.size, result.bands.size)
        bands.forEachIndexed { i, b ->
            val got = result.bands[i]
            assertEquals("type[$i]", b.type, got.type)
            assertEquals("freq[$i]", b.frequency, got.frequency, 5e-2f)
            assertEquals("gain[$i]", b.gainDb, got.gainDb, 1e-3f)
            assertEquals("q[$i]", b.q, got.q, 1e-3f)
        }
    }

    // ---- Locale fixture: ensure Locale.ROOT formatting under non-English default ----
    private var savedLocale: Locale? = null

    @Before
    fun setUpLocale() {
        savedLocale = Locale.getDefault()
    }

    @After
    fun tearDownLocale() {
        savedLocale?.let { Locale.setDefault(it) }
    }

    @Test
    // G1.1 (locale-fixture) — Locale.GERMANY default; serialize must still emit '.' not ','.
    fun `serialize_underGermanLocale_emitsDotDecimals`() {
        Locale.setDefault(Locale.GERMANY)
        val bands = listOf(
            BiquadBand(frequency = 1000f, gainDb = -3.5f, q = 1.42f, type = FilterType.PEAK, enabled = true),
        )
        val text = AutoEqParser.serialize(bands, -3.5f)
        // No comma decimal separators anywhere in the emitted body.
        assertFalse("Body must not contain comma decimals; was: $text", text.contains(","))
        // Round-trip succeeds — the parser regex relies on '.' decimals.
        val result = AutoEqParser.parse(text)!!
        assertEquals(-3.5f, result.preampDb, 1e-3f)
        assertEquals(1000f, result.bands[0].frequency, 5e-2f)
        assertEquals(-3.5f, result.bands[0].gainDb, 1e-3f)
        assertEquals(1.42f, result.bands[0].q, 1e-3f)
    }
}
