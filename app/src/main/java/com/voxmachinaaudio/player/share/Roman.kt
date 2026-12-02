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

/**
 * Roman-numeral conversion shared by [CardStamp] (date stamp) and the
 * PDF renderer's page-footer numeral. Supports values `1..3999` —
 * comfortably wider than any year, day, or page count produced here.
 * Values outside the range throw `IllegalArgumentException`.
 */
internal fun Int.toRomanNumeral(): String {
    require(this in 1..3999) { "Roman numeral conversion supports 1..3999 (got $this)" }
    val sb = StringBuilder()
    var remaining = this
    for ((numeric, letters) in ROMAN_LADDER) {
        while (remaining >= numeric) {
            sb.append(letters)
            remaining -= numeric
        }
    }
    return sb.toString()
}

private val ROMAN_LADDER: List<Pair<Int, String>> = listOf(
    1000 to "M", 900 to "CM", 500 to "D", 400 to "CD",
    100 to "C", 90 to "XC", 50 to "L", 40 to "XL",
    10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I",
)
