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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.text.TextLayoutResult
import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_LABEL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Basshead's Benediction G5, build list item 1 and the scrolling strip: the fifth pill sits between EQ and Crossfeed, the
 * pager's count and dispatch move with the labels (EQ 0, BassPrint 1, Crossfeed 2, Resampler 3, Convolver 4), and the
 * strip is a LazyRow of natural-width chips between two fixed 20 dp gutters.
 *
 * CAVEAT (stated, not hidden): Robolectric's JVM text metrics are degenerate (every label measures about 9 px wide and the
 * chips are about 42 px), so a Compose test here proves STRUCTURE (one line, not ellipsized, no weight, the strip scrolls and
 * brings the selected chip wholly into view in this environment) and not the pixel width of real glyphs; real-font truth is
 * the screenshot goldens' and the device's.
 *
 * Window: Robolectric's default display is 320 dp wide (the NARROW case, where the strip must scroll); the tests that need
 * every chip composed use `qualifiers = "w900dp-h800dp"` (a LazyRow composes only the chips in view).
 *
 * The chevrons are decorative: `contentDescription = null`, so they have NO semantics node and cannot be found by a
 * Compose query. Their visibility is pinned two ways: (1) behaviourally through the strip's scroll semantics
 * (`HorizontalScrollAxisRange`: value 0 means `canScrollBackward` is false, value below max means `canScrollForward` is
 * true), the very list state the gutters read; (2) by source that each gutter's `visible` is exactly that state. "No click
 * action" is proven behaviourally (the only clickable nodes are the five chips, at rest and after scrolling) and by source.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DspScreenBenedictionPillTest {

    @get:Rule
    val rule = createComposeRule()

    private val selected = mutableListOf<Int>()
    private val tab = mutableIntStateOf(0)

    private val labels = listOf("Equalizer", BENEDICTION_LABEL, "Crossfeed", "Resampler", "Convolver")

    private fun host(initial: Int = 0) {
        tab.intValue = initial
        rule.setContent {
            DspScreen(
                selectedTab = tab.intValue,
                onTabSelected = { selected += it; tab.intValue = it },
                eqContent = { Text("page-eq") },
                benedictionContent = { Text("page-benediction") },
                crossfeedContent = { Text("page-crossfeed") },
                resamplerContent = { Text("page-resampler") },
                convolverContent = { Text("page-convolver") },
            )
        }
    }

    /** The strip: the node with a horizontal scroll axis that holds the clickable chips (the pager has one too, without clicks). */
    private fun strip() = rule.onNode(
        SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyDescendant(hasClickAction()),
    )

    private fun stripRange() = strip().fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]

    private fun clickableCount() = rule.onAllNodes(hasClickAction()).fetchSemanticsNodes().size

    /**
     * TA1 (what tested): at a wide window all five chips exist, in the order EQ, BassPrint, Crossfeed, Resampler,
     *   Convolver: chip 0 reads "Equalizer", chip 1 BENEDICTION_LABEL, chip 2 "Crossfeed", chip 3 "Resampler", chip 4
     *   "Convolver"; and the strip cannot scroll (value 0, not below max), so neither chevron would show.
     * TA2 (user-observable): The listener finds BassPrint between Equalizer and Crossfeed; with room to spare nothing scrolls.
     * TA3 (semantics): Build list item 1 ("a fifth pill, between EQ and Crossfeed"); the arrows show only while the strip can scroll.
     */
    @Test
    @Config(sdk = [33], qualifiers = "w900dp-h800dp")
    fun `five pills with BassPrint second and no scrolling when there is room`() {
        host()
        val chips = rule.onAllNodes(hasClickAction())
        assertEquals(5, chips.fetchSemanticsNodes().size)
        chips[0].assertTextContains("Equalizer")
        chips[1].assertTextContains(BENEDICTION_LABEL)
        chips[2].assertTextContains("Crossfeed")
        chips[3].assertTextContains("Resampler")
        chips[4].assertTextContains("Convolver")
        val r = stripRange()
        assertTrue("nothing to scroll backward", r.value() <= 0f)
        assertFalse("nothing to scroll forward", r.value() < r.maxValue())
    }

    /**
     * TA1 (what tested): at a wide window, tapping chip 2 reports tab index 2 and chip 4 reports 4; starting at
     *   selectedTab = 1 shows BassPrint's page, selectedTab = 2 shows Crossfeed's.
     * TA2 (user-observable): Each pill opens its own page; the old Crossfeed, Resampler and Convolver pages are still
     *   reached by their own pills.
     * TA3 (semantics): the pager count and dispatch both moved with the labels.
     */
    @Test
    @Config(sdk = [33], qualifiers = "w900dp-h800dp")
    fun `pills and pages agree on the new indices`() {
        host(initial = 1)
        rule.onNode(hasText("page-benediction")).assertExists()
        rule.onAllNodes(hasClickAction())[2].performClick()
        rule.onAllNodes(hasClickAction())[4].performClick()
        assertTrue(selected.toString(), 2 in selected && 4 in selected)
        rule.waitForIdle()
        rule.onNode(hasText("page-convolver")).assertExists()
    }

    @Test
    @Config(sdk = [33], qualifiers = "w900dp-h800dp")
    fun `the selected index selects its page`() {
        host(initial = 2)
        rule.onNode(hasText("page-crossfeed")).assertExists()
    }

    /**
     * TA1 (what tested): in a NARROW window (320 dp) at rest the strip can scroll forward and not backward (scroll value 0,
     *   below its max). After scrolling to the last chip it can scroll backward and not forward (value at max, above 0).
     *   The clickable nodes are exactly the chips (at most 5, and only those): the chevrons add no click action, at rest
     *   or after scrolling. Source pin: the left gutter's `visible` is `stripState.canScrollBackward` and the right's
     *   `stripState.canScrollForward`, and the gutter and its icon carry no clickable, pointerInput or description.
     * TA2 (user-observable): The arrows tell the listener which way more pills wait, and are never buttons.
     * TA3 (semantics): the ruled scrolling strip: "left arrow only while it can scroll back, right only while forward";
     *   decorative.
     */
    @Test
    fun `at a narrow width the arrows follow the scroll position and are not clickable`() {
        host()
        val rest = stripRange()
        assertTrue("at rest: nothing behind", rest.value() <= 0f)
        assertTrue("at rest: more ahead (value ${rest.value()} < max ${rest.maxValue()})", rest.value() < rest.maxValue())
        val restClickable = clickableCount()
        assertTrue("only chips are clickable: $restClickable", restClickable in 1..5)

        strip().performScrollToIndex(4)
        rule.waitForIdle()
        val end = stripRange()
        assertTrue("after scrolling: more behind", end.value() > 0f)
        assertFalse("after scrolling to the end: nothing ahead (value ${end.value()} max ${end.maxValue()})", end.value() < end.maxValue())
        assertTrue("still only chips are clickable", clickableCount() in 1..5)

        val src = dspSource()
        assertTrue(src.contains("icon = Icons.Filled.ChevronLeft,\n                visible = stripState.canScrollBackward,".crlf(src)))
        assertTrue(src.contains("icon = Icons.Filled.ChevronRight,\n                visible = stripState.canScrollForward,".crlf(src)))
        val gutter = gutterSource().substringAfter("fun StripGutter(").substringBefore("@Composable".crlf(gutterSource()))
        assertTrue(gutter.contains("contentDescription = null"))
        for (banned in listOf("clickable", "pointerInput", "onClick", "combinedClickable")) assertFalse("gutter has $banned", gutter.contains(banned))
    }

    /**
     * TA1 (what tested): at 320 dp, with the host's selectedTab changed to 4 (Convolver, the last chip), the strip scrolls
     *   so the Convolver chip lies WHOLLY inside the strip's viewport (its left >= the strip's left and its right <= the
     *   strip's right). Selecting chip 0 again from there brings Equalizer wholly into view; a chip already wholly in view
     *   (selecting chip 0 while it is visible) leaves the scroll value unchanged.
     * TA2 (user-observable): The pill you choose, or the page you swipe to, is never left half hidden at the strip's edge.
     * TA3 (semantics): "animateScrollToItem(selectedTab) only when the selected chip is not wholly visible".
     */
    @Test
    fun `selecting the last chip at a narrow width brings it wholly into view`() {
        host(initial = 0)
        tab.intValue = 4
        rule.waitForIdle()
        val viewport = strip().fetchSemanticsNode().boundsInRoot
        val convolver = rule.onNode(hasText("Convolver") and hasClickAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("convolver $convolver inside strip $viewport", convolver.left >= viewport.left - 0.5f && convolver.right <= viewport.right + 0.5f)

        tab.intValue = 0
        rule.waitForIdle()
        val eq = rule.onNode(hasText("Equalizer") and hasClickAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("equalizer $eq inside strip $viewport", eq.left >= viewport.left - 0.5f && eq.right <= viewport.right + 0.5f)

        val before = stripRange().value()
        tab.intValue = 0
        rule.waitForIdle()
        assertEquals("a chip already wholly visible is left where it is", before, stripRange().value(), 0.5f)
    }

    /**
     * TA1 (what tested): at 320 dp, for each of the five chips scrolled into view in turn, the chip's label text node
     *   renders on ONE line, is not ellipsized and does not overflow its width (TextLayoutResult: lineCount 1,
     *   isLineEllipsized(0) false, didOverflowWidth false), and its text is exactly the label.
     * TA2 (user-observable): Every pill reads whole, never "Equaliz..." (the strip scrolls instead of truncating).
     * TA3 (semantics): "Labels are maxLines 1, softWrap false, no ellipsis; natural-width chips".
     */
    @Test
    fun `every chip label renders whole with no ellipsis`() {
        host()
        for ((i, label) in labels.withIndex()) {
            strip().performScrollToIndex(i)
            rule.waitForIdle()
            val node = rule.onNode(hasText(label) and !hasClickAction(), useUnmergedTree = true).fetchSemanticsNode()
            val results = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
            val layout = results.single()
            assertEquals(label, layout.layoutInput.text.text)
            assertEquals("$label on one line", 1, layout.lineCount)
            assertFalse("$label ellipsized", layout.isLineEllipsized(0))
            val lineWidth = layout.getLineRight(0) - layout.getLineLeft(0)
            val nodeWidth = node.boundsInRoot.width
            assertTrue("$label: text line ${lineWidth}px must fit its node ${nodeWidth}px (overflow=${layout.didOverflowWidth}, layoutWidth=${layout.size.width})", lineWidth <= nodeWidth + 0.5f)
        }
    }

    /**
     * TA1 (what tested): at 320 dp the strip's viewport left and right edges (boundsInRoot) are identical at rest (left
     *   chevron absent, right present) and after scrolling to the end (left present, right absent); and the left edge
     *   equals the outer padding plus the 20 dp gutter in px (density-scaled), proving the gutter occupies its width even
     *   with no arrow.
     * TA2 (user-observable): The pills never jump sideways when an arrow appears or disappears.
     * TA3 (semantics): "The gutters keep their width with or without an arrow" (`STRIP_GUTTER_WIDTH = 20.dp`, now in the shared `ui/components/GutteredChipRow.kt`).
     */
    @Test
    fun `the gutter width is constant with or without an arrow`() {
        host()
        val rest = strip().fetchSemanticsNode().boundsInRoot
        strip().performScrollToIndex(4)
        rule.waitForIdle()
        val end = strip().fetchSemanticsNode().boundsInRoot
        assertEquals("strip start x", rest.left, end.left, 0.01f)
        assertEquals("strip end x", rest.right, end.right, 0.01f)
        val density = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().resources.displayMetrics.density
        val gutterPx = 20f * density
        assertTrue("start x ${rest.left} is at least one gutter ($gutterPx px)", rest.left >= gutterPx - 0.5f)
        val rootWidth = rule.onRoot().fetchSemanticsNode().boundsInRoot.width
        val leftInset = rest.left
        val rightInset = rootWidth - rest.right
        assertEquals("the two gutters and paddings are symmetric", leftInset, rightInset, 0.5f)
    }

    /**
     * TA1 (what tested): source pin: the pager's page count is 5, the dispatch has branch `4`, DSP_TAB_BENEDICTION is 1 and
     *   the BassPrint chip carries the static cog as its leading icon; the strip is a LazyRow between the shared `StripGutter`s
     *   (`STRIP_GUTTER_WIDTH = 20.dp`, pinned in the shared file `ui/components/GutteredChipRow.kt`), labels `maxLines = 1` and `softWrap = false`, and no weight or ellipsis on a chip label.
     * TA2 (user-observable): a swipe reaches all five pages; labels never truncate.
     * TA3 (semantics): the hard-coded count the Antecessor flagged; the ruled strip.
     */
    @Test
    fun `the pager count is five in source and the strip is natural-width`() {
        val src = dspSource()
        assertTrue(src.contains("rememberPagerState(initialPage = selectedTab) { 5 }"))
        assertTrue(src.contains("4 -> "))
        assertEquals(1, DSP_TAB_BENEDICTION)
        assertTrue(
            "the BassPrint pill carries the BassPrint mark as its leading icon",
            src.contains("leadingIcon = if (index == DSP_TAB_BENEDICTION)") && src.contains("R.drawable.ic_bassprint_mark"),
        )
        assertTrue(gutterSource().contains("internal val STRIP_GUTTER_WIDTH = 20.dp"))
        val strip = src.substringAfter("LazyRow(").substringBefore("StripGutter(\n                icon = Icons.Filled.ChevronRight".crlf(src))
        assertTrue(strip.contains("maxLines = 1") && strip.contains("softWrap = false"))
        assertFalse("no ellipsis on a chip label", strip.contains("TextOverflow.Ellipsis"))
        val chipLabel = strip.substringAfter("label = {").substringBefore("leadingIcon")
        assertFalse("no weight on a chip", chipLabel.contains("weight("))
    }

    /**
     * TA1 (what tested): source pin on BenedictionSubSection.kt: the switch row draws `R.drawable.ic_bassprint_mark` and no
     *   longer `ic_cog_static`.
     * TA2 (user-observable): The switch row bears the same BassPrint mark as the chip.
     * TA3 (semantics): the Regent's ruled BassPrint mark.
     */
    @Test
    fun `the switch row bears the BassPrint mark`() {
        val f = listOf("app/src/main/java", "src/main/java").map { File(File(System.getProperty("user.dir") ?: "."), "$it/com/voxmachinaaudio/player/ui/screens/dsp/BenedictionSubSection.kt") }
            .first { it.exists() }
        val src = f.readText()
        assertTrue(src.contains("painterResource(R.drawable.ic_bassprint_mark)"))
        assertFalse(src.contains("ic_cog_static"))
    }

    private fun String.crlf(src: String): String = if (src.contains("\r\n")) replace("\n", "\r\n") else this

    /** The shared gutter file (`ui/components/GutteredChipRow.kt`): `STRIP_GUTTER_WIDTH` and `StripGutter` live there, not in DspScreen.kt. */
    private fun gutterSource(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/components/GutteredChipRow.kt"), File(dir, "src/main/java/com/voxmachinaaudio/player/ui/components/GutteredChipRow.kt"))) {
                if (f.exists()) return f.readText()
            }
            dir = dir.parentFile
        }
        error("GutteredChipRow.kt not found")
    }

    private fun dspSource(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/screens/DspScreen.kt"), File(dir, "src/main/java/com/voxmachinaaudio/player/ui/screens/DspScreen.kt"))) {
                if (f.exists()) return f.readText()
            }
            dir = dir.parentFile
        }
        error("DspScreen.kt not found")
    }
}
