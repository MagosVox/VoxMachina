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

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import com.voxmachinaaudio.player.data.lyrics.MainSource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CancellationException
import kotlin.random.Random

/**
 * Rite of the Luminous Immersion, G4b (V4, V5, V7, V8) -- the Filament and Cog's prerendered metal and the renderer's
 * draw calls, RUN under Robolectric (Bitmaps and a Canvas that records what it is asked to draw). A small cog keeps the
 * render quick. Pixels are not asserted (Robolectric's legacy graphics rasterises no paths): what is asserted is what
 * the renderer ASKS the canvas for, and the lifecycle of what it holds.
 *
 * TA2: the near cog is rendered once per size and freed when swapped out; a frame turns it and tints it with a paint
 * write, never a new bitmap or paint; nothing is drawn from a released set (the swap's brief absence of the rings is
 * the same guard). TA3: V4, V5, V8. NOT covered: the pixels, the main-thread race between a recorded frame and a
 * recycle, the real memory (a device matter).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FilamentCogMetalTest {

    /** A canvas that records the draw calls the cog's painters make (the real shadow does the rest). */
    private class RecordingCanvas : Canvas() {
        class Blit(val bitmap: Bitmap, val paint: Paint?)

        val blits = ArrayList<Blit>()
        val rotations = ArrayList<Float>()
        val translations = ArrayList<FloatArray>()
        val scales = ArrayList<FloatArray>()
        val rects = ArrayList<FloatArray>()
        var circles = 0
        var paths = 0
        var saves = 0
        var restores = 0

        override fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) { blits.add(Blit(bitmap, paint)) }
        override fun rotate(degrees: Float) { rotations.add(degrees) }
        override fun translate(dx: Float, dy: Float) { translations.add(floatArrayOf(dx, dy)) }
        override fun scale(sx: Float, sy: Float) { scales.add(floatArrayOf(sx, sy)) }
        override fun save(): Int = ++saves
        override fun restore() { restores++ }
        override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) { circles++ }
        override fun drawRect(left: Float, top: Float, right: Float, bottom: Float, paint: Paint) { rects.add(floatArrayOf(left, top, right, bottom)) }
        override fun drawPath(path: Path, paint: Paint) { paths++ }
    }

    private fun renderer(w: Float = 300f, h: Float = 200f, seed: Int = 1) = FilamentCogRenderer(Random(seed)).also { it.layout(w, h, 1f, 0f) }

    private fun FilamentCogRenderer.heldMetal(): CogMetal? =
        FilamentCogRenderer::class.java.getDeclaredField("metal").also { it.isAccessible = true }.get(this) as CogMetal?

    /**
     * TA1 (V4): a render for a stage of long side 300 returns a set stamped with that size, a stored side of
     *   ceil((2 * 0.49 * 300 + 0.08 * 300) / 4) = 80 pixels for both layers (the storage is 1/4), the rim as an ALPHA_8
     *   mask (so its paint colour IS the tint); not released; `recycle()` frees both bitmaps and marks it released, and a
     *   second `recycle()` is harmless.
     */
    @Test
    fun aRenderedSetCarriesItsSizeAndRecycleReleasesBothLayers() {
        assertEquals(4, CogMetal.K)
        val m = runBlocking { CogMetalRenderer.render(300f) }
        assertEquals(300f, m.long, 0f)
        assertEquals(80, m.side)
        assertEquals(80, m.sil.width); assertEquals(80, m.sil.height)
        assertEquals(80, m.rim.width); assertEquals(80, m.rim.height)
        assertEquals(Bitmap.Config.ALPHA_8, m.rim.config)
        assertFalse(m.released)
        assertFalse(m.sil.isRecycled); assertFalse(m.rim.isRecycled)
        m.recycle()
        assertTrue(m.released)
        assertTrue(m.sil.isRecycled); assertTrue(m.rim.isRecycled)
        m.recycle()
        assertTrue(m.released)
    }

    /**
     * TA1 (V4): a superseded render (its `ensureActive` throws) stops at the checkpoint and propagates the cancellation;
     *   each phase boundary is a checkpoint (three on a full render: after the silhouette is drawn, after its blur, after
     *   the rim's light is cut), and every one of them stops it. The catch frees the partial set (pinned below).
     */
    @Test
    fun aSupersededRenderStopsAtItsNextCheckpoint() {
        var calls = 0
        runBlocking { CogMetalRenderer.render(300f) { calls++ } }
        assertTrue("a checkpoint between each phase, and one a far cog (R69): $calls", calls >= 3 + FarCogs.COUNT)
        for (stopAt in 1..calls) {
            var n = 0
            var stopped = false
            runBlocking {
                try {
                    CogMetalRenderer.render(300f) { if (++n == stopAt) throw CancellationException("superseded") }
                } catch (e: CancellationException) {
                    stopped = true
                }
            }
            assertTrue("the render must stop at checkpoint $stopAt", stopped)
            assertEquals(stopAt, n)
        }
    }

    /**
     * TA1 (V4, structural): the render's catch frees the silhouette and the rim's working bitmap it had built before it
     *   rethrows; the unblurred rim is recycled once extracted to its mask; the blur's radius is a function of the stage's
     *   long side alone (FIXED: no light, glow or time enters the render), and the render runs off the main thread.
     */
    @Test
    fun theCancelledRenderFreesItsPartialSet_andTheBlurIsFixed() {
        val src = MainSource.read("ui/components/LuminousFilamentCog.kt").replace("\r\n", "\n")
        val catchBlock = src.substringAfter("} catch (e: Throwable) {").substringBefore("throw e")
        assertTrue(catchBlock.contains("sil?.recycle()") && catchBlock.contains("rimArgb?.recycle()"))
        val render = src.substringAfter("suspend fun render(long: Float, ensureActive: () -> Unit = {}): CogMetal {").substringBefore("internal class CogSparkThrower(")
            .lines().filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") && !it.trim().startsWith("/**") }.joinToString("\n")
        assertTrue("the working rim is freed after its mask is taken", render.contains("edgeBitmap.recycle()"))
        assertEquals("one fixed radius from the long side", 1, Regex("""val radius = stackRadius\(long \* 0\.011f / k\)""").findAll(render).count())
        assertFalse("the render reads no light", render.contains("light") || render.contains("glow") || render.contains("ballistics"))
        assertTrue("off the main thread, through the one helper", src.contains("prerenderOffThread({ began != epoch }, { it.recycle() }) {") && src.contains("CogMetalRenderer.render(long) { ensureActive() }"))
        assertTrue("the helper runs on the default dispatcher", MainSource.read("ui/components/LuminousStage.kt").contains("withContext(Dispatchers.Default) { out = render() }"))
    }

    /**
     * TA1 (V4): the renderer prerenders ONCE per size: a first `layout` reports a change (the stage bumps its stamp and
     *   prerenders), the same size again reports none, a new size or density does; before a layout `prerender` renders
     *   nothing; after one the set is held at the stage's long side; a second prerender (a resize) swaps the new set in and
     *   RECYCLES the replaced one; `release()` (the swap out, or the dispose) recycles the held set and forgets it.
     */
    @Test
    fun theRendererPrerendersOncePerSize_replacesAndReleases() {
        val unlaid = FilamentCogRenderer(Random(1))
        runBlocking { unlaid.prerender() }
        assertNull("nothing to render before a layout", unlaid.heldMetal())

        val r = FilamentCogRenderer(Random(1))
        assertTrue(r.layout(300f, 200f, 1f, 0f))
        assertFalse("the same size is not a change", r.layout(300f, 200f, 1f, 0f))
        // R44 cure (was: any height change): the metal depends on the long side and the density, so a height-only change
        // that keeps the long side (300) is NOT one; the long side moving (below, 300 to 400) is.
        assertFalse("a height-only change keeps the metal's inputs", r.layout(300f, 220f, 1f, 0f))
        assertTrue("a new density is a change", r.layout(300f, 220f, 2f, 0f))
        assertFalse(r.layout(300f, 220f, 2f, 0f))
        runBlocking { r.prerender() }
        val first = r.heldMetal()
        assertNotNull(first)
        assertEquals(300f, first!!.long, 0f)
        assertFalse(first.released)
        assertTrue("a new long side is a change", r.layout(400f, 220f, 2f, 0f))
        runBlocking { r.prerender() }
        val second = r.heldMetal()!!
        assertEquals(400f, second.long, 0f)
        assertTrue("the replaced set is recycled", first.released && first.sil.isRecycled && first.rim.isRecycled)
        assertFalse(second.released)
        r.release()
        assertTrue("the swap out frees the held set", second.released && second.sil.isRecycled && second.rim.isRecycled)
        assertNull(r.heldMetal())
        r.release()
    }

    /**
     * TA1 (V4, V5, V7): a frame draws the cog as the foundation's angle and the light's colour say, and builds nothing:
     *   nothing before its first prerender lands and nothing after a release (the swap-back's brief absence is this guard);
     *   with a set, ONE save around two blits: the silhouette then the rim, translated to the stage's centre, rotated by
     *   the cog instance's own angle, scaled by K; the rim's paint is the SAME Paint object frame after frame, its colour
     *   the thread's mix at `0.45 + 0.55 * min(1, glow * 1.4)` (so a louder passage re-tints it by a colour write and
     *   nothing else), and the bitmaps drawn are the held set's; a set rendered for another long side is scaled by the
     *   ratio until the new one lands.
     */
    @Test
    fun aFrameTurnsAndTintsTheCogWithAPaintWrite() {
        val light = LuminousLight()
        light.selectVariant(LuminousVariant.FILAMENT_COG)
        val r = renderer(300f, 200f)
        val none = RecordingCanvas()
        r.drawCog(none, light)
        assertEquals("nothing before the first prerender lands", 0, none.blits.size)

        runBlocking { r.prerender() }
        val held = r.heldMetal()!!
        light.kin.nudgeRings(37f)
        assertEquals(37f, light.kin.angle, 0f)
        val a = RecordingCanvas()
        r.drawCog(a, light)
        assertEquals(2, a.blits.size)
        assertSame(held.sil, a.blits[0].bitmap)
        assertSame(held.rim, a.blits[1].bitmap)
        assertEquals(1, a.saves); assertEquals(1, a.restores)
        assertEquals(listOf(150f, 100f), a.translations.single().toList())
        assertEquals(listOf(37f), a.rotations)
        assertEquals(listOf(4f, 4f), a.scales.single().toList())
        val rimPaint = a.blits[1].paint!!
        assertEquals(light.colours.mix(light.ballistics.warmth, 0.45f), rimPaint.color)

        repeat(2000) { light.ballistics.step(0.001f, 1f, 0.5f) }
        assertTrue("louder: ${light.ballistics.glow}", light.ballistics.glow > 0.9f)
        light.kin.nudgeRings(10f)
        val b = RecordingCanvas()
        r.drawCog(b, light)
        assertSame("the same paint, written again", rimPaint, b.blits[1].paint)
        assertSame(a.blits[0].paint, b.blits[0].paint)
        assertEquals(light.colours.mix(light.ballistics.warmth, 0.45f + 0.55f * 1f), rimPaint.color)
        assertEquals(listOf(47f), b.rotations)

        // The stage grows: the old set is scaled by the ratio until the new one lands.
        r.layout(600f, 400f, 1f, 0f)
        val scaled = RecordingCanvas()
        r.drawCog(scaled, light)
        assertEquals(listOf(8f, 8f), scaled.scales.single().toList())

        r.release()
        val gone = RecordingCanvas()
        r.drawCog(gone, light)
        assertEquals("nothing is drawn from a released set", 0, gone.blits.size)
    }

    /**
     * TA1 (V5, V8): the embers are one soft disc each, one save and restore per disc, none when there are none, at most
     *   the thrower's cap (160) discs in a frame. (R55: the thread's sides are faded in the worker's sprites; no rect is drawn.)
     */
    @Test
    fun theEmbersAreOneDiscEach() {
        val light = LuminousLight()
        val r = renderer(300f, 200f)
        val empty = RecordingCanvas()
        r.drawSparks(empty, light)
        assertEquals(0, empty.circles)
        for (i in 0 until 5) light.kin.sparks.emit(10f * i, 20f, 0f, 0f, 1f - 0.1f * i, 1.5f, 6f)
        val c = RecordingCanvas()
        r.drawSparks(c, light)
        assertEquals(5, c.circles)
        assertEquals(5, c.saves); assertEquals(5, c.restores)
        assertEquals(160, CogSparkThrower.MAX_SPARKS)
    }

    /**
     * TA1 (R13, behavioural, on the renderers the stage swaps between): the OUTGOING renderer keeps drawing its metal while
     *   the incoming one is prerendered, and is released only afterwards. Emblem displayed and rendered; the cog is fitted
     *   and prerendered (the stage's pre-warm); until it has landed the Emblem still draws its rings (the same blits as
     *   before, none lost); the cog's set is then held and drawable; only then does the flip happen and the Emblem's
     *   `release()` runs, after which it draws nothing and the cog draws its two blits. Swapping back is the same dance the
     *   other way, with the cog released after the Emblem has landed: the rings are never absent.
     */
    @Test
    fun theOutgoingRendererKeepsDrawingUntilTheIncomingSetHasLanded() {
        val light = LuminousLight()
        val emblem = EmblemRenderer(Random(1))
        val cog = FilamentCogRenderer(Random(2))
        emblem.layout(200f, 100f, 1f, 5f)
        runBlocking { emblem.prerender() }
        val before = RecordingCanvas()
        emblem.drawMetal(before, light)
        assertTrue(before.blits.size >= 5)

        // Pre-warm: the incoming is fitted and prerendered while the Emblem is still the displayed renderer.
        cog.layout(200f, 100f, 1f, 5f)
        assertNull("nothing yet", cog.heldMetal())
        val duringFit = RecordingCanvas()
        emblem.drawMetal(duringFit, light)
        assertEquals("the outgoing draws while the incoming is only fitted", before.blits.size, duringFit.blits.size)
        runBlocking { cog.prerender() }
        assertNotNull("landed", cog.heldMetal())
        val afterLanding = RecordingCanvas()
        emblem.drawMetal(afterLanding, light)
        assertEquals("the outgoing still draws the moment the incoming has landed (the flip has not happened)", before.blits.size, afterLanding.blits.size)
        val cogDraw = RecordingCanvas()
        cog.drawCog(cogDraw, light)
        assertEquals("and the incoming is ready to draw at once", 2, cogDraw.blits.size)

        // The flip, then the release of the outgoing.
        emblem.release()
        val gone = RecordingCanvas()
        emblem.drawMetal(gone, light)
        assertEquals(0, gone.blits.size)

        // Back again: Emblem pre-warmed while the cog is displayed, the cog released after.
        runBlocking { emblem.prerender() }
        val cogStill = RecordingCanvas()
        cog.drawCog(cogStill, light)
        assertEquals("the cog draws until the Emblem has landed", 2, cogStill.blits.size)
        cog.release()
        val back = RecordingCanvas()
        emblem.drawMetal(back, light)
        assertEquals(before.blits.size, back.blits.size)
        emblem.release()
    }

    /**
     * TA1 (R13 + epoch): a render begun BEFORE `release()` must not install its set afterwards, for either renderer: begin
     *   `prerender()` (it is suspended on the worker with its epoch taken), release the renderer, let the render finish: the
     *   renderer holds nothing and draws nothing (the set was freed). A render begun AFTER the release installs normally.
     */
    @Test
    fun aRenderBegunBeforeReleaseDoesNotInstallItsSet() {
        for (which in listOf("cog", "emblem")) {
            val r: StageRenderer = if (which == "cog") renderer(300f, 200f) else EmblemRenderer(Random(1)).also { it.layout(200f, 100f, 1f, 5f) }
            fun held(): Any? = when (r) {
                is FilamentCogRenderer -> r.heldMetal()
                is EmblemRenderer -> EmblemRenderer::class.java.getDeclaredField("metal").also { it.isAccessible = true }.get(r)
                else -> null
            }
            runBlocking {
                val job = launch(start = CoroutineStart.UNDISPATCHED) { r.prerender() }   // runs to its first suspension: the epoch is taken
                r.release()
                job.join()
            }
            assertNull("$which: the stale set is not installed", held())
            runBlocking { r.prerender() }
            assertNotNull("$which: a render begun after the release installs", held())
            r.release()
            assertNull(held())
        }
    }

    /**
     * TA1 (R13, `prerenderOffThread`): a normal return gives the set and frees nothing; `stale()` true frees the set (once)
     *   and returns null; a cancel DURING the render (before it has a set) rethrows and frees nothing; a cancel that lands
     *   AFTER `render` returns (the caller is cancelled from inside the render just before it returns) frees the finished
     *   set exactly once and rethrows; a render that fails with a RuntimeException (G3) is dropped: null is returned, nothing is freed that was never built, and the gate stays usable.
     */
    @Test
    fun prerenderOffThreadReturnsFreesAndRethrows() {
        val freed = ArrayList<String>()
        fun free(s: String) { freed.add(s) }

        assertEquals("set", runBlocking { prerenderOffThread({ false }, ::free) { "set" } })
        assertTrue(freed.isEmpty())

        assertNull(runBlocking { prerenderOffThread({ true }, ::free) { "stale" } })
        assertEquals(listOf("stale"), freed)
        freed.clear()

        runBlocking {
            lateinit var caller: Job
            var cancelled = false
            caller = launch {
                try {
                    prerenderOffThread({ false }, ::free) {
                        caller.cancel()
                        ensureActive()   // cancelled during the render, before there is a set
                        "never"
                    }
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            }
            caller.join()
            assertTrue("rethrown", cancelled && caller.isCancelled)
        }
        assertTrue("nothing was built, nothing is freed: $freed", freed.isEmpty())

        runBlocking {
            lateinit var caller: Job
            var cancelled = false
            caller = launch {
                try {
                    prerenderOffThread({ false }, ::free) {
                        caller.cancel()   // the cancel lands as the render returns its finished set
                        "finished"
                    }
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            }
            caller.join()
            assertTrue("rethrown", cancelled && caller.isCancelled)
        }
        assertEquals("the finished set is freed exactly once", listOf("finished"), freed)
        freed.clear()

        // G3: a RuntimeException from the render is a dropped render, not a crash: null, nothing was built so nothing is freed, and
        // the gate is usable afterwards (twice: the fault is logged once, and a second one is dropped the same way).
        repeat(2) {
            val dropped = runBlocking { prerenderOffThread<String>({ false }, ::free) { throw IllegalStateException("boom") } }
            assertNull("a faulted render returns null", dropped)
            assertTrue("nothing was built, nothing is freed: $freed", freed.isEmpty())
        }
        assertEquals("the gate is usable after a fault", "after", runBlocking { prerenderOffThread({ false }, ::free) { "after" } })
        // Cancellation is a RuntimeException too, and is still rethrown (its catch comes first): it is not swallowed as a fault.
        runBlocking {
            lateinit var caller: Job
            var cancelled = false
            caller = launch {
                try {
                    prerenderOffThread<String>({ false }, ::free) {
                        caller.cancel()
                        ensureActive()
                        "never"
                    }
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            }
            caller.join()
            assertTrue("cancellation still propagates", cancelled)
        }
        assertTrue(freed.isEmpty())
    }

    /**
     * TA1 (R13, behavioural): a renderer whose `prerender()` is cancelled while its render is on the worker (the pending
     *   swap was reversed, or the size changed) holds NO set afterwards and its previous set, if any, is untouched.
     */
    @Test
    fun aCancelledPrerenderLeavesTheRendererHoldingNothingNew() {
        val r = renderer(300f, 200f)
        runBlocking { r.prerender() }
        val held = r.heldMetal()!!
        runBlocking {
            val job = launch(start = CoroutineStart.UNDISPATCHED) { r.prerender() }
            job.cancel()
            job.join()
        }
        assertSame("the previous set stays", held, r.heldMetal())
        assertFalse(held.released)
        r.release()
    }

}
