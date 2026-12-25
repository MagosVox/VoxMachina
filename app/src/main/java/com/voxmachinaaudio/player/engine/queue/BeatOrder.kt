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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.engine.session.PassageAdmission

/** Arranges the upcoming part of a shuffle so that neighbouring tempos match. */
internal object BeatOrder {
    /** A song's beat periods at its two ends; 0 for an end with no beat. */
    data class Ends(val headPeriodSec: Double, val tailPeriodSec: Double)

    /** How many of the earliest remaining songs each place chooses from. */
    const val LOOK_AHEAD = 10

    /** The most upcoming songs one arrangement covers. */
    const val MAX_ARRANGED = 500

    /**
     * For each upcoming place in turn, the first of the [LOOK_AHEAD] earliest remaining songs whose head matches the
     * tail of the song before it, else the earliest remaining. Element i says how many places further on the song taken
     * for place i stands in the remaining order at that moment: 0 to [LOOK_AHEAD] - 1.
     */
    fun picks(current: Ends?, upcoming: List<Ends?>): IntArray {
        val result = IntArray(upcoming.size)
        val window = ArrayList<Ends?>(LOOK_AHEAD)
        var unseen = 0
        var previous = current
        for (place in upcoming.indices) {
            while (window.size < LOOK_AHEAD && unseen < upcoming.size) window.add(upcoming[unseen++])
            val tail = previous?.tailPeriodSec
            val match = if (tail == null) -1 else window.indexOfFirst {
                it != null && PassageAdmission.tempoMatches(tail, it.headPeriodSec)
            }
            result[place] = match.coerceAtLeast(0)
            previous = window.removeAt(result[place])
        }
        return result
    }
}
