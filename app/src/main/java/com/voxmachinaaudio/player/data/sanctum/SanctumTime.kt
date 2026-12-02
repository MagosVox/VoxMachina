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
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Canonical time constants + helpers for the Sanctum Anamnesium substrate.
 *
 * Centralizes millisecond-per-unit constants shared across
 * [LaurelCatalog], [SanctumWriter] (indirectly), and [SanctumViewModel].
 *
 * Also owns the canonical local-day key formatter ([localDayKey]) consumed by
 * [SanctumWriter] at every row emission and by [SanctumDayStreak] in the streak
 * walk.
 *
 * All consumers within the `data.sanctum` package and the `ui.viewmodel` package
 * import from here rather than declaring local copies.
 */
object SanctumTime {
    /** Milliseconds per hour: 3 600 000 (Long). */
    const val MS_PER_HOUR_LONG: Long = 3_600_000L

    /** Milliseconds per hour: 3 600 000.0 (Double). For division producing a fractional hours value. */
    const val MS_PER_HOUR_DOUBLE: Double = 3_600_000.0

    /** Milliseconds per day: 86 400 000 (Long). */
    const val MS_PER_DAY: Long = 86_400_000L

    /**
     * ISO local-date format (`YYYY-MM-DD`) used as the dayKey vocabulary across
     * the `sanctum_events` spine. Format-fixed; consumers MUST NOT pass any
     * other string shape into `sanctum_events.dayKey` — [computeDayStreak]'s
     * walk parses with `LocalDate.parse`.
     */
    private val DAY_KEY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    /**
     * Formats [ts] (epoch ms) into the canonical local-date dayKey.
     *
     * Zone-bound to `ZoneId.systemDefault()` — the listener's local calendar
     * day is the doctrinal frame for "days kindled" and streak counting.
     *
     * Implemented via `LocalDateTime.ofInstant(...).toLocalDate()` (both API 26+)
     * rather than `LocalDate.ofInstant(...)` (API 33+) so this is safe on minSdk 29
     * without requiring core-library desugaring. The 1.4 launch crash on Android 10
     * traced to this exact call (`NoSuchMethodError`); do not revert without first
     * enabling `coreLibraryDesugaringEnabled` in `app/build.gradle.kts`.
     */
    fun localDayKey(ts: Long): String =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(ts), ZoneId.systemDefault())
            .toLocalDate()
            .format(DAY_KEY_FORMAT)
}
