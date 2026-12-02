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

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.voxmachinaaudio.player.ui.components.AmbientStyle
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Rite of the Shared Witness, G1 (cure round): the picker's Share entry label. It reads "Share" at rest and "Share · crafting"
 * while the craft is not Idle (Crafting or Pending), so a greyed Share says why it is greyed. Greyed in place, never hidden.
 *
 * [ShareItemUnderTest] composes the real `AmbientStyleMenu` with `shareCrafting` as the craft-state input; the test opens its dropdown. The label strings are the coordinator's literals.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class ShareMenuLabelTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Composable
    private fun ShareItemUnderTest(crafting: Boolean) {
        MaterialTheme { AmbientStyleMenu(currentStyle = AmbientStyle.BLUR, onStyleSelected = {}, shareEnabled = true, shareCrafting = crafting) }
    }

    /** Opens the picker (its dropdown is a popup), then counts the nodes whose text is exactly [text]. */
    private fun open() {
        rule.onNodeWithContentDescription("Ambient Style").performClick()
        rule.waitForIdle()
    }

    private fun count(text: String): Int = rule.onAllNodesWithText(text).fetchSemanticsNodes().size

    /**
     * TA1 (what tested): the Share entry composed with the craft Idle; asserts the text "Share" is present once and
     *   "Share · crafting" is absent.
     * TA2 (user-observable): at rest the picker says plain Share.
     * TA3 (semantics): cure round (the label shows while the craft is not Idle and is absent at Idle); "gated = greyed in place".
     *   BITE: a label that never changes fails the crafting test; one that always shows "crafting" fails here.
     */
    @Test
    fun atIdleTheEntryReadsShareAndNeverCrafting() {
        rule.setContent { ShareItemUnderTest(crafting = false) }
        rule.waitForIdle()
        open()
        assertEquals(1, count("Share"))
        assertEquals(0, count("Share · crafting"))
    }

    /**
     * TA1: the Share entry composed with the craft not Idle; asserts "Share · crafting" is present once and the bare "Share" is
     *   absent.
     * TA2: while the card is being made the entry tells the listener it is working, and does not offer a second Share.
     * TA3: cure round; lock G1.7 (Share greyed in place while a craft runs). BITE: a label that ignores the craft state fails.
     */
    @Test
    fun whileCraftingTheEntryReadsShareCrafting() {
        rule.setContent { ShareItemUnderTest(crafting = true) }
        rule.waitForIdle()
        open()
        assertEquals(1, count("Share · crafting"))
        assertEquals(0, count("Share"))
    }
}
