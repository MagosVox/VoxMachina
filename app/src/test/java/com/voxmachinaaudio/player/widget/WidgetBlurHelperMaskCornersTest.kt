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

package com.voxmachinaaudio.player.widget

import android.graphics.Bitmap
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Rite of the Shared Witness, G2 (build spec item 3): `WidgetBlurHelper.prepare` gains one trailing defaulted parameter,
 * `maskCorners: Boolean = true`. `false` skips the widget's corner mask and returns the blurred, darkened bitmap unmasked (the share
 * card's lit cover is stretched over the whole card, so its corners must be opaque); the default reproduces today's output exactly
 * (the widget caller and `BAKE_VERSION` untouched; `WidgetBlurHelperCornerAlphaTest`, `WidgetBlurHelperRecycleTest`,
 * `WidgetBlurHelperDimCapTest`, `WidgetBlurHelperSubstrateBgCornerAlphaTest` and `WidgetBgBakeVersionTest` stay unedited and green).
 * Real pixels: `GraphicsMode.NATIVE`. (Under Robolectric's LEGACY graphics shadow, the one the older widget tests run in, `prepare`
 * writes through into its source bitmap, so two calls on one source differ; that is the legacy shadow's, not production's: under
 * NATIVE the source is untouched and two calls are pixel-identical, which this file asserts.)
 *
 * The source is a deterministic opaque gradient (every pixel different), so a change to the blur, the darken or the crop shows.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(manifest = Config.NONE, sdk = [33])
class WidgetBlurHelperMaskCornersTest {

    private fun gradient(w: Int, h: Int): Bitmap {
        val px = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            (0xFF shl 24) or ((x * 255 / (w - 1)) shl 16) or ((y * 255 / (h - 1)) shl 8) or (((x + y) * 127 / (w + h - 2)) + 64)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.ARGB_8888, true)
    }

    private fun pixels(b: Bitmap): IntArray = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    /**
     * TA1: `prepare(src, 270, 130)` and `prepare(src, 270, 130, maskCorners = true)` on one opaque gradient; asserts the two outputs
     *   are pixel-identical, and the source is neither mutated nor recycled.
     * TA2: the home-screen widget's baked background is exactly what it was before the share card's backdrop was built.
     * TA3: G2.3 ("The widget caller (`LesserWitnessController.kt:949`) and `BAKE_VERSION` are untouched: the default reproduces
     *   today's output exactly"); G2-I6. BITE: a default of `false` returns opaque corners, which differ from `true`'s transparent
     *   ones; a change to the default path's blur or darken is caught by the existing corner-alpha tests.
     */
    @Test
    fun theDefaultIsTheMaskedPath() {
        val source = gradient(600, 600)
        val before = pixels(source)
        val byDefault = WidgetBlurHelper.prepare(source, 270, 130)
        val masked = WidgetBlurHelper.prepare(source, 270, 130, maskCorners = true)
        try {
            assertEquals(masked.width, byDefault.width)
            assertEquals(masked.height, byDefault.height)
            assertArrayEquals("the default output is the masked output, pixel for pixel", pixels(masked), pixels(byDefault))
            assertEquals("the default still masks its corners: (0, 0) alpha", 0, byDefault.getPixel(0, 0) ushr 24)
            assertFalse("the source is never recycled", source.isRecycled)
            assertArrayEquals("the source is never mutated", before, pixels(source))
        } finally {
            source.recycle(); byDefault.recycle(); masked.recycle()
        }
    }

    /**
     * TA1: `prepare(src, 1, 1, maskCorners = false)` on a 256 px opaque gradient (the share path's call: a fixed 256 px square, aspect
     *   1:1) against `prepare(src, 1, 1)`; asserts every pixel of the unmasked output is alpha 255 (the four corners named), the same
     *   size as the masked one, and equal to it wherever the masked output is opaque (the blur and the darken are the same; only
     *   the mask is skipped); and that the masked output does mask at least one corner pixel (so the comparison is not vacuous).
     * TA2: the share card's lit cover reaches into the corners of the picture; it never shows the widget's rounded cut-outs.
     * TA3: G2.3 ("`false` skips the widget's corner mask ... and returns the blurred, darkened (the existing 0.468) bitmap
     *   unmasked"); G2-I8 (every exported PNG opaque). BITE: a flag ignored leaves alpha-0 corners; a flag that also skips or
     *   changes the blur or the darken fails the equality over the opaque interior.
     */
    @Test
    fun maskCornersFalseReturnsTheSameBlurWithOpaqueCorners() {
        val source = gradient(256, 256)
        val unmasked = WidgetBlurHelper.prepare(source, 1, 1, maskCorners = false)
        val masked = WidgetBlurHelper.prepare(source, 1, 1)
        try {
            val w = unmasked.width
            val h = unmasked.height
            assertEquals(masked.width, w)
            assertEquals(masked.height, h)
            for ((x, y) in listOf(0 to 0, w - 1 to 0, 0 to h - 1, w - 1 to h - 1)) {
                assertEquals("corner ($x, $y) is opaque", 0xFF, unmasked.getPixel(x, y) ushr 24)
            }
            val u = pixels(unmasked)
            val m = pixels(masked)
            val firstTransparent = u.indexOfFirst { (it ushr 24) != 0xFF }
            assertEquals("every unmasked pixel is opaque (first offender index $firstTransparent)", -1, firstTransparent)
            var maskedOut = 0
            var compared = 0
            for (i in u.indices) {
                if ((m[i] ushr 24) == 0xFF) {
                    compared++
                    if (u[i] != m[i]) throw AssertionError("pixel ${i % w},${i / w}: unmasked #%08X != masked #%08X".format(u[i], m[i]))
                } else {
                    maskedOut++
                }
            }
            assertTrue("the default masks some corner pixels ($maskedOut), so the comparison is not vacuous", maskedOut > 0)
            assertTrue("most of the bitmap is compared ($compared of ${u.size})", compared > u.size * 9 / 10)
            assertFalse("the source is never recycled", source.isRecycled)
        } finally {
            source.recycle(); unmasked.recycle(); masked.recycle()
        }
    }
}
