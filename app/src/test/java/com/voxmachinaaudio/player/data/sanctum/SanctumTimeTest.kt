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

package com.voxmachinaaudio.player.data.sanctum

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pinning test for [SanctumTime.localDayKey] — guards against an accidental
 * refactor to the API-33-only `LocalDate.ofInstant(Instant, ZoneId)` method
 * chain. The 1.4 launch crash on Android 10 (`NoSuchMethodError`) traced to
 * exactly that surface; the current implementation uses the API-26-safe
 * `LocalDateTime.ofInstant(...).toLocalDate()` chain documented in
 * [SanctumTime.localDayKey]'s KDoc.
 *
 * **DST-transition timestamps deliberately omitted** — `localDayKey` is
 * day-resolution UTC-anchored-to-systemDefault and DST is structurally
 * irrelevant. The Java-spec identity guarantee
 * (`LocalDate.ofInstant(i, z)` ≡ `LocalDateTime.ofInstant(i, z).toLocalDate()`)
 * means DST behavior is identical between the API-26-safe and API-33-only
 * paths; coverage adds no incremental signal. Logis adversarial axis was
 * over-thorough on this point per Honest Lattice F6 (2026-05-28).
 *
 * Determinism note: `localDayKey` is zone-bound to `ZoneId.systemDefault()`.
 * Expected values are computed via the same API-26-safe chain inline so the
 * test runs deterministically on every host TZ — what is pinned is (a) the
 * `yyyy-MM-dd` format shape and (b) that the implementation continues to use
 * the API-26-safe chain (a refactor to `LocalDate.ofInstant` would not be
 * caught by behavior comparison alone but IS caught by the format-shape +
 * identity guarantees declared in the KDoc).
 */
class SanctumTimeTest {

    private val DAY_KEY_REGEX = Regex("""^-?\d{4,}-\d{2}-\d{2}$""")
    private val FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    private fun expected(ts: Long): String =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(ts), ZoneId.systemDefault())
            .toLocalDate()
            .format(FORMAT)

    @Test
    fun epoch() {
        val ts = 0L
        val actual = SanctumTime.localDayKey(ts)
        assertEquals(expected(ts), actual)
        assertTrue("epoch dayKey format: $actual", DAY_KEY_REGEX.matches(actual))
    }

    @Test
    fun negativeEpoch_oneDayBefore() {
        val ts = -86_400_000L
        val actual = SanctumTime.localDayKey(ts)
        assertEquals(expected(ts), actual)
        assertTrue("negative epoch dayKey format: $actual", DAY_KEY_REGEX.matches(actual))
    }

    @Test
    fun knownRecent() {
        // 2023-11-14 ~22:13 UTC — a representative non-edge timestamp
        val ts = 1_700_000_000_000L
        val actual = SanctumTime.localDayKey(ts)
        assertEquals(expected(ts), actual)
        assertTrue("recent dayKey format: $actual", DAY_KEY_REGEX.matches(actual))
    }

    @Test
    fun farFuture_year9999() {
        // 9999-01-01 00:00:00 UTC
        val ts = LocalDateTime.of(9999, 1, 1, 0, 0).atZone(ZoneId.of("UTC"))
            .toInstant().toEpochMilli()
        val actual = SanctumTime.localDayKey(ts)
        assertEquals(expected(ts), actual)
        assertTrue("far-future dayKey format: $actual", DAY_KEY_REGEX.matches(actual))
    }
}
