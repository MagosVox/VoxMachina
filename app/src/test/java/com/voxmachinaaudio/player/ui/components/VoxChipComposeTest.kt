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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * [VoxChip] behaves as a chip should and keeps its states apart.
 *
 * TA1: selected and unselected chips keep their selected semantics when enabled and when disabled; a disabled chip
 *   reports not enabled; onClick fires once per click when enabled and never when disabled; every chip, however
 *   short its label, offers a touch target at least 48 dp wide and tall.
 * TA2: the oracle (48 dp) is written here, not read from the code under test. NOT covered: rendered pixels (window
 *   capture is unavailable under Robolectric here; the disabled-selected colours are pinned in VoxChipSourcePinTest),
 *   label colours and the cut-corner path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoxChipComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private var selectedState by mutableStateOf(false)
    private var enabledState by mutableStateOf(true)

    private fun show(selected: Boolean, enabled: Boolean, onClick: () -> Unit = {}, label: String = "A") {
        selectedState = selected
        enabledState = enabled
        rule.setContent {
            MaterialTheme {
                Box(Modifier.background(Color.Black).padding(8.dp)) {
                    VoxChip(
                        selected = selectedState,
                        onClick = onClick,
                        label = { Text(label) },
                        enabled = enabledState,
                        modifier = Modifier.testTag("chip"),
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun set(selected: Boolean, enabled: Boolean) {
        Snapshot.withMutableSnapshot {
            selectedState = selected
            enabledState = enabled
        }
        rule.waitForIdle()
    }

    @Test
    fun selectedStateSurvivesBothEnabledAndDisabled() {
        show(selected = true, enabled = true)
        rule.onNodeWithTag("chip").assertIsSelected().assertIsEnabled()
        set(selected = true, enabled = false)
        rule.onNodeWithTag("chip").assertIsSelected().assertIsNotEnabled()
    }

    @Test
    fun unselectedDisabledIsNotSelectedAndNotEnabled() {
        show(selected = false, enabled = false)
        rule.onNodeWithTag("chip").assertIsNotSelected().assertIsNotEnabled()
    }

    @Test
    fun clickFiresWhenEnabled() {
        val clicks = mutableIntStateOf(0)
        show(selected = false, enabled = true, onClick = { clicks.intValue++ })
        rule.onNodeWithTag("chip").performClick()
        rule.waitForIdle()
        assertEquals(1, clicks.intValue)
    }

    @Test
    fun clickDoesNotFireWhenDisabled() {
        val clicks = mutableIntStateOf(0)
        show(selected = true, enabled = false, onClick = { clicks.intValue++ })
        rule.onNodeWithTag("chip").performClick()
        rule.waitForIdle()
        assertEquals(0, clicks.intValue)
    }

    /** The semantics node's touch bounds (Material's minimum interactive size grows them past the drawn chip). */
    private fun assertTouchTarget48() {
        val node = rule.onNodeWithTag("chip").fetchSemanticsNode()
        val density = rule.density.density
        val b = node.touchBoundsInRoot
        assertTrue("touch width ${b.width / density} dp is under 48", b.width / density >= 47.5f)
        assertTrue("touch height ${b.height / density} dp is under 48", b.height / density >= 47.5f)
    }

    @Test
    fun touchTargetIsAtLeast48dpForAShortLabel() {
        show(selected = false, enabled = true, label = "A")
        assertTouchTarget48()
    }

    @Test
    fun touchTargetIsAtLeast48dpTallForALongLabelToo() {
        show(selected = true, enabled = true, label = "A longer chip label")
        assertTouchTarget48()
    }
}
