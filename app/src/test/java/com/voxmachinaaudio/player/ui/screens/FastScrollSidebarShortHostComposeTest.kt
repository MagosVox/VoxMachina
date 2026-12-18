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

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.components.FastScrollSidebar
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The A-Z sidebar keeps every one of its 27 letters visible in a host too short for its natural size. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class FastScrollSidebarShortHostComposeTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `the sidebar shows all 27 letters in a 260 dp host`() {
        rule.setContent {
            Box(Modifier.height(260.dp)) {
                FastScrollSidebar(letterIndexMap = mapOf('A' to 0, 'M' to 5), listState = rememberLazyListState())
            }
        }
        rule.waitForIdle()

        val hidden = (listOf("#") + ('A'..'Z').map { it.toString() }).filter { letter ->
            runCatching { rule.onNodeWithText(letter).assertIsDisplayed() }.isFailure
        }
        val bounds = (listOf("#") + ('A'..'Z').map { it.toString() }).joinToString(" ") {
            "$it=" + runCatching { rule.onNodeWithText(it).fetchSemanticsNode().boundsInRoot.let { r -> "${r.top.toInt()}-${r.bottom.toInt()}" } }.getOrDefault("none")
        }
        assertTrue("letters not visible: $hidden (measured tops-bottoms: $bounds)", hidden.isEmpty())
    }

    @Test
    fun `a drag at the centre of the Z cell selects Z and scrolls to its row`() {
        lateinit var state: androidx.compose.foundation.lazy.LazyListState
        rule.setContent {
            state = rememberLazyListState()
            Box(Modifier.height(260.dp)) {
                androidx.compose.foundation.lazy.LazyColumn(state = state) {
                    items(100) { androidx.compose.material3.Text("row $it", Modifier.height(40.dp)) }
                }
                FastScrollSidebar(
                    letterIndexMap = mapOf('A' to 0, 'Y' to 40, 'Z' to 77),
                    listState = state,
                    modifier = Modifier.testTag("rail").align(androidx.compose.ui.Alignment.CenterEnd),
                )
            }
        }
        rule.waitForIdle()
        val cell = (260f - 8f) / 27f * 0.97f
        val zCentre = 4f + cell * 26.5f

        rule.onNodeWithTag("rail").performTouchInput {
            down(androidx.compose.ui.geometry.Offset(12f, zCentre))
            moveBy(androidx.compose.ui.geometry.Offset(0f, 2f))
            up()
        }
        rule.waitForIdle()

        org.junit.Assert.assertEquals(77, state.firstVisibleItemIndex)
    }
}
