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

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Parses the HTTP `Retry-After` response header.
 *
 * **Both forms RFC 9110 §10.2.3 permits — delta-seconds AND HTTP-date.**
 * A host is free to start emitting the date form
 * (`Retry-After: Fri, 31 Dec 1999 23:59:59 GMT`) at any time without notice, so
 * [parseSeconds] tries the digit-only fast path FIRST (the common case, zero
 * allocation beyond the `trim`/`toLongOrNull`), falling back to an RFC 1123
 * date parse only when the fast path fails. **Fails SAFE to `null` on anything
 * unparseable by EITHER form** — never a crash, never a fabricated delay; every
 * caller falls back to [com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff]'s
 * ordinary exponential schedule on a `null` reading.
 */
internal object RetryAfterParser {

    // RFC 9110 §10.2.3 references the RFC 5322/1123 IMF-fixdate form (the
    // ONLY form actually seen in real-world Retry-After deployments, per the
    // spec's own §5.6.7 example) — java.time's built-in RFC_1123_DATE_TIME
    // formatter parses it directly, including its optional obsolete
    // two-digit-year / named-zone variants.
    private val HTTP_DATE_FORMATTER = DateTimeFormatter.RFC_1123_DATE_TIME

    /** Parse [headerValue] into a delay in seconds, or `null` when absent,
     *  blank, or matching neither the delta-seconds nor the HTTP-date form.
     *  [nowMs] — injectable purely for deterministic date-form tests; real
     *  callers accept the default. A date already in the past (or exactly
     *  now) parses to `0`, never a negative delay — mirrors the delta-form's
     *  own `>= 0` floor. */
    fun parseSeconds(headerValue: String?, nowMs: Long = System.currentTimeMillis()): Long? {
        val trimmed = headerValue?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.all(Char::isDigit)) {
            return trimmed.toLongOrNull()?.takeIf { it >= 0 }
        }
        return parseHttpDateSeconds(trimmed, nowMs)
    }

    /** [parseSeconds] widened to milliseconds — the unit
     *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff]'s
     *  own interval arithmetic already uses. **Fails safe to `null` on
     *  multiply overflow** — a digit-string header that fits a `Long` on its
     *  own (e.g. `Retry-After: 18446744073709552`) but wraps when widened
     *  `× 1_000` would otherwise silently land as a small, FABRICATED delay
     *  (that example wraps to `+384`ms), violating this class's own "never a
     *  fabricated delay" contract (class KDoc above). Mirrors the date
     *  path's [ArithmeticException] catch in [parseHttpDateSeconds] below —
     *  same failure family, same fail-safe shape. */
    fun parseMillis(headerValue: String?, nowMs: Long = System.currentTimeMillis()): Long? =
        parseSeconds(headerValue, nowMs)?.let {
            try {
                Math.multiplyExact(it, 1_000L)
            } catch (e: ArithmeticException) {
                // Fail-safe — overflow means no honest hint; the caller
                // falls back to EnrichmentBackoff's ordinary schedule.
                null
            }
        }

    private fun parseHttpDateSeconds(value: String, nowMs: Long): Long? {
        // Catches Exception, not just
        // DateTimeParseException. A formatter-parseable but EXTREME date
        // (e.g. a four-digit year at or near Long overflow) can parse
        // successfully via ZonedDateTime.parse and then overflow inside
        // toEpochMilli()/the subtraction below with an uncaught
        // ArithmeticException — this class's own "fails SAFE to null on
        // anything unparseable... never a crash" contract (class KDoc) must
        // hold for that failure mode too, not just a parse-time rejection.
        return try {
            val target = ZonedDateTime.parse(value, HTTP_DATE_FORMATTER)
            val deltaMs = target.toInstant().toEpochMilli() - nowMs
            (deltaMs / 1_000L).coerceAtLeast(0L)
        } catch (e: java.time.format.DateTimeParseException) {
            // Fail-safe — an unparseable/malformed date form is "no hint",
            // never a crash.
            null
        } catch (e: ArithmeticException) {
            // Fail-safe — a formatter-parseable but EXTREME date (near
            // Long overflow) that blows up toEpochMilli()/the subtraction
            // above is likewise "no hint", never a crash.
            null
        }
    }
}
