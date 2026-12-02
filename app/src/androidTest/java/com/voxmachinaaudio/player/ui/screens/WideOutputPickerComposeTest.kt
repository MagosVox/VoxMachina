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

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.common.WideOutputTargetState
import com.voxmachinaaudio.player.ui.screens.settings.WideOutputSubBlock
import com.voxmachinaaudio.player.ui.screens.settings.WideTargetInputs
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WideOutputPickerComposeTest {
    @get:Rule val rule = createComposeRule()
    private val profiles = listOf(DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 1, endpointAddress = 1, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = 3, bitResolution = 24,
        maxPacketSize = 1024, sampleRates = setOf(48_000, 96_000),
    ))

    /**
     * TA1: Holds persistence pending after a real rate-menu selection without publishing a new saved pair;
     *   both dropdowns must expose disabled semantics and neither can open until the committed pair arrives.
     * TA2: During a slow save, the listener sees both choices held off instead of losing the first axis to a second edit.
     * TA3: Wide Measure I2 and Ergonomicus P1: pending intent is visibly guarded until coherent publication.
     */
    @Test fun a_pending_save_disables_both_selectors_until_the_pair_is_published() {
        var stored by mutableStateOf(WideOutputTargetState(10, 20, WideOutputTarget.AUTO))
        var pending by mutableStateOf(false)
        var selected: WideOutputTargetState? = null
        rule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(320, 600)) {
                    WideOutputSubBlock(
                        WideTargetInputs(stored, vendorId = 10, productId = 20, profiles = profiles, selectionInFlight = pending),
                        true, onTargetSelected = { selected = it; pending = true },
                    )
                }
            }
        }
        rule.onNodeWithContentDescription("Choose Sample rate").performClick()
        rule.onNodeWithText("96 kHz").performClick()
        rule.onNodeWithContentDescription("Choose Sample rate").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Choose Bit depth").assertIsNotEnabled()
        rule.onNodeWithText("Saving output choices…").assertExists()
        rule.onAllNodesWithText("24-bit").assertCountEquals(0)
        rule.runOnIdle { stored = checkNotNull(selected); pending = false }
        rule.onNodeWithText("96 kHz").assertExists()
        rule.onNodeWithContentDescription("Choose Bit depth").performClick()
        rule.onNodeWithText("24-bit").performClick()
        rule.runOnIdle { assertEquals(WideOutputTarget(96_000, 24), selected!!.target) }
    }

    /**
     * TA1: Opens the real Wide rate menu, selects 96k, and requires one DAC-keyed complete-pair callback.
     *   Opens it again, applies the preparation lock, and checks that the popup disappears and cannot select.
     * TA2: Wide offers Auto and saves a choice directly; a preparation lock closes an already-open chooser.
     * TA3: Wide Measure I2/I3 and the preflight stale-menu safeguard; no Apply or current-track rebuild.
     */
    @Test fun selecting_a_rate_publishes_one_pair_and_lock_closes_the_open_menu() {
        var stored by mutableStateOf(WideOutputTargetState(10, 20, WideOutputTarget.AUTO))
        var unlocked by mutableStateOf(true)
        val selections = mutableListOf<WideOutputTargetState>()
        rule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(320, 600)) {
                    WideOutputSubBlock(
                        WideTargetInputs(stored, vendorId = 10, productId = 20, profiles = profiles), unlocked,
                        onTargetSelected = { selections += it; stored = it },
                    )
                }
            }
        }
        rule.onAllNodesWithText("Auto").assertCountEquals(2)
        rule.onNodeWithContentDescription("Choose Sample rate").performClick()
        rule.onNodeWithText("96 kHz").performClick()
        rule.runOnIdle { assertEquals(listOf(WideOutputTargetState(10, 20, WideOutputTarget(96_000, null))), selections) }
        rule.onNodeWithContentDescription("Choose Sample rate").performClick()
        rule.runOnIdle { unlocked = false }
        rule.onAllNodesWithText("48 kHz").assertCountEquals(0)
        rule.runOnIdle { assertEquals(1, selections.size) }
    }

    /**
     * TA1: Opens a live menu, replaces its DAC identity and loaded target, and checks the old popup is removed.
     * TA2: A menu opened for a previous DAC cannot commit a stale choice after a device change.
     * TA3: Wide Measure I1/I2: menus are keyed to witnessed identity and revalidated at the write door.
     */
    @Test fun a_dac_swap_closes_the_previous_devices_menu() {
        var identity by mutableStateOf(10)
        val selections = mutableListOf<WideOutputTargetState>()
        rule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(320, 600)) {
                    WideOutputSubBlock(
                        WideTargetInputs(WideOutputTargetState(identity, 20, WideOutputTarget.AUTO),
                            vendorId = identity, productId = 20, profiles = profiles), true,
                        onTargetSelected = { selections += it },
                    )
                }
            }
        }
        rule.onNodeWithContentDescription("Choose Sample rate").performClick()
        rule.runOnIdle { identity = 30 }
        rule.onAllNodesWithText("96 kHz").assertCountEquals(0)
        rule.runOnIdle { assertEquals(0, selections.size) }
    }
}
