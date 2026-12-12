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

package com.voxmachinaaudio.player.ui.util

import java.util.Locale

/** Typographic minus (U+2212) used in every signed decibel figure. */
internal const val MINUS_SIGN = '\u2212'

/**
 * Decibel figure to [decimals] places, number only, with no plus sign: negatives use the
 * typographic minus (U+2212) in place of the hyphen, and a value that rounds to zero prints
 * unsigned (`0.0`, never a minus zero).
 */
internal fun formatDb(db: Double, decimals: Int = 1): String {
    val formatted = String.format(Locale.ROOT, "%.${decimals}f", db)
    return if (formatted.trimStart('-').all { it == '0' || it == '.' }) {
        formatted.trimStart('-')
    } else {
        formatted.replace('-', MINUS_SIGN)
    }
}

/** [formatDb] for a single-precision level. */
internal fun formatDb(db: Float, decimals: Int = 1): String = formatDb(db.toDouble(), decimals)

/**
 * Signed decibel figure to one decimal, number only: positives carry a plus and negatives the
 * typographic minus (U+2212) in place of the hyphen. A value that rounds to zero prints `+0.0`,
 * never a minus zero.
 */
internal fun formatSignedDb(db: Double): String {
    val unsigned = formatDb(db)
    return if (unsigned.startsWith(MINUS_SIGN)) unsigned else "+$unsigned"
}

/** [formatSignedDb] for a single-precision level. */
internal fun formatSignedDb(db: Float): String = formatSignedDb(db.toDouble())
