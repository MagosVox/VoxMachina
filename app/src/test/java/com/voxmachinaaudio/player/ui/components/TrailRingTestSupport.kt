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

package com.voxmachinaaudio.player.ui.components

/**
 * Rite of the Luminous Immersion, R53 -- test support: a ring's worker thread starts with its first tick and stops only at
 * `release`, so a bench that ticks a light registers its ring here and the class's `@After` releases every one.
 */
internal object TrailRingTestSupport {
    private val rings = ArrayList<LuminousTrailRing>()

    @Synchronized
    fun ring(): LuminousTrailRing = LuminousTrailRing().also { rings.add(it) }

    @Synchronized
    fun track(ring: LuminousTrailRing): LuminousTrailRing = ring.also { rings.add(it) }

    @Synchronized
    fun releaseAll() {
        rings.forEach { it.release(Int.MAX_VALUE) }
        rings.clear()
    }
}
