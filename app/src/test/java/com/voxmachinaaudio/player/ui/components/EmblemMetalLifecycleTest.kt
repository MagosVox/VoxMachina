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

import com.voxmachinaaudio.player.data.lyrics.MainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CancellationException

/**
 * Rite of the Luminous Immersion, G4a CURE PASS (K10) -- the prerendered metal's lifecycle: a set carries the radius it
 * was rendered for, `recycle()` releases every bitmap and marks it `released` (a draw skips a released set), and a
 * superseded render stops at its next `ensureActive` and frees the partial set it built. Robolectric supplies the
 * Bitmaps (a small emblem, so the render is quick); the stage's own guards are pinned structurally.
 *
 * TA2: a resize or a dismissed stage never leaves bitmaps behind or draws from a recycled one. TA3: K10. NOT covered:
 * the pixels, and the main-thread race between a recorded frame and a recycle (a device matter: the stage recycles the
 * OLD set only after the new one lands).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EmblemMetalLifecycleTest {

    /** TA1: a render at ro 24 returns a set stamped with ro 24 and not released; `recycle()` marks it released and recycles the ring, all three marks and the shade. */
    @Test
    fun aRenderedSetCarriesItsRadiusAndRecycleReleasesEverything() {
        val m = EmblemMetalRenderer.render(24f, 1f)
        assertEquals(24f, m.ro, 0f)
        assertFalse(m.released)
        assertEquals(3, m.marks.size)
        assertFalse(m.ring.isRecycled)
        m.recycle()
        assertTrue(m.released)
        assertTrue(m.ring.isRecycled)
        assertTrue(m.marks.all { it.isRecycled })
        assertTrue(m.shade.isRecycled)
    }

    /** TA1: a render whose `ensureActive` throws (a superseded size) propagates the cancellation at once and the render does not return a set; each phase boundary is a checkpoint (at least three calls on a full render). */
    @Test
    fun aSupersededRenderStopsAtItsNextCheckpoint() {
        var calls = 0
        EmblemMetalRenderer.render(24f, 1f) { calls++ }
        assertTrue("checkpoints between the phases: $calls", calls >= 3)
        for (stopAt in 1..calls) {
            var n = 0
            try {
                EmblemMetalRenderer.render(24f, 1f) { if (++n == stopAt) throw CancellationException("superseded") }
                fail("the render must stop at checkpoint $stopAt")
            } catch (e: CancellationException) {
                assertEquals(stopAt, n)
            }
        }
    }

    /**
     * TA1 (structural; re-pinned at G4b, when the stage's metal moved into `EmblemRenderer`): the renderer's catch frees the
     *   ring, the marks and the shade it had built before it rethrows; `EmblemRenderer` draws the metal only when it is not
     *   released, recycles the replaced set in `prerender`, and `release()` recycles and forgets it; the stage releases the
     *   renderer when its effect is disposed (a swap of variant, or the stage's disposal); and the grain's gate (only once
     *   the stage has fully arrived) is in the shared `drawHushAndGrain`, which since R39 is called by the screen's own
     *   overlay (`LuminousHushAndGrain`), not by the stage.
     */
    @Test
    fun theCancelledRenderFreesItsPartialSet_andTheStageGuardsTheDraw() {
        fun String.lf() = replace("\r\n", "\n")
        val emblem = MainSource.read("ui/components/LuminousEmblem.kt").lf()
        val catchBlock = emblem.substringAfter("} catch (e: Throwable) {").substringBefore("throw e")
        assertTrue(catchBlock.contains("ring.recycle()") && catchBlock.contains("for (m in marks) m.recycle()") && catchBlock.contains("shade?.recycle()"))
        val renderer = emblem.substringAfter("internal class EmblemRenderer(")
        assertTrue(renderer.contains("if (m != null && !m.released && geometry.width > 0f) painter.drawMetal("))
        val prerender = renderer.substringAfter("override suspend fun prerender(): Boolean {").substringBefore("override fun release()")
        assertTrue(prerender.contains("old?.recycle()"))
        assertTrue(prerender.indexOf("metal = fresh") in 0 until prerender.indexOf("old?.recycle()"))
        // G5: `release()` supersedes then discards; `discard()` recycles and forgets the set, and never touches the epoch.
        val release = renderer.substringAfter("override fun release() {").substringBefore("    }\n")
        assertTrue(release.contains("epoch++") && release.contains("discard()"))
        val discard = renderer.substringAfter("override fun discard() {").substringBefore("    }\n")
        assertTrue(discard.contains("metal?.recycle()") && discard.contains("metal = null"))
        assertFalse(discard.contains("epoch"))
        val stage = MainSource.read("ui/components/LuminousStage.kt").lf()
        // R13 + R44: both renderers live for the holder's life (the screen's, no longer the stage's); leaving composition
        // releases the holder, whose release frees both; the outgoing is released after the flip.
        assertTrue(stage.replace(Regex("""\s+"""), " ").contains("DisposableEffect(holder) { onDispose { holder.release() } }"))
        val holderRelease = stage.substringAfter("    fun release() {").substringBefore("    }\n")
        assertTrue(holderRelease.contains("emblem.release()") && holderRelease.contains("cog.release()"))
        assertTrue(stage.contains("outgoing.release()"))
        // The epoch: `release()` bumps it and `prerender` drops a set rendered across it.
        assertTrue(release.contains("epoch++"))
        assertTrue(prerender.contains("val began = epoch") && prerender.contains("{ began != epoch }") && prerender.contains("prerenderOffThread("))
        assertTrue(stage.contains("if (progress >= 1f) nc.drawRect(0f, 0f, w, h, grain)"))
        // R39: the stage no longer draws the hush and grain; the one call is the overlay's, to the ambient's reach.
        assertEquals("the stage calls it once, from the overlay", 1, Regex("""drawHushAndGrain\(c\.nativeCanvas""").findAll(stage).count())
        assertFalse("not from the Emblem's crisp layer", stage.contains("drawHushAndGrain(nc,"))
    }
}
