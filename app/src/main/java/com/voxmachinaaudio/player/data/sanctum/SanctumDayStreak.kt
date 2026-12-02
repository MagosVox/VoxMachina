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

import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * Pure-function streak derivation over a descending dayKey history.
 *
 * The distinct `dayKey` set from `sanctum_events` rows where
 * `axis IN ('fidelity', 'heretical_listening')` (queried via
 * `SanctumEventDao.distinctAudibleDayKeysDescUnion`, which unions heretical listening days into the streak) is the sole
 * source of truth for day-counting. Both `daysKindled` (list size) and the Long Vigil
 * `calendarDayStreak{Current,Best}` derive from this list — no parallel cache.
 *
 * Inputs are pre-validated `YYYY-MM-DD` ISO local-date strings (the dayKey
 * format produced by [SanctumTime.localDayKey], written into the
 * `sanctum_events.dayKey` column at row emission by [SanctumWriter]).
 *
 * Yesterday-anchor permitted: if the first marker is today OR yesterday,
 * the streak walk anchors there.
 *
 * @param dayKeysDesc the dayKey list ordered descending (newest first).
 * @param todayKey the current local dayKey (caller-supplied, snapshot read).
 * @return Pair of (currentStreak, bestStreak).
 */
internal fun computeDayStreak(dayKeysDesc: List<String>, todayKey: String): Pair<Int, Int> {
    if (dayKeysDesc.isEmpty()) return 0 to 0

    // --- best: single walk tracking max contiguous run ---
    var bestRun = 1
    var currentRun = 1
    for (i in 1 until dayKeysDesc.size) {
        val prev = dayKeysDesc[i - 1]   // newer
        val curr = dayKeysDesc[i]       // older
        if (isDayBefore(curr, prev)) {
            currentRun += 1
            if (currentRun > bestRun) bestRun = currentRun
        } else {
            currentRun = 1
        }
    }

    // --- current: anchor at today or yesterday, then walk descending ---
    val anchor = dayKeysDesc[0]
    val yesterdayKey = previousDay(todayKey)
    val current = when (anchor) {
        todayKey, yesterdayKey -> {
            var run = 1
            for (i in 1 until dayKeysDesc.size) {
                if (isDayBefore(dayKeysDesc[i], dayKeysDesc[i - 1])) {
                    run += 1
                } else {
                    break
                }
            }
            run
        }
        else -> 0
    }

    return current to bestRun
}

/** Returns true iff [older] is the calendar day immediately before [newer]. */
private fun isDayBefore(older: String, newer: String): Boolean {
    return try {
        LocalDate.parse(newer).minusDays(1) == LocalDate.parse(older)
    } catch (_: DateTimeParseException) {
        false
    }
}

/** Returns the dayKey of the day before [dayKey]. */
private fun previousDay(dayKey: String): String {
    return try {
        LocalDate.parse(dayKey).minusDays(1).toString()
    } catch (_: DateTimeParseException) {
        ""
    }
}
