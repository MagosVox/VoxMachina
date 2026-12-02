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
import android.graphics.Paint
import android.graphics.Rect
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * Rite of the Shared Witness, G2: the real card over the real backdrop, through the production path (`captureCard`, then
 * `finishPng` with the default backdrop; [ShareWitnessTestRender]). Lock G2.2 (the card's ground transparent, the image never; the
 * corner marks' `Ground` mask replaced by a gap in the hairline) and G2-I8; proof "opacity" and "the corner marks".
 *
 * The card is the minimal bit-perfect card (no tags, no Assay: the shortest card, 1080 x 1987). Geometry from `ShareWitnessCard.kt`:
 * the frame is a 1 dp (2 px) border inset 22 dp (44 px); the four "+" marks sit 15 dp in from the sides and 10 dp from the top and
 * bottom; the content is padded 42 dp (84 px) at the sides, so each 84 x 84 px corner square holds only the frame and its mark.
 *
 * NAMED MUTANTS: C1 the card root still paints `Ground` (no backdrop shows); C2 a mark still masked with `background(Ground)`
 * (a Ground patch over the lit ground); C3 the mask removed with no gap (the hairline runs through the mark); C4 the composite
 * leaves a transparent pixel (a transparent cover reaches the file).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h400dp-xhdpi")
class ShareWitnessBackdropCardPixelTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun owners() = rule.setContent { Box {} }   // the compose rule's first content gives the window its lifecycle owners

    private val ground = ShareWitnessTestRender.GROUND

    private fun request(cover: Bitmap?) = ShareWitnessTestRender.withCover(ShareFixtures.request(ShareFixtures.Kind.BIT_PERFECT_MINIMAL), cover)

    private fun dist(a: Int, b: Int): Int =
        abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) + abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) + abs((a and 0xFF) - (b and 0xFF))

    // ---- opacity ----

    private fun assertOpaque(label: String, cover: Bitmap?) {
        val png = ShareWitnessTestRender.render(rule.activity, request(cover))
        assertEquals("$label: 1080 px wide", 1080, png.width)
        val w = png.width
        val h = png.height
        for ((x, y) in listOf(0 to 0, w - 1 to 0, 0 to h - 1, w - 1 to h - 1, 44 to 44, w / 2 to 44, w / 2 to h - 45, 44 to h / 2, w - 45 to h / 2)) {
            assertEquals("$label: ($x, $y) (a corner or the frame band) is opaque", 0xFF, png.getPixel(x, y) ushr 24)
        }
        assertEquals("$label: every pixel alpha 255", null, ShareWitnessTestRender.firstNonOpaque(png))
    }

    /**
     * TA1: the floor card with NO cover through the whole path; asserts the four corners, the frame band and then every pixel of
     *   the finished image are alpha 255. Siblings: a fully transparent cover, a partly transparent cover (on the card and lighting
     *   the ground).
     * TA2: the shared picture never has see-through corners or holes, whatever the cover art.
     * TA3: G2-I8 ("every exported PNG is opaque, every pixel alpha 255"), G2.2 ("the composite always ends on `Ground`, so a
     *   transparent cover or any gap in the backdrop never reaches the file"); proof "opacity". BITE: C4.
     */
    @Test
    fun theFinishedCardIsOpaqueWithNoCover() = assertOpaque("no cover", null)

    @Test
    fun theFinishedCardIsOpaqueWithATransparentCover() = assertOpaque("transparent cover", ShareWitnessTestRender.transparentCover())

    @Test
    fun theFinishedCardIsOpaqueWithAPartlyTransparentCover() = assertOpaque("partly transparent cover", ShareWitnessTestRender.partlyTransparentCover())

    // ---- the corner marks ----

    private data class Box4(val l: Int, val t: Int, val r: Int, val b: Int)

    /** The corner squares (84 px), clockwise from the top left. */
    private fun corners(w: Int, h: Int) = listOf(
        "top-left" to Box4(0, 0, 84, 84),
        "top-right" to Box4(w - 84, 0, w, 84),
        "bottom-right" to Box4(w - 84, h - 84, w, h),
        "bottom-left" to Box4(0, h - 84, 84, h),
    )

    /** Pixels in [box] of [bmp] within 6 (of 765) of `Ground` and opaque. */
    private fun groundPixels(bmp: Bitmap, box: Box4): Int {
        var n = 0
        for (y in box.t until box.b) for (x in box.l until box.r) {
            val c = bmp.getPixel(x, y)
            if ((c ushr 24) == 0xFF && dist(c, ground) <= 6) n++
        }
        return n
    }

    /**
     * TA1: the floor card with the vivid cover (a lit ground); on the CARD LAYER (the captured card, before `finishPng`) the frame's
     *   rows and columns are found (alpha > 0 at the frame's middle, within 30..60 px of each edge) and the frame's colour read
     *   there; in each corner square the mark's ink (non-transparent pixels not of the frame's colour) is bounded; asserts (a) a
     *   frame row and a frame column pass through each mark's ink box (so the check is not vacuous), (b) along them, inside the ink
     *   box, NO pixel is the frame's colour (the hairline breaks at the mark), (c) the frame row is the frame's colour all along
     *   x = 150..930 (it does continue away from the marks: the detector is sound); then (d) no pixel within 6 of `Ground`, on the
     *   card layer or on the FINISHED image, in any corner square (no Ground patch), and (e) the detector fires on a positive
     *   control: a 20 x 20 `Ground` rect painted into a copy of the finished image's top-left square.
     * TA2: the four corner marks sit on the lit picture with the frame line stopping short of each, as on the plain card, and no
     *   dark square shows around them.
     * TA3: G2.2 ("replaced by a gap in the hairline itself at each mark ... so no `Ground`-coloured patch remains anywhere on the
     *   card"); proof "pixels around each of the four marks over a lit backdrop show no `Ground` patch, and the hairline breaks at
     *   each". BITE: C2 fails (d); C3 fails (b).
     */
    @Test
    fun theHairlineBreaksAtEachMarkAndNoGroundPatchRemains() {
        val (png, layer) = ShareWitnessTestRender.renderWithLayer(rule.activity, request(ShareWitnessTestRender.vividCover()))
        val w = layer.width
        val h = layer.height
        assertEquals(w, png.width)
        assertEquals(h, png.height)
        val topRows = (30..60).filter { (layer.getPixel(w / 2, it) ushr 24) != 0 }
        val bottomRows = (h - 61..h - 31).filter { (layer.getPixel(w / 2, it) ushr 24) != 0 }
        val leftCols = (30..60).filter { (layer.getPixel(it, h / 2) ushr 24) != 0 }
        val rightCols = (w - 61..w - 31).filter { (layer.getPixel(it, h / 2) ushr 24) != 0 }
        val report = StringBuilder("frame rows top=$topRows bottom=$bottomRows cols left=$leftCols right=$rightCols\n")
        assertTrue("the frame's top row is found: $report", topRows.isNotEmpty() && bottomRows.isNotEmpty() && leftCols.isNotEmpty() && rightCols.isNotEmpty())
        val frameColours = (topRows.map { layer.getPixel(w / 2, it) } + leftCols.map { layer.getPixel(it, h / 2) }).toSet()
        report.append("frame colours ${frameColours.map { "#%08X".format(it) }}\n")
        for (y in topRows) for (x in 150..930) {
            assertTrue("the frame row $y continues away from the marks: ($x, $y) = #%08X\n$report".format(layer.getPixel(x, y)), layer.getPixel(x, y) in frameColours)
        }
        val rows = topRows + bottomRows
        val cols = leftCols + rightCols
        for ((name, box) in corners(w, h)) {
            var l = Int.MAX_VALUE; var t = Int.MAX_VALUE; var r = -1; var b = -1
            for (y in box.t until box.b) for (x in box.l until box.r) {
                val c = layer.getPixel(x, y)
                if ((c ushr 24) != 0 && c !in frameColours) { if (x < l) l = x; if (x > r) r = x; if (y < t) t = y; if (y > b) b = y }
            }
            assertTrue("$name: the mark's ink is found\n$report", r >= 0)
            report.append("$name ink box x $l..$r y $t..$b\n")
            val crossingRows = rows.filter { it in t..b }
            val crossingCols = cols.filter { it in l..r }
            assertTrue("$name: a frame row crosses the mark's ink box\n$report", crossingRows.isNotEmpty())
            assertTrue("$name: a frame column crosses the mark's ink box\n$report", crossingCols.isNotEmpty())
            val onRows = crossingRows.sumOf { y -> (l..r).count { x -> layer.getPixel(x, y) in frameColours } }
            val onCols = crossingCols.sumOf { x -> (t..b).count { y -> layer.getPixel(x, y) in frameColours } }
            assertEquals("$name: the hairline breaks at the mark (frame-coloured pixels on its rows inside the ink box)\n$report", 0, onRows)
            assertEquals("$name: the hairline breaks at the mark (frame-coloured pixels on its columns inside the ink box)\n$report", 0, onCols)
            assertEquals("$name: no Ground patch on the card layer\n$report", 0, groundPixels(layer, box))
            assertEquals("$name: no Ground patch on the finished image\n$report", 0, groundPixels(png, box))
        }
        val control = png.copy(Bitmap.Config.ARGB_8888, true)
        Canvas(control).drawRect(Rect(30, 30, 50, 50), Paint().apply { color = ground })
        assertTrue("positive control: a painted Ground patch is detected", groundPixels(control, corners(w, h).first().second) >= 400)
        println("CORNER_MARKS_REPORT\n$report")
    }
}
