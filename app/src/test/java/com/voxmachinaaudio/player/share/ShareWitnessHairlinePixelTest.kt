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
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Rite of the Shared Witness, G1, Amendment A: the provenance hairline has no text, so the semantics tree cannot show it; it is read
 * from the pixels of the production path (`ShareWitnessRenderer.captureCard`, then `finishPng`; G2: read on the card layer).
 *
 * TA1 (what tested): renders the minimal bit-perfect card untagged and tagged and counts the pixel rows that are one uniform
 *   non-ground (G2: non-transparent) colour across x = 100..980 (full-width rules: the frame's own top and bottom lines are in both); asserts the tagged
 *   card has exactly two more such rows (the 1 dp hairline at density 2) than the untagged one.
 * TA2 (user-observable): a card with tags has a thin line setting the provenance off from the badge; a card without tags has no stray line.
 * TA3: Amendment A ("With no tags and no barcode, none of it is drawn"). BITE: A3 (hairline drawn unconditionally) gives equal counts
 *   and fails; a hairline never drawn also fails.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h400dp-xhdpi")
class ShareWitnessHairlinePixelTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    /**
     * G2 (named amendment): the far cogs now cross the frame rows and the lit ground is not uniform, so the rows are counted on the
     * CARD LAYER (the captured card on its transparent ground, copied before `finishPng` consumes it), where the ground is alpha 0;
     * the production path still runs whole (capture, then `finishPng` over the default backdrop).
     */
    private fun render(request: ShareRenderRequest): Bitmap {
        val (png, layer) = ShareWitnessTestRender.renderWithLayer(rule.activity, request)
        assertEquals("the finished PNG is the card's size", layer.height, png.height)
        return layer
    }

    private fun ruleRows(bmp: Bitmap): Int {
        var rows = 0
        val row = IntArray(881)
        for (y in 0 until bmp.height) {
            bmp.getPixels(row, 0, 881, 100, y, 881, 1)
            val c = row[0]
            // G2: the card's ground is transparent (alpha 0) on the card layer; G1 compared against the opaque 0xFF06070A.
            if ((c ushr 24) != 0 && row.all { it == c }) rows++
        }
        return rows
    }

    @Test
    fun theHairlineIsDrawnOnlyWhenThereIsProvenance() {
        rule.setContent { Box {} }
        val untagged = render(ShareFixtures.request(ShareFixtures.Kind.BIT_PERFECT_MINIMAL))
        val tagged = render(ShareFixtures.request(ShareFixtures.Kind.BIT_PERFECT_MINIMAL, provenance = ShareFixtures.FULL_PROVENANCE, assay = null))
        assertEquals("both images are 1080 px wide", 1080, untagged.width)
        val u = ruleRows(untagged)
        val t = ruleRows(tagged)
        assertTrue("the untagged card shows its frame rules ($u rows)", u >= 1)
        assertEquals("tagged ($t rows) has the 1 dp hairline (2 px) more than untagged ($u rows)", u + 2, t)
    }
}
