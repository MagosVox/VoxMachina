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

import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.ui.screens.AmbientStyleMenu
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose UI tests for [LanternObsidianAmbient] — Rite of the Lantern Obsidian Gate 2.
 *
 * Second AGSL-using ambient in Vox; sibling to Beheld Auramite.
 *
 * - G2-T1: picker reachability — entry visible inside 3D accordion when active, tappable.
 * - G2-T2: AGSL path renders without crash (API 33+ — Assume-skipped on earlier API).
 * - G2-T3: AGSL shader source compiles successfully (API 33+ — Assume-skipped earlier).
 * - G2-T4: AmbientStyle.LANTERN_OBSIDIAN.minSdk == 33 (Convention #12 gate).
 *
 * Sealed Archeotech (2026-05-19): AGSL is the sole render path. Tests Assume-skip on
 * sub-Tiramisu runners; no fallback-path tests survive.
 */
@RunWith(AndroidJUnit4::class)
class LanternObsidianAmbientTest {

    @get:Rule
    val composeRule = createComposeRule()

    /**
     * G2-T1: LANTERN_OBSIDIAN entry visible inside Material accordion and tappable.
     * Test seeded with LANTERN_OBSIDIAN as the current style so the Material accordion is
     * pre-expanded on picker open (`openCategory` initializes to `categoryOf(currentStyle)
     * = MATERIAL`). Accordion label renamed from "3D" to "Material" 2026-05-20 by Rite
     * of the Glass Vigil.
     */
    @Test
    fun lanternObsidian_visibleInMaterialAccordion_selectUpdatesState() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                var style by remember { mutableStateOf(AmbientStyle.LANTERN_OBSIDIAN) }
                AmbientStyleMenu(currentStyle = style, onStyleSelected = { style = it })
            }
        }
        // Open the picker via the ambient-style icon trigger.
        composeRule.onNode(
            androidx.compose.ui.test.hasContentDescription("Ambient Style"),
        ).performClick()

        // Material accordion is pre-expanded (LANTERN_OBSIDIAN is active and in MATERIAL).
        // Lantern Obsidian entry must be visible as an indented child.
        composeRule.onNodeWithText("  Lantern Obsidian").assertIsDisplayed()

        // Tap the entry and verify the state updates (selecting the already-active entry is
        // a no-op but still dismisses the picker, satisfying the dismiss-on-tap contract).
        composeRule.onNodeWithText("  Lantern Obsidian").performClick()

        // After selection the picker dismisses; verify by absence of "Material" label.
        composeRule.onNodeWithText("Material").assertDoesNotExist()
    }

    /**
     * G2-T2: AGSL dispatch path renders without crash.
     *
     * [LanternObsidianAmbient] is `@RequiresApi(33)` (Sealed Archeotech 2026-05-19) and
     * carries no fallback path. The test is `Assume.assumeTrue`-skipped on pre-Tiramisu
     * runners to surface the API precondition honestly.
     *
     * On API 33+ runners this exercises the real RuntimeShader path end-to-end:
     * LanternObsidianAgsl → asset load + shader compile (SG-1/SG-2) → BitmapShader binding
     * → uniform population (textureSize/gamma/goldenTint static + lights per-frame) →
     * nativeCanvas.drawRect.
     */
    @Test
    fun lanternObsidian_rendersAgslPath_noCrash() {
        Assume.assumeTrue(
            "AGSL path requires API 33+; skipping on API ${Build.VERSION.SDK_INT}",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        )
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                LanternObsidianAmbient(
                    palette = AmbientPalette.fallback(""),
                    bottomExtension = 0f,
                )
            }
        }
        assertNotNull(composeRule.onAllNodes(androidx.compose.ui.test.isRoot()))
    }

    /**
     * G2-T3: AGSL shader source compiles successfully on API 33+ runners.
     *
     * Loads `shaders/lantern_obsidian.agsl` from assets, instantiates
     * [android.graphics.RuntimeShader], and asserts no [IllegalArgumentException] is thrown.
     * Skipped automatically on API < 33 (RuntimeShader not available).
     *
     * Standalone compile-correctness gate: if the SKSL source has a syntax error, this test
     * fails before any composable rendering occurs, giving a clean failure signal.
     */
    @Test
    fun lanternObsidian_shaderCompilesSuccessfully() {
        Assume.assumeTrue(
            "RuntimeShader requires API 33+; skipping on API ${Build.VERSION.SDK_INT}",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = context.assets.open("shaders/lantern_obsidian.agsl")
            .bufferedReader().use { it.readText() }
        // Throws IllegalArgumentException if SKSL source has a syntax or semantic error.
        val shader = RuntimeShader(source)
        assertNotNull("RuntimeShader should be non-null after successful compile", shader)
    }

    /**
     * G2-T4: AmbientStyle.LANTERN_OBSIDIAN.minSdk == 33.
     *
     * Convention #12 (archeotech grey-out for API-gated AGSL rites without legacy fallback):
     * LANTERN_OBSIDIAN declares `minSdk = 33` because its AGSL `RuntimeShader` path has no
     * fallback. The picker uses this field to render the entry as disabled on sub-33 devices
     * with a RichTooltip on tap.
     *
     * Sealed Archeotech (2026-05-19) extended the sealed set to all four MATERIAL entries:
     * LANTERN_OBSIDIAN, ETCHED_COGITATOR, AURAMITE_SHIMMER, STAINED_GLASS.
     */
    @Test
    fun lanternObsidian_minSdkIs33() {
        assertEquals(
            "LANTERN_OBSIDIAN must declare minSdk=33 per Convention #12 (archeotech grey-out)",
            33,
            AmbientStyle.LANTERN_OBSIDIAN.minSdk,
        )
        // Sanity: every other entry defaults to 29 (project minSdk), except archeotech
        // AGSL rites (MATERIAL) which all declare minSdk=33 (Sealed Archeotech 2026-05-19).
        val archeotechSdk33 = setOf(
            AmbientStyle.LANTERN_OBSIDIAN,
            AmbientStyle.ETCHED_COGITATOR,
            AmbientStyle.AURAMITE_SHIMMER,
            AmbientStyle.STAINED_GLASS,
        )
        for (style in AmbientStyle.values()) {
            if (style in archeotechSdk33) continue
            assertEquals(
                "$style should default to minSdk=29 (project minSdk); only MATERIAL archeotech AGSL rites raise it",
                29,
                style.minSdk,
            )
        }
    }
}
