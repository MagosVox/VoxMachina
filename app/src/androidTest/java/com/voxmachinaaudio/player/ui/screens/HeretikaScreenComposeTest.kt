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
import com.voxmachinaaudio.player.data.sanctum.HeretikaGates
import com.voxmachinaaudio.player.data.sanctum.heretikaGatesFlow
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import kotlinx.coroutines.flow.flowOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose smoke test for [HeretikaScreen].
 *
 * Verifies that [HeretikaScreen] composes without crash at a representative gate state
 * (Sanctum unlocked + XXVII read (named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV), 0 completions — renders Frontispiece header + Entry I locked).
 *
 * ## Scope (Gate B)
 *
 * This test only verifies no-crash composition and presence of key UI nodes at one
 * representative state. The full 8-state matrix and counter-example tests are Gate C
 * scope ([HeretikaScreenTitlesTest]).
 *
 * ## Note on Flow injection
 *
 * [HeretikaScreen] accepts three Flows and internally calls [heretikaGatesFlow]. The smoke
 * test injects static [flowOf] sources to pin the gate state without a real Room DB.
 *
 * Rite of the Other Account — Gate B.
 */
@RunWith(AndroidJUnit4::class)
class HeretikaScreenComposeTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    /**
     * Representative gate state: Sanctum unlocked, XXVII read, 0 completions.
     * Expected visible rows: Frontispiece (unlocked body) + Entry I (locked / hint).
     * Verifies no-crash composition and the header is present.
     */
    @Test
    fun heretikaScreen_composes_withoutCrash_atSanctumUnlockedZeroCompletions() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                HeretikaScreen(
                    onBack = {},
                    sanctumUnlockedFlow = flowOf(true),
                    xxviiReadFlow = flowOf(true),
                    hereticalCompletionsFlow = flowOf(0L),
                )
            }
        }

        // Screen header must be rendered
        composeTestRule
            .onNodeWithText("CODEX HERETIKA")
            .assertIsDisplayed()
    }

    /**
     * Pre-Sanctum gate state: Sanctum locked, XXVII unread, 0 completions.
     * The dais shows only the redacted Frontispiece hint row — no entry prose visible.
     * Verifies no-crash composition. The header must still be present.
     */
    @Test
    fun heretikaScreen_composes_withoutCrash_atPreSanctumState() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                HeretikaScreen(
                    onBack = {},
                    sanctumUnlockedFlow = flowOf(false),
                    xxviiReadFlow = flowOf(false),
                    hereticalCompletionsFlow = flowOf(0L),
                )
            }
        }

        composeTestRule
            .onNodeWithText("CODEX HERETIKA")
            .assertIsDisplayed()
    }
}
