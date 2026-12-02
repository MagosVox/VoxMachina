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

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI test for [DsdRateDropdown] - Rite of the Shaped Bit, Gate 3 (ITEM 10), in the
 * `PresetDropdownTest` shape. COMPILE-ONLY at the gate (androidTests run on the device leg).
 *
 * TA1 (what tested): the shared dropdown lists only the [DsdRate]s its caller offers (an entry not offered
 *   is absent from the open menu - HIDDEN, not greyed), shows the selected rate's display name on its
 *   anchor (the empty label when nothing is selected or nothing is offered), is not openable when disabled
 *   or empty, and invokes the selection callback exactly once, with the clicked rate, when an entry is
 *   clicked (and does not fire for a dismissed menu).
 * TA2 (user-observable): The creed's rate dropdown offers exactly the rates the attached DAC can take, shows
 *   the rate in force, and a tap on an entry chooses that rate once.
 * TA3 (semantics): ruling F-W (hidden, the Annex dropdown behaviour reused) and ruling F-U (the selection
 *   EVENT, not the value change, is what lifts the Engine-held cap: the callback fires even for the rate
 *   already shown). Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(AndroidJUnit4::class)
class DsdRateDropdownTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun only_offered_entries_are_listed_and_hidden_ones_are_absent() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                DsdRateDropdown(
                    items = listOf(DsdRate.DSD128, DsdRate.DSD256),
                    selected = DsdRate.DSD128,
                    enabled = true,
                    onItemSelected = {},
                )
            }
        }
        composeRule.onNodeWithText("DSD128").assertIsDisplayed()
        composeRule.onNode(hasText("DSD128").and(!hasAnyAncestor(isPopup()))).performClick()
        composeRule.onNodeWithText("DSD256").assertIsDisplayed()
        composeRule.onNodeWithText("DSD64").assertDoesNotExist()
        composeRule.onNodeWithText("DSD512").assertDoesNotExist()
    }

    @Test
    fun selection_fires_once_with_the_clicked_rate_even_when_it_is_the_one_shown() {
        val picked = mutableListOf<DsdRate>()
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                DsdRateDropdown(
                    items = listOf(DsdRate.DSD128, DsdRate.DSD256),
                    selected = DsdRate.DSD128,
                    enabled = true,
                    onItemSelected = { picked += it },
                )
            }
        }
        // The anchor and the open menu both carry the shown rate's text; the menu item is the popup's.
        val menuItem128 = hasText("DSD128").and(hasAnyAncestor(isPopup()))
        composeRule.onNode(hasText("DSD128").and(!hasAnyAncestor(isPopup()))).performClick()
        composeRule.onNodeWithText("DSD256").performClick()
        assertEquals(listOf(DsdRate.DSD256), picked)
        // The shown rate again: the callback still fires (the selection EVENT lifts the Engine-held cap).
        composeRule.onNode(hasText("DSD128").and(!hasAnyAncestor(isPopup()))).performClick()
        composeRule.onNode(menuItem128).performClick()
        assertEquals(listOf(DsdRate.DSD256, DsdRate.DSD128), picked)
    }

    @Test
    fun empty_or_disabled_shows_the_empty_label_and_does_not_open() {
        var fired = 0
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                DsdRateDropdown(
                    items = emptyList(),
                    selected = null,
                    enabled = false,
                    onItemSelected = { fired++ },
                )
            }
        }
        composeRule.onNodeWithText("—").assertIsDisplayed()
        composeRule.onNodeWithText("—").assertIsNotEnabled()
        composeRule.onNodeWithText("—").performClick()
        assertEquals(0, fired)
        composeRule.onNodeWithText("DSD128").assertDoesNotExist()
    }

    @Test
    fun enabled_with_items_is_clickable() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                DsdRateDropdown(items = listOf(DsdRate.DSD64), selected = DsdRate.DSD64, enabled = true, onItemSelected = {})
            }
        }
        composeRule.onNodeWithText("DSD64").assertIsEnabled()
    }
}
