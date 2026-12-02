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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Luminous Immersion, R35 -- the Emblem's placement on the whole-screen stage, RUN.
 *
 * TA1: after `layout(w, h, ...)` the Emblem is centred across (`cx = w / 2`) and sits at 46% of the stage's height
 *   (`cy = h * 0.46`, the mock's), for portrait, landscape and tablet sizes; the thread's centre line and the trails'
 *   vanishing point follow it (`centreY(u) == cy`, `vanishY == cy`); the outer radius is the width's fit
 *   `(w / 2 - margin) / 1.095` (`EARS_OUTER`, the ears' outer edge) unless the height's 38% caps it; a repeated layout reports no change, and (R44 cure) a new height reports one only when it moves the outer radius.
 * TA2: the waveform is the hero: centred a little above the middle of the screen, not at the middle of a carved box.
 * TA3: R35, L4. NOT covered: the drawn pixels.
 */
class LuminousEmblemPlacementTest {

    /**
     * TA1 (what tested): R41 on the taller stage, RUN: a 412 x 915 dp window with a 24 dp status bar gives a stage of
     *   891 dp (the reach carries it to the screen's bottom). At density 1 (dp units): the Filament and Cog's centre is
     *   `cy = 891 / 2 = 445.5` from the stage's top (= 469.5 from the screen's top, the middle of the screen BELOW the status
     *   bar), the Emblem's `cy = 0.46 * 891 = 409.86`; at density 2.625 (px) both scale exactly, and the Emblem is
     *   lower than on the old 811 dp stage (373.06) by 36.8 dp ("about 37 dp lower").
     * TA2 (user-observable): the Filament sits dead centre under the status bar, the Emblem a little above the middle.
     * TA3 (semantics): R41. NOT covered: the stage's measured size in the layout (the geometry is fed the height).
     */
    @Test
    fun theTallerStage_centresTheFilamentAndKeepsTheEmblemAtFortySix_r41() {
        for (density in listOf(1f, 2.625f)) {
            val w = 412f * density
            val h = (915f - 24f) * density
            val f = FilamentGeometry().also { it.layout(w, h, density) }
            assertEquals(445.5f * density, f.cy, 1e-2f)
            assertEquals(w / 2f, f.cx, 1e-3f)
            assertEquals("from the screen's top, in dp", 469.5f, (f.cy / density) + 24f, 1e-3f)
            val e = EmblemGeometry().also { it.layout(w, h, density, 24f) }
            assertEquals(409.86f * density, e.cy, 1e-1f)
            assertEquals(0.46f * h, e.cy, 1e-3f)
        }
        val old = EmblemGeometry().also { it.layout(412f, 811f, 1f, 24f) }
        val taller = EmblemGeometry().also { it.layout(412f, 891f, 1f, 24f) }
        assertEquals(373.06f, old.cy, 1e-2f)
        assertEquals(36.8f, taller.cy - old.cy, 1e-2f)
    }

    @Test
    fun theEmblemSitsAtFortySixPercentOfTheScreenHeight() {
        for ((w, h) in listOf(1080f to 2400f, 2400f to 1080f, 1600f to 2560f, 720f to 1560f)) {
            val g = EmblemGeometry()
            assertTrue(g.layout(w, h, 3f, 24f))
            assertEquals("cx for $w x $h", w / 2f, g.cx, 0f)
            assertEquals("cy for $w x $h", h * 0.46f, g.cy, 0.001f)
            assertEquals(g.cy, g.centreY(0.3f), 0f)
            assertEquals(g.cy, g.vanishY, 0f)
            assertEquals(g.cx, g.vanishX, 0f)
            val expected = minOf((w / 2f - 24f) / EmblemGeometry.EARS_OUTER, h * 0.38f)
            assertEquals("ro for $w x $h", expected, g.ro, 0.001f)
        }
        val g = EmblemGeometry()
        g.layout(1080f, 2400f, 3f, 24f)
        assertEquals("the same size again changes nothing", false, g.layout(1080f, 2400f, 3f, 24f))
        // R44 cure (was: a new height always reported a change): the metal depends on `ro` and the density alone. Here the
        // width fits the radius ((1080 / 2 - 24) / 1.095 = 471.2 < 0.38 * 2000), so a new height leaves `ro` alone: no change,
        // though `cy` follows the new height (the geometry's fields update on every call).
        assertEquals("a height that leaves the radius alone is not a change", false, g.layout(1080f, 2000f, 3f, 24f))
        assertEquals(2000f * 0.46f, g.cy, 0.001f)
        assertEquals(2000f, g.height, 0f)
        // Where the height's 38% is the cap (a short wide stage), the same kind of change DOES move `ro`, so it is one.
        val short = EmblemGeometry()
        short.layout(1080f, 1000f, 3f, 24f)
        assertEquals(380f, short.ro, 1e-3f)
        assertEquals("a height that moves the radius is a change", true, short.layout(1080f, 900f, 3f, 24f))
        assertEquals(342f, short.ro, 1e-3f)
    }
}
