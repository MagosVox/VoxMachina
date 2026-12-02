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

import com.voxmachinaaudio.player.ui.screens.eq.EqFileFormat
import com.voxmachinaaudio.player.ui.screens.eq.detectEqFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * REW (Room EQ Wizard) compatibility tests for [AutoEqParser].
 *
 * Documents Vox's accidental REW compatibility — the existing AutoEQ parser
 * accepts REW "Save filter settings as text" exports without modification,
 * and reads its high-pass and low-pass rows (Rite of the Kept Filter).
 *
 * **Supported (no work required):**
 * - REW header lines (`Filter Settings file`, `Room EQ V5.20…`, `Dated:`,
 *   `Notes:`, `Equaliser: Generic`) — skipped as no-match noise.
 * - REW filter rows with double-space `Filter  N:` separator — the parser's
 *   `\s+` whitespace tolerance accepts the extra whitespace.
 * - REW PK, LS, HS, LSC, HSC filter types — all map via existing TYPE_MAP.
 * - REW `Preamp:` lines (when "Apply preamp" is enabled in REW) — recovered.
 * - REW `None` placeholder rows — silently skipped by name (no band, no warning).
 * - REW `OFF` rows — not consumed by the 31-band budget.
 *
 * **High-pass / low-pass (Rite of the Kept Filter):**
 * - `HP`/`LP` rows omit the `Gain X dB` token (and often `Q`); they are read
 *   with gain 0 and Q 1/sqrt(2). The witness is the Equalizer APO Configuration
 *   reference, which states its Q-form `Filter` line is the text format REW uses
 *   for equaliser type "Generic". It is a reference of that format, not a raw
 *   REW export (none was found); the fixture below is named for it.
 *
 * Probe-evidenced by Regent 2026-05-19; promoted to regression artifact.
 */
class RewCompatibilityTest {
    // REW-style export: header lines, five PK filter rows and three None placeholder
    // rows; no preamp line. (HP/LP rows are covered by the APO-reference fixture below.)
    private val rewBasicExport = """
        Filter Settings file

        Room EQ V5.20.13
        Dated: 21/04/2024 15:30:00

        Notes:

        Equaliser: Generic
        Filter  1: ON  PK       Fc    35.0 Hz  Gain   6.00 dB  Q  4.000
        Filter  2: ON  PK       Fc    50.0 Hz  Gain  -3.50 dB  Q  5.000
        Filter  3: ON  PK       Fc   125.0 Hz  Gain  -2.50 dB  Q  2.000
        Filter  4: ON  PK       Fc  1200.0 Hz  Gain   1.50 dB  Q  3.000
        Filter  5: ON  PK       Fc  8000.0 Hz  Gain  -4.00 dB  Q  6.000
        Filter  6: ON  None
        Filter  7: ON  None
        Filter  8: ON  None
    """.trimIndent()

    // REW export WITH a preamp line — when "Apply preamp" is enabled in REW.
    private val rewWithPreamp = """
        Filter Settings file

        Room EQ V5.20.13
        Dated: 21/04/2024 16:00:00

        Notes:

        Equaliser: Generic
        Preamp:  -6.50 dB
        Filter  1: ON  PK       Fc   100.0 Hz  Gain   3.00 dB  Q  1.000
        Filter  2: ON  PK       Fc  1000.0 Hz  Gain  -2.00 dB  Q  2.000
    """.trimIndent()

    // REW export with LP / HP / LS / HS — non-PK filter types.
    private val rewWithShelvesAndCuts = """
        Filter Settings file

        Equaliser: Generic
        Filter  1: ON  LS       Fc    50.0 Hz  Gain   3.00 dB  Q  0.707
        Filter  2: ON  HS       Fc 10000.0 Hz  Gain  -2.00 dB  Q  0.707
        Filter  3: ON  HP       Fc    20.0 Hz  Q  0.707
        Filter  4: ON  LP       Fc 20000.0 Hz  Q  0.707
        Filter  5: ON  PK       Fc  1000.0 Hz  Gain   1.50 dB  Q  3.000
    """.trimIndent()

    // OFF filter rows must not consume the band budget.
    private val rewWithOffRows = """
        Filter Settings file

        Equaliser: Generic
        Filter  1: ON   PK       Fc   100.0 Hz  Gain   3.00 dB  Q  1.000
        Filter  2: OFF  PK       Fc   200.0 Hz  Gain  -3.00 dB  Q  2.000
        Filter  3: ON   PK       Fc   500.0 Hz  Gain   2.00 dB  Q  1.500
    """.trimIndent()

    @Test
    fun `REW basic export — detector recognises as PARAMETRIC`() {
        assertEquals(EqFileFormat.PARAMETRIC, detectEqFormat(null, rewBasicExport))
    }

    @Test
    fun `REW basic export — five PK bands recovered, None rows silently skipped`() {
        val result = AutoEqParser.parse(rewBasicExport)
        assertNotNull(result)
        result!!
        assertEquals(5, result.bands.size)
        assertEquals(0f, result.preampDb, 1e-3f)
        // Spot-check values.
        assertEquals(35.0f, result.bands[0].frequency, 0.1f)
        assertEquals(6.0f,  result.bands[0].gainDb,    0.01f)
        assertEquals(4.0f,  result.bands[0].q,         0.01f)
        assertEquals(8000.0f, result.bands[4].frequency, 0.1f)
        assertEquals(-4.0f,   result.bands[4].gainDb,    0.01f)
        // 'None' rows carry no filter: the parser names them as placeholders and stays
        // silent (Rite of the Kept Filter, F2), so no warning is produced for them.
        assertTrue("None rows must not warn: ${result.warnings}", result.warnings.isEmpty())
    }

    @Test
    fun `REW export with Preamp line — preamp recovered`() {
        val result = AutoEqParser.parse(rewWithPreamp)
        assertNotNull(result)
        result!!
        assertEquals(-6.5f, result.preampDb, 1e-3f)
        assertEquals(2, result.bands.size)
    }

    @Test
    fun `REW shelves and cuts — LS HS HP LP PK all recovered, five bands`() {
        val result = AutoEqParser.parse(rewWithShelvesAndCuts)
        assertNotNull(result)
        result!!
        // LS (1), HS (2), HP (3), LP (4), PK (5): all five rows are read. HP/LP rows
        // carry no Gain token (as in Equalizer APO's reference); gain is 0.
        assertEquals(5, result.bands.size)
        assertTrue("no warnings expected: ${result.warnings}", result.warnings.isEmpty())
        // Verify types survived, in file order.
        assertEquals(FilterType.LOW_SHELF,  result.bands[0].type)
        assertEquals(FilterType.HIGH_SHELF, result.bands[1].type)
        assertEquals(FilterType.HIGH_PASS,  result.bands[2].type)
        assertEquals(20.0f, result.bands[2].frequency, 1e-3f)
        assertEquals(0f,    result.bands[2].gainDb,    1e-6f)
        assertEquals(0.707f, result.bands[2].q,        1e-3f)
        assertEquals(FilterType.LOW_PASS,   result.bands[3].type)
        assertEquals(20000.0f, result.bands[3].frequency, 1e-1f)
        assertEquals(0f,    result.bands[3].gainDb,    1e-6f)
        assertEquals(0.707f, result.bands[3].q,        1e-3f)
        assertEquals(FilterType.PEAK,       result.bands[4].type)
        println("REW shelves+cuts — bands: ${result.bands.map { "${it.type}@${it.frequency}Hz" }}")
        println("REW shelves+cuts — warnings: ${result.warnings}")
    }

    @Test
    fun `REW OFF rows do not consume band budget`() {
        val result = AutoEqParser.parse(rewWithOffRows)
        assertNotNull(result)
        result!!
        assertEquals(2, result.bands.size)
        assertEquals(100.0f, result.bands[0].frequency, 0.1f)
        assertEquals(500.0f, result.bands[1].frequency, 0.1f)
    }

    @Test
    fun `REW None-only file produces no bands and parse returns null`() {
        val noneOnly = """
            Filter Settings file
            Equaliser: Generic
            Filter  1: ON  None
            Filter  2: ON  None
        """.trimIndent()
        // None rows carry no filter → bands empty → parse returns null.
        assertNull(AutoEqParser.parse(noneOnly))
    }

    @Test
    fun `REW comment-style line tolerance — quasi-Notes section`() {
        // REW does not actually use '#' comments, but if a user adds them,
        // the parser must skip them per the existing comment convention.
        val withComment = """
            # Manually annotated REW export
            Filter Settings file
            Equaliser: Generic
            # Bass shelf
            Filter  1: ON  PK       Fc   100.0 Hz  Gain   3.00 dB  Q  1.000
        """.trimIndent()
        val result = AutoEqParser.parse(withComment)
        assertNotNull(result)
        assertEquals(1, result!!.bands.size)
    }

    @Test
    fun `REW double-space separator after Filter number — regex tolerates`() {
        // REW emits "Filter  1:" with two spaces; AutoEQ emits "Filter 1:" with one.
        // FILTER_REGEX uses \s+ which accepts both.
        val doubleSpace = "Filter  1: ON PK Fc 100 Hz Gain 3.0 dB Q 1.0"
        val singleSpace = "Filter 1: ON PK Fc 100 Hz Gain 3.0 dB Q 1.0"
        assertTrue(AutoEqParser.parse(doubleSpace) != null)
        assertTrue(AutoEqParser.parse(singleSpace) != null)
    }

    // Lines copied from the Equalizer APO Configuration reference's "Filter" section
    // (APO's reference of REW's "Generic" text format), each prefixed `Filter N:`.
    // NOT a raw REW export.
    private val apoReferenceOfRewGeneric = """
        Filter 1: ON  PK       Fc    50.0 Hz  Gain -10.0 dB  Q  2.50
        Filter 2: ON  LP       Fc   8000 Hz
        Filter 3: ON  HP       Fc    30.0 Hz
        Filter 4: ON  HPQ      Fc    20.0 Hz  Q  0.500
        Filter 5: ON  LS       Fc     300 Hz  Gain   5.0 dB
        Filter 6: ON  HS       Fc   1000 Hz  Gain  -3.0 dB
    """.trimIndent()

    @Test
    fun `APO reference of REW Generic format — all six rows read with hand-figured values`() {
        val result = AutoEqParser.parse(apoReferenceOfRewGeneric)!!
        assertTrue("no warnings expected: ${result.warnings}", result.warnings.isEmpty())
        assertEquals(6, result.bands.size)
        val b = result.bands

        // 1: PK as written.
        assertEquals(FilterType.PEAK, b[0].type)
        assertEquals(50.0f, b[0].frequency, 1e-3f)
        assertEquals(-10.0f, b[0].gainDb, 1e-3f)
        assertEquals(2.5f, b[0].q, 1e-3f)

        // 2: LP, no Gain, no Q -> gain 0, Q = 1/sqrt(2) = 0.70710678.
        assertEquals(FilterType.LOW_PASS, b[1].type)
        assertEquals(8000f, b[1].frequency, 1e-2f)
        assertEquals(0f, b[1].gainDb, 1e-6f)
        assertEquals(0.70710678f, b[1].q, 1e-4f)

        // 3: HP, no Gain, no Q.
        assertEquals(FilterType.HIGH_PASS, b[2].type)
        assertEquals(30.0f, b[2].frequency, 1e-3f)
        assertEquals(0f, b[2].gainDb, 1e-6f)
        assertEquals(0.70710678f, b[2].q, 1e-4f)

        // 4: HPQ with Q 0.500 as written.
        assertEquals(FilterType.HIGH_PASS, b[3].type)
        assertEquals(20.0f, b[3].frequency, 1e-3f)
        assertEquals(0f, b[3].gainDb, 1e-6f)
        assertEquals(0.5f, b[3].q, 1e-4f)

        // 5: LS Gain 5.0, no Q -> slope 0.9 -> Q hand-figured:
        //   A = 10^(5/40) = 1.333521; 1/A = 0.749894; A+1/A = 2.083415
        //   x (1/0.9 - 1 = 0.111111) = 0.231491; + 2 = 2.231491; sqrt = 1.493818
        //   Q = 1/1.493818 = 0.66943
        assertEquals(FilterType.LOW_SHELF, b[4].type)
        assertEquals(300f, b[4].frequency, 1e-2f)
        assertEquals(5.0f, b[4].gainDb, 1e-3f)
        assertEquals(0.66943f, b[4].q, 1e-3f)

        // 6: HS Gain -3.0, no Q:
        //   A = 10^(-3/40) = 0.841395; 1/A = 1.188502; A+1/A = 2.029897
        //   x 0.111111 = 0.225544; + 2 = 2.225544; sqrt = 1.491826
        //   Q = 1/1.491826 = 0.67032
        assertEquals(FilterType.HIGH_SHELF, b[5].type)
        assertEquals(1000f, b[5].frequency, 1e-2f)
        assertEquals(-3.0f, b[5].gainDb, 1e-3f)
        assertEquals(0.67032f, b[5].q, 1e-3f)
    }
}
