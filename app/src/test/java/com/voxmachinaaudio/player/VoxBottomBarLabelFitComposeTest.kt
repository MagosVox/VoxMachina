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

package com.voxmachinaaudio.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import com.voxmachinaaudio.player.ui.theme.VoxTypography
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import com.voxmachinaaudio.player.ui.navigation.NavTab
import com.voxmachinaaudio.player.ui.navigation.ShellOverlay
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The bottom bar's labels fit at the narrowest widths: the real [VoxBottomBar] is rendered at 320, 360 and 411 dp
 * (portrait, font scale 1.0, a 420 dpi display, the width's own [VoxDimensions] provided), once per selected tab.
 *
 * TA1 (what tested): for each width and each of the five tabs selected in turn: (a) the display really is that many
 *   dp wide; (b) the bar shows exactly five text labels, left to right Library, DSP, Player, Playlists, Settings, each
 *   the plain name in capitals, the selected one flanked "+ NAME +", the others plain; (c) every label is one line;
 *   (d) every label is set at the size and tracking written for its width's bucket (read from the laid-out text
 *   style, so a wrong bucket fails) and is at least glyph count times that tracking step wide; (e) the bar's
 *   measured height is 81 dp (1 dp horizon line + 80 dp bar); (f) the selected label's horizontal bounds stand at
 *   least 2 dp inside both screen edges and at least 2 dp clear of each neighbouring label; (h) all five labels share one baseline; (g) TalkBack still finds
 *   each tab by its plain name (a content description equal to "Library", "DSP", ... exists) and none reads the flanks.
 * TA2 (user-observable): on the narrowest phone the flanked label never wraps, never touches the screen edge and never
 *   runs into the next tab's label, and the bar does not grow taller.
 * TA3 (semantics): the oracles are written here, never read from the code under test: 81 dp, the 2 dp margin, the
 *   single line, and the bucket figures (320 dp: 8 sp / 0.09 em; 360 dp: 8 sp / 0.18 em; 411 dp: 8.9 sp / 0.20 em).
 *   A label's bounds are its text node's bounds. NOT covered: rendered pixels, the hairline and the glow (drawn,
 *   never measured), font scale other than 1.0, landscape, and the exact font file a device loads (native text measurement with the app typography is used).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoxBottomBarLabelFitComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private var tab by mutableStateOf(NavTab.Library)
    private var overlay by mutableStateOf<ShellOverlay>(ShellOverlay.None)
    private var density = 0f
    private var fontScale = 0f

    private class Item(val plain: String, val selectTab: NavTab, val selectOverlay: ShellOverlay) {
        val caps: String = plain.uppercase()
    }

    /** The bar's five tabs in left-to-right order. */
    private val items = listOf(
        Item("Library", NavTab.Library, ShellOverlay.None),
        Item("DSP", NavTab.Library, ShellOverlay.Dsp),
        Item("Player", NavTab.Library, ShellOverlay.NowPlaying),
        Item("Playlists", NavTab.Playlists, ShellOverlay.None),
        Item("Settings", NavTab.Settings, ShellOverlay.None),
    )

    private class Label(val text: String, val lines: Int, val left: Float, val right: Float, val sizeSp: Float, val trackingEm: Float, val baseline: Float)

    private fun labels(): List<Label> {
        val nodes: List<SemanticsNode> = rule.onAllNodesText().fetchSemanticsNodes()
        return nodes.map { node ->
            val text = node.config[SemanticsProperties.Text].joinToString("") { it.text }
            val results = mutableListOf<TextLayoutResult>()
            rule.runOnIdle { node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results) }
            val layout = results.single()
            val bounds = node.boundsInRoot
            val style = layout.layoutInput.style
            Label(text, layout.lineCount, bounds.left, bounds.right, style.fontSize.value, style.letterSpacing.value, bounds.top + layout.getLineBaseline(0))
        }.sortedBy { it.left }
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesText() =
        onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)

    private fun proveBar(widthDp: Int, heightDp: Int, sizeSp: Float, trackingEm: Float) {
        rule.setContent {
            density = LocalDensity.current.density
            fontScale = LocalDensity.current.fontScale
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                Box(Modifier.testTag("bar")) {
                    // The window-level provider the app installs: the bucket for this width.
                    CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)) {
                        MaterialTheme(typography = VoxTypography) {
                            VoxBottomBar(currentTab = tab, shellOverlay = overlay)
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        val ctx = "width ${widthDp}dp"

        // (a) the display really is this wide, at font scale 1.0.
        assertEquals("$ctx: the qualifier must set the display width", widthDp.toFloat(), rule.onRoot().fetchSemanticsNode().size.width / density, 1f)
        assertEquals("$ctx: font scale is 1.0", 1f, fontScale, 0f)

        val trackStepPx = trackingEm * sizeSp * density
        val marginPx = 2f * density - 1f // 2 dp, less one pixel of rounding

        items.forEach { sel ->
            Snapshot.withMutableSnapshot {
                tab = sel.selectTab
                overlay = sel.selectOverlay
            }
            rule.waitForIdle()
            val where = "$ctx, ${sel.plain} selected"

            // (e) height: 1 dp horizon + 80 dp, no height moves.
            val barHeightPx = rule.onNodeWithTag("bar").fetchSemanticsNode().size.height
            assertEquals("$where: bar height is 81 dp", 81f * density, barHeightPx.toFloat(), 1.5f)

            // (b) five labels, in order, capitals, only the selected flanked.
            val shown = labels()
            assertEquals("$where: five labels", 5, shown.size)
            items.forEachIndexed { i, item ->
                val expected = if (item === sel) "+ ${item.caps} +" else item.caps
                assertEquals("$where: label $i", expected, shown[i].text)
            }

            // (c) one line each; (d) tracking really applied.
            shown.forEachIndexed { i, label ->
                assertEquals("$where: '${label.text}' is one line", 1, label.lines)
                assertEquals("$where: '${label.text}' size (sp) is this width's bucket figure", sizeSp, label.sizeSp, 0.01f)
                assertEquals("$where: '${label.text}' tracking (em) is this width's bucket figure", trackingEm, label.trackingEm, 0.001f)
                val minWidthPx = label.text.length * trackStepPx
                assertTrue(
                    "$where: '${label.text}' width ${label.right - label.left}px is below ${minWidthPx}px (tracking not applied?)",
                    label.right - label.left >= minWidthPx,
                )
            }

            // (h) one baseline: every label sits at the same height, whichever tab is selected.
            val baseline0 = shown[0].baseline
            shown.forEach { assertEquals("$where: '${it.text}' shares the one label baseline", baseline0, it.baseline, 1f) }

            // (f) the selected label clears the glass and its neighbours by 2 dp.
            val i = items.indexOf(sel)
            val s = shown[i]
            val rootWidthPx = rule.onRoot().fetchSemanticsNode().size.width.toFloat()
            assertTrue("$where: left edge ${s.left}px is under 2 dp", s.left >= marginPx)
            assertTrue("$where: right edge ${s.right}px is within 2 dp of $rootWidthPx", s.right <= rootWidthPx - marginPx)
            if (i > 0) assertTrue("$where: ${s.left - shown[i - 1].right}px clear of the left neighbour is under 2 dp", s.left - shown[i - 1].right >= marginPx)
            if (i < 4) assertTrue("$where: ${shown[i + 1].left - s.right}px clear of the right neighbour is under 2 dp", shown[i + 1].left - s.right >= marginPx)

            // (g) TalkBack reads the plain name, never the flanks.
            val descriptions = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .flatMap { it.config[SemanticsProperties.ContentDescription] }
            items.forEach { item ->
                assertTrue("$where: a content description '${item.plain}' exists", descriptions.contains(item.plain))
            }
            assertTrue("$where: no content description carries the flanks: $descriptions", descriptions.none { it.contains("+") })
        }
    }

    /** Compact (320 dp, the Android floor): 8 sp at 0.09 em. */
    @Test
    @Config(qualifiers = "w320dp-h640dp-420dpi")
    fun width320_everyLabelOneLine_height81_selectedClearOfEdgesAndNeighbours() = proveBar(320, 640, 8f, 0.09f)

    /** Regular (360 dp): 8 sp at 0.18 em. */
    @Test
    @Config(qualifiers = "w360dp-h780dp-420dpi")
    fun width360_everyLabelOneLine_height81_selectedClearOfEdgesAndNeighbours() = proveBar(360, 780, 8f, 0.18f)

    /** Large (411 dp): 8.9 sp at 0.20 em. */
    @Test
    @Config(qualifiers = "w411dp-h891dp-420dpi")
    fun width411_everyLabelOneLine_height81_selectedClearOfEdgesAndNeighbours() = proveBar(411, 891, 8.9f, 0.20f)

    /** Compact's last width: 8 sp at 0.09 em. */
    @Test
    @Config(qualifiers = "w359dp-h780dp-420dpi")
    fun width359_everyLabelOneLine_height81_selectedClearOfEdgesAndNeighbours() = proveBar(359, 780, 8f, 0.09f)

    /** Regular's last width: 8 sp at 0.18 em. */
    @Test
    @Config(qualifiers = "w409dp-h820dp-420dpi")
    fun width409_everyLabelOneLine_height81_selectedClearOfEdgesAndNeighbours() = proveBar(409, 820, 8f, 0.18f)

    /** Large's first width: 8.9 sp at 0.20 em. */
    @Test
    @Config(qualifiers = "w410dp-h820dp-420dpi")
    fun width410_everyLabelOneLine_height81_selectedClearOfEdgesAndNeighbours() = proveBar(410, 820, 8.9f, 0.20f)
}
