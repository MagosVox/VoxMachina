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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

/**
 * Rite of the Luminous Immersion R44 / R45 / R46 and the defect cures, RUN on the real geometry and renderer classes
 * (Robolectric supplies the Bitmaps; no GPU, no Compose).
 *
 * TA1: the Emblem's and the cog's `layout` report a change only when the METAL's inputs moved (the Emblem's `ro` or the
 *   density; the cog's long side or the density; either one's very first layout), though the geometry fields follow every
 *   call; the cog's edge fade refits on a width change even when the metal's inputs did not move; `hasMetal` (the arrival
 *   fade's target, R45) is set on an install and cleared by `discard()` and `release()`, and only `release()` moves the
 *   epoch (R46's guard); the Emblem's ring sweep and each ear call `ensureActive` (the cancel unwinds mid-ring, not at the
 *   ring's end).
 * TA2 (user-observable): no rebuild of 18 MB of metal when only the height moved, and a cancelled render stops at once.
 * TA3 (semantics): the R44 defect cures, R45, R46. NOT covered: the drawn alpha of the arrival fade (Robolectric's canvas
 *   keeps no pixels) and the 300 ms animation itself (the stage's composable); both are pinned in source
 *   (`LuminousWiringStructureTest`, `FilamentCogTest`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LuminousMetalRenderersTest {

    @Test
    fun emblemLayout_signalsChangeOnlyOnRoOrDensityOrFirstLayout() {
        val g = EmblemGeometry()
        assertTrue("the very first layout", g.layout(300f, 600f, 2f, 10f))
        val ro = g.ro
        assertFalse("the same again", g.layout(300f, 600f, 2f, 10f))
        // The width's fit ((300 / 2 - 10) / 1.094) is the radius; the height's cap (0.38 h) is above it either way.
        assertFalse("height-only: ro unchanged, no change", g.layout(300f, 900f, 2f, 10f))
        assertEquals(ro, g.ro, 0f)
        assertEquals("the geometry fields still follow", 900f, g.height, 0f)
        assertEquals(900f * 0.46f, g.cy, 1e-3f)
        assertFalse(g.layout(300f, 520f, 2f, 10f))
        assertTrue("a width change moves ro", g.layout(360f, 520f, 2f, 10f))
        assertTrue("the density", g.layout(360f, 520f, 3f, 10f))
        assertFalse(g.layout(360f, 520f, 3f, 10f))
    }

    @Test
    fun cogLayout_signalsChangeOnlyOnTheLongSideOrDensityOrFirstLayout() {
        val g = FilamentGeometry()
        assertTrue("the very first layout", g.layout(1000f, 400f, 2f))
        assertFalse(g.layout(1000f, 400f, 2f))
        assertFalse("landscape, height-only: the long side (the width) is unchanged", g.layout(1000f, 300f, 2f))
        assertEquals("the geometry fields still follow", 300f, g.height, 0f)
        assertTrue("the long side moves", g.layout(1000f, 1100f, 2f))
        assertTrue("the density", g.layout(1000f, 1100f, 3f))
        assertTrue("portrait: the long side is the height", g.layout(300f, 900f, 3f))
        assertFalse("portrait, width-only: the long side is unchanged", g.layout(280f, 900f, 3f))
        assertEquals(280f, g.width, 0f)
        assertTrue(g.layout(280f, 1000f, 3f))
    }

    /** R55: the Cog's edge fade is baked by the worker from the geometry (no painter latch to go stale): it is derived from the width on every read. */
    @Test
    fun theCogsEdgeFadeFollowsTheWidth_derivedFromTheGeometryNotLatched() {
        val r = FilamentCogRenderer(Random(1))
        assertTrue(r.layout(1000f, 400f, 1f, 0f))
        assertEquals(1000f, r.geometry.stageWidthPx, 0f)
        assertEquals(1000f * FilamentCogPainter.EDGE_FADE, r.geometry.edgeFadePx, 1e-3f)
        assertFalse("landscape, height-only: no metal change", r.layout(1000f, 300f, 1f, 0f))
        assertEquals(1000f, r.geometry.stageWidthPx, 0f)
        assertTrue(r.layout(300f, 900f, 1f, 0f))
        assertFalse("the metal's inputs are unchanged (long side 900)", r.layout(400f, 900f, 1f, 0f))
        assertEquals("the edge fade follows the width", 400f, r.geometry.stageWidthPx, 0f)
        assertEquals(400f * FilamentCogPainter.EDGE_FADE, r.geometry.edgeFadePx, 1e-3f)
    }

    @Test
    fun hasMetalIsSetOnInstall_clearedByDiscard_andByRelease_andOnlyReleaseMovesTheEpoch() {
        for (which in listOf("emblem", "cog")) {
            val r: StageRenderer = if (which == "cog") FilamentCogRenderer(Random(1)).also { it.layout(300f, 200f, 1f, 0f) }
            else EmblemRenderer(Random(1)).also { it.layout(200f, 300f, 1f, 5f) }
            assertFalse("$which: nothing before a render", r.hasMetal)
            assertEquals(0, r.epoch)
            assertTrue("$which: installed", runBlocking { r.prerender() })
            assertTrue("$which: set on install", r.hasMetal)
            r.discard()
            assertFalse("$which: cleared by discard", r.hasMetal)
            assertEquals("$which: discard never moves the epoch (the successor's render must survive it)", 0, r.epoch)
            assertTrue(runBlocking { r.prerender() })
            assertTrue(r.hasMetal)
            r.release()
            assertFalse("$which: cleared by release (ON_STOP)", r.hasMetal)
            assertEquals("$which: release supersedes: the epoch moves", 1, r.epoch)
            // An unlaid-out renderer installs nothing and so claims none.
            val unlaid: StageRenderer = if (which == "cog") FilamentCogRenderer(Random(1)) else EmblemRenderer(Random(1))
            assertFalse(runBlocking { unlaid.prerender() })
            assertFalse("$which: a refused render sets no metal", unlaid.hasMetal)
        }
    }

    @Test
    fun theRingSweepAndEachEarCallEnsureActive_soACancelUnwindsMidRing() {
        val ro = 60f
        var full = 0
        EmblemMetalRenderer.render(ro, 1f) { full++ }.recycle()
        // The ring phase alone is hundreds of hairline slices (the pre-cure render checked three times, between phases).
        assertTrue("ensureActive is called inside the ring sweep, not only between phases: $full", full > 20)

        // A cancellation raised at the first check unwinds from inside the ring phase: the later phases never run.
        var calls = 0
        try {
            EmblemMetalRenderer.render(ro, 1f) { calls++; throw CancellationException("cancel") }
            fail("the cancel must unwind the render")
        } catch (e: CancellationException) {
            assertEquals("stopped at the very first check", 1, calls)
        }
        // Cancelled a quarter of the way in: it stops there, having made far fewer checks than a whole render.
        var n = 0
        val stopAt = full / 4
        try {
            EmblemMetalRenderer.render(ro, 1f) { if (++n >= stopAt) throw CancellationException("cancel") }
            fail("the cancel must unwind the render")
        } catch (e: CancellationException) {
            assertEquals(stopAt, n)
            assertTrue(n < full)
        }
    }
}
