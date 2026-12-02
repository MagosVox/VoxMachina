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

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Rite of the Kindred Seal, G1.6 / invariant G-I2: the Long Vigil's two-by-three stat bar never cuts a value or a label off.
 *
 * Composes the whole production [SanctumShareCard] (the stat bar's composable is file-private, and the whole card is the surface
 * the listener's PDF is cut from) at the card's own density and font scale (`CARD_DENSITY` 3, `CARD_FONT_SCALE` 2.0, width
 * 1080 dp), for a snapshot whose hours value is the seven-glyph worst case "10247.5", and reads each value's and label's real
 * `TextLayoutResult` (Robolectric NATIVE text metrics). The bound "309 dp" is the campaign's stated cell width (6.G1.5), not a
 * number read from the card's code.
 *
 * TA1 (what tested): (1) the "10247.5" value lays out on ONE line, whole (last line ends at the text's end, not ellipsized) and no wider than 309 dp (927 px at density 3); (2) all six values of that bar share ONE font size, drawn
 *   from the declared ladder 48 / 40 / 34 sp; (3) with an ordinary profile every value keeps today's 48 sp; (4) the six labels
 *   BP BEST, BP NOW, DAY BEST, HRS, DAYS, WHOLE are present and none is ellipsized.
 * TA2 (user-observable): a listener past ten thousand hours reads "10247.5" on their shared card, whole and on one line, and
 *   a listener of ordinary hours sees the card sized as the Sanctum sizes it.
 * TA3 (semantics): Kindred Seal G-I2 ("no value or label is cut off or ellipsized on any realistic profile"), 6.G1.5 (the
 *   48/40/34 sp ladder, six together, `Ellipsis` removed), K5 ("Keep Sanctum sizes"), K7 (labels); the no-cutoff law. BITE: a
 *   value cell still carrying `overflow = Ellipsis` at a size too large for 309 dp renders "10247..." and fails (1); per-cell
 *   sizing fails (2).
 *
 * HARNESS RISK, stated: nothing was run when this was authored; the real glyph widths (the 40 sp step's fit) are a G8 witness
 * per the campaign (Geometricus), so (1) asserts the measured outcome, not which rung is chosen.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w1080dp-h8000dp-xxhdpi")
class SanctumShareStatBarTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val ladderSp = setOf(48f, 40f, 34f)

    /** Hand-chosen distinct values so each node is found by its exact text and no two cells can be confused. */
    private fun snapshot(audibleHours: Double, days: Int = 365, whole: Int = 982) = SanctumShareSnapshot(
        name = "Marti",
        issued = 1716307200L,
        stats = SanctumShareSnapshot.Stats(
            audibleHours = audibleHours,
            daysKindled = days,
            tracksHeardWhole = whole,
            calendarStreakBest = 123,
            bpStreakCurrent = 61,
            bpStreakBest = 247,
            formatRows = emptyList(),
            fidelityRows = emptyList(),
            hardware = emptyList(),
            topAlbums = emptyList(),
            topArtists = emptyList(),
            topTracks = emptyList(),
            laurels = emptyList(),
            tracksStarted = 1203,
            calendarStreakCurrent = 9,
            longestSessionMs = 12_307_000L,
            bpCompletions = 311,
        ),
    )

    private fun compose(snapshot: SanctumShareSnapshot) {
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(CARD_DENSITY, CARD_FONT_SCALE)) {
                Box(Modifier.requiredWidth(CARD_WIDTH_DP).wrapContentHeight(Alignment.Top, unbounded = true)) {
                    SanctumShareCard(snapshot = snapshot)
                }
            }
        }
        rule.waitForIdle()
    }

    private fun node(text: String): SemanticsNodeInteraction =
        rule.onAllNodes(hasText(text), useUnmergedTree = true).also {
            assertEquals("exactly one node reads '$text'", 1, it.fetchSemanticsNodes().size)
        }[0]

    private fun layoutOf(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node(text).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        return layouts.single()
    }

    private fun valueSizesSp(values: List<String>): List<Float> =
        values.map { layoutOf(it).layoutInput.style.fontSize.value }

    /**
     * TA1 (1) and (2): the worst-case "10247.5" on one line, whole, within 309 dp; the six values one shared size on the ladder.
     * TA2: a ten-thousand-hour listener's value is never cut. TA3: G-I2, 6.G1.5; K9 ("Use the Sanctum format": the cells read
     *   "3,650" and "98,234" with their thousands separators, HRS unchanged), so the worst case is measured WITH commas.
     */
    @Test
    fun theWorstCaseHoursValueStandsWholeOnOneLine() {
        compose(snapshot(10247.5, days = 3650, whole = 98234))

        val hours = layoutOf("10247.5")
        assertEquals("one line", 1, hours.lineCount)
        assertFalse("not ellipsized", hours.isLineEllipsized(0))
        assertEquals("whole: the line ends at the text's end", "10247.5".length, hours.getLineEnd(0, visibleEnd = false))
        assertEquals("whole: the visible end is the text's end", "10247.5".length, hours.getLineEnd(0, visibleEnd = true))
        assertTrue(
            "line width ${hours.getLineRight(0)} px must fit the 309 dp cell (927 px)",
            hours.getLineRight(0) <= 309f * CARD_DENSITY + 1f,
        )

        val sizes = valueSizesSp(listOf("10247.5", "3,650", "98,234", "247", "61", "123")).toSet()
        assertEquals("the six values share one size: $sizes", 1, sizes.size)
        assertTrue("size $sizes is on the 48/40/34 ladder", ladderSp.containsAll(sizes))
    }

    /**
     * TA1 (3): an ordinary profile (312.5 h) keeps all six values at 48 sp, one line each.
     * TA2: a listener of ordinary hours sees the Sanctum's own size. TA3: K5 ("Keep Sanctum sizes"), 6.G1.5 (48 unless the
     *   widest value would not fit). BITE: a ladder that always steps down fails.
     */
    @Test
    fun anOrdinaryProfileKeepsTheSanctumSize() {
        compose(snapshot(312.5))
        val values = listOf("312.5", "365", "982", "247", "61", "123")
        assertEquals(listOf(48f, 48f, 48f, 48f, 48f, 48f), valueSizesSp(values))
        values.forEach { assertEquals("'$it' on one line", 1, layoutOf(it).lineCount) }
    }

    /**
     * TA1 (4): the six labels of K7 are all present, each whole (not ellipsized, ends at its own end).
     * TA2: every figure on the bar is named; none of the names is cut. TA3: K7 ("BP BEST, BP NOW, DAY BEST"), G-I2 (no label
     *   cut off).
     */
    @Test
    fun allSixLabelsArePresentAndWhole() {
        compose(snapshot(10247.5))
        listOf("HRS", "DAYS", "WHOLE", "BP BEST", "BP NOW", "DAY BEST").forEach { label ->
            val layout = layoutOf(label)
            assertFalse("'$label' not ellipsized", layout.isLineEllipsized(layout.lineCount - 1))
            assertEquals("'$label' is whole", label.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = false))
        }
    }
}
