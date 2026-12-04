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

import com.voxmachinaaudio.player.ui.screens.AmbientCategory
import com.voxmachinaaudio.player.ui.screens.categoryOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Rite of the Glass Vigil — Gate 1 JVM unit tests.
 *
 * Covers the host-side / pure-math half of the G1 test matrix declared in
 * `memory/proposed/campaign_rite_of_the_glass_vigil.md` (rev3.1 §Tests):
 *
 *  - G1-T3  : enum tail-append + name-based persistence (`valueOf("GLASS_VIGIL")` non-null).
 *  - G1-T5  : drift math at sample t values; |tx| ≤ Ax; ty == 0.
 *  - G1-T6  : drift edge-safety across a representative t sweep.
 *  - G1-T9  : shipped asset present + non-empty + SHA-256 recorded in PROVENANCE.txt.
 *  - G1-T10 : render-purity grep — no `RuntimeShader` / `RenderEffect` / GLES / Vulkan
 *             tokens in the Glass Vigil composable's code (KDoc mentions permitted).
 *  - G1-T11 : amplitude floor (I12) — `ax < 80` -> `(0, 0)` offset.
 *  - G1-T12 : attributions folder + PROVENANCE.txt existence (I14).
 *  - G1-T13 : loop-seam discharge surface — host-side note (the visual regression
 *             portion is TC44Grip / pure-UI per §L; we assert here that the upstream
 *             discharge is recorded in PROVENANCE.txt).
 *  - G1-T14 : category enum integrity — `MATERIAL` present, `CINEMATIC` present,
 *             `THREE_D` absent (rename complete, no compat alias).
 *  - G1-T15 : `categoryOf` round-trip for every `AmbientStyle`.
 *
 * G1-T1 / G1-T2 / G1-T4 / G1-T7 / G1-T8 / G1-T16 (Compose-runtime / Choreographer /
 * picker UI / screenshot matrix) require an emulator + TC44Grip harness; their
 * deterministic prerequisites live here. The remaining instrumented assertions will
 * land alongside `SingularityAmbientInstrumentedTest.kt` when the harness gains an
 * injection seam for `MediaPlayer.onPrepared` (mirrors the Singularity gap).
 */
class GlassVigilAmbientTest {

    // ── G1-T3: enum persistence + tail-append ─────────────────────────────────

    @Test
    fun glassVigilEnumEntryExists_persistsByName() {
        // Name-based persistence per AmbientBackground.kt:59 KDoc — ordinal-stability
        // is non-load-bearing but tail-append is the defensive hygiene we enforce.
        val byName = AmbientStyle.valueOf("GLASS_VIGIL")
        assertNotNull("AmbientStyle.valueOf(\"GLASS_VIGIL\") must round-trip", byName)
        assertEquals(AmbientStyle.GLASS_VIGIL, byName)
    }

    @Test
    fun glassVigilEnumEntryIsTailAppended_appearsAfterSingularity() {
        // I7: re-entry / new entries append at the end. SINGULARITY ordinal must
        // precede GLASS_VIGIL's ordinal — defensive hygiene against accidental
        // ordinal reshuffle of older entries.
        val singularityOrdinal = AmbientStyle.SINGULARITY.ordinal
        val glassVigilOrdinal = AmbientStyle.GLASS_VIGIL.ordinal
        assertTrue(
            "GLASS_VIGIL ordinal ($glassVigilOrdinal) must be greater than SINGULARITY ($singularityOrdinal) — tail-append discipline",
            glassVigilOrdinal > singularityOrdinal,
        )
        // GLASS_VIGIL must be the FINAL entry (rev3.1 doc has it as the last enum
        // value; future rites tail-append behind it).
        val lastOrdinal = AmbientStyle.values().maxOf { it.ordinal }
        assertEquals(
            "GLASS_VIGIL must be the final AmbientStyle entry",
            lastOrdinal,
            glassVigilOrdinal,
        )
    }

    @Test
    fun glassVigilLabelIsHumanFacing() {
        assertEquals("Glass Vigil", AmbientStyle.GLASS_VIGIL.label)
    }

    @Test
    fun glassVigilMinSdkIs29_videoBaked() {
        // I7 + Glass Vigil rev3 §C: CINEMATIC entries are exempt from Sealed
        // Archeotech's minSdk=33 floor — MediaPlayer + TextureView + Compose
        // Brush.verticalGradient are all pre-API-33.
        assertEquals(
            "GLASS_VIGIL must declare minSdk=29 (CINEMATIC entry — Sealed Archeotech exempt)",
            29,
            AmbientStyle.GLASS_VIGIL.minSdk,
        )
    }

    // ── G1-T5: drift math at sample t values ─────────────────────────────────

    @Test
    fun driftOffsetAtT_zero_isZero() {
        val (tx, ty) = glassVigilDriftOffsetAt(0.0, ax = 600)
        assertEquals(0.0, tx, 1e-9)
        assertEquals(0.0, ty, 0.0)
    }

    @Test
    fun driftOffsetAtT_Tx_over_4_isPositiveMaximum() {
        val ax = 600
        val (tx, ty) = glassVigilDriftOffsetAt(GLASS_VIGIL_DRIFT_TX_SEC / 4.0, ax = ax)
        assertEquals(ax.toDouble(), tx, 1e-6)
        assertEquals(0.0, ty, 0.0)
    }

    @Test
    fun driftOffsetAtT_Tx_over_2_returnsToZero() {
        val (tx, ty) = glassVigilDriftOffsetAt(GLASS_VIGIL_DRIFT_TX_SEC / 2.0, ax = 600)
        assertEquals(0.0, tx, 1e-6)
        assertEquals(0.0, ty, 0.0)
    }

    @Test
    fun driftOffsetAtT_threeQuartersTx_isNegativeMaximum() {
        val ax = 600
        val (tx, ty) = glassVigilDriftOffsetAt(3.0 * GLASS_VIGIL_DRIFT_TX_SEC / 4.0, ax = ax)
        assertEquals(-ax.toDouble(), tx, 1e-6)
        assertEquals(0.0, ty, 0.0)
    }

    @Test
    fun driftOffsetAtT_Tx_returnsToZero() {
        val (tx, ty) = glassVigilDriftOffsetAt(GLASS_VIGIL_DRIFT_TX_SEC, ax = 600)
        assertEquals(0.0, tx, 1e-6)
        assertEquals(0.0, ty, 0.0)
    }

    @Test
    fun driftOffsetAt_1000Tx_isStillBoundedByAx() {
        // Long-running session — floating-point error must not accumulate enough to
        // breach the ±A bound.
        val ax = 600
        val (tx, ty) = glassVigilDriftOffsetAt(1000.0 * GLASS_VIGIL_DRIFT_TX_SEC, ax = ax)
        assertTrue("|tx| ($tx) must be ≤ ax ($ax)", abs(tx) <= ax.toDouble() + 1e-3)
        assertEquals(0.0, ty, 0.0)
    }

    // ── G1-T6: drift edge-safety sweep ────────────────────────────────────────

    @Test
    fun driftOffsetSweep_neverExceedsAxBound() {
        // Sweep `[0, 4·Tx]` at 1s strides for a phone-portrait-typical amplitude.
        // The amplitude formula already includes the 0.85 safety factor, so the
        // returned `tx` must always sit at or below `ax`. This is the I10 invariant.
        val ax = 609 // matches doc §D example for phone portrait
        val strides = (4.0 * GLASS_VIGIL_DRIFT_TX_SEC).toInt()
        for (t in 0..strides) {
            val (tx, ty) = glassVigilDriftOffsetAt(t.toDouble(), ax = ax)
            assertTrue("|tx| ($tx) must be ≤ ax ($ax) at t=$t", abs(tx) <= ax.toDouble() + 1e-9)
            assertEquals("ty must be exactly zero (single-axis) at t=$t", 0.0, ty, 0.0)
        }
    }

    // ── G1-T11: amplitude floor (I12) ─────────────────────────────────────────

    @Test
    fun amplitudeBelowFloor_driftDisabled() {
        // I12: Ax < 80 source-pixels -> drift implicitly disabled (returns identity).
        val belowFloor = GLASS_VIGIL_DRIFT_FLOOR_SRC_PX - 1
        for (t in listOf(0.0, 10.0, GLASS_VIGIL_DRIFT_TX_SEC / 4.0, 1000.0)) {
            val (tx, ty) = glassVigilDriftOffsetAt(t, ax = belowFloor)
            assertEquals("tx must be zero below amplitude floor (t=$t)", 0.0, tx, 0.0)
            assertEquals("ty must be zero below amplitude floor (t=$t)", 0.0, ty, 0.0)
        }
    }

    @Test
    fun amplitudeAtFloor_driftActive() {
        // Boundary: exactly at the floor, drift is active.
        val (tx, _) = glassVigilDriftOffsetAt(
            GLASS_VIGIL_DRIFT_TX_SEC / 4.0,
            ax = GLASS_VIGIL_DRIFT_FLOOR_SRC_PX,
        )
        assertEquals(GLASS_VIGIL_DRIFT_FLOOR_SRC_PX.toDouble(), tx, 1e-6)
    }

    // ── G1-T5 (amplitude computation): headroom-from-full-source ─────────────

    @Test
    fun computeAmplitude_phonePortrait_matchesDocExample() {
        // Doc §D (rev5 4K Pexels source): phone portrait with srcVisibleW=972 source-px
        // (from 1080×2400 display height-fitted against 3840×2160 source) ->
        // floor((3840-972)/2 * 0.85) = floor(1218.9) = 1218. Pre-rev5 the source was
        // 1920×1080 and the example was srcVisibleW=486 → 609; the rev5 4K upgrade
        // doubled the source linear dimensions and the amplitude with it.
        val ax = computeGlassVigilAmplitude(srcVisibleW = 972)
        assertEquals(1218, ax)
    }

    @Test
    fun computeAmplitude_clampsToNonNegative() {
        // Pathological input (srcVisibleW > SRC_WIDTH) must not produce negative amp.
        val ax = computeGlassVigilAmplitude(srcVisibleW = GLASS_VIGIL_SRC_WIDTH + 100)
        assertEquals(0, ax)
    }

    @Test
    fun computeAmplitude_atFullSourceWidth_isZero() {
        val ax = computeGlassVigilAmplitude(srcVisibleW = GLASS_VIGIL_SRC_WIDTH)
        assertEquals(0, ax)
    }

    // ── G1-T9: shipped asset existence + non-empty ──────────────────────────

    @Test
    fun shippedAsset_existsAtExpectedPath_andIsNonEmpty() {
        val candidates = listOf(
            File("src/main/assets/ambient/glass_vigil/glass_vigil_compound.mp4"),
            File("app/src/main/assets/ambient/glass_vigil/glass_vigil_compound.mp4"),
        )
        val asset = candidates.firstOrNull { it.exists() }
        assertNotNull(
            "Shipped glass_vigil_compound.mp4 must exist under app/src/main/assets/ambient/glass_vigil/ (I15)",
            asset,
        )
        assertTrue("Shipped asset must be non-empty", (asset?.length() ?: 0L) > 0L)
    }

    // ── G1-T10: render-purity grep ───────────────────────────────────────────

    @Test
    fun sourceFile_containsNoForbiddenRenderEffectTokens() {
        val candidates = listOf(
            File("src/main/java/com/voxmachinaaudio/player/ui/components/AmbientStyleGlassVigil.kt"),
            File("app/src/main/java/com/voxmachinaaudio/player/ui/components/AmbientStyleGlassVigil.kt"),
        )
        val src = (candidates.firstOrNull { it.exists() }
            ?: error("AmbientStyleGlassVigil.kt not found; cwd=${File(".").absolutePath}"))
            .readText()
        val forbidden = listOf(
            "RuntimeShader",
            "RenderEffect",
            "GLES20", "GLES30", "GLES31", "GLES32",
            "Vulkan",
            "OnFrameAvailable",
        )
        // Strip KDoc / `//` comments before grep so the documentation may reference
        // these tokens (the KDoc names them to forbid them).
        val codeOnly = src.lineSequence()
            .filterNot { it.trimStart().startsWith("//") }
            .filterNot { it.trimStart().startsWith("*") }
            .filterNot { it.trimStart().startsWith("/*") }
            .joinToString("\n")
        for (token in forbidden) {
            assertFalse(
                "AmbientStyleGlassVigil.kt code (non-comment) must not contain forbidden token '$token' per I8",
                codeOnly.contains(token),
            )
        }
    }

    // ── G1-T12 + G1-T13: attributions + provenance ──────────────────────────

    @Test
    fun attributionsFolder_existsWithProvenanceTxt() {
        val candidates = listOf(
            File("attributions/glass_vigil"),
            File("../attributions/glass_vigil"),
        )
        val dir = candidates.firstOrNull { it.exists() && it.isDirectory }
        assertNotNull("attributions/glass_vigil folder must exist (I14)", dir)

        val provenance = File(dir, "PROVENANCE.txt")
        assertTrue("PROVENANCE.txt must exist (I14)", provenance.exists())

        val text = provenance.readText()
        assertTrue(
            "PROVENANCE.txt must record SHA-256 of shipped asset",
            text.contains("SHA-256", ignoreCase = true),
        )
        assertTrue(
            "PROVENANCE.txt must name Phil Desforges as the Pexels contributor (rev5)",
            text.contains("Phil Desforges"),
        )
        assertTrue(
            "PROVENANCE.txt must record the Pexels source URL (video ID 15161525)",
            text.contains("15161525"),
        )
        assertTrue(
            "PROVENANCE.txt must record the Pexels Free License as the source license",
            text.contains("Pexels Free License"),
        )
        // G1-T13 host-side note: the loop-seam discharge happens upstream in Resolve.
        // PROVENANCE.txt is the durable record of that decision.
        assertTrue(
            "PROVENANCE.txt must record the upstream seamless-loop discharge in DaVinci Resolve",
            text.contains("Resolve", ignoreCase = true),
        )
    }

    @Test
    fun provenanceRecordsSha256OfShippedAsset() {
        val asset = listOf(
            File("src/main/assets/ambient/glass_vigil/glass_vigil_compound.mp4"),
            File("app/src/main/assets/ambient/glass_vigil/glass_vigil_compound.mp4"),
        ).first { it.exists() }
        val provenance = listOf(
            File("attributions/glass_vigil/PROVENANCE.txt"),
            File("../attributions/glass_vigil/PROVENANCE.txt"),
        ).first { it.exists() }

        val digest = java.security.MessageDigest.getInstance("SHA-256")
        asset.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }

        assertTrue(
            "PROVENANCE.txt must contain the SHA-256 of the shipped asset ($sha256)",
            provenance.readText().contains(sha256),
        )
    }

    // ── G1-T14: category enum integrity ─────────────────────────────────────

    @Test
    fun ambientCategoryEnum_containsMaterialAndCinematic_butNotThreeD() {
        val names = AmbientCategory.values().map { it.name }.toSet()
        assertTrue(
            "AmbientCategory must contain MATERIAL after the Glass Vigil rename",
            "MATERIAL" in names,
        )
        assertTrue(
            "AmbientCategory must contain CINEMATIC for the video-baked register",
            "CINEMATIC" in names,
        )
        assertFalse(
            "AmbientCategory.THREE_D must not survive the rename (no compat alias permitted)",
            "THREE_D" in names,
        )
    }

    @Test
    fun ambientCategoryValueOf_threeDThrows() {
        try {
            AmbientCategory.valueOf("THREE_D")
            error("AmbientCategory.valueOf(\"THREE_D\") must throw — rename is permanent")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    // ── G1-T15: categoryOf round-trip for every AmbientStyle ────────────────

    @Test
    fun categoryOf_roundTrip_postGlassVigilRework() {
        // Material register (AGSL BRDF).
        for (style in listOf(
            AmbientStyle.AURAMITE_SHIMMER,
            AmbientStyle.LANTERN_OBSIDIAN,
            AmbientStyle.STAINED_GLASS,
            AmbientStyle.ETCHED_COGITATOR,
            AmbientStyle.TARNISHED_BRONZE,
        )) {
            assertEquals(
                "$style must route to MATERIAL (post-Glass-Vigil rename)",
                AmbientCategory.MATERIAL,
                categoryOf(style),
            )
        }
        // Cinematic register (video-baked).
        assertEquals(
            "SINGULARITY must route to CINEMATIC (post-Glass-Vigil split)",
            AmbientCategory.CINEMATIC,
            categoryOf(AmbientStyle.SINGULARITY),
        )
        assertEquals(
            "GLASS_VIGIL must route to CINEMATIC",
            AmbientCategory.CINEMATIC,
            categoryOf(AmbientStyle.GLASS_VIGIL),
        )
        // Photographic register (Coil-backed).
        for (style in listOf(
            AmbientStyle.BLUR,
            AmbientStyle.DUAL_PARALLAX,
            AmbientStyle.PRISMATIC,
        )) {
            assertEquals(
                "$style must route to PHOTOGRAPHIC",
                AmbientCategory.PHOTOGRAPHIC,
                categoryOf(style),
            )
        }
        // MINIMAL top-level leaf.
        assertNull("MINIMAL must route to null (top-level leaf)", categoryOf(AmbientStyle.MINIMAL))
        // Everything else -> PROCEDURAL.
        val nonProcedural = setOf(
            AmbientStyle.MINIMAL,
            AmbientStyle.BLUR, AmbientStyle.DUAL_PARALLAX, AmbientStyle.PRISMATIC,
            AmbientStyle.AURAMITE_SHIMMER, AmbientStyle.LANTERN_OBSIDIAN,
            AmbientStyle.STAINED_GLASS, AmbientStyle.ETCHED_COGITATOR,
            AmbientStyle.TARNISHED_BRONZE,
            AmbientStyle.SINGULARITY, AmbientStyle.GLASS_VIGIL,
        )
        for (style in AmbientStyle.values()) {
            if (style in nonProcedural) continue
            assertEquals(
                "$style (unenumerated above) must route to PROCEDURAL via else-arm",
                AmbientCategory.PROCEDURAL,
                categoryOf(style),
            )
        }
    }

    // ── Drift formula sanity — primary sine cross-check ─────────────────────

    @Test
    fun driftMatchesPureSineFormula() {
        // Cross-check against the simple sine formula at arbitrary t — guards against
        // accidental multi-frequency contamination (Singularity rev4.4 layer must
        // NOT appear here per Glass Vigil rev3 §D motivation).
        val ax = 500
        for (t in listOf(7.0, 53.7, 113.13, 199.99)) {
            val expected = ax * sin(2.0 * PI * t / GLASS_VIGIL_DRIFT_TX_SEC)
            val (tx, _) = glassVigilDriftOffsetAt(t, ax = ax)
            assertEquals("drift at t=$t must match pure-sine formula", expected, tx, 1e-9)
        }
    }
}
