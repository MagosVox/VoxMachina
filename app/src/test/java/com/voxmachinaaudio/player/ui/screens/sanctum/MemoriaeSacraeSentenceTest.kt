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

package com.voxmachinaaudio.player.ui.screens.sanctum

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Path-level proof (Law XIV) for the Memoriae Sacrae cornerstone + first-Bit-Perfect
 * inscription builders — the boundary effect of the durable-name extension (Reaching
 * Hand G4, Regent ruling 2026-06-27). The period-placement asymmetry between the
 * no-artist and with-artist forms is doctrinal verbatim copy (Linguistica-ratified);
 * a regression here ships a malformed or mis-attributed witness.
 *
 * The artist is optional: null OR blank (empty / whitespace-only) must render the
 * no-artist form (period inside the closing quote), never a `by .` artifact. The
 * reducer is responsible for never passing a blank TITLE (it suppresses the cornerstone
 * instead) — these helpers assume a non-blank title.
 *
 * Rite of the Reaching Hand — Gate 4.
 */
class MemoriaeSacraeSentenceTest {

    // ── Cornerstone ──────────────────────────────────────────────────────────────

    @Test
    fun `cornerstone with artist names the work and the artist, period after artist`() {
        assertEquals(
            "The first work to find passage entire was 'Blackstar' by David Bowie. It crossed on June 5, 2025.",
            cornerstoneSentence("Blackstar", "David Bowie", "June 5, 2025"),
        )
    }

    @Test
    fun `cornerstone without artist keeps the period inside the closing quote`() {
        assertEquals(
            "The first work to find passage entire was 'Blackstar.' It crossed on June 5, 2025.",
            cornerstoneSentence("Blackstar", null, "June 5, 2025"),
        )
    }

    @Test
    fun `cornerstone with blank artist degrades to the no-artist form (no trailing-by artifact)`() {
        val expected =
            "The first work to find passage entire was 'Blackstar.' It crossed on June 5, 2025."
        assertEquals(expected, cornerstoneSentence("Blackstar", "", "June 5, 2025"))
        assertEquals(expected, cornerstoneSentence("Blackstar", "   ", "June 5, 2025"))
    }

    // ── First Bit-Perfect ────────────────────────────────────────────────────────

    @Test
    fun `first-BP with artist names the work and the artist, period after artist`() {
        assertEquals(
            "The first work to pass unbroken — bit for bit, source to wire — was " +
                "'Blackstar' by David Bowie. Date: June 5, 2025.",
            firstBitPerfectSentence("Blackstar", "David Bowie", "June 5, 2025"),
        )
    }

    @Test
    fun `first-BP without artist keeps the period inside the closing quote`() {
        assertEquals(
            "The first work to pass unbroken — bit for bit, source to wire — was " +
                "'Blackstar.' Date: June 5, 2025.",
            firstBitPerfectSentence("Blackstar", null, "June 5, 2025"),
        )
    }

    @Test
    fun `first-BP with blank artist degrades to the no-artist form`() {
        val expected =
            "The first work to pass unbroken — bit for bit, source to wire — was " +
                "'Blackstar.' Date: June 5, 2025."
        assertEquals(expected, firstBitPerfectSentence("Blackstar", "", "June 5, 2025"))
        assertEquals(expected, firstBitPerfectSentence("Blackstar", "  ", "June 5, 2025"))
    }
}
