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

import java.time.Instant
import java.time.ZoneOffset

/**
 * Display utilities for the card's stamp line.
 *
 * Kept separate from `SanctumShareCard.kt` so the composable file stays
 * focused on layout. These helpers are pure display logic — they consume
 * the snapshot's already-frozen fields and return strings. No side effects.
 */
internal object CardStamp {

    /**
     * Format the snapshot's `issued` epoch-seconds as a granular Vox stamp
     * line in Roman numerals + Latin month name:
     *
     *  `STRUCK  ·  XXI  ·  MAII  ·  MMXXVI`
     *
     * Date is interpreted in UTC for unambiguous global rendering (the
     * stamp is a hallmark of when, not where).
     */
    fun struckLine(issuedEpochSeconds: Long): String {
        val date = Instant.ofEpochSecond(issuedEpochSeconds).atZone(ZoneOffset.UTC).toLocalDate()
        val day = toRoman(date.dayOfMonth)
        val month = LATIN_MONTHS_GENITIVE[date.monthValue - 1]
        val year = toRoman(date.year)
        return "STRUCK  ·  $day  ·  $month  ·  $year"
    }

    /**
     * The share card's stamp, a sibling of [struckLine]:
     * day, month and year in Roman numerals, and the local clock, e.g.
     * `Struck XXVI · XI · MMXXVI · 21:14`. The month is its number in Roman numerals
     * (the card's own style), not the Latin name. Local time: the stamp is the listener's
     * own moment of striking.
     */
    fun struckStamp(epochMillis: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String {
        val moment = Instant.ofEpochMilli(epochMillis).atZone(zone)
        val clock = "%02d:%02d".format(java.util.Locale.ROOT, moment.hour, moment.minute)
        return "Struck ${toRoman(moment.dayOfMonth)} · ${toRoman(moment.monthValue)} · ${toRoman(moment.year)} · $clock"
    }

    /** Convert a positive integer to a Roman numeral. Thin alias over
     *  the shared [toRomanNumeral] extension (Roman.kt). Preserved as a
     *  named function for tests that key on `CardStamp.toRoman(value)`. */
    fun toRoman(value: Int): String = value.toRomanNumeral()

    /**
     * Latin month names in the genitive case (matching "the 21st OF May").
     */
    private val LATIN_MONTHS_GENITIVE = listOf(
        "IANUARII", "FEBRUARII", "MARTII", "APRILIS",
        "MAII", "IUNII", "IULII", "AUGUSTI",
        "SEPTEMBRIS", "OCTOBRIS", "NOVEMBRIS", "DECEMBRIS",
    )
}
