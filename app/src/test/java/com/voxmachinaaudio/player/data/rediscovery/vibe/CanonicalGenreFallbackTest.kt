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

package com.voxmachinaaudio.player.data.rediscovery.vibe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [CanonicalGenreFallback] (§6.6, §13 call 4, §14 Gate 2 obligation).
 *
 * Covers:
 *  - Verbatim primary: short undelimited string returned as-is
 *  - Length trigger: >30 chars collapses to canonical (or terminal fallback)
 *  - Delimiter triggers: '/', ';', ',', '|' each cause collapse
 *  - Case-insensitive match
 *  - Terminal fallback for unrecognised long/delimited genres
 *  - requiresFallback predicate correctness
 */
class CanonicalGenreFallbackTest {

    /**
     * Verbatim primary: "Jazz" is short, no delimiters → returned as-is (§13 call 4).
     */
    @Test
    fun `verbatim primary short undelimited string returned unchanged`() {
        assertEquals("Jazz", CanonicalGenreFallback.resolve("Jazz"))
    }

    /**
     * "Rock" verbatim primary.
     */
    @Test
    fun `Rock verbatim primary returned unchanged`() {
        assertEquals("Rock", CanonicalGenreFallback.resolve("Rock"))
    }

    /**
     * Length trigger: string length > 30 triggers collapse.
     * "This Is A Very Very Long Genre Name" has 35 chars → fallback required.
     * "Jazz" is in CANONICAL_MAP, so it should produce "Jazz" if tokenised match works.
     * But a pure gibberish long string falls through to terminal "Music".
     */
    @Test
    fun `length trigger collapses long string to canonical if match found`() {
        // "Jazz And Soul And Blues Combined" = 31 chars, contains "Jazz" as a token
        val longJazz = "Jazz And Soul And Blues Combined"
        assertTrue("test string must exceed 30 chars", longJazz.length > 30)
        val result = CanonicalGenreFallback.resolve(longJazz)
        // Tokenised match on "Jazz" → "Jazz"
        assertEquals("Jazz", result)
    }

    @Test
    fun `length trigger with no canonical match falls back to Music`() {
        val longGibberish = "GibberishGenreNoOneHasEverHeardOfXyz"
        assertTrue("test string must exceed 30 chars", longGibberish.length > 30)
        val result = CanonicalGenreFallback.resolve(longGibberish)
        assertEquals("Music", result)
    }

    /**
     * Delimiter trigger: '/' triggers collapse regardless of length.
     */
    @Test
    fun `slash delimiter triggers fallback`() {
        val slashed = "Rock/Pop"
        assertTrue(CanonicalGenreFallback.requiresFallback(slashed))
        val result = CanonicalGenreFallback.resolve(slashed)
        // "Rock" token → "Rock"
        assertEquals("Rock", result)
    }

    /**
     * Delimiter trigger: ';' triggers collapse.
     */
    @Test
    fun `semicolon delimiter triggers fallback`() {
        val delimited = "Electronic; Ambient"
        assertTrue(CanonicalGenreFallback.requiresFallback(delimited))
        val result = CanonicalGenreFallback.resolve(delimited)
        // "Electronic" token → "Electronic"
        assertEquals("Electronic", result)
    }

    /**
     * Delimiter trigger: ',' triggers collapse.
     */
    @Test
    fun `comma delimiter triggers fallback`() {
        val delimited = "Jazz, Blues"
        assertTrue(CanonicalGenreFallback.requiresFallback(delimited))
        val result = CanonicalGenreFallback.resolve(delimited)
        // "Jazz" token → "Jazz"
        assertEquals("Jazz", result)
    }

    /**
     * Delimiter trigger: '|' triggers collapse.
     */
    @Test
    fun `pipe delimiter triggers fallback`() {
        val delimited = "Folk|Country"
        assertTrue(CanonicalGenreFallback.requiresFallback(delimited))
        val result = CanonicalGenreFallback.resolve(delimited)
        // "Folk" token → "Folk"
        assertEquals("Folk", result)
    }

    /**
     * Case-insensitive match: "JAZZ" should match canonical "Jazz".
     */
    @Test
    fun `case-insensitive match JAZZ matches canonical Jazz`() {
        // "JAZZ" is short and undelimited; requiresFallback returns false.
        // But resolve returns verbatim for passing strings.
        // So we test canonicalFor directly for case-insensitive behavior.
        val canonical = CanonicalGenreFallback.canonicalFor("JAZZ")
        assertEquals("Jazz", canonical)
    }

    /**
     * Case-insensitive match via resolve on a long uppercase genre.
     */
    @Test
    fun `case-insensitive match on long all-caps genre collapses correctly`() {
        val longUpper = "JAZZ AND MORE JAZZ THAN YOU CAN HANDLE"
        assertTrue(longUpper.length > 30)
        val result = CanonicalGenreFallback.resolve(longUpper)
        assertEquals("Jazz", result)
    }

    /**
     * Terminal fallback: genre with no canonical match AND fails verbatim test → "Music".
     */
    @Test
    fun `terminal fallback for unrecognised long genre`() {
        val gibberish = "GibberishGenreNoOneHasEverHeardOfXyz"
        assertTrue(gibberish.length > 30)
        assertEquals("Music", CanonicalGenreFallback.resolve(gibberish))
    }

    /**
     * requiresFallback: short clean string → false.
     */
    @Test
    fun `requiresFallback returns false for short clean string`() {
        assertFalse(CanonicalGenreFallback.requiresFallback("Jazz"))
        assertFalse(CanonicalGenreFallback.requiresFallback("Rock"))
        assertFalse(CanonicalGenreFallback.requiresFallback("Ambient"))
    }

    /**
     * requiresFallback: exactly 30 chars → false (> 30 is the trigger).
     */
    @Test
    fun `requiresFallback returns false for exactly 30 chars`() {
        val exactly30 = "A".repeat(30)
        assertEquals(30, exactly30.length)
        assertFalse(CanonicalGenreFallback.requiresFallback(exactly30))
    }

    /**
     * requiresFallback: 31 chars → true.
     */
    @Test
    fun `requiresFallback returns true for 31 chars`() {
        val thirtyOne = "A".repeat(31)
        assertEquals(31, thirtyOne.length)
        assertTrue(CanonicalGenreFallback.requiresFallback(thirtyOne))
    }

    /**
     * canonicalFor returns non-null for "Jazz" (exact match).
     */
    @Test
    fun `canonicalFor returns non-null for exact match Jazz`() {
        assertNotNull(CanonicalGenreFallback.canonicalFor("Jazz"))
        assertEquals("Jazz", CanonicalGenreFallback.canonicalFor("Jazz"))
    }

    /**
     * canonicalFor returns null for genuine gibberish.
     */
    @Test
    fun `canonicalFor returns null for unknown genre token`() {
        assertNull(CanonicalGenreFallback.canonicalFor("Mxyzptlk"))
    }

    /**
     * resolveForMatching collapses even short strings (used for dimension comparison).
     * "Jazz" → "Jazz" (canonical), "Cool Jazz" → "Jazz" (canonical collapse).
     */
    @Test
    fun `resolveForMatching collapses Cool Jazz to canonical Jazz`() {
        assertEquals("Jazz", CanonicalGenreFallback.resolveForMatching("Cool Jazz"))
    }

    /**
     * resolveForMatching returns verbatim when no canonical entry — preserves unknown genres.
     */
    @Test
    fun `resolveForMatching returns verbatim for unknown genre`() {
        assertEquals("Qawwali", CanonicalGenreFallback.resolveForMatching("Qawwali"))
    }
}
