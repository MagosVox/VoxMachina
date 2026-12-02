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
import com.voxmachinaaudio.player.ui.components.CogMetal
import com.voxmachinaaudio.player.ui.components.CogMetalRenderer
import com.voxmachinaaudio.player.ui.components.FarCogs
import com.voxmachinaaudio.player.ui.components.FilamentGeometry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.max

/**
 * Rite of the Kindred Seal Amendment B: the gear train's layout, pinned without a page (nothing else pins it).
 *
 * TA1 (what tested): `SanctumGearTrain.draw` onto a canvas that logs the translates it makes. (1) The gear centres: gear k
 *   stands at y = 1620 + k x pitch (pitch about 2603.6, the rims' mesh distance less the sideways offset) and at x = the page
 *   centre, then +1393, centre, -1393 for k = 0, 1, 2, 3 and so on. (2) The far cogs are drawn only on the centred (even k)
 *   gears, all before any near cog. (3) The cull distance REACH reaches at least as far as the far cogs and the frame are drawn
 *   (read from the real metal's far-cog sizes at the painter's own scale), and a window just inside REACH of a gear draws it
 *   while a window just outside does not.
 * TA2 (user-observable): the gears mesh in a zig-zag down the card with no gear cut off at a page's edge before its far cogs
 *   are done, and none is drawn where it cannot reach.
 * TA3 (semantics): Amendment B (campaign doc 13: centres at y = 1620 + k x 2603.6, alternating +1393, far cogs on the centred
 *   gears, cull REACH). BITE: a pitch, an offset, a far-cog parity or a REACH smaller than the far extent each fails below.
 * The layout tests use a metal at a quarter of the train size; the REACH bound reads the real-size metal (its blur padding does not scale), a
 * few seconds under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class SanctumGearTrainTest {

    /** A canvas on a 4 x 4 bitmap that logs each translate with the save depth it was made at (gear translates are depth 3). */
    private class LogCanvas(bitmap: Bitmap) : Canvas(bitmap) {
        val gearTranslates = ArrayList<Pair<Float, Float>>()
        override fun translate(dx: Float, dy: Float) {
            if (saveCount == GEAR_DEPTH) gearTranslates.add(dx to dy)
            super.translate(dx, dy)
        }
    }

    private lateinit var metal: CogMetal
    private lateinit var train: SanctumGearTrain
    private lateinit var bitmap: Bitmap

    @Before
    fun setUp() {
        metal = runBlocking { CogMetalRenderer.render(SanctumGearTrain.METAL_LONG_PX / 4f) }
        train = SanctumGearTrain(metal)
        bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
    }

    @After
    fun tearDown() {
        bitmap.recycle()
        metal.recycle()
    }

    private fun gearsOn(pageTop: Int, pageHeight: Int): List<Pair<Float, Float>> =
        LogCanvas(bitmap).also { train.draw(it, CARD_WIDTH_PX, pageTop, pageHeight) }.gearTranslates

    @Test
    fun theGearCentresStandAtTheirPitchAndAlternateSideways() {
        val log = gearsOn(0, 13_000)
        // The near pass is the last run: it restarts at gear 0 (dy = 0), so it begins where dy stops rising.
        val nearStart = (1 until log.size).first { log[it].second < log[it - 1].second }
        val near = log.drop(nearStart)
        assertTrue("six or more gears stand in 13,000 px (got ${near.size})", near.size >= 6)
        val half = CARD_WIDTH_PX / 2f
        near.forEachIndexed { k, (dx, dy) ->
            // The translate moves the frame's origin: the centre is (half + dx, half + dy) for a frame of CARD_WIDTH_PX.
            val centreY = half + dy
            assertEquals("gear $k centre y = 1620 + k x pitch", 1620f + k * PITCH, centreY, 0.5f * (k + 1))
            val expectedDx = when {
                k % 2 == 0 -> 0f
                k % 4 == 1 -> 1393.2f
                else -> -1393.2f
            }
            assertEquals("gear $k centre x offset", expectedDx, dx, 0.5f)
        }
        assertEquals("the pitch between gear 0 and gear 1", PITCH, near[1].second - near[0].second, 0.5f)
    }

    @Test
    fun theFarCogsStandOnTheCentredGearsOnlyAndAreDrawnBeforeEveryNearCog() {
        val log = gearsOn(0, 13_000)
        val nearStart = (1 until log.size).first { log[it].second < log[it - 1].second }
        val far = log.take(nearStart)
        val near = log.drop(nearStart)
        assertTrue("far cogs were drawn on at least two gears (${far.size})", far.size >= 2)
        far.forEach { (dx, dy) ->
            val k = Math.round(dy / PITCH)
            assertEquals("a far-cog gear is an even gear (k=$k)", 0, k % 2)
            assertEquals("a far-cog gear is a centred gear", 0f, dx, 0.5f)
        }
        val evens = near.indices.filter { it % 2 == 0 }
        assertEquals("every even gear has far cogs and no odd gear has", evens, far.map { Math.round(it.second / PITCH) })
    }

    @Test
    fun reachCoversTheFarCogsAndTheFrameAndCullsExactly() {
        val g = FilamentGeometry().apply { layout(SanctumGearTrain.SIDE, SanctumGearTrain.SIDE, SHARE_CARD_DENSITY) }
        // The bound is read from the real-size metal: the far bitmaps carry blur padding that does not scale with the metal.
        val real = runBlocking { CogMetalRenderer.render(SanctumGearTrain.METAL_LONG_PX) }
        val fit = g.long / real.long
        var extent = SanctumGearTrain.SIDE / 2f
        for (i in real.far.indices) {
            val r = real.far[i].width / 2f * FarCogs.REDUCTION * fit
            extent = max(extent, max(g.farY(i) - g.cy + r, g.cy - g.farY(i) + r))
        }
        real.recycle()
        assertTrue("REACH ${SanctumGearTrain.REACH} covers the drawn extent $extent", SanctumGearTrain.REACH >= extent)

        // Gear 0's centre is at y = 1620: a one-pixel window REACH below it draws it, one pixel further does not.
        val centre = 1620
        val reach = SanctumGearTrain.REACH.toInt()
        val inside = gearsOn(centre + reach - 1, 1)
        val outside = gearsOn(centre + reach + 1, 1)
        assertTrue("gear 0 is drawn on a window just inside REACH", inside.any { it.second == 0f })
        assertFalse("gear 0 is not drawn on a window just outside REACH", outside.any { it.second == 0f })
    }

    private companion object {
        const val GEAR_DEPTH = 3
        const val PITCH = 2603.6f
    }
}
