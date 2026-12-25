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

import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [buildLoudnessCoverageLine] — Rite of the Measured Sigil, Gate G1.
 * INV-MS-2 proof artifact (Logis/Scrutator G1 [P0]) + singular-noun cure
 * (Linguistica G1 [P2]). Plain string formatting, no Compose runtime.
 */
class LibraryCoverageLineFormatTest {

    private fun snap(total: Long, measured: Int, unreadable: Int = 0, unsupported: Int = 0) =
        LoudnessCoverageWitness.Snapshot(
            totalTracks = total,
            measuredTracks = measured,
            unreadableTracks = unreadable,
            unsupportedFormatTracks = unsupported,
        )

    @Test
    fun `partial coverage — thousands grouped, denominator is measurable not total`() {
        // 1150 total, 3 unreadable → measurable denominator 1147 (NOT 1150).
        assertEquals(
            "1,047 of 1,147 tracks measured · 3 unreadable",
            buildLoudnessCoverageLine(snap(total = 1150, measured = 1047, unreadable = 3)),
        )
    }

    @Test
    fun `full coverage — no disclosures`() {
        assertEquals(
            "1,150 of 1,150 tracks measured",
            buildLoudnessCoverageLine(snap(total = 1150, measured = 1150)),
        )
    }

    @Test
    fun `single measurable track — singular noun (Linguistica P2)`() {
        assertEquals(
            "1 of 1 track measured",
            buildLoudnessCoverageLine(snap(total = 1, measured = 1)),
        )
    }

    @Test
    fun `single track not yet measured — singular noun, agrees with denominator`() {
        assertEquals(
            "0 of 1 track measured",
            buildLoudnessCoverageLine(snap(total = 1, measured = 0)),
        )
    }

    @Test
    fun `plural at denominator of two`() {
        assertEquals(
            "1 of 2 tracks measured",
            buildLoudnessCoverageLine(snap(total = 2, measured = 1)),
        )
    }

    @Test
    fun `empty library renders zero of zero, plural (never crashes)`() {
        assertEquals(
            "0 of 0 tracks measured",
            buildLoudnessCoverageLine(snap(total = 0, measured = 0)),
        )
    }

    @Test
    fun `both unreadable and excluded disclosures appended in order`() {
        assertEquals(
            "50 of 90 tracks measured · 5 unreadable · 5 excluded",
            buildLoudnessCoverageLine(snap(total = 100, measured = 50, unreadable = 5, unsupported = 5)),
        )
    }

    private fun beats(total: Long, measured: Int, stale: Int, unreadable: Int = 0) =
        snap(total = total, measured = measured, unreadable = unreadable).copy(staleTempoTracks = stale)

    /**
     * TA1: 534 measured rows of which 120 await a beat figure: "414 of 534".
     * TA2: the screen says how far beat matching has come.
     * TA3: local contract: measured minus awaiting, of the measurable tracks.
     */
    @Test
    fun `beat line counts the measured tracks that have their beats`() {
        assertEquals("Beats measured in 414 of 534 tracks", buildBeatMatchingLine(beats(534, 534, 120)))
        assertEquals("Beats measured in 414 of 534 tracks", buildBeatMatchingLine(beats(537, 534, 120, unreadable = 3)))
    }

    @Test
    fun `beat line groups thousands`() {
        assertEquals("Beats measured in 12,345 of 1,234,567 tracks", buildBeatMatchingLine(beats(1_234_567, 12_400, 55)))
    }

    @Test
    fun `beat line uses the singular for one track`() {
        assertEquals("Beats measured in 0 of 1 track", buildBeatMatchingLine(beats(1, 1, 1)))
    }

    @Test
    fun `beat line is absent with nothing left to check`() {
        assertNull(buildBeatMatchingLine(beats(534, 534, 0)))
        assertNull(buildBeatMatchingLine(beats(534, 200, 0)))
    }

    @Test
    fun `beat line never goes below zero`() {
        assertEquals("Beats measured in 0 of 10 tracks", buildBeatMatchingLine(beats(10, 4, 9)))
    }
}
