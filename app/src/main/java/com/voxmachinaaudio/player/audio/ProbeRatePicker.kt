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

package com.voxmachinaaudio.player.audio

/**
 * Scan-time probe-rate selection — pure preference policy, no Android deps.
 *
 * Picks a representative sample rate to drive scan-time capability classification.
 * Preference order: 48000 (universal baseline) > 44100 (CD) > 96000 (hi-res) >
 * lowest rate >= 32000 > any rate > the continuous-range floor > 48000.
 *
 * The terminal fall-throughs exist for the empty-[rates] edge: an empty projection
 * arises only from (a) a sub-44100-only continuous range (expandContinuousRange seeds
 * nothing, [continuousRange] non-null) or (b) a malformed-discrete descriptor (all rates
 * outside `UsbIsoMath.RATE_ADMISSION_HZ`, [continuousRange] null). Both are unreachable on real hi-fi
 * hardware; the guard prevents a NoSuchElementException crash on such a device.
 */
object ProbeRatePicker {
    fun pick(rates: Set<Int>, continuousRange: IntRange?): Int = when {
        48000 in rates -> 48000
        44100 in rates -> 44100
        96000 in rates -> 96000
        else -> rates.filter { it >= 32000 }.minOrNull()
            ?: rates.minOrNull()
            ?: continuousRange?.first
            ?: 48000
    }
}
