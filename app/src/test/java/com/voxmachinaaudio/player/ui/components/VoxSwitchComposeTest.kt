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
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * [VoxSwitch] behaves as a switch should and draws only from the state it is given.
 *
 * TA1: with a callback the node carries Role.Switch and a toggleable state that follows `checked`; a click fires
 *   onCheckedChange(!checked) once; a disabled switch reports not enabled and never fires; the touch target is at
 *   least 48 dp wide and tall; with a null callback the node has no Role, no toggle state and no click action; a
 *   switch whose caller keeps `checked` false (a refused toggle) still fires the callback and stays Off.
 * TA2: the oracle (48 dp, the roles) is written here, not read from the code under test. NOT covered: rendered pixels
 *   (window capture is unavailable under Robolectric here), the palette and the thumb travel.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoxSwitchComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private var checkedState by mutableStateOf(false)
    private var enabledState by mutableStateOf(true)

    private fun show(
        checked: Boolean,
        enabled: Boolean = true,
        onCheckedChange: ((Boolean) -> Unit)? = {},
    ) {
        checkedState = checked
        enabledState = enabled
        rule.setContent {
            MaterialTheme {
                Box(Modifier.background(Color.Black).padding(8.dp)) {
                    VoxSwitch(
                        checked = checkedState,
                        onCheckedChange = onCheckedChange,
                        enabled = enabledState,
                        modifier = Modifier.testTag("sw"),
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun toggleState(): ToggleableState? =
        rule.onNodeWithTag("sw").fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState)

    @Test
    fun withACallbackTheNodeIsASwitchWhoseStateFollowsChecked() {
        show(checked = false)
        assertEquals(Role.Switch, rule.onNodeWithTag("sw").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role))
        assertEquals(ToggleableState.Off, toggleState())
        Snapshot.withMutableSnapshot { checkedState = true }
        rule.waitForIdle()
        assertEquals(ToggleableState.On, toggleState())
    }

    @Test
    fun clickFiresOnCheckedChangeWithTheOppositeValueOnce() {
        val received = mutableListOf<Boolean>()
        show(checked = false, onCheckedChange = { received += it })
        rule.onNodeWithTag("sw").performClick()
        rule.waitForIdle()
        assertEquals(listOf(true), received)

        received.clear()
        Snapshot.withMutableSnapshot { checkedState = true }
        rule.waitForIdle()
        rule.onNodeWithTag("sw").performClick()
        rule.waitForIdle()
        assertEquals(listOf(false), received)
    }

    @Test
    fun disabledSwitchReportsNotEnabledAndNeverFires() {
        val clicks = mutableIntStateOf(0)
        show(checked = true, enabled = false, onCheckedChange = { clicks.intValue++ })
        rule.onNodeWithTag("sw").assertIsNotEnabled()
        rule.onNodeWithTag("sw").performClick()
        rule.waitForIdle()
        assertEquals(0, clicks.intValue)
        assertEquals(ToggleableState.On, toggleState())
    }

    @Test
    fun enabledSwitchReportsEnabled() {
        show(checked = false, enabled = true)
        rule.onNodeWithTag("sw").assertIsEnabled()
    }

    @Test
    fun touchTargetIsAtLeast48dpWideAndTall() {
        show(checked = false)
        val node = rule.onNodeWithTag("sw").fetchSemanticsNode()
        val density = rule.density.density
        val b = node.touchBoundsInRoot
        assertTrue("touch width ${b.width / density} dp is under 48", b.width / density >= 47.5f)
        assertTrue("touch height ${b.height / density} dp is under 48", b.height / density >= 47.5f)
    }

    @Test
    fun nullCallbackEmitsNoRoleNoToggleStateAndNoClickAction() {
        show(checked = true, onCheckedChange = null)
        val config = rule.onNodeWithTag("sw").fetchSemanticsNode().config
        assertNull("Role", config.getOrNull(SemanticsProperties.Role))
        assertNull("ToggleableState", config.getOrNull(SemanticsProperties.ToggleableState))
        assertNull("OnClick", config.getOrNull(SemanticsActions.OnClick))
    }

    @Test
    fun refusedToggleFiresTheCallbackAndTheThumbStaysOff() {
        val clicks = mutableIntStateOf(0)
        // A bit-perfect refusal: the caller shows its message and leaves `checked` false.
        show(checked = false, onCheckedChange = { clicks.intValue++ })
        rule.onNodeWithTag("sw").performClick()
        rule.waitForIdle()
        assertEquals(1, clicks.intValue)
        assertEquals(ToggleableState.Off, toggleState())
    }
}
