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

package com.voxmachinaaudio.player.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3 post-audit additions, Errant P2 follow-ups 2026-05-22: `normalizeName` edge cases: supplementary-plane glyphs,
 * Cf-category preservation (ZWJ / RLM / LRM), the codepoint-vs-UTF-16-unit clamp boundary that hand-rolled `String.length`
 * clamps get wrong. (The QR URL round-trip tests retired with the signature, Kindred Seal Amendment A.)
 */
class SanctumShareNameNormalizationTest {

    // ── normalizeName edge cases ──

    @Test
    fun normalizeNamePreservesZeroWidthJoiner() {
        // ZWJ is Cf (Format), not Cc (Control). R9 explicitly preserves Cf
        // because ZWJ is load-bearing for emoji-ZWJ sequences and many
        // South Asian / Arabic scripts.
        val zwj = "‍"
        val input = "A${zwj}B"
        val out = SanctumShareWriter.normalizeName(input)
        assertNotNull("ZWJ must be preserved post-pipeline", out)
        assertTrue("ZWJ must remain in output", out!!.contains(zwj))
    }

    @Test
    fun normalizeNamePreservesRightToLeftMark() {
        val rlm = "‏"
        val input = "${rlm}عربي"
        val out = SanctumShareWriter.normalizeName(input)
        assertNotNull(out)
        assertTrue("RLM must remain in output", out!!.contains(rlm))
    }

    @Test
    fun normalizeNameStripsControlCharacter() {
        // U+0001 START OF HEADING — Cc category, must be stripped.
        val input = "AB"
        val out = SanctumShareWriter.normalizeName(input)
        assertEquals("AB", out)
    }

    @Test
    fun normalizeNameClampsCodepointsNotUtf16Units() {
        // Construct a 25-codepoint name using a supplementary-plane glyph
        // (U+1F3B5 MUSICAL NOTE = 2 UTF-16 units per codepoint).
        // String.length-based clamp would mis-count this as 50 units and
        // either over-truncate or under-truncate; codePointCount-based
        // clamp counts 25 codepoints and trims to 24.
        val musicalNote = String(Character.toChars(0x1F3B5))
        val input = musicalNote.repeat(25)
        assertEquals(50, input.length) // 25 codepoints × 2 UTF-16 units
        assertEquals(25, input.codePointCount(0, input.length))

        val out = SanctumShareWriter.normalizeName(input)
        assertNotNull(out)
        // Post-clamp: exactly 24 codepoints, 48 UTF-16 units.
        assertEquals(24, out!!.codePointCount(0, out.length))
        assertEquals(48, out.length)
    }

    @Test
    fun normalizeNameRejectsEmptyAfterStripping() {
        // Pure-Cc (Character.CONTROL) input — every codepoint is stripped
        // by the R9 pipeline, leaving the empty string → normalizeName
        // returns null. Distinct from `normalizeNameRejectsEmptyInput`
        // below, which tests the actual empty-string path; this test
        // exercises the strip-to-empty path. NOTE — the literal below
        // contains three Cc control bytes (U+0001, U+0002, U+0007) which
        // render invisibly in most editors; verify via `od -c` if in doubt.
        val input = ""
        assertNull(SanctumShareWriter.normalizeName(input))
    }

    @Test
    fun normalizeNameRejectsEmptyInput() {
        assertNull(SanctumShareWriter.normalizeName(""))
    }
}
