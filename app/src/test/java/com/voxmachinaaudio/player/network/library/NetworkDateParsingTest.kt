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

package com.voxmachinaaudio.player.network.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [parseIso8601ToEpochMs] — the shared, null-tolerant ISO-8601
 * → epoch-milliseconds parser Rite of the Ordered Hand G1 threads at the
 * Subsonic (`created`) and Jellyfin (`DateCreated`) mapping sites
 * (`memory/proposed/campaign_rite_of_the_ordered_hand.md` §4).
 */
class NetworkDateParsingTest {

    @Test
    fun `parses a UTC-Z ISO-8601 string to epoch milliseconds`() {
        assertEquals(1622548800000L, parseIso8601ToEpochMs("2021-06-01T12:00:00.000Z"))
    }

    @Test
    fun `parses a longer fractional-second precision string (Jellyfin 100ns-tick-shaped)`() {
        assertEquals(1622548800000L, parseIso8601ToEpochMs("2021-06-01T12:00:00.0000000Z"))
    }

    @Test
    fun `null input returns null`() {
        assertNull(parseIso8601ToEpochMs(null))
    }

    @Test
    fun `empty string returns null`() {
        assertNull(parseIso8601ToEpochMs(""))
    }

    @Test
    fun `malformed string returns null, never throws`() {
        assertNull(parseIso8601ToEpochMs("not-a-timestamp"))
    }

    @Test
    fun `a plain date without a time component returns null (not ISO-8601 instant-shaped)`() {
        // Instant.parse requires an offset/instant shape -- a bare date is a
        // different (LocalDate) shape this function does not widen into.
        assertNull(parseIso8601ToEpochMs("2021-06-01"))
    }

    @Test
    fun `a syntactically-valid but out-of-range timestamp returns null, never throws (Gate 1 P0)`() {
        // "+999999999-01-01T00:00:00Z" is a well-formed ISO-8601 instant --
        // Instant.parse succeeds -- but its epoch-millisecond value overflows
        // Long, so toEpochMilli() throws ArithmeticException. Before the
        // Gate 1 cure this escaped the function's own catch (which only
        // covered DateTimeParseException, the string-parse-stage failure),
        // contradicting this function's "never throws" KDoc contract.
        assertNull(parseIso8601ToEpochMs("+999999999-01-01T00:00:00Z"))
    }
}
