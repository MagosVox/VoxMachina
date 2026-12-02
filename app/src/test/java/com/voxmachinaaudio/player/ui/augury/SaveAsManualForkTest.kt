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

package com.voxmachinaaudio.player.ui.augury

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [SaveAsManualFork.buildForkedTitle] (§10.2, §13 call 21, §12 Gate 5).
 *
 * [SaveAsManualFork.fork] requires a real [PlaylistRepository] (DataStore-backed) and is
 * an integration concern. These tests cover the pure title construction logic.
 *
 * Axes:
 *  - Date-stamp suffix is appended with the separator " · " (§13 call 21).
 *  - Fixed-title cards produce correct fork names.
 *  - Interpolated-title cards (composer, genre) with full title produce correct fork names.
 *  - dayKey format is preserved verbatim (ISO-8601 YYYY-MM-DD).
 *  - The separator "·" is the middle dot (U+00B7), not a hyphen or asterisk.
 */
class SaveAsManualForkTest {

    // ---- Date-stamp suffix format (§13 call 21) ----

    @Test
    fun `buildForkedTitle appends date-stamp with middle-dot separator`() {
        val result = SaveAsManualFork.buildForkedTitle("The Fated", "2026-05-31")
        assertEquals("The Fated · 2026-05-31", result)
    }

    @Test
    fun `buildForkedTitle contains ISO-8601 dayKey verbatim`() {
        val dayKey = "2026-05-31"
        val result = SaveAsManualFork.buildForkedTitle("The Fated", dayKey)
        assertTrue("Fork title must contain dayKey verbatim", result.contains(dayKey))
    }

    @Test
    fun `buildForkedTitle uses middle dot separator not hyphen`() {
        val result = SaveAsManualFork.buildForkedTitle("Test Title", "2026-05-31")
        // Middle dot U+00B7, not hyphen
        assertTrue("Separator must be middle dot (·)", result.contains("·"))
    }

    // ---- Fixed-title cards ----

    @Test
    fun `the_fated fork title has correct format`() {
        assertEquals(
            "The Fated · 2026-05-31",
            SaveAsManualFork.buildForkedTitle("The Fated", "2026-05-31"),
        )
    }

    @Test
    fun `lapsed_beloveds fork title has correct format`() {
        assertEquals(
            "Lapsed Beloveds · 2026-05-31",
            SaveAsManualFork.buildForkedTitle("Lapsed Beloveds", "2026-05-31"),
        )
    }

    @Test
    fun `from_same_shelf fork title has correct format`() {
        assertEquals(
            "From the Same Shelf · 2026-05-31",
            SaveAsManualFork.buildForkedTitle("From the Same Shelf", "2026-05-31"),
        )
    }

    // ---- Interpolated-title cards (§10.2 — templated title interpolated first, then date-stamp) ----

    @Test
    fun `by_the_same_hand with composer fork title has correct format`() {
        // The card title carries the composer name at render time
        assertEquals(
            "By the Same Hand: Ralph Vaughan Williams · 2026-05-31",
            SaveAsManualFork.buildForkedTitle(
                "By the Same Hand: Ralph Vaughan Williams",
                "2026-05-31",
            ),
        )
    }

    @Test
    fun `the_genre_codex with genre fork title has correct format`() {
        assertEquals(
            "The Krautrock Codex · 2026-05-31",
            SaveAsManualFork.buildForkedTitle("The Krautrock Codex", "2026-05-31"),
        )
    }

    @Test
    fun `chunk_vibe with vibe title fork has correct format`() {
        assertEquals(
            "Late Night Lo-Fi · 2026-05-31",
            SaveAsManualFork.buildForkedTitle("Late Night Lo-Fi", "2026-05-31"),
        )
    }

    // ---- Same-day uniqueness property ----

    @Test
    fun `same card same day produces same fork title`() {
        val title1 = SaveAsManualFork.buildForkedTitle("The Fated", "2026-05-31")
        val title2 = SaveAsManualFork.buildForkedTitle("The Fated", "2026-05-31")
        assertEquals("Same-day fork title must be identical (collision => no-op)", title1, title2)
    }

    @Test
    fun `same card different days produces different fork titles`() {
        val title1 = SaveAsManualFork.buildForkedTitle("The Fated", "2026-05-31")
        val title2 = SaveAsManualFork.buildForkedTitle("The Fated", "2026-06-01")
        assertTrue("Different-day forks must have different names", title1 != title2)
    }

    @Test
    fun `different cards same day produce different fork titles`() {
        val title1 = SaveAsManualFork.buildForkedTitle("The Fated", "2026-05-31")
        val title2 = SaveAsManualFork.buildForkedTitle("Lapsed Beloveds", "2026-05-31")
        assertTrue("Different cards must have different fork names", title1 != title2)
    }
}
