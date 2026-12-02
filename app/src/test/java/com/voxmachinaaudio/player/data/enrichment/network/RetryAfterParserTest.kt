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

package com.voxmachinaaudio.player.data.enrichment.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [RetryAfterParser] — network-etiquette hardening fixup [P2 Noosphericus],
 * 2026-08-06: RFC 9110 §10.2.3 HTTP-date form support, added alongside the
 * pre-existing delta-seconds fast path.
 */
class RetryAfterParserTest {

    // -- delta-seconds form (pre-existing, unchanged behavior) --------------

    @Test
    fun `a plain non-negative integer parses as delta-seconds`() {
        assertEquals(120L, RetryAfterParser.parseSeconds("120"))
        assertEquals(0L, RetryAfterParser.parseSeconds("0"))
    }

    @Test
    fun `parseMillis widens the delta-seconds form to milliseconds`() {
        assertEquals(120_000L, RetryAfterParser.parseMillis("120"))
    }

    @Test
    fun `null, blank, negative, or non-numeric non-date input fails safe to null`() {
        assertNull(RetryAfterParser.parseSeconds(null))
        assertNull(RetryAfterParser.parseSeconds(""))
        assertNull(RetryAfterParser.parseSeconds("   "))
        assertNull(RetryAfterParser.parseSeconds("-5"))
        assertNull(RetryAfterParser.parseSeconds("not-a-number-or-date"))
    }

    // -- HTTP-date form (new, this fixup) ------------------------------------

    @Test
    fun `an RFC 1123 HTTP-date in the future parses as the delta to now`() {
        // "now" pinned to 2026-08-06T00:00:00Z; the header names a point
        // exactly 120 seconds later.
        val nowMs = ZonedDateTimeUtcMs(2026, 8, 6, 0, 0, 0)
        val header = "Thu, 06 Aug 2026 00:02:00 GMT"

        assertEquals(120L, RetryAfterParser.parseSeconds(header, nowMs = nowMs))
        assertEquals(120_000L, RetryAfterParser.parseMillis(header, nowMs = nowMs))
    }

    @Test
    fun `an HTTP-date already in the past coerces to zero, never negative`() {
        val nowMs = ZonedDateTimeUtcMs(2026, 8, 6, 0, 5, 0)
        val header = "Thu, 06 Aug 2026 00:00:00 GMT" // 5 minutes BEFORE now

        assertEquals(0L, RetryAfterParser.parseSeconds(header, nowMs = nowMs))
    }

    @Test
    fun `a malformed HTTP-date-shaped header fails safe to null, never crashes`() {
        assertNull(RetryAfterParser.parseSeconds("Fri, 32 Aug 2026 00:00:00 GMT"))
        assertNull(RetryAfterParser.parseSeconds("not, even close, to, a date"))
    }

    // -- P2 Logis fixup, 2026-08-06: overflow, not just parse failure --------

    @Test
    fun `an extreme but formatter-parseable HTTP-date overflows toEpochMilli and fails safe to null, never crashes`() {
        // "01 Jan 999999999 00:00:00 GMT" (weekday prefix is OPTIONAL in
        // RFC_1123_DATE_TIME, per that formatter's own builder — omitted
        // here to avoid a spurious day-of-week conflict) parses cleanly via
        // ZonedDateTime.parse (year 999999999 is within java.time's own
        // representable range) but then blows toInstant().toEpochMilli()
        // with an uncaught ArithmeticException (long overflow) — the exact
        // failure mode DateTimeParseException alone never catches. Prior to
        // this fixup this call would have propagated the exception and
        // crashed the caller; RetryAfterParser's own class KDoc "fails SAFE
        // to null on anything unparseable... never a crash" contract must
        // hold here too.
        assertNull(RetryAfterParser.parseSeconds("01 Jan 999999999 00:00:00 GMT"))
        assertNull(RetryAfterParser.parseMillis("01 Jan 999999999 00:00:00 GMT"))
    }

    // -- Rite of the Tempered Drip, TD-1 (2026-08-07): parseMillis overflow --

    @Test
    fun `a digit-string Retry-After that overflows the times-1000 widening fails safe to null, not a wrapped value`() {
        // 18446744073709552 fits a Long on its own (parseSeconds accepts
        // it), but * 1_000L wraps around to a small POSITIVE value
        // (+384) — before TD-1's Math.multiplyExact guard this would have
        // silently handed the caller a fabricated ~0.4s delay instead of
        // failing safe, violating this class's own "never a fabricated
        // delay" class KDoc contract.
        val overflowingHeader = "18446744073709552"
        assertEquals(18_446_744_073_709_552L, RetryAfterParser.parseSeconds(overflowingHeader))
        assertNull(RetryAfterParser.parseMillis(overflowingHeader))

        assertNull(RetryAfterParser.parseMillis(Long.MAX_VALUE.toString()))
    }

    @Test
    fun `a normal delta-seconds Retry-After still widens correctly after the overflow guard`() {
        assertEquals(120_000L, RetryAfterParser.parseMillis("120"))
    }

    private fun ZonedDateTimeUtcMs(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long =
        java.time.ZonedDateTime.of(year, month, day, hour, minute, second, 0, java.time.ZoneOffset.UTC)
            .toInstant()
            .toEpochMilli()
}
