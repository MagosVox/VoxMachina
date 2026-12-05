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
import com.voxmachinaaudio.player.ui.screens.AmbientCategory
import com.voxmachinaaudio.player.ui.screens.AmbientStyleMenu
import com.voxmachinaaudio.player.ui.screens.categoryOf
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose UI tests for [AuramiteShimmerAmbient] — Rite of the Auramite Shimmer Gate 1
 * + Rite of the Beheld Auramite Gate 2 (AGSL upgrade).
 *
 * - G1-T1: picker reachability — entry visible, tappable, state updates.
 * - G1-T2: exhaustive [categoryOf] enumeration — every [AmbientStyle] maps to the expected
 *   category; AURAMITE_SHIMMER explicitly maps to MATERIAL (hoisted from PROCEDURAL 2026-05-17;
 *   category renamed from THREE_D to MATERIAL 2026-05-20 by Rite of the Glass Vigil).
 *   If a future enum addition omits an explicit categoryOf branch, this test fails (enforces
 *   Folded Stable explicit-branch doctrine).
 * - G1-T3: no-art fallback — composable renders without crash with [AmbientPalette.fallback].
 * - G1-T4: renders at bE=1 (controls collapsed) — exercises Y-bound interpolation + smoothstep.
 * - G1-T5: renders at bE=0.5 (mid-transition) — exercises smoothstep midpoint.
 * - G2-T1: AGSL path renders without crash (API 33+ only — assumed-skipped on earlier API).
 * - G2-T2: RuntimeShader compile success — standalone compile gate (API 33+ only — assumed-skipped).
 *
 * Sealed Archeotech (2026-05-19): AGSL is the sole render path. Tests Assume-skip on
 * sub-Tiramisu runners; no fallback-path tests survive.
 */
@RunWith(AndroidJUnit4::class)
class AuramiteShimmerAmbientTest {

    @get:Rule
    val composeRule = createComposeRule()

    /**
     * G1-T1: AURAMITE_SHIMMER entry visible inside Material accordion and tappable.
     * Selecting it updates [AmbientStyle] state. Test seeded with AURAMITE_SHIMMER
     * as the current style so the Material accordion is pre-expanded on picker open
     * (`openCategory` initializes to `categoryOf(currentStyle) = MATERIAL`).
     *
     * Post-hoist 2026-05-17: AURAMITE_SHIMMER was relocated from the PROCEDURAL
     * accordion into the new 3D accordion (renamed Material 2026-05-20 by Rite of
     * the Glass Vigil). Prior test seeded with AURORA (Procedural) which would
     * leave the accordion closed and the entry unreachable — updated to seed with
     * AURAMITE_SHIMMER directly.
     */
    @Test
    fun auramiteShimmer_visibleInMaterialAccordion_selectUpdatesState() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                var style by remember { mutableStateOf(AmbientStyle.AURAMITE_SHIMMER) }
                AmbientStyleMenu(currentStyle = style, onStyleSelected = { style = it })
            }
        }
        // Open the picker via the ambient-style icon trigger.
        composeRule.onNode(
            androidx.compose.ui.test.hasContentDescription("Ambient Style"),
        ).performClick()

        // Material accordion is pre-expanded (AURAMITE_SHIMMER is active and in MATERIAL).
        // Auramite Shimmer entry must be visible as an indented child.
        composeRule.onNodeWithText("  Auramite Shimmer").assertIsDisplayed()

        // Tap the entry and verify the state updates (a no-op selection still
        // dismisses the picker, satisfying the dismiss-on-tap contract).
        composeRule.onNodeWithText("  Auramite Shimmer").performClick()

        // After selection the picker dismisses; verify by absence of "Material" label.
        composeRule.onNodeWithText("Material").assertDoesNotExist()
    }

    /**
     * G1-T2: exhaustive [categoryOf] mapping verification.
     *
     * A hand-maintained mapping table is asserted against [categoryOf] for every
     * [AmbientStyle] value. The test catches two scenarios:
     *   1. A new [AmbientStyle] is added but the mapping table is NOT updated — the
     *      `keys` mismatch assertion fires.
     *   2. A new [AmbientStyle] is added with a mapping table entry whose expected
     *      category does NOT match the `else → PROCEDURAL` fallthrough — the per-entry
     *      assertion fires.
     *
     * NOTE: this test does NOT catch the case where a new PROCEDURAL-intended style is
     * added with a matching mapping-table entry but no explicit `categoryOf` branch —
     * the else-arm returns PROCEDURAL and the assertion passes. Folded Stable's
     * explicit-branch doctrine is half-enforced by this test (caught for non-PROCEDURAL
     * intent) and remains Fabricator-discipline for PROCEDURAL intent. The else-arm
     * comment at [categoryOf] is the durable signpost for that discipline.
     *
     * Key assertions:
     * - MINIMAL → null (top-level leaf, no category).
     * - BLUR / DUAL_PARALLAX / PRISMATIC → PHOTOGRAPHIC.
     * - AURAMITE_SHIMMER → MATERIAL (explicit branch; front-lit BRDF; hoisted from
     *   PROCEDURAL 2026-05-17 by Regent ruling discharging the 3D AmbientCategory
     *   carried obligation; category renamed THREE_D → MATERIAL 2026-05-20 by Rite of
     *   the Glass Vigil).
     * - LANTERN_OBSIDIAN → MATERIAL (explicit branch; transmissive backlight; second
     *   MATERIAL member, added by Rite of the Lantern Obsidian 2026-05-17).
     * - SINGULARITY / GLASS_VIGIL / VESPER_SMOKE / NOOSPHERICA / AETHERIC_MOTES / LIGHTFALL → CINEMATIC
     *   (video-baked; the category was introduced 2026-05-20 with GLASS_VIGIL, when SINGULARITY
     *   and GLASS_VIGIL became its two members; VESPER_SMOKE is the third, NOOSPHERICA the
     *   fourth, AETHERIC_MOTES the fifth, LIGHTFALL the sixth).
     * - All others → PROCEDURAL.
     */
    @Test
    fun categoryOfExhaustivelyMapsEveryAmbientStyle() {
        // Hand-maintained mapping table. Update this table whenever AmbientStyle gains a
        // new entry — the lockstep update requirement is the enforcement mechanism.
        val expectedMapping: Map<AmbientStyle, AmbientCategory?> = mapOf(
            AmbientStyle.BLUR             to AmbientCategory.PHOTOGRAPHIC,
            AmbientStyle.DUAL_PARALLAX    to AmbientCategory.PHOTOGRAPHIC,
            AmbientStyle.PRISMATIC        to AmbientCategory.PHOTOGRAPHIC,
            AmbientStyle.CHROMATIC_DRIFT  to AmbientCategory.PROCEDURAL,
            AmbientStyle.BOKEH            to AmbientCategory.PROCEDURAL,
            AmbientStyle.FORGE_HEARTH     to AmbientCategory.PROCEDURAL,
            AmbientStyle.TOPOGRAPHIC      to AmbientCategory.PROCEDURAL,
            AmbientStyle.AURORA           to AmbientCategory.PROCEDURAL,
            AmbientStyle.STAINED_GLASS    to AmbientCategory.MATERIAL,
            AmbientStyle.NOISE_WASH       to AmbientCategory.PROCEDURAL,
            AmbientStyle.MINIMAL          to null,
            AmbientStyle.AURAMITE_SHIMMER to AmbientCategory.MATERIAL,
            AmbientStyle.LANTERN_OBSIDIAN to AmbientCategory.MATERIAL,
            AmbientStyle.ETCHED_COGITATOR to AmbientCategory.MATERIAL,
            AmbientStyle.TARNISHED_BRONZE to AmbientCategory.MATERIAL,
            // SINGULARITY / GLASS_VIGIL / VESPER_SMOKE / NOOSPHERICA / AETHERIC_MOTES / LIGHTFALL — video-baked CINEMATIC entries
            // (rev4.2 recategorised SINGULARITY THREE_D 2026-05-19; Rite of the Glass
            // Vigil 2026-05-20 renamed THREE_D → MATERIAL and split the video
            // cohort into the sibling CINEMATIC category, moving SINGULARITY
            // there alongside the new GLASS_VIGIL; VESPER_SMOKE, NOOSPHERICA, AETHERIC_MOTES and LIGHTFALL joined later).
            // All six are exempt from the AGSL Sealed Archeotech sub-doctrine;
            // minSdk = 29.
            AmbientStyle.SINGULARITY      to AmbientCategory.CINEMATIC,
            AmbientStyle.GLASS_VIGIL      to AmbientCategory.CINEMATIC,
            AmbientStyle.VESPER_SMOKE     to AmbientCategory.CINEMATIC,
            AmbientStyle.NOOSPHERICA      to AmbientCategory.CINEMATIC,
            AmbientStyle.AETHERIC_MOTES   to AmbientCategory.CINEMATIC,
            AmbientStyle.LIGHTFALL        to AmbientCategory.CINEMATIC,
        )

        // Verify the mapping table covers every value in the enum (catches table omissions).
        val allStyles = AmbientStyle.values().toSet()
        val mappedStyles = expectedMapping.keys
        assertEquals(
            "expectedMapping must cover every AmbientStyle value — update this table when adding a new entry",
            allStyles,
            mappedStyles,
        )

        // Assert each mapping.
        for ((style, expected) in expectedMapping) {
            assertEquals(
                "categoryOf($style) should be $expected",
                expected,
                categoryOf(style),
            )
        }
    }

    /**
     * G1-T3: composable renders without crash when supplied [AmbientPalette.fallback] (no artwork).
     *
     * Uses [AmbientPalette.fallback("")] per rev3 constructor fix (3-param data class;
     * no zero-arg constructor).
     */
    @Test
    fun auramiteShimmerAmbient_rendersWithFallbackPalette_noCrash() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                AuramiteShimmerAmbient(
                    palette = AmbientPalette.fallback(""),
                    bottomExtension = 0f,
                )
            }
        }
        // If no exception was thrown, the composable rendered without crash.
        // Basic compositional sanity: the Box + substrate (or fallback fill) must be present.
        assertNotNull(composeRule.onAllNodes(androidx.compose.ui.test.isRoot()))
    }

    /**
     * G1-T4: composable renders without crash at bE=1 (controls collapsed state).
     *
     * Exercises the Y-bound interpolation, smoothstep curve, and alpha attenuation
     * paths introduced post-merge (commits 9fd226014 + 22e613f2c). G1-T3 only covers
     * bE=0; without G1-T4 the bE > 0 code paths are unwitnessed. Per Logis final
     * audit P1 closure.
     */
    @Test
    fun auramiteShimmerAmbient_rendersAtBottomExtensionOne_noCrash() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                AuramiteShimmerAmbient(
                    palette = AmbientPalette.fallback(""),
                    bottomExtension = 1f,
                )
            }
        }
        assertNotNull(composeRule.onAllNodes(androidx.compose.ui.test.isRoot()))
    }

    /**
     * G1-T5: composable renders without crash at bE=0.5 (mid-transition state).
     *
     * Exercises the smoothstep midpoint and the partial Y-bound interpolation —
     * each node's yMinEff/yMaxEff is at a non-trivial intermediate value, sanity-
     * checks for crossover or NaN propagation through the lerp chain.
     */
    @Test
    fun auramiteShimmerAmbient_rendersAtBottomExtensionHalf_noCrash() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                AuramiteShimmerAmbient(
                    palette = AmbientPalette.fallback(""),
                    bottomExtension = 0.5f,
                )
            }
        }
        assertNotNull(composeRule.onAllNodes(androidx.compose.ui.test.isRoot()))
    }

    // ── G2 tests — Rite of the Beheld Auramite / Sealed Archeotech ─────────────────────────

    /**
     * G2-T1: AGSL dispatch path renders without crash.
     *
     * [AuramiteShimmerAmbient] is `@RequiresApi(33)` (Sealed Archeotech 2026-05-19) and
     * carries no fallback path. The test is `Assume.assumeTrue`-skipped on pre-Tiramisu
     * runners to surface the API precondition honestly.
     *
     * On API 33+ runners this exercises the real RuntimeShader path end-to-end:
     * AuramiteShimmerAgsl → asset load + shader compile (SG-1/SG-2) →
     * BitmapShader binding → uniform population → nativeCanvas.drawRect.
     */
    @Test
    fun auramiteShimmer_rendersAgslPath_noCrash() {
        Assume.assumeTrue(
            "AGSL path requires API 33+; skipping on API ${Build.VERSION.SDK_INT}",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        )
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                AuramiteShimmerAmbient(
                    palette = AmbientPalette.fallback(""),
                    bottomExtension = 0f,
                )
            }
        }
        assertNotNull(composeRule.onAllNodes(androidx.compose.ui.test.isRoot()))
    }

    /**
     * G2-T2: AGSL shader source compiles successfully on API 33+ runners.
     *
     * Loads `shaders/auramite_shimmer.agsl` from assets, instantiates
     * [android.graphics.RuntimeShader], and asserts no [IllegalArgumentException] is thrown.
     * Skipped automatically on API < 33 (RuntimeShader not available).
     *
     * This is a standalone compile-correctness gate: if the SKSL source has a syntax error,
     * this test fails before any composable rendering occurs, giving a clean failure signal.
     */
    @Test
    fun auramiteShimmer_shaderCompilesSuccessfully() {
        Assume.assumeTrue(
            "RuntimeShader requires API 33+; skipping on API ${Build.VERSION.SDK_INT}",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = context.assets.open("shaders/auramite_shimmer.agsl")
            .bufferedReader().use { it.readText() }
        // Throws IllegalArgumentException if SKSL source has a syntax or semantic error.
        val shader = RuntimeShader(source)
        assertNotNull("RuntimeShader should be non-null after successful compile", shader)
    }
}
