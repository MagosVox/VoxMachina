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

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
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
 * The scrolling tier chip rows (Review the Findings and Discogs Matches) share one row that owns the side gutters, the
 * remembered list state and the `horizontalPadding - STRIP_GUTTER_WIDTH` padding.
 *
 * The chevrons are decorative (`contentDescription = null`): no semantics node, so they are pinned through the row's scroll
 * semantics (`HorizontalScrollAxisRange`: value 0 = `canScrollBackward` false; value below max = `canScrollForward` true,
 * the very list state the gutters read) and by a source pin that each gutter's `visible` is exactly that state.
 *
 * Window: Robolectric's default display is 320 dp wide (the NARROW case); the wider-class tests use a w400dp qualifier.
 * Dimensions are provided explicitly from the window width, as the app root does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TierChipRowGuttersTest {

    @get:Rule
    val rule = createComposeRule()

    private companion object {
        /**
         * Robolectric's text metrics are degenerate (chips about 42 px wide), so five chips fit in a real 320 dp host; the
         * overflow tests keep the 320 dp class dimensions but narrow the host box so the row overflows structurally.
         */
        const val NARROW_BOX_DP = 120
    }

    private val allEnrichment = EnrichmentVerdictTier.entries.associateWith { 3 }
    private val allDiscogs = DiscogsConfidenceTier.entries.associateWith { 3 }

    private var enrichmentCounts by mutableStateOf(allEnrichment)
    private var discogsCounts by mutableStateOf(allDiscogs)

    private fun hostEnrichment(widthDp: Int, boxDp: Int = widthDp) {
        rule.setContent {
            CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(widthDp, 800)) {
                Box(Modifier.width(boxDp.dp)) {
                    EnrichmentTierChipRow(
                        counts = enrichmentCounts,
                        totalCount = enrichmentCounts.values.sum(),
                        selected = null,
                        onSelect = {},
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    private fun hostDiscogs(widthDp: Int, boxDp: Int = widthDp) {
        rule.setContent {
            CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(widthDp, 800)) {
                Box(Modifier.width(boxDp.dp)) {
                    DiscogsTierChipRow(
                        counts = discogsCounts,
                        totalCount = discogsCounts.values.sum(),
                        selected = null,
                        onSelect = {},
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    private fun row() = rule.onNode(
        SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyDescendant(hasClickAction()),
    )

    private fun range() = row().fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]

    private fun assertForwardOnlyAtRestThenBackwardOnlyAtEnd() {
        val rest = range()
        assertTrue("at rest: nothing behind (value ${rest.value()})", rest.value() <= 0f)
        assertTrue("at rest: more ahead (value ${rest.value()} < max ${rest.maxValue()})", rest.value() < rest.maxValue())
        row().performScrollToIndex(4)
        rule.waitForIdle()
        val end = range()
        assertTrue("at the end: more behind (value ${end.value()})", end.value() > 0f)
        assertFalse("at the end: nothing ahead (value ${end.value()} max ${end.maxValue()})", end.value() < end.maxValue())
    }

    private fun assertNotScrollable() {
        val r = range()
        assertTrue("nothing behind", r.value() <= 0f)
        assertFalse("nothing ahead (value ${r.value()} max ${r.maxValue()})", r.value() < r.maxValue())
    }

    /**
     * The row viewport's left edge (padding plus the left gutter), where the first chip starts. The chip's own node is not
     * used: Robolectric's degenerate text makes chips narrower than the 48 dp minimum touch target, which centres the chip
     * inside a wider node and shifts its bounds by a few dp.
     */
    private fun firstChipLeft(): Float = row().fetchSemanticsNode().boundsInRoot.left

    private fun density(): Float =
        androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().resources.displayMetrics.density

    /** TA1: 320 dp, five chips: forward-only at rest, backward-only after scrolling to the end. TA2: the right arrow alone shows at first, then the left alone. TA3: R1. */
    @Test
    fun `enrichment row at 320 dp scrolls forward at rest and backward at the end`() {
        hostEnrichment(320, boxDp = NARROW_BOX_DP)
        assertForwardOnlyAtRestThenBackwardOnlyAtEnd()
    }

    @Test
    fun `discogs row at 320 dp scrolls forward at rest and backward at the end`() {
        hostDiscogs(320, boxDp = NARROW_BOX_DP)
        assertForwardOnlyAtRestThenBackwardOnlyAtEnd()
    }

    /** TA1: a wide host shows every chip: neither direction can scroll. TA2: no arrows when nothing hides. TA3: R1. */
    @Test
    @Config(sdk = [33], qualifiers = "w900dp-h800dp")
    fun `enrichment row in a wide host does not scroll`() {
        hostEnrichment(900)
        assertNotScrollable()
    }

    @Test
    @Config(sdk = [33], qualifiers = "w900dp-h800dp")
    fun `discogs row in a wide host does not scroll`() {
        hostDiscogs(900)
        assertNotScrollable()
    }

    /** TA1: at 320 dp the counts shrink to nothing but All: forward scroll clears. TA2: the right arrow goes when the chips fit. TA3: R1. */
    @Test
    fun `enrichment row clears forward scroll when the counts shrink the row`() {
        hostEnrichment(320, boxDp = NARROW_BOX_DP)
        assertTrue(range().value() < range().maxValue())
        enrichmentCounts = emptyMap()
        rule.waitForIdle()
        assertNotScrollable()
    }

    @Test
    fun `discogs row clears forward scroll when the counts shrink the row`() {
        hostDiscogs(320, boxDp = NARROW_BOX_DP)
        assertTrue(range().value() < range().maxValue())
        discogsCounts = emptyMap()
        rule.waitForIdle()
        assertNotScrollable()
    }

    /** TA1: the first chip's left edge equals horizontalPadding (the gutters sit inside that margin), Compact. TA2: chips stay level with the Sort chip. TA3: R2. */
    @Test
    fun `enrichment first chip sits at horizontal padding on Compact`() {
        hostEnrichment(320)
        assertEquals(VoxDimensions.from(320, 800).horizontalPadding.value * density(), firstChipLeft(), 0.5f)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w400dp-h800dp")
    fun `enrichment first chip sits at horizontal padding on a wider class`() {
        hostEnrichment(400)
        assertEquals(VoxDimensions.from(400, 800).horizontalPadding.value * density(), firstChipLeft(), 0.5f)
    }

    @Test
    fun `discogs first chip sits at horizontal padding on Compact`() {
        hostDiscogs(320)
        assertEquals(VoxDimensions.from(320, 800).horizontalPadding.value * density(), firstChipLeft(), 0.5f)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w400dp-h800dp")
    fun `discogs first chip sits at horizontal padding on a wider class`() {
        hostDiscogs(400)
        assertEquals(VoxDimensions.from(400, 800).horizontalPadding.value * density(), firstChipLeft(), 0.5f)
    }

    /**
     * TA1: source pin: the shared row's left gutter `visible` reads canScrollBackward and the right's canScrollForward; the
     *   gutter body has no click, pointer input or description. TA2: arrows follow the scroll position and are never buttons.
     *   TA3: R1 and R4.
     */
    @Test
    fun `the shared row gutters read the scroll state and the gutter is decorative`() {
        val files = componentSources()
        val row = files.values.filter { it.contains("canScrollBackward") && it.contains("canScrollForward") }
        assertEquals("exactly one shared row reads the scroll state", 1, row.size)
        val src = row.single()
        assertTrue(Regex("""StripGutter\([^)]*ChevronLeft[^)]*canScrollBackward""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(src))
        assertTrue(Regex("""StripGutter\([^)]*ChevronRight[^)]*canScrollForward""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(src))
        for (chipRow in listOf("EnrichmentTierChipRow.kt", "DiscogsTierChipRow.kt")) {
            assertFalse("$chipRow no longer owns a LazyRow", files.getValue(chipRow).contains("LazyRow("))
        }
        val gutterFile = files.values.single { it.contains("fun StripGutter(") }
        val gutter = gutterFile.substringAfter("fun StripGutter(")
        assertTrue(gutter.contains("contentDescription = null"))
        for (banned in listOf("clickable", "pointerInput", "onClick", "combinedClickable")) assertFalse("gutter has $banned", gutter.contains(banned))
        assertTrue(gutterFile.contains("val STRIP_GUTTER_WIDTH = 20.dp"))
    }

    private fun componentSources(): Map<String, String> {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (c in listOf(File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/components"), File(dir, "src/main/java/com/voxmachinaaudio/player/ui/components"))) {
                if (c.isDirectory) return c.listFiles { f -> f.extension == "kt" }!!.associate { it.name to it.readText() }
            }
            dir = dir.parentFile
        }
        error("ui/components not found")
    }
}
