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

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose proof-of-gating test for the "Wired Headphones" row in [OutputDevicePicker].
 *
 * ## Scope (Wired Petition G3 fixup — Fix 2)
 *
 * Gate G3 added a wired row gated on `if (wiredConnected)` in [OutputDevicePicker].
 * The Veritas audit found no exercised proof that the row appears and disappears with
 * the [wiredConnected] flag. This test provides the strongest proof the infra supports:
 * an instrumented Compose UI test on the real production composable.
 *
 * ## Proof path choice
 *
 * [OutputDevicePicker] is a `private fun` — unreachable from outside [SettingsScreen].
 * The screenshotTest source set cannot reference private composables from another file.
 * The instrumented Compose test path (this file) is the correct tier: [SettingsScreen]
 * is `internal`, accessible from the same Gradle module's androidTest source set, and
 * the wired row is rendered directly inside [SettingsScreen] when:
 *   - `currentPolicy = FidelityPolicy.HERETICAL` (triggers the output picker)
 *   - `wiredConnected = true` (renders the wired row)
 *
 * ## TA1 — What is tested
 *   - `wiredConnected = true` → "Wired Headphones" row node EXISTS in the composition tree.
 *   - `wiredConnected = false` → "Wired Headphones" row node DOES NOT EXIST.
 *
 * ## TA2 — User-observable behavior protected
 *   - Listener plugs in headphones → wired row appears, can be selected.
 *   - Listener unplugs headphones → wired row disappears, no orphaned row stays visible.
 *
 * ## TA3 — Semantics preserved
 *   - The `if (wiredConnected)` branch in [OutputDevicePicker] is load-bearing;
 *     this test locks it against accidental removal or refactor drift.
 */
@RunWith(AndroidJUnit4::class)
class OutputDevicePickerWiredRowTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    /**
     * TA1a — wiredConnected = true → "Wired Headphones" row IS present.
     *
     * Uses HERETICAL policy so the output device picker is rendered. Supplies the
     * minimal required parameters with default values for everything else.
     */
    @Test
    fun wiredRow_isPresent_whenWiredConnected() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.HERETICAL,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    wiredConnected = MutableStateFlow(true),
                    onHereticalWiredSelected = {},
                )
            }
        }

        composeTestRule
            .onNodeWithText("Wired Headphones")
            .assertIsDisplayed()
    }

    /**
     * TA1b — wiredConnected = false → "Wired Headphones" row is ABSENT.
     *
     * The `if (wiredConnected)` guard must suppress the row entirely when no jack is present.
     */
    @Test
    fun wiredRow_isAbsent_whenWiredNotConnected() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.HERETICAL,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    wiredConnected = MutableStateFlow(false),
                    onHereticalWiredSelected = null,
                )
            }
        }

        composeTestRule
            .onNodeWithText("Wired Headphones")
            .assertDoesNotExist()
    }
}
