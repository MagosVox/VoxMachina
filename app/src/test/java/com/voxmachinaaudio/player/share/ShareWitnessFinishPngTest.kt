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

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.ui.graphics.toArgb
import com.voxmachinaaudio.player.ui.components.CogMetal
import com.voxmachinaaudio.player.ui.components.CogMetalRenderer
import com.voxmachinaaudio.player.ui.components.FarCogs
import com.voxmachinaaudio.player.ui.components.FilamentCogPainter
import com.voxmachinaaudio.player.ui.components.FilamentGeometry
import com.voxmachinaaudio.player.ui.components.LuminousLight
import com.voxmachinaaudio.player.ui.components.LuminousPalette
import com.voxmachinaaudio.player.ui.components.LuminousThreadColours
import com.voxmachinaaudio.player.ui.components.LuminousVariant
import com.voxmachinaaudio.player.widget.WidgetBlurHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Rite of the Shared Witness, G2: `ShareWitnessRenderer.finishPng(card, cover, backdrop)` and the Great Wheel backdrop it lays under
 * the card (lock G2.1, G2.3, G2.6; invariants I4 and G2-I8; proof "determinism", "through finishPng with the seam", "a 256 x 256
 * cover").
 *
 * HARNESS. A fully TRANSPARENT card through `finishPng` yields the backdrop itself (the card adds nothing), whatever the painter is
 * named; so the backdrop is read through the production entry. The backdrop is a pure function of (width, height, cover) and its
 * wheel follows `max(w, h)`, so the backdrop-internal proofs run at a small 270 x 480 card (9:16; the stage's own
 * `FilamentCogMetalTest` renders at 300). The ORACLES are built here from the lock's own recipe (G2.3) through the UNEDITED stage
 * painters (`CogMetalRenderer`, `FilamentGeometry`, `FilamentCogPainter`, `LuminousLight`, `LuminousPalette`,
 * `WidgetBlurHelper.prepare(maskCorners = false)`); each proof is RELATIVE (the production backdrop is closer to the oracle of the
 * rule than to the oracle of the named defect, over the pixels where the two oracles differ), so a harmless difference of paint
 * flags in the cover's stretch cannot fail it and the named defect cannot pass it.
 *
 * NAMED MUTANTS: B1 `selectVariant(FILAMENT_COG)` omitted (the kinematics carry two extra angles; two of the four far cogs drawn);
 * B2 any one far cog never drawn; B3 the palette eased, not snapped (`step` never called, or at a frame's dt); B4 randomness (a
 * seeded or unseeded thread, sparks or grain) in the backdrop; B5 a throwable from the backdrop escapes `finishPng`; B6 the
 * `CancellationException` swallowed; B7 the card not recycled on a path; B8 the cover recycled (the 256 px source that
 * `createScaledBitmap` returns as itself).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class ShareWitnessFinishPngTest {

    private val ground = ShareWitnessTestRender.GROUND
    private val w = 270
    private val h = 480

    private fun transparentCard(cw: Int = w, ch: Int = h): Bitmap =
        Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.TRANSPARENT) }

    private fun pixels(b: Bitmap): IntArray = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    private fun backdropOf(cover: Bitmap?, cw: Int = w, ch: Int = h): Bitmap =
        ShareWitnessTestRender.decode(ShareWitnessTestRender.finish(transparentCard(cw, ch), cover))

    private fun dist(a: Int, b: Int): Int =
        abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) + abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) + abs((a and 0xFF) - (b and 0xFF))

    // ---- the oracle: the lock's recipe, G2.3, through the unedited painters ----

    private fun stillLight(palette: IntArray?, snapped: Boolean, selectCog: Boolean = true): LuminousLight = LuminousLight().apply {
        if (selectCog) selectVariant(LuminousVariant.FILAMENT_COG)
        colours.setTargets(palette)
        if (snapped) colours.step(60f)
    }

    private fun paletteOf(cover: Bitmap?): IntArray? {
        if (cover == null) return null
        val small = Bitmap.createScaledBitmap(cover, 64, 64, true)
        val px = pixels(small)
        if (small !== cover) small.recycle()
        return LuminousPalette.fromPixels(px)
    }

    /** The lock's recipe; [veil] and [cogs] (both on by default, the rule) switch off the veil and the wheel for the veil pin. */
    private fun oracle(cover: Bitmap?, metal: CogMetal, light: LuminousLight, veil: Boolean = true, cogs: Boolean = true): IntArray {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(ground)
        if (cover != null) {
            val c256 = Bitmap.createScaledBitmap(cover, 256, 256, true)
            val base = WidgetBlurHelper.prepare(c256, 1, 1, maskCorners = false)
            c.drawBitmap(base, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
            // G2.4, the Regent's ruling "Add the veil" (named change to the reference picture): over the cover layer only, a
            // full-canvas fill of Ground at alpha 0.45, plain SRC_OVER, before the far cogs.
            if (veil) c.drawColor(androidx.compose.ui.graphics.Color(ground).copy(alpha = 0.45f).toArgb())
            base.recycle()
            if (c256 !== cover) c256.recycle()
        }
        val g = FilamentGeometry().apply { layout(w.toFloat(), h.toFloat(), SHARE_CARD_DENSITY) }
        if (cogs) {
            val painter = FilamentCogPainter()
            painter.drawFarCogs(c, g, metal, light, 1f)
            painter.drawCog(c, g, metal, light, 1f)
        }
        return pixels(out).also { out.recycle() }
    }

    /**
     * Over the pixels where [rule] and [defect] differ by at least 6 (of 765), the share of them at which [actual] is strictly
     * closer to [rule] than to [defect]; and how many such pixels there are.
     */
    private fun closerToRule(actual: IntArray, rule: IntArray, defect: IntArray): Pair<Double, Int> {
        var region = 0
        var closer = 0
        for (i in actual.indices) {
            if (dist(rule[i], defect[i]) < 6) continue
            region++
            if (dist(actual[i], rule[i]) < dist(actual[i], defect[i])) closer++
        }
        return (if (region == 0) 0.0 else closer.toDouble() / region) to region
    }

    // ---- determinism ----

    /**
     * TA1: the backdrop through `finishPng` (a transparent 540 x 960 card) twice for one vivid cover and twice with none; asserts
     *   each pair is pixel-identical (and the vivid and the bare backdrops differ, so the comparison is not of two blanks).
     * TA2: the same track shared twice gives the same picture.
     * TA3: G2.3 ("No thread, no blooms, no sparks, no grain, no randomness: the same cover and height always give the same
     *   backdrop", I4). BITE: B4.
     */
    @Test
    fun theBackdropIsPixelIdenticalTwiceForOneInput() {
        val cover = ShareWitnessTestRender.vividCover()
        val a = pixels(backdropOf(cover, 540, 960))
        val b = pixels(backdropOf(cover, 540, 960))
        assertArrayEquals("one vivid cover, two backdrops, pixel-identical", a, b)
        val n1 = pixels(backdropOf(null, 540, 960))
        val n2 = pixels(backdropOf(null, 540, 960))
        assertArrayEquals("no cover, two backdrops, pixel-identical", n1, n2)
        assertFalse("the vivid and the bare backdrops differ", a.contentEquals(n1))
    }

    // ---- all four far silhouettes ----

    /**
     * TA1: with no cover (the flat ground), for EACH far cog i of [FarCogs.COUNT]: the oracle with all four far cogs and the oracle
     *   with far cog i blanked (its silhouette replaced by an empty ALPHA_8 bitmap of the same size) are built from one
     *   `CogMetalRenderer.render(480)`; over the pixels where they differ (at least 30 of them), asserts the production backdrop is
     *   closer to the four-cog oracle at 95 % or more. Also the B1 oracle (no `selectVariant`, the Emblem's two extra angles) is
     *   checked to differ from the rule's, so the test is the named defect's.
     * TA2: the shared picture shows the four great cogs behind the wheel, as the Great Wheel stage does, none missing.
     * TA3: G2.3 ("calls `selectVariant(LuminousVariant.FILAMENT_COG)` (without it `kin` carries two extra angles and `drawFarCogs`
     *   silently draws two of the four far cogs)"); proof "all four far silhouettes are painted". BITE: B1 fails cogs 2 and 3; B2
     *   fails its cog.
     */
    @Test
    fun allFourFarSilhouettesArePainted() {
        val metal = runBlocking { CogMetalRenderer.render(maxOf(w, h).toFloat()) }
        try {
            assertEquals("the metal carries every far cog", FarCogs.COUNT, metal.far.size)
            val actual = pixels(backdropOf(null))
            val light = stillLight(null, snapped = true)
            val rule = oracle(null, metal, light)
            val b1 = oracle(null, metal, stillLight(null, snapped = true, selectCog = false))
            assertFalse("the B1 oracle (two far cogs) differs from the rule's", b1.contentEquals(rule))
            val report = StringBuilder()
            for (i in 0 until FarCogs.COUNT) {
                val blank = Bitmap.createBitmap(metal.far[i].width, metal.far[i].height, Bitmap.Config.ALPHA_8)
                val without = CogMetal(metal.long, metal.side, metal.sil, metal.rim, Array(metal.far.size) { j -> if (j == i) blank else metal.far[j] })
                val defect = oracle(null, without, light)
                blank.recycle()
                val (share, region) = closerToRule(actual, rule, defect)
                report.append("far cog $i: $region px differ, production closer to the four-cog oracle at ${"%.3f".format(share)}\n")
                assertTrue("far cog $i leaves a visible trace in the oracle ($region px)\n$report", region >= 30)
                assertTrue("far cog $i is painted (closer at $share)\n$report", share >= 0.95)
            }
            println("FAR_COGS_REPORT\n$report")
        } finally {
            metal.recycle()
        }
    }

    // ---- the palette, snapped ----

    /**
     * TA1: the snap's arithmetic on the unedited `LuminousThreadColours`: after `setTargets(p)` and one `step(60f)`, `mix(0, 1)` and
     *   `mix(1, 1)` are exactly p's lo and hi (the colours equal their targets), where `setTargets` alone leaves the defaults.
     * TA2: none (the premise of the next test). TA3: G2.3 ("at dt 60 the easing factor is exactly 1.0f, so the colours equal their
     *   targets"). BITE: an easing factor below 1 leaves the colours short of the targets.
     */
    @Test
    fun oneStepOfSixtySecondsLandsTheColoursOnTheirTargets() {
        val p = intArrayOf(20, 90, 250, 200, 220, 255)
        val c = LuminousThreadColours()
        c.setTargets(p)
        assertEquals("before the step the defaults stand", Color.rgb(232, 160, 74), c.mix(0f, 1f))
        c.step(60f)
        assertEquals("lo equals its target", Color.rgb(20, 90, 250), c.mix(0f, 1f))
        assertEquals("hi equals its target", Color.rgb(200, 220, 255), c.mix(1f, 1f))
    }

    /**
     * TA1: a solid vivid blue cover (far from the default amber; uniform, so its blurred, stretched base is the same whatever the
     *   stretch's paint flags): its palette from `LuminousPalette.fromPixels` over a 64 px copy is not null; over the pixels where
     *   the oracle with the SNAPPED palette and the oracle with the palette set but never stepped (the defaults; a frame's dt
     *   eases less than 2 % of the way) differ (the rim light, at least 30 px), asserts the production backdrop is closer to the
     *   snapped oracle at 95 % or more.
     * TA2: the wheel's rim on the shared picture takes the cover's colour, as the stage's does once it has settled.
     * TA3: G2.3 ("sets the palette with `colours.setTargets(palette)` then `colours.step(60f)` once ... never ticks it");
     *   proof "the palette is snapped (the colours equal their targets)". BITE: B3.
     */
    @Test
    fun thePaletteIsSnappedToTheCover() {
        val cover = ShareWitnessTestRender.solidCover(Color.rgb(20, 70, 255))
        val palette = paletteOf(cover)
        assertNotNull("the blue cover has a vivid hue (a palette)", palette)
        val metal = runBlocking { CogMetalRenderer.render(maxOf(w, h).toFloat()) }
        try {
            val actual = pixels(backdropOf(cover))
            val snapped = oracle(cover, metal, stillLight(palette, snapped = true))
            val eased = oracle(cover, metal, stillLight(palette, snapped = false))
            val (share, region) = closerToRule(actual, snapped, eased)
            println("PALETTE_REPORT palette=${palette!!.toList()} region=$region px closer-to-snapped=${"%.3f".format(share)}")
            assertTrue("the snapped and the unstepped palettes differ visibly on the rim ($region px)", region >= 30)
            assertTrue("the production rim follows the snapped palette (closer at $share over $region px)", share >= 0.95)
            assertFalse("the cover is never recycled", cover.isRecycled)
        } finally {
            metal.recycle()
        }
    }

    // ---- the veil, exactly ----

    /** One channel of [top] at [alpha] (of 255) over the opaque [under], src-over, rounded. */
    private fun over(top: Int, alpha: Int, under: Int, shift: Int): Int =
        Math.round((((top shr shift) and 0xFF) * alpha + ((under shr shift) and 0xFF) * (255 - alpha)) / 255f)

    private fun overArgb(alpha: Int, under: Int): Int =
        (0xFF shl 24) or (over(ground, alpha, under, 16) shl 16) or (over(ground, alpha, under, 8) shl 8) or over(ground, alpha, under, 0)

    private fun maxChannelDiff(a: Int, b: Int): Int = maxOf(
        abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)), abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)), abs((a and 0xFF) - (b and 0xFF)),
    )

    /**
     * TA1: a uniform near-white cover; from the oracle with the wheel off and the veil off, the lit cover layer per pixel (the
     *   blurred, darkened, stretched cover over Ground); the expected pixel is Ground at alpha 115 (`0.45f` as `toArgb` rounds it)
     *   src-over that layer, computed by hand. Over the pixels the wheel does not reach (the oracle with the wheel and without it
     *   are equal there; at least 500 of them), asserts the production backdrop is within 1 per channel of the expected pixel,
     *   and that the same arithmetic at alpha 102 (0.40) and 128 (0.50) misses by more than 1 somewhere (so the pin resolves the
     *   veil's alpha). Then with no cover: over the pixels the wheel does not reach, asserts the backdrop is exactly Ground (no
     *   cover layer). A Ground veil over opaque Ground is Ground, so whether the veil is drawn without a cover is not observable in
     *   pixels and is not pinned here.
     * TA2: behind the card the cover glows at the Regent's ember level, never brighter, and a track with no art shows the plain dark
     *   ground.
     * TA3: G2.4, the Regent's ruling "Add the veil" (Ground at alpha 0.45, plain SRC_OVER over the cover layer only, before the far
     *   cogs; no veil when there is no cover). BITE: the veil omitted, at another alpha (resolved to about 0.44..0.46 by the ±1
     *   bound), or drawn under the cover; a cover layer drawn with no cover.
     */
    @Test
    fun theVeilIsGroundAtAlpha045OverTheCoverAndTheGroundIsPlainWithoutOne() {
        val veilAlpha = androidx.compose.ui.graphics.Color(ground).copy(alpha = 0.45f).toArgb() ushr 24
        assertEquals("0.45f is drawn as alpha 115 of 255", 115, veilAlpha)
        val metal = runBlocking { CogMetalRenderer.render(maxOf(w, h).toFloat()) }
        try {
            // With a cover.
            val cover = ShareWitnessTestRender.solidCover(Color.rgb(250, 245, 240))
            val palette = paletteOf(cover)
            val light = stillLight(palette, snapped = true)
            val layer = oracle(cover, metal, light, veil = false, cogs = false)
            val bare = oracle(cover, metal, light, veil = true, cogs = false)
            val full = oracle(cover, metal, light, veil = true, cogs = true)
            val actual = pixels(backdropOf(cover))
            var region = 0
            var worst = 0
            var worstAt = -1
            var resolves40 = 0
            var resolves50 = 0
            for (i in actual.indices) {
                if (full[i] != bare[i]) continue
                region++
                val d = maxChannelDiff(actual[i], overArgb(veilAlpha, layer[i]))
                if (d > worst) { worst = d; worstAt = i }
                resolves40 = maxOf(resolves40, maxChannelDiff(overArgb(102, layer[i]), overArgb(veilAlpha, layer[i])))
                resolves50 = maxOf(resolves50, maxChannelDiff(overArgb(128, layer[i]), overArgb(veilAlpha, layer[i])))
            }
            val probe = (h / 2) * w + w / 2
            println(
                "VEIL_REPORT cover-layer(centre)=#%08X expected(centre)=#%08X region=%d px worst=%d at %d alpha-0.40 miss=%d alpha-0.50 miss=%d"
                    .format(layer[probe], overArgb(veilAlpha, layer[probe]), region, worst, worstAt, resolves40, resolves50),
            )
            assertTrue("the wheel leaves at least 500 px of plain veiled cover ($region)", region >= 500)
            assertTrue("alpha 0.40 is resolvable by the ±1 pin (misses by $resolves40)", resolves40 > 1)
            assertTrue("alpha 0.50 is resolvable by the ±1 pin (misses by $resolves50)", resolves50 > 1)
            if (worst > 1) {
                fail(
                    "the veil is not Ground at 0.45 src-over the cover: at (%d, %d) got #%08X, expected #%08X (cover layer #%08X)"
                        .format(worstAt % w, worstAt / w, actual[worstAt], overArgb(veilAlpha, layer[worstAt]), layer[worstAt]),
                )
            }

            // With no cover: no layer, no veil, the plain Ground wherever the wheel does not reach.
            val nullLight = stillLight(null, snapped = true)
            val nullBare = oracle(null, metal, nullLight, cogs = false)
            val nullFull = oracle(null, metal, nullLight)
            val nullActual = pixels(backdropOf(null))
            var nullRegion = 0
            for (i in nullActual.indices) {
                if (nullFull[i] != nullBare[i]) continue
                nullRegion++
                if (nullActual[i] != ground) {
                    fail("no cover: (%d, %d) = #%08X, expected the plain Ground #%08X".format(i % w, i / w, nullActual[i], ground))
                }
            }
            assertTrue("no cover: the wheel leaves at least 500 px of plain Ground ($nullRegion)", nullRegion >= 500)
        } finally {
            metal.recycle()
        }
    }

    // ---- finishPng's failure paths (the backdrop seam) ----

    /** A small card: transparent, with an opaque red 10 x 10 square at (20, 30). */
    private fun markedCard(): Bitmap = transparentCard(64, 96).also { b ->
        Canvas(b).drawRect(Rect(20, 30, 30, 40), Paint().apply { color = Color.RED })
    }

    private fun assertCardOverGround(png: ByteArray) {
        val out = ShareWitnessTestRender.decode(png)
        assertEquals(64, out.width)
        assertEquals(96, out.height)
        val px = pixels(out)
        for (y in 0 until 96) for (x in 0 until 64) {
            val expected = if (x in 20 until 30 && y in 30 until 40) Color.RED else ground
            val got = px[y * 64 + x]
            if (got != expected) fail("($x, $y) = #%08X, expected #%08X (the card over the opaque Ground)".format(got, expected))
        }
    }

    /**
     * TA1: `finishPng` with a backdrop that throws an `IllegalStateException`, then one that throws an `OutOfMemoryError`; asserts
     *   each returns a PNG equal, pixel for pixel, to the card over the opaque `Ground` (the red square kept, every other pixel
     *   0xFF06070A), and the card is recycled.
     * TA2: if the wheel cannot be drawn, the card is still saved, on its plain dark ground, and "saved" is said.
     * TA3: G2.6 ("any throwable from the backdrop except `CancellationException` ... takes the plain path,
     *   `Canvas(card).drawColor(Ground, PorterDuff.Mode.DST_OVER)` ... The backdrop never makes a card unshareable"); G2-I8;
     *   G2.1 (finishPng recycles the card in `finally`). BITE: B5 (the throw escapes), an Error not caught (a catch of Exception
     *   only), a plain path that leaves the ground transparent, B7.
     */
    @Test
    fun aThrowingBackdropGivesTheCardOverTheOpaqueGround() {
        for (failure in listOf<Throwable>(IllegalStateException("backdrop failed"), OutOfMemoryError("backdrop too large"))) {
            val card = markedCard()
            val png = runBlocking { ShareWitnessRenderer.finishPng(card, null, backdrop = { _, _, _ -> throw failure }) }
            assertCardOverGround(png)
            assertTrue("the card is recycled after a ${failure::class.simpleName}", card.isRecycled)
        }
    }

    /**
     * TA1: `finishPng` with a backdrop that throws `CancellationException`; asserts the same `CancellationException` reaches the
     *   caller (no PNG), and the card is recycled.
     * TA2: a craft abandoned because the app's state was torn down writes nothing and says nothing.
     * TA3: G2.6 ("except `CancellationException` (rethrown, never swallowed)"); G2.1 (recycled in `finally`, cancellation
     *   included). BITE: B6 (a catch of Throwable that saves the plain card), B7.
     */
    @Test
    fun aCancellationFromTheBackdropPropagates() {
        val card = markedCard()
        val ce = CancellationException("the view model was cleared")
        try {
            runBlocking { ShareWitnessRenderer.finishPng(card, null, backdrop = { _, _, _ -> throw ce }) }
            fail("finishPng returned a PNG after the backdrop was cancelled")
        } catch (e: CancellationException) {
            assertTrue("the backdrop's own CancellationException propagates (got $e)", e === ce || e.cause === ce || e.message == ce.message)
        }
        assertTrue("the card is recycled on cancellation", card.isRecycled)
    }

    /**
     * TA1: `finishPng` started on a worker with a backdrop that suspends until cancelled; once it has entered the backdrop the
     *   caller's job is cancelled; asserts the job ends cancelled (no PNG) within 5 s and the card is recycled.
     * TA2: a cleared view model stops the card's finishing; nothing is saved and no memory is held.
     * TA3: G2.1 ("`CogMetalRenderer.render` is passed `{ ensureActive() }` so a cleared view model stops the render";
     *   "finishPng owns it from entry and recycles it in `finally` (success, encode failure, cancellation)"). BITE: B6, B7.
     */
    @Test
    fun aFinishCancelledInTheBackdropEndsCancelledAndRecyclesTheCard() = runBlocking {
        val card = markedCard()
        val entered = CountDownLatch(1)
        val job = async(Dispatchers.Default, start = CoroutineStart.DEFAULT) {
            ShareWitnessRenderer.finishPng(card, null, backdrop = { _, _, _ -> entered.countDown(); awaitCancellation() })
        }
        assertTrue("the backdrop was entered", entered.await(5, TimeUnit.SECONDS))
        job.cancel()
        try {
            job.await()
            fail("a cancelled finish returned a PNG")
        } catch (_: CancellationException) {
        }
        assertTrue("the card is recycled", card.isRecycled)
    }

    /**
     * TA1: the default backdrop over a transparent card with a cover of exactly 256 x 256 (`createScaledBitmap` then returns the
     *   source itself); asserts the cover is not recycled after the card is struck, is still drawable (drawn into a canvas) and its
     *   pixels are unchanged; the card is recycled.
     * TA2: sharing never breaks the cover art the player is showing.
     * TA3: G2.3 ("the cover base only when it is not the cover itself (`base !== cover`: `createScaledBitmap` returns its source when
     *   the size already matches)"; "The cover is never recycled"). BITE: B8.
     */
    @Test
    fun aCoverOfExactly256PxIsStillDrawableAfterTheCardIsStruck() {
        val cover = ShareWitnessTestRender.vividCover(256)
        val before = pixels(cover)
        val card = transparentCard()
        ShareWitnessTestRender.finish(card, cover)
        assertTrue("the card is recycled on success", card.isRecycled)
        assertFalse("the 256 px cover is never recycled", cover.isRecycled)
        assertArrayEquals("the cover's pixels are untouched", before, pixels(cover))
        val probe = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        Canvas(probe).drawBitmap(cover, 0f, 0f, null)   // throws on a recycled bitmap
        assertEquals("the cover still draws", cover.getPixel(128, 128), probe.getPixel(128, 128))
    }

    /**
     * TA1: the default backdrop over a transparent card with a fully transparent cover, with a partly transparent cover, and with
     *   none; asserts every pixel of each finished PNG is alpha 255.
     * TA2: a cover with transparency never makes holes in the shared picture.
     * TA3: G2-I8 ("every exported PNG is opaque, every pixel alpha 255"); G2.2 ("the composite always ends on `Ground`, so a
     *   transparent cover or any gap in the backdrop never reaches the file"). BITE: a backdrop that starts from the cover
     *   instead of Ground leaves alpha-0 pixels.
     */
    @Test
    fun theBackdropIsOpaqueWithATransparentCoverAndWithNone() {
        for ((label, cover) in listOf(
            "transparent cover" to ShareWitnessTestRender.transparentCover(),
            "partly transparent cover" to ShareWitnessTestRender.partlyTransparentCover(),
            "no cover" to null,
        )) {
            val offender = ShareWitnessTestRender.firstNonOpaque(backdropOf(cover))
            assertEquals("$label: every pixel alpha 255", null, offender)
        }
    }
}
