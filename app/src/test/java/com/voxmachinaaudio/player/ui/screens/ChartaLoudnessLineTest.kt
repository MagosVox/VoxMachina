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

import com.voxmachinaaudio.player.data.loudness.MeasuredSourceProvenance
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Rite of the Spoken Measure: the Charta's loudness line (`chartaLoudnessLine`).
 *
 * File-wide attestations (each test below restates its own).
 *
 * TA3 (limit, shared): exercises the pure string function only, not Compose rendering,
 *   truncation or layout of the row. The shared formatter is Locale.US-pinned; the suite
 *   still sets Locale.US around each test (one test overrides it) and restores it afterwards.
 */
class ChartaLoudnessLineTest {

    private var savedLocale: Locale = Locale.getDefault()

    @Before fun pinLocale() {
        savedLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After fun restoreLocale() {
        Locale.setDefault(savedLocale)
    }

    private fun prov(
        source: NormalizationSource,
        stored: Boolean,
        lufs: Double?,
    ) = MeasuredSourceProvenance(
        normalizationSource = source,
        hasStoredMeasurement = stored,
        isDsd = false,
        provenance = null,
        boostRefused = false,
        integratedLufs = lufs,
    )

    /**
     * TA1: LOUDNESS + stored measurement + integratedLufs=-14.23 -> line is the
     *   diagnostics figure with its hyphen shown as a true minus, a true-minus "Loudness: Measured at -14.2 LUFS" under US.
     * TA2: The listener sees the measured level of the track in the Charta, not a bare "Measured".
     *   Fails if the line reverts to "Loudness: Measured" or shows an applied gain.
     * TA3: Rite of the Spoken Measure; the stored integratedLufs is shown, never an applied/clamped
     *   gain (INV-LG-B3). Limit: string function, Locale.US pinned.
     */
    @Test fun measured_line_names_the_stored_figure() {
        val line = chartaLoudnessLine(prov(NormalizationSource.LOUDNESS, true, -14.23))
        assertEquals("Loudness: Measured at " + formatMeasuredLoudnessRow(-14.23).replace('-', '\u2212'), line)
        assertEquals("Loudness: Measured at \u221214.2 LUFS", line)
    }

    /**
     * TA1: For -14.23, 3.5 and -9.0 the line ends with formatMeasuredLoudnessRow(v) (same formatter
     *   as Advanced Diagnostics); -9.0 renders "-9.0 LUFS".
     * TA2: The Charta and Advanced Diagnostics never show two different figures for one track.
     *   Fails if the line formats the value independently and the two drift apart.
     * TA3: Rite of the Spoken Measure; one formatter, one figure. Limit: string function, Locale.US.
     */
    @Test fun figure_matches_advanced_diagnostics_row() {
        for (v in listOf(-14.23, 3.5, -9.0)) {
            val line = chartaLoudnessLine(prov(NormalizationSource.LOUDNESS, true, v))
            // The line carries a true minus (U+2212); the diagnostics row keeps an ASCII hyphen.
            // Compare the same figure by normalising the row's sign, so a changed digit still fails.
            val row = formatMeasuredLoudnessRow(v).replace('-', '\u2212')
            assertTrue(line, line.endsWith(row))
        }
        assertEquals(
            "Loudness: Measured at \u22129.0 LUFS",
            chartaLoudnessLine(prov(NormalizationSource.LOUDNESS, true, -9.0)),
        )
    }

    /**
     * TA1: LOUDNESS, no stored measurement, lufs null -> "Loudness: Not yet measured".
     * TA2: A track not yet scanned is described as such, with no invented level.
     *   Fails if a figure or "Measured" appears for an unmeasured track.
     * TA3: Rite of the Spoken Measure; absence is not fabrication (INV-LG-B1). Limit: string function.
     */
    @Test fun unmeasured_line_says_not_yet_measured() {
        assertEquals(
            "Loudness: Not yet measured",
            chartaLoudnessLine(prov(NormalizationSource.LOUDNESS, false, null)),
        )
    }

    /**
     * TA1: Measured tier (stored=true) but integratedLufs null -> "Loudness: Measured" only.
     * TA2: If the figure is unavailable the Charta states the tier and invents no number.
     *   Fails if a placeholder such as "Not measured" or "0.0 LUFS" is appended.
     * TA3: Rite of the Spoken Measure; INV-LG-B1 absence != fabrication. Limit: string function.
     */
    @Test fun measured_tier_without_figure_invents_none() {
        assertEquals(
            "Loudness: Measured",
            chartaLoudnessLine(prov(NormalizationSource.LOUDNESS, true, null)),
        )
    }

    /**
     * TA1: NormalizationSource.NONE with a stored value (-14.23) -> "Loudness: Off".
     * TA2: With normalization off the Charta never claims a measured level it is not acting on.
     *   Fails if the stored figure leaks into the line while Off.
     * TA3: Rite of the Spoken Measure; displayTier "Off" outranks stored data. Limit: string function.
     */
    /**
     * TA1: Default Locale set to GERMANY (comma decimal) -> line is a true-minus "Loudness: Measured at -14.2 LUFS"
     *   and formatMeasuredLoudnessRow(-14.23) is "-14.2 LUFS"; the @After restores the Locale.
     * TA2: On a phone set to a comma-decimal language both surfaces still read 14.2 with a point, never 14,2.
     *   Fails if the shared formatter falls back to the default Locale.
     * TA3: Rite of the Spoken Measure, the Regent's decimal-point ruling (2026-11-09). Limit: string function.
     */
    @Test fun figure_keeps_a_decimal_point_in_comma_locales() {
        Locale.setDefault(Locale.GERMANY)
        assertEquals("-14.2 LUFS", formatMeasuredLoudnessRow(-14.23))
        assertEquals(
            "Loudness: Measured at \u221214.2 LUFS",
            chartaLoudnessLine(prov(NormalizationSource.LOUDNESS, true, -14.23)),
        )
    }

    @Test fun off_line_ignores_stored_value() {
        assertEquals(
            "Loudness: Off",
            chartaLoudnessLine(prov(NormalizationSource.NONE, true, -14.23)),
        )
    }
}
