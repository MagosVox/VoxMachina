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

import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.ui.components.AmbientStyle
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose UI test for [AmbientStyleMenu] — Rite of the Folded Stable Gate 1.
 *
 * Verifies accordion behavior:
 * - AC1: when currentStyle == MINIMAL, both Photographic and Procedural
 *   accordions are collapsed on initial expansion. Minimal is the top-level
 *   leaf; Noise Wash lives inside Procedural so its label is NOT in the tree
 *   when Procedural is collapsed.
 * - AC2/AC3/I2: when currentStyle ∈ Procedural (AURORA), the Procedural
 *   accordion auto-expands on initial expansion; its children are visible and
 *   Photographic children are not.
 * - AC4/I1: mutually-exclusive open-category — tapping a closed parent opens it
 *   AND closes the previously-open one in the same recomposition.
 *
 * Additional tests per Sealed Archeotech rite rev1 §G1 P2-A (2026-05-19):
 * - T-G1: [auramiteShimmer_archeotech_gated_on_sub33_api] — assert that tapping
 *   AURAMITE_SHIMMER on a sub-API-33 runner does NOT invoke onStyleSelected
 *   (archeotech-greyed entry shows hint instead). Runs only on API < 33 via
 *   Assume; Assume-skipped on API 33+ runners by design.
 * - T-G2: [materialCategory_autoExpands_when_MaterialStyle_active] — assert the
 *   Material accordion auto-opens and shows AURAMITE_SHIMMER when currentStyle is a
 *   MATERIAL member, and Photographic children remain hidden. API-agnostic.
 *   Accordion label "3D" renamed to "Material" 2026-05-20 by Rite of the Glass Vigil.
 */
@RunWith(AndroidJUnit4::class)
class AmbientStyleMenuTest {

    @get:Rule
    val composeRule = createComposeRule()

    /**
     * G1-T1 (AC1): MINIMAL active → both categories collapsed.
     * Parents visible; children of both Photographic and Procedural hidden.
     */
    @Test
    fun minimalActive_bothCategoriesCollapsed() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                var style by remember { mutableStateOf(AmbientStyle.MINIMAL) }
                AmbientStyleMenu(currentStyle = style, onStyleSelected = { style = it })
            }
        }
        // Open the dropdown via the trigger icon.
        composeRule.onNodeWithText("Ambient Style").assertDoesNotExist()
        composeRule.onNodeWithText("Photographic").assertDoesNotExist()
        // Click the IconButton via its content description proxy: it's an Icon
        // with description "Ambient Style", so use onNodeWithContentDescription.
        composeRule.onNode(
            androidx.compose.ui.test.hasContentDescription("Ambient Style"),
        ).performClick()

        composeRule.onNodeWithText("Photographic").assertIsDisplayed()
        composeRule.onNodeWithText("Procedural").assertIsDisplayed()
        // Minimal is top-level leaf, always visible.
        composeRule.onNodeWithText("Minimal").assertIsDisplayed()
        // Children of both accordions hidden (Noise Wash lives in Procedural).
        composeRule.onNodeWithText("  Blur").assertDoesNotExist()
        composeRule.onNodeWithText("  Aurora").assertDoesNotExist()
        composeRule.onNodeWithText("  Noise Wash").assertDoesNotExist()
    }

    /**
     * G1-T2 (AC2/AC3/I2): AURORA active → Procedural auto-expands; Aurora child
     * visible; Blur (Photographic) child NOT visible.
     */
    @Test
    fun auroraActive_proceduralAutoExpanded_photographicCollapsed() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                var style by remember { mutableStateOf(AmbientStyle.AURORA) }
                AmbientStyleMenu(currentStyle = style, onStyleSelected = { style = it })
            }
        }
        composeRule.onNode(
            androidx.compose.ui.test.hasContentDescription("Ambient Style"),
        ).performClick()

        composeRule.onNodeWithText("Procedural").assertIsDisplayed()
        composeRule.onNodeWithText("Photographic").assertIsDisplayed()
        // Procedural child visible (indented).
        composeRule.onNodeWithText("  Aurora").assertIsDisplayed()
        // Photographic child NOT visible.
        composeRule.onNodeWithText("  Blur").assertDoesNotExist()
    }

    /**
     * G1-T3 (AC4/I1): AURORA active, tap Photographic parent → mutually-exclusive
     * switch. Aurora child disappears; Blur child appears.
     */
    @Test
    fun tapPhotographic_swapsOpenCategory() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                var style by remember { mutableStateOf(AmbientStyle.AURORA) }
                AmbientStyleMenu(currentStyle = style, onStyleSelected = { style = it })
            }
        }
        composeRule.onNode(
            androidx.compose.ui.test.hasContentDescription("Ambient Style"),
        ).performClick()

        // Initial: Procedural open, Aurora visible, Blur hidden.
        composeRule.onNodeWithText("  Aurora").assertIsDisplayed()
        composeRule.onNodeWithText("  Blur").assertDoesNotExist()

        // Tap Photographic parent.
        composeRule.onNodeWithText("Photographic").performClick()

        // After swap: Blur visible, Aurora hidden.
        composeRule.onNodeWithText("  Blur").assertIsDisplayed()
        composeRule.onNodeWithText("  Aurora").assertDoesNotExist()
    }

    /**
     * T-G2 (Sealed Archeotech P2-A): AURAMITE_SHIMMER active → Material accordion
     * auto-expands; "Auramite Shimmer" child is visible; Photographic children
     * (e.g., "Blur") are NOT visible (Photographic remains collapsed). Sibling
     * Cinematic accordion (introduced 2026-05-20 by Rite of the Glass Vigil) is
     * visible as a parent row but its children remain collapsed.
     *
     * API-agnostic — accordion expansion logic does not depend on SDK level.
     * The entry may be archeotech-greyed on sub-API-33 runners but is still
     * present in the tree, satisfying the auto-expand invariant.
     */
    @Test
    fun materialCategory_autoExpands_when_MaterialStyle_active() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                var style by remember { mutableStateOf(AmbientStyle.AURAMITE_SHIMMER) }
                AmbientStyleMenu(currentStyle = style, onStyleSelected = { style = it })
            }
        }
        composeRule.onNode(
            androidx.compose.ui.test.hasContentDescription("Ambient Style"),
        ).performClick()

        // Material category label is present (always visible as a parent row).
        composeRule.onNodeWithText("Material").assertIsDisplayed()
        // Cinematic accordion is its sibling — also visible as a parent row.
        composeRule.onNodeWithText("Cinematic").assertIsDisplayed()
        // Material accordion auto-opened: Auramite Shimmer child visible (indented).
        composeRule.onNodeWithText("  Auramite Shimmer").assertIsDisplayed()
        // Photographic accordion remains collapsed: Blur child NOT in tree.
        composeRule.onNodeWithText("  Blur").assertDoesNotExist()
        // Cinematic accordion remains collapsed: Singularity child NOT in tree.
        composeRule.onNodeWithText("  Singularity").assertDoesNotExist()
    }

    /**
     * T-G1 (Sealed Archeotech P2-A): on a sub-API-33 runner, tapping the
     * AURAMITE_SHIMMER picker entry does NOT invoke [onStyleSelected] — the
     * archeotech-gated path surfaces an inline hint instead.
     *
     * Runs only on API < 33 (Android 13 / Tiramisu). The test Assume-skips on
     * API 33+ runners, where the entry is enabled and selecting it is the normal
     * flow. CI must supply at least one sub-33 runner; if none are available the
     * test is silently skipped on all runners — acceptable per rev1 doc.
     *
     * Load-bearing assertion: [onStyleSelected] is NOT called → the tracked
     * [AmbientStyle] state remains [AmbientStyle.MINIMAL] after the tap. The
     * archeotech Convention #12 inline-hint mechanism (swapping display text to
     * "  Requires Android 13+") is intentionally not tested here, as it is a
     * text-content side-effect that cannot be directly asserted after tap without
     * a recomposition synchronization risk on the indented hint string.
     */
    @Test
    fun auramiteShimmer_archeotech_gated_on_sub33_api() {
        Assume.assumeTrue(
            "Skipped on API 33+: entry is enabled on Tiramisu; test verifies sub-33 gating only.",
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU,
        )

        var selectedStyle = AmbientStyle.MINIMAL
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                // currentStyle = MINIMAL so Material accordion starts collapsed;
                // user must explicitly expand it to reach AURAMITE_SHIMMER.
                var style by remember { mutableStateOf(AmbientStyle.MINIMAL) }
                AmbientStyleMenu(
                    currentStyle = style,
                    onStyleSelected = {
                        style = it
                        selectedStyle = it
                    },
                )
            }
        }

        // Open the dropdown.
        composeRule.onNode(
            androidx.compose.ui.test.hasContentDescription("Ambient Style"),
        ).performClick()

        // Expand the Material accordion by tapping its parent row.
        composeRule.onNodeWithText("Material").performClick()

        // Auramite Shimmer child is now in the tree (indented).
        composeRule.onNodeWithText("  Auramite Shimmer").assertIsDisplayed()

        // Tap the gated entry — on sub-API-33 this triggers the archeotech hint,
        // NOT a style selection.
        composeRule.onNodeWithText("  Auramite Shimmer").performClick()

        // Load-bearing assertion: onStyleSelected was NOT called;
        // selectedStyle remains MINIMAL (the initial value).
        assert(selectedStyle == AmbientStyle.MINIMAL) {
            "Expected onStyleSelected to NOT be called on archeotech-gated entry " +
                "(API ${Build.VERSION.SDK_INT} < 33), but got: $selectedStyle"
        }
    }
}
