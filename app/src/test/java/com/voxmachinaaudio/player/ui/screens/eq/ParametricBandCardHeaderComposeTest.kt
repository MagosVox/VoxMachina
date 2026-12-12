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

package com.voxmachinaaudio.player.ui.screens.eq

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.FilterType
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The parametric band card's header and its expanded Q figure, RUN in a Compose host (Robolectric).
 * (a) The collapsed header carries no Q readout. (b) The expanded Q figure opens the Q entry dialog when enabled and
 * does nothing when disabled. (c) At a 264 dp row (a 320 dp screen) every header cell keeps its declared width and the
 * switch stays inside the card.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ParametricBandCardHeaderComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private val band = BiquadBand(
        frequency = 1000f, gainDb = 3f, q = 0.71f, type = FilterType.PEAK, enabled = true,
    )

    /** The card's own padding is 8 dp a side, so a 280 dp host gives the header row 264 dp. */
    private fun host(enabled: Boolean, hostWidthDp: Int = 280) {
        rule.setContent {
            VoxMachinaSecundusTheme {
                Box(Modifier.width(hostWidthDp.dp)) {
                    ParametricBandCard(index = 0, band = band, enabled = enabled, onBandChanged = {})
                }
            }
        }
    }

    @Test
    fun collapsedHeaderShowsNoQReadout() {
        host(enabled = true)
        rule.onNodeWithText("Band 1", useUnmergedTree = true).assertIsDisplayed()
        val qTexts = rule.onAllNodesWithText("Q ", substring = true, useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("collapsed header must not show a 'Q ' readout, found $qTexts", qTexts.isEmpty())
        assertTrue(rule.onAllNodesWithText("0.71", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun expandedQFigureOpensQDialogWhenEnabled() {
        host(enabled = true)
        rule.onNodeWithText("Band 1", useUnmergedTree = true).performClick()
        rule.onNodeWithText("Band 1 \u2014 Q", substring = true).assertDoesNotExist()
        rule.onNodeWithText("0.71").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Band 1 \u2014 Q", substring = true, useUnmergedTree = true).assertExists()
    }

    @Test
    fun expandedQFigureIsInertWhenDisabled() {
        host(enabled = false)
        rule.onNodeWithText("Band 1", useUnmergedTree = true).performClick()
        rule.onNodeWithText("0.71").assertHasNoClickAction()
        rule.onNodeWithText("0.71").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Band 1 \u2014 Q", substring = true).assertDoesNotExist()
    }

    @Test
    fun headerCellsKeepDeclaredWidthsAt264dpRow() {
        host(enabled = true)
        fun widthDp(node: androidx.compose.ui.test.SemanticsNodeInteraction) =
            node.getUnclippedBoundsInRoot().width.value

        assertEquals("chevron cell", 12f, widthDp(rule.onNodeWithText("\u25B6", useUnmergedTree = true)), 0.6f)
        assertEquals("band label cell", 40f, widthDp(rule.onNodeWithText("Band 1", useUnmergedTree = true)), 0.6f)
        assertEquals("type cell", 64f, widthDp(rule.onNodeWithText("Peak", useUnmergedTree = true)), 0.6f)
        assertEquals("frequency cell", 56f, widthDp(rule.onNode(hasClickAction() and hasText("1000"))), 0.6f)
        assertEquals("gain cell (tappable 50 dp plus 6 dp end pad)", 50f, widthDp(rule.onNodeWithText("+3.0 dB", useUnmergedTree = true)), 0.6f)

        val gainRight = rule.onNodeWithText("+3.0 dB", useUnmergedTree = true).getUnclippedBoundsInRoot().right
        assertEquals("gain cell ends 6 dp pad before the switch box (box 36 dp at the row end)", (8 + 264 - 36 - 6).toFloat(), gainRight.value, 0.6f)
        val rootBounds = rule.onRoot().getUnclippedBoundsInRoot()
        val sw = rule.onNode(isToggleable()).getUnclippedBoundsInRoot()
        val rowRight = rootBounds.right - 8.dp
        // The switch's 48 dp track is centred on its 36 dp box, which sits at the row end: the track may overhang the
        // row by half the difference (6 dp) into the card padding, never past the card itself.
        assertTrue("switch right ${sw.right} must stay inside the card ${rootBounds.right}", sw.right <= rootBounds.right)
        assertTrue("switch left ${sw.left} must stay right of the gain cell", sw.left >= 8.dp + 228.dp - 6.dp - 1.dp)
        assertEquals("switch centre sits on the 36 dp box at the row end", (rowRight - 18.dp).value, ((sw.left + sw.right) / 2).value, 0.6f)
    }

    @Test
    fun headerLabelAndGainFiguresFitTheirCellsInOutfit() {
        val t = com.voxmachinaaudio.player.ui.theme.VoxTypography
        val minus = "\u2212"
        val cases = listOf(
            Triple("Band 10", t.labelSmall, 40f),
            Triple("Band 22", t.labelSmall, 40f),
            Triple("Band 31", t.labelSmall, 40f),
            Triple("${minus}12.0 dB", t.bodySmall.copy(fontFeatureSettings = "tnum"), 56f),
            Triple("${minus}12.0 dB (no tnum)", t.bodySmall, 56f),
        )
        val out = mutableListOf<Pair<String, Float>>()
        rule.setContent {
            val measurer = androidx.compose.ui.text.rememberTextMeasurer()
            val density = androidx.compose.ui.platform.LocalDensity.current
            for ((text, style, _) in cases) {
                val r = measurer.measure(text.removeSuffix(" (no tnum)"), style, softWrap = false, maxLines = 1)
                out += text to with(density) { r.size.width.toDp().value }
            }
        }
        rule.waitForIdle()
        println("HeaderFigureWidths: " + out.zip(cases).joinToString { (o, c) -> "${o.first}=${o.second}/${c.third}" })
        for ((o, c) in out.zip(cases)) assertTrue("${o.first} needs ${o.second} dp, cell ${c.third} dp", o.second <= c.third)
    }
}
