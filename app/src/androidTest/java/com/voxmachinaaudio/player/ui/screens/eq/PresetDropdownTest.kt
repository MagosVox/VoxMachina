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

package com.voxmachinaaudio.player.ui.screens.eq

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI test for [PresetDropdown] — Rite of the Open Export, G1.7.
 *
 * Verifies that when `onExportFile` is non-null, the dropdown contains an
 * "Export to File…" entry that, when clicked, invokes the callback exactly once.
 */
@RunWith(AndroidJUnit4::class)
class PresetDropdownTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun export_entry_present_and_invokes_callback_when_clicked() {
        var exportCount = 0
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                PresetDropdown(
                    presets = emptyList(),
                    enabled = true,
                    activePresetName = null,
                    onLoad = {},
                    onSaveNew = {},
                    onSaveToCurrent = {},
                    onDelete = {},
                    onRename = { _, _ -> },
                    onResetFlat = {},
                    onImportFile = {},
                    onSearchAutoEq = {},
                    onExportFile = { exportCount++ },
                )
            }
        }
        // Open the dropdown via the "Presets" anchor.
        composeRule.onNodeWithText("Presets").performClick()
        // Export entry visible.
        composeRule.onNodeWithText("Export to File…").assertIsDisplayed()
        // Click it; assert callback fired.
        composeRule.onNodeWithText("Export to File…").performClick()
        assertEquals(1, exportCount)
    }
}
