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

/**
 * Maps a BP-completion streak count to one of 9 visual notches (0..8).
 *
 * Doctrine: discrete notches provide legible state-change feedback that a smooth
 * continuum would lose. On a physical screen the cog is a small ornamental element;
 * a continuous linear gradient would read as display-brightness drift rather than
 * intentional state change. Discrete notches cross a visible threshold at each step,
 * making the progression perceptible without being attention-demanding.
 *
 * The thresholds escalate sub-exponentially: notch 1 fires after a single BP
 * completion (immediate reward for the first qualifying track), while notch 8 (full
 * kindle, BadgeBitPerfect gold) requires sustained devotion — 151+ unbroken BP
 * completions. The widening gaps between notches ensure the cog brightens rapidly
 * at first but slows as the listener demonstrates sustained commitment.
 *
 * ```
 * Notch  Min streak  Visual meaning
 *   0         0      Cool stone — current Steady Flame default
 *   1         1      First ember
 *   2         3      Warming
 *   3         6      Kindling
 *   4        11      Burning
 *   5        21      Bright flame
 *   6        41      Hot forge
 *   7        76      Near-apex
 *   8       151      Full kindle — BadgeBitPerfect gold apex
 * ```
 */
public fun quantizeBpStreakToNotch(streak: Int): Int = when {
    streak >= 151 -> 8
    streak >= 76  -> 7
    streak >= 41  -> 6
    streak >= 21  -> 5
    streak >= 11  -> 4
    streak >= 6   -> 3
    streak >= 3   -> 2
    streak >= 1   -> 1
    else          -> 0
}
