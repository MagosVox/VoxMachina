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

package com.voxmachinaaudio.player.data.rediscovery

/**
 * Pure fatigue-decay function for the Rediscovery Augury engine.
 *
 * Fatigue is a uniform post-score multiplier (invariant 4). Applied after
 * component scoring; never folded into individual signal scores.
 *
 * Appearance lookup contract: [recentAppearanceDayKeys] contains the dayKey values
 * from shelf_appearances for the given (slug, songId) pair, ordered or unordered —
 * only the count relative to today matters.
 *
 * Decay table:
 *  - not shown in shelf in last 3 days → 1.0
 *  - shown exactly once in last 3 days → 0.6
 *  - shown in BOTH of last 2 days (3-day suppression) → 0.0
 *
 * "Last 3 days" = dayKeys in {today-1, today-2, today-3} (exclusive of today, since
 * today's materialization is the run currently being executed).
 *
 * The function is deterministic from its inputs (invariant 8). No Date.now(),
 * no Random() — today is passed explicitly.
 */
public fun rediscoveryFatigueDecay(
    recentAppearanceDayKeys: List<String>,
    today: String,
): Double {
    val yesterday = dayKeyMinus(today, 1)
    val twoDaysAgo = dayKeyMinus(today, 2)
    val threeDaysAgo = dayKeyMinus(today, 3)

    val window = setOf(yesterday, twoDaysAgo, threeDaysAgo)
    val appearancesInWindow = recentAppearanceDayKeys.count { it in window }

    return when {
        appearancesInWindow == 0 -> 1.0
        // Shown in BOTH of last 2 days (yesterday AND twoDaysAgo) → suppress.
        yesterday in recentAppearanceDayKeys && twoDaysAgo in recentAppearanceDayKeys -> 0.0
        else -> 0.6
    }
}

/**
 * Subtract [n] days from an ISO-8601 dayKey string "YYYY-MM-DD".
 *
 * Uses java.time.LocalDate (API 26+, minSdk=29).
 * dayKey derivation uses LocalDate.now(ZoneId.systemDefault()) at materialization
 * start.
 */
internal fun dayKeyMinus(dayKey: String, n: Int): String {
    val date = java.time.LocalDate.parse(dayKey)
    return date.minusDays(n.toLong()).toString()
}
