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

package com.voxmachinaaudio.player.ui.screens.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Sounding Line, G2 (L1): the Settings > Display "Player Visualizer" row, the real [SettingsDisplaySection]
 * composed under Robolectric. The expected titles and the row order are the lock's own words ("last in the section, after
 * Text Contrast"), not read from the code under test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SettingsDisplaySectionPlayerVisualizerComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private var keepScreenOn by mutableStateOf(false)
    private var playerVisualizer by mutableStateOf(false)
    private val keepCalls = mutableListOf<Boolean>()
    private val visualizerCalls = mutableListOf<Boolean>()

    private fun host(visualizerHandler: Boolean = true) {
        rule.setContent {
            VoxMachinaSecundusTheme {
                // The section emits its rows as siblings into its caller's Column (SettingsScreen); the bare root would overlap them.
                androidx.compose.foundation.layout.Column {
                SettingsDisplaySection(
                    keepScreenOn = keepScreenOn,
                    onKeepScreenOnChanged = { keepCalls += it; keepScreenOn = it },
                    onTextContrastTap = {},
                    playerVisualizer = playerVisualizer,
                    onPlayerVisualizerChanged = if (visualizerHandler) { v -> visualizerCalls += v; playerVisualizer = v } else null,
                )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun switches(): List<SemanticsNode> =
        rule.onAllNodes(isToggleable()).fetchSemanticsNodes().sortedBy { it.boundsInRoot.top }

    /**
     * TA1 (what tested): the DISPLAY section composed with a Text Contrast tap-out: the text "Player Visualizer" exists
     *   exactly once; it sits below "Keep screen on during playback" and below "Text Contrast" and its explanatory line
     *   (so it is after them); and no other text node in the section lies below it. Fails if the row is absent, titled
     *   otherwise, or placed before the Text Contrast row or anywhere but last.
     * TA2 (user-observable): Settings > Display ends with one new switch, "Player Visualizer", under Text Contrast; nothing
     *   else in the section moved.
     * TA3 (semantics): L1 ("one ToggleSetting row last in the Display section (after Text Contrast)"), the Regent's PF-6
     *   title. Does NOT attest the closing rule's place (`SettingsSectionClosingRulePinTest` does) nor the pixels.
     */
    @Test
    fun playerVisualizerRow_existsOnce_andIsLastInTheSection() {
        host()
        rule.onNodeWithText("Player Visualizer").assertExists()
        assertEquals(1, rule.onAllNodesWithText("Player Visualizer").fetchSemanticsNodes().size)
        val top = { t: String -> rule.onNodeWithText(t).fetchSemanticsNode().boundsInRoot.top }
        val bottom = { t: String -> rule.onNodeWithText(t).fetchSemanticsNode().boundsInRoot.bottom }
        val pv = top("Player Visualizer")
        assertTrue("below Keep screen on", pv > bottom("Keep screen on during playback"))
        assertTrue("below Text Contrast", pv > top("Text Contrast"))
        assertTrue("below the Text Contrast line", pv > bottom("Lift the Engine's fainter text toward greater legibility."))
        // Nothing textual lies below it (the SectionHeader, the two toggles' titles and the Text Contrast pair are all above).
        val textNodes = rule.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Text)).fetchSemanticsNodes()
        assertTrue("the section has text nodes to compare", textNodes.size >= 4)
        assertTrue("no text node starts below Player Visualizer", textNodes.none { it.boundsInRoot.top > pv + 0.5f })
    }

    /**
     * TA1 (what tested): with the default `playerVisualizer = false` the second switch reads off, and is enabled when a
     *   handler is given; one click on it calls the handler exactly once with `true`, after which the switch reads on and
     *   the Keep-screen-on switch (the first) is unchanged and its handler was never called; a second click calls it with
     *   `false`. Fails if the row is wired to the keep-screen-on handler or inert.
     * TA2 (user-observable): tapping "Player Visualizer" flips that switch and only that switch.
     * TA3 (semantics): L1 (the row toggles the setting; the mirror of the keep-screen-on row). Does NOT attest persistence
     *   (`PlaybackStateStorePlayerVisualizerTest`) or the screen's reaction.
     */
    @Test
    fun playerVisualizerRow_togglesTheSetting_andNotKeepScreenOn() {
        host()
        assertEquals("two switches in the section", 2, switches().size)
        rule.onAllNodes(isToggleable())[1].assertIsOff().assertIsEnabled()
        rule.onAllNodes(isToggleable())[1].performClick()
        rule.waitForIdle()
        assertEquals(listOf(true), visualizerCalls)
        assertTrue("keep-screen-on handler never called", keepCalls.isEmpty())
        rule.onAllNodes(isToggleable())[1].assertIsOn()
        rule.onAllNodes(isToggleable())[0].assertIsOff()
        rule.onAllNodes(isToggleable())[1].performClick()
        rule.waitForIdle()
        assertEquals(listOf(true, false), visualizerCalls)
    }

    /**
     * TA1 (what tested): with `onPlayerVisualizerChanged = null` (a caller that does not wire it, e.g. a preview) the row
     *   is still shown but its switch is disabled, as the keep-screen-on row is when its handler is null.
     * TA2 (user-observable): a Settings host that does not offer the setting shows it greyed in place, never hidden and
     *   never a live switch that does nothing.
     * TA3 (semantics): the mirror of `onKeepScreenOnChanged: ((Boolean) -> Unit)?`; gated things are greyed in place.
     */
    @Test
    fun playerVisualizerRow_isGreyedInPlace_whenUnwired() {
        host(visualizerHandler = false)
        rule.onNodeWithText("Player Visualizer").assertExists()
        rule.onAllNodes(isToggleable())[1].assertIsNotEnabled()
    }
}
