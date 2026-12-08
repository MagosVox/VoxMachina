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
        // GLASS_VIGIL precedes VESPER_SMOKE; later entries tail-append behind it.
        assertEquals(
            "GLASS_VIGIL must sit immediately before VESPER_SMOKE",
            AmbientStyle.VESPER_SMOKE.ordinal - 1,
            glassVigilOrdinal,
        )
    }

    /**
     * TA1 (what tested): Calls `AmbientStyle.valueOf("VESPER_SMOKE")` and asserts it returns
     *   `AmbientStyle.VESPER_SMOKE` with label "Vesper Smoke"; asserts it sits directly after
     *   `GLASS_VIGIL` and that its `minSdk` is 29. A pure enum check; no composable runs and no
     *   video plays.
     * TA2 (user-observable): A listener who chose Vesper Smoke keeps it after an app update or
     *   restart (the choice is stored by name), and the picker shows it under its proper name. If
     *   the entry were renamed, reordered ahead of an older entry, or given a higher SDK floor,
     *   a stored choice could fall back to another style or the style could vanish from phones
     *   that run the other filmed styles. This test does not witness the picture itself.
     * TA3 (semantics): Preserves the name-based persistence and tail-append rule for
     *   `AmbientStyle` (AmbientBackground.kt KDoc) and the filmed styles' shared SDK floor
     *   (`Doctrine/now_playing_conventions.md`, CINEMATIC scope clarification).
     */
    @Test
    fun vesperSmokeEnumEntryExists_persistsByName_andFollowsGlassVigil() {
        val byName = AmbientStyle.valueOf("VESPER_SMOKE")
        assertEquals(AmbientStyle.VESPER_SMOKE, byName)
        assertEquals("Vesper Smoke", byName.label)
        assertEquals(
            "VESPER_SMOKE must sit immediately after GLASS_VIGIL",
            AmbientStyle.GLASS_VIGIL.ordinal + 1,
            AmbientStyle.VESPER_SMOKE.ordinal,
        )
        assertEquals("VESPER_SMOKE must keep the project minSdk (29)", 29, AmbientStyle.VESPER_SMOKE.minSdk)
    }

    /**
     * TA1 (what tested): Calls `AmbientStyle.valueOf("NOOSPHERICA")`,
     *   `AmbientStyle.valueOf("AETHERIC_MOTES")` and `AmbientStyle.valueOf("LIGHTFALL")` and asserts
     *   each returns its entry with label "Noospherica", "Aetheric Motes" and "Lightfall"
     *   respectively and `minSdk` 29; asserts the last five names of `AmbientStyle.values()` are, in
     *   order, GLASS_VIGIL, VESPER_SMOKE, NOOSPHERICA, AETHERIC_MOTES, LIGHTFALL. A pure enum check;
     *   no composable runs and no video plays.
     * TA2 (user-observable): A listener who chooses Noospherica, Aetheric Motes or Lightfall keeps it
     *   after an update or restart (stored by name), and the picker shows its name; the styles chosen before
     *   them keep their stored choices because nothing was inserted ahead of them. A rename, an
     *   insertion ahead of the older filmed entries, a reorder of the filmed entries, or a higher
     *   SDK floor breaks this test. It does not witness the picture.
     * TA3 (semantics): Enum constants are persisted by name and never renamed, and the tail-append
     *   rule for `AmbientStyle` (AmbientBackground.kt KDoc); the filmed styles' shared SDK floor.
     */
    @Test
    fun laterFilmedEntriesPersistByName_andTheCinematicTailIsInOrder() {
        for ((name, label) in listOf(
            "NOOSPHERICA" to "Noospherica",
            "AETHERIC_MOTES" to "Aetheric Motes",
            "LIGHTFALL" to "Lightfall",
        )) {
            val byName = AmbientStyle.valueOf(name)
            assertEquals("$name must round-trip by name", name, byName.name)
            assertEquals("$name label", label, byName.label)
            assertEquals("$name must keep the project minSdk (29)", 29, byName.minSdk)
        }
        assertEquals(AmbientStyle.NOOSPHERICA, AmbientStyle.valueOf("NOOSPHERICA"))
        assertEquals(AmbientStyle.AETHERIC_MOTES, AmbientStyle.valueOf("AETHERIC_MOTES"))
        assertEquals(AmbientStyle.LIGHTFALL, AmbientStyle.valueOf("LIGHTFALL"))
        assertEquals(
            "the last five AmbientStyle entries must be GLASS_VIGIL, VESPER_SMOKE, NOOSPHERICA, AETHERIC_MOTES, LIGHTFALL",
            listOf("GLASS_VIGIL", "VESPER_SMOKE", "NOOSPHERICA", "AETHERIC_MOTES", "LIGHTFALL"),
            AmbientStyle.values().takeLast(5).map { it.name },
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

    /**
     * TA1 (what tested): Reads `AmbientStyleGlassVigil.kt` and `AmbientStyleVesperSmoke.kt` as
     *   text, drops comment lines (those starting with a double slash, a star or a slash-star), and asserts the remaining code contains none of
     *   that file's forbidden tokens (Glass Vigil: runtime-shader, render-effect, GLES and Vulkan
     *   names and `OnFrameAvailable`; Vesper Smoke: those plus `graphicsLayer`,
     *   `CompositingStrategy`, `saveLayer`, `AGSL`, `LocalConfiguration`, `MediaPlayer(`). A source
     *   text check; nothing is rendered or played.
     * TA2 (user-observable): The filmed ambient styles stay light on the GPU and keep one video
     *   player: a listener keeps smooth playback and battery life with these backgrounds, and no
     *   second player appears for Vesper Smoke. This test cannot show the frame rate; it only
     *   catches the code returning to a shader, offscreen layer or second player, which is the
     *   change that would put that at risk.
     * TA3 (semantics): Preserves the filmed-style rule that CINEMATIC entries are plain video plus
     *   a compositing draw with no runtime shader (`Doctrine/now_playing_conventions.md`, CINEMATIC
     *   scope clarification), and `charter.PE2` (ambient layer): Vesper Smoke adds no
     *   `MediaPlayer` construction site, so the speaker pin stays in the one reused allocator.
     */
    @Test
    fun filmedStyleSourceFiles_containNoForbiddenRenderTokens() {
        val glassVigilTokens = listOf(
            "RuntimeShader",
            "RenderEffect",
            "GLES20", "GLES30", "GLES31", "GLES32",
            "Vulkan",
            "OnFrameAvailable",
        )
        val vesperSmokeTokens = listOf(
            "graphicsLayer", "CompositingStrategy", "saveLayer",
            "RuntimeShader", "RenderEffect", "AGSL",
            "GLES", "Vulkan", "OnFrameAvailable",
            "LocalConfiguration", "MediaPlayer(",
        )
        for ((fileName, forbidden) in listOf(
            "AmbientStyleGlassVigil.kt" to glassVigilTokens,
            "AmbientStyleVesperSmoke.kt" to vesperSmokeTokens,
        )) {
            // Comments are stripped so the documentation may name the tokens it forbids.
            val codeOnly = stripCommentLines(readComponentSource(fileName))
            for (token in forbidden) {
                assertFalse(
                    "$fileName code (non-comment) must not contain forbidden token '$token'",
                    codeOnly.contains(token),
                )
            }
        }
    }

    /**
     * TA1 (what tested): Reads `AmbientStyleVesperSmoke.kt` as text with comments stripped. Asserts
     *   (a) `VesperSmokeAmbient`'s parameters are, in order, `palette`, `modifier`, then
     *   `assetPath: String = VESPER_SMOKE_ASSET_PATH` and `logTag: String = VESPER_SMOKE_LOG_TAG`;
     *   (b) its `GlassVigilAmbient(...)` call forwards `assetPath = assetPath`, `logTag = logTag` and
     *   a `driftOffsetAt = ...` argument, exactly once in its body. Then asserts the eight
     *   constants equal their literal values and that a non-empty file exists at each asset path
     *   under `app/src/main/assets/`. A source text, constant and file check; no composable runs.
     * TA2 (user-observable): Each filmed style shows its own film: Vesper Smoke the smoke film,
     *   Noospherica the network film, Aetheric Motes the dust film and Lightfall the light-streak
     *   film, never another style's film or the Glass Vigil film. The video layer's asset and log tag
     *   have defaults, so a call that dropped the forward would still compile and play the wrong film
     *   for all four styles; a default that
     *   drifted would change Vesper Smoke; a constant naming no file would show a blank
     *   background. This test does not witness the picture, the tint or the motion.
     * TA3 (semantics): Vesper Smoke is unchanged (the defaults reproduce its asset path and log
     *   tag), and `charter.PE2` (ambient layer: the films share one video layer, no
     *   second `MediaPlayer` construction site); `Doctrine/now_playing_conventions.md` (CINEMATIC
     *   entries are pre-rendered video).
     */
    @Test
    fun vesperSmokeAmbient_defaultsToTheSmokeFilm_forwardsItsFilmToTheVideoLayer_andEachFilmExists() {
        val code = stripCommentLines(readComponentSource("AmbientStyleVesperSmoke.kt"))

        // (a) Signature: the original two parameters first, the two new ones defaulting to the smoke.
        val params = balancedArgs(code, "fun VesperSmokeAmbient(")
            ?: error("AmbientStyleVesperSmoke.kt must declare fun VesperSmokeAmbient(...)")
        val paramList = splitTopLevel(params)
        assertEquals(
            "VesperSmokeAmbient parameters: $paramList",
            listOf(
                "palette: AmbientPalette",
                "modifier: Modifier = Modifier",
                "assetPath: String = VESPER_SMOKE_ASSET_PATH",
                "logTag: String = VESPER_SMOKE_LOG_TAG",
            ),
            paramList,
        )

        // (b) The video layer call forwards the parameters, not a fixed film.
        val bodyStart = code.indexOf("fun VesperSmokeAmbient(")
        val body = code.substring(bodyStart)
        val callArgs = balancedArgs(body, "GlassVigilAmbient(")
            ?: error("VesperSmokeAmbient must call GlassVigilAmbient(...)")
        assertTrue(
            "VesperSmokeAmbient must forward assetPath = assetPath to GlassVigilAmbient; call args: $callArgs",
            Regex("""\bassetPath\s*=\s*assetPath\b""").containsMatchIn(callArgs),
        )
        assertTrue(
            "VesperSmokeAmbient must forward logTag = logTag to GlassVigilAmbient; call args: $callArgs",
            Regex("""\blogTag\s*=\s*logTag\b""").containsMatchIn(callArgs),
        )
        assertTrue(
            "VesperSmokeAmbient must pass its own pan (driftOffsetAt = ...) to GlassVigilAmbient; call args: $callArgs",
            Regex("""\bdriftOffsetAt\s*=\s*\w+""").containsMatchIn(callArgs),
        )
        assertEquals("VesperSmokeAmbient must call GlassVigilAmbient exactly once", 1, Regex("""\bGlassVigilAmbient\(""").findAll(body).count())

        // The constants, against literals.
        assertEquals("ambient/vesper_smoke/vesper_smoke_compound.mp4", VESPER_SMOKE_ASSET_PATH)
        assertEquals("VesperSmokePlaybackHolder", VESPER_SMOKE_LOG_TAG)
        assertEquals("ambient/noospherica/noospherica_compound.mp4", NOOSPHERICA_ASSET_PATH)
        assertEquals("NoosphericaPlaybackHolder", NOOSPHERICA_LOG_TAG)
        assertEquals("ambient/aetheric_motes/aetheric_motes_compound.mp4", AETHERIC_MOTES_ASSET_PATH)
        assertEquals("AethericMotesPlaybackHolder", AETHERIC_MOTES_LOG_TAG)
        assertEquals("ambient/lightfall/lightfall_compound.mp4", LIGHTFALL_ASSET_PATH)
        assertEquals("LightfallPlaybackHolder", LIGHTFALL_LOG_TAG)

        for (assetPath in listOf(
            "ambient/vesper_smoke/vesper_smoke_compound.mp4",
            "ambient/noospherica/noospherica_compound.mp4",
            "ambient/aetheric_motes/aetheric_motes_compound.mp4",
            "ambient/lightfall/lightfall_compound.mp4",
        )) {
            val asset = listOf(File("src/main/assets/$assetPath"), File("app/src/main/assets/$assetPath"))
                .firstOrNull { it.exists() }
            assertNotNull("\"$assetPath\" must name a file under app/src/main/assets/", asset)
            assertTrue("Shipped asset $assetPath must be non-empty", (asset?.length() ?: 0L) > 0L)
        }
    }

    /**
     * TA1 (what tested): Reads `AmbientBackground.kt` as text with comments stripped; finds every
     *   `VesperSmokeAmbient(...)` call and the nearest `AmbientStyle.<NAME> ->` arm before it.
     *   Asserts there are exactly four such calls, under `VESPER_SMOKE`, `NOOSPHERICA`,
     *   `AETHERIC_MOTES` and `LIGHTFALL`; the smoke call is `VesperSmokeAmbient(palette)` (defaults,
     *   no film named); each of the other three passes exactly `palette`, `assetPath = <ITS>_ASSET_PATH`
     *   and `logTag = <ITS>_LOG_TAG`, and nothing else. A source text check; no composable runs.
     * TA2 (user-observable): Choosing Noospherica shows the network film, choosing Aetheric Motes
     *   shows the dust film, choosing Lightfall shows the light-streak film, and choosing Vesper
     *   Smoke still shows the smoke. If an arm dropped an
     *   argument it would compile and play the smoke film (or log under the smoke's tag); if an arm
     *   named another style's constant it would play that style's film; if the smoke arm named a
     *   film, the default style would change for every listener who never chose one. This test does
     *   not witness the picture.
     * TA3 (semantics): Vesper Smoke is unchanged, and each later filmed style is drawn by the
     *   smoke's composable through its dispatch arm with its own film and log tag.
     */
    @Test
    fun dispatchArms_smokeTakesTheDefaults_eachLaterFilmPassesOnlyItsOwnFilmAndTag() {
        val code = stripCommentLines(readComponentSource("AmbientBackground.kt"))
        val arm = Regex("""AmbientStyle\.(\w+)\s*->""")
        val calls = Regex("""\bVesperSmokeAmbient\(""").findAll(code).map { m ->
            val armName = arm.findAll(code.substring(0, m.range.first)).lastOrNull()?.groupValues?.get(1)
                ?: error("no AmbientStyle arm before VesperSmokeAmbient( at ${m.range.first}")
            val args = balancedArgs(code.substring(m.range.first), "VesperSmokeAmbient(")
                ?: error("unbalanced VesperSmokeAmbient( call")
            armName to splitTopLevel(args)
        }.toList()
        assertEquals(
            "AmbientBackground.kt must call VesperSmokeAmbient exactly under VESPER_SMOKE, NOOSPHERICA, AETHERIC_MOTES and LIGHTFALL: $calls",
            listOf("AETHERIC_MOTES", "LIGHTFALL", "NOOSPHERICA", "VESPER_SMOKE"),
            calls.map { it.first }.sorted(),
        )
        assertEquals(
            "the Vesper Smoke arm must call VesperSmokeAmbient(palette) with the defaults",
            listOf("palette"),
            calls.single { it.first == "VESPER_SMOKE" }.second,
        )
        assertEquals(
            "the Noospherica arm must pass only palette and its own film and tag",
            setOf("palette", "assetPath = NOOSPHERICA_ASSET_PATH", "logTag = NOOSPHERICA_LOG_TAG"),
            calls.single { it.first == "NOOSPHERICA" }.second.toSet(),
        )
        assertEquals(
            "the Aetheric Motes arm must pass only palette and its own film and tag",
            setOf("palette", "assetPath = AETHERIC_MOTES_ASSET_PATH", "logTag = AETHERIC_MOTES_LOG_TAG"),
            calls.single { it.first == "AETHERIC_MOTES" }.second.toSet(),
        )
        assertEquals(
            "the Lightfall arm must pass only palette and its own film and tag",
            setOf("palette", "assetPath = LIGHTFALL_ASSET_PATH", "logTag = LIGHTFALL_LOG_TAG"),
            calls.single { it.first == "LIGHTFALL" }.second.toSet(),
        )
    }

    /**
     * TA1 (what tested): Reads `AmbientStyleGlassVigil.kt` as text; asserts it still declares
     *   `GLASS_VIGIL_ASSET_PATH` as "ambient/glass_vigil/glass_vigil_compound.mp4", the log tag
     *   "GlassVigilPlaybackHolder", and that the video layer's `assetPath` and `logTag`
     *   parameters default to the Glass Vigil constant and tag, and that both the video layer and its
     *   playback holder declare `driftOffsetAt` with the default `::glassVigilDriftOffsetAt`. A
     *   source text check; nothing runs.
     * TA2 (user-observable): Choosing Glass Vigil still shows the Glass Vigil film. The video layer
     *   is now shared with Vesper Smoke through those parameters; if the defaults drifted,
     *   Glass Vigil would play the wrong film or a missing file (blank background), or would pan on
     *   another style's path. This test does not witness the picture or the motion.
     * TA3 (semantics): Preserves the Glass Vigil style's behaviour while its video layer is reused
     *   by another style (`charter.PE2`, ambient layer: one shared allocator, one speaker pin).
     */
    @Test
    fun glassVigilDefaults_assetPathLogTagAndDriftPathAreUnchanged() {
        val src = readComponentSource("AmbientStyleGlassVigil.kt")
        assertTrue(
            "Glass Vigil must keep its asset path constant",
            src.contains("""GLASS_VIGIL_ASSET_PATH: String = "ambient/glass_vigil/glass_vigil_compound.mp4""""),
        )
        assertTrue(
            "Glass Vigil must keep its log tag string",
            src.contains("""= "GlassVigilPlaybackHolder""""),
        )
        assertTrue(
            "Glass Vigil's asset path parameter must default to the Glass Vigil constant",
            Regex("""assetPath\s*:\s*String\s*=\s*GLASS_VIGIL_ASSET_PATH""").containsMatchIn(src),
        )
        assertTrue(
            "Glass Vigil's log tag parameter must default to the Glass Vigil tag",
            Regex("""logTag\s*:\s*String\s*=\s*TAG""").containsMatchIn(src),
        )
        val driftDefault = Regex(
            """driftOffsetAt\s*:\s*\(tSec\s*:\s*Double,\s*ax\s*:\s*Int\)\s*->\s*Pair<Double,\s*Double>\s*=\s*::glassVigilDriftOffsetAt""",
        )
        assertEquals(
            "Both GlassVigilAmbient and GlassVigilPlaybackHolder must default driftOffsetAt to ::glassVigilDriftOffsetAt",
            2,
            driftDefault.findAll(src).count(),
        )
    }

    // ── Vesper Smoke pan wiring ─────────────────────────────────────────────

    /**
     * TA1 (what tested): Reads `AmbientStyleGlassVigil.kt` and `AmbientStyleVesperSmoke.kt` as text
     *   with comments stripped. Asserts (a) the body of `GlassVigilPlaybackHolder.applyTransform`
     *   calls the injected `driftOffsetAt(` and does not call `glassVigilDriftOffsetAt(`; (b) the
     *   Vesper Smoke pan calls `lissajousOffsetAt(` with `SingularityAmplitudes(ax = ax, ay = 0)`
     *   and a time argument that adds a start value drawn by `Random.nextDouble(` over
     *   `VESPER_SMOKE_PAN_START_SPAN_SEC`; (c) `GLASS_VIGIL_DRIFT_FLOOR_SRC_PX` equals
     *   `SINGULARITY_DRIFT_FLOOR_SRC_PX`. A source text and constant check; nothing runs.
     * TA2 (user-observable): Vesper Smoke pans sideways only, from a different place in its cycle
     *   each time it is chosen, and never shows a film edge. If the video layer went back to
     *   calling Glass Vigil's pan directly, the injected pan would be ignored and Vesper Smoke
     *   would move like Glass Vigil with every other test still passing. If the two floors
     *   disagreed, the video layer could run its per-frame pan where the pan function returns
     *   no motion, or stop it where the function would move. This test does not witness motion.
     * TA3 (semantics): Preserves the video layer's injected-pan seam (`charter.PE2`, ambient layer:
     *   one shared video layer) and the `lissajousOffsetAt` contract (bounds and amplitude floor,
     *   pinned in `SingularityAmbientMathTest`) as used with a zero vertical amplitude.
     */
    @Test
    fun vesperSmokePan_isInjectedIntoTheVideoLayer_andUsesTheSingularityPanWithItsOwnStart() {
        // (a) The video layer's per-frame transform must use the injected pan, not Glass Vigil's.
        val glassCode = stripCommentLines(readComponentSource("AmbientStyleGlassVigil.kt"))
        val afterSignature = glassCode.substringAfter("fun applyTransform(", missingDelimiterValue = "")
        assertTrue("applyTransform must exist in AmbientStyleGlassVigil.kt", afterSignature.isNotEmpty())
        // The function is a member: its body ends at the first line that is only a 4-space-indented brace.
        val applyBody = afterSignature.split(Regex("""\r?\n {4}\}[ \t]*\r?\n""")).first()
        assertTrue(
            "applyTransform must call the injected driftOffsetAt(...)",
            Regex("""(?<![\w:.])driftOffsetAt\s*\(""").containsMatchIn(applyBody),
        )
        assertFalse(
            "applyTransform must not call glassVigilDriftOffsetAt(...) directly",
            Regex("""glassVigilDriftOffsetAt\s*\(""").containsMatchIn(applyBody),
        )

        // (b) The Vesper Smoke pan is Singularity's X-only pan, read at the elapsed time plus a random start.
        val vesperCode = stripCommentLines(readComponentSource("AmbientStyleVesperSmoke.kt"))
        val startName = Regex(
            """val\s+(\w+)\s*=\s*Random\.nextDouble\([^)]*\bVESPER_SMOKE_PAN_START_SPAN_SEC\b[^)]*\)""",
        ).find(vesperCode)?.groupValues?.get(1)
            ?: error("the Vesper Smoke pan must draw its start from Random.nextDouble(... VESPER_SMOKE_PAN_START_SPAN_SEC)")
        assertTrue(
            "the Vesper Smoke pan must call lissajousOffsetAt(<elapsed> + $startName, SingularityAmplitudes(ax = ax, ay = 0))",
            Regex(
                """lissajousOffsetAt\s*\(\s*\w+\s*\+\s*\b$startName\b\s*,\s*""" +
                    """SingularityAmplitudes\s*\(\s*ax\s*=\s*ax\s*,\s*ay\s*=\s*0\s*,?\s*\)\s*,?\s*\)""",
            ).containsMatchIn(vesperCode),
        )

        // (c) The video layer's tick gate and the pan function's own gate share one floor.
        assertEquals(
            "the video layer's tick gate (GLASS_VIGIL_DRIFT_FLOOR_SRC_PX) and the pan function's own " +
                "gate (SINGULARITY_DRIFT_FLOOR_SRC_PX) must agree",
            GLASS_VIGIL_DRIFT_FLOOR_SRC_PX,
            SINGULARITY_DRIFT_FLOOR_SRC_PX,
        )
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

    /**
     * TA1 (what tested): Calls `fallbackFilmPath` with each of the six film asset-path constants
     *   (Glass Vigil, Vesper Smoke, Noospherica, Aetheric Motes, Lightfall, Singularity) and compares
     *   the result with a literal `ambient/<film>/<film>_1080.mp4` written in the test.
     * TA2 (user-observable): On a device whose decoder refuses a 4K film, the holder opens the path
     *   this function returns; a wrong string means the copy is not found and the listener sees the
     *   black degrade instead of the film. This test does not play any video.
     * TA3 (semantics): Preserves the rule that the copy path is derived from the 4K path by one
     *   function that both holders call; no governing-document clause is cited beyond that rule.
     */
    @Test
    fun fallbackFilmPath_mapsEachFilmToItsLiteral1080Copy() {
        assertEquals("ambient/glass_vigil/glass_vigil_1080.mp4", fallbackFilmPath(GLASS_VIGIL_ASSET_PATH))
        assertEquals("ambient/vesper_smoke/vesper_smoke_1080.mp4", fallbackFilmPath(VESPER_SMOKE_ASSET_PATH))
        assertEquals("ambient/noospherica/noospherica_1080.mp4", fallbackFilmPath(NOOSPHERICA_ASSET_PATH))
        assertEquals("ambient/aetheric_motes/aetheric_motes_1080.mp4", fallbackFilmPath(AETHERIC_MOTES_ASSET_PATH))
        assertEquals("ambient/lightfall/lightfall_1080.mp4", fallbackFilmPath(LIGHTFALL_ASSET_PATH))
        assertEquals("ambient/singularity/singularity_1080.mp4", fallbackFilmPath(SINGULARITY_ASSET_PATH))
    }

    /**
     * TA1 (what tested): Reads `AmbientStyleGlassVigil.kt` and `AmbientStyleSingularity.kt` as text,
     *   takes each file's playback-holder class (comment lines removed), and asserts that the holder
     *   calls `setOnErrorListener` exactly once, that the first `=== mediaPlayer` identity guard
     *   after it sits within the listener (as the prepared listener's does), that the same window
     *   holds a condition comparing `currentPath` with the 4K path, and that the holder calls
     *   `fallbackFilmPath(` exactly once. It also checks that its own `currentPath` pattern rejects
     *   the window with that condition cut out. Text only; no listener is run.
     * TA2 (user-observable): A device whose decoder refuses the 4K film falls back to the 1080p copy
     *   once, instead of showing black; a stale callback from a released player never switches the
     *   live one. This test does not witness either.
     * TA3 (semantics): Pins the text shape of the rule that each holder switches at most once, and of
     *   the identity-guard rule the prepared listener already follows (`preparedMp === mediaPlayer`).
     *   It cannot show that the condition actually stops an error loop at run time. No
     *   governing-document clause is cited beyond that.
     */
    @Test
    fun playbackHolders_setGuardedErrorListenerAndSwitchPathOnce() {
        val holders = listOf(
            Triple("AmbientStyleGlassVigil.kt", "class GlassVigilPlaybackHolder", "GlassVigilPlaybackHolder"),
            Triple("AmbientStyleSingularity.kt", "class SingularityPlaybackHolder", "SingularityPlaybackHolder"),
        )
        for ((file, classDecl, name) in holders) {
            val code = stripCommentLines(readComponentSource(file))
            val at = code.indexOf(classDecl)
            assertTrue("$name declaration not found in $file", at >= 0)
            val holder = code.substring(at)
            val fourKPath = if (name == "GlassVigilPlaybackHolder") "assetPath" else "SINGULARITY_ASSET_PATH"

            assertEquals(
                "$name must set exactly one error listener",
                1,
                Regex("""\bsetOnErrorListener\b""").findAll(holder).count(),
            )
            val listenerAt = holder.indexOf("setOnErrorListener")
            val listenerWindow = holder.substring(listenerAt, minOf(holder.length, listenerAt + 400))
            assertTrue(
                "$name error listener must be guarded by an identity check `=== mediaPlayer`; window: $listenerWindow",
                Regex("""===\s*mediaPlayer\b""").containsMatchIn(listenerWindow),
            )
            val onceOnly = Regex("""\bcurrentPath\s*==\s*""" + Regex.escape(fourKPath) + """\b""")
            assertTrue(
                "$name error listener must switch only while `currentPath == $fourKPath`; window: $listenerWindow",
                onceOnly.containsMatchIn(listenerWindow),
            )
            assertFalse(
                "$name once-only pattern must reject a listener window without the condition",
                onceOnly.containsMatchIn(listenerWindow.replace(onceOnly, "true")),
            )
            assertEquals(
                "$name must switch to fallbackFilmPath( exactly once",
                1,
                Regex("""\bfallbackFilmPath\(""").findAll(holder).count(),
            )
        }
    }

    /**
     * TA1 (what tested): For each of the Singularity, Glass Vigil, Vesper Smoke, Noospherica,
     *   Aetheric Motes and Lightfall films, hashes both the shipped 4K mp4 (`<film>_compound.mp4`) and
     *   its 1080p fallback copy (`<film>_1080.mp4`) under `app/src/main/assets/ambient/` with SHA-256
     *   and asserts each hex digest appears in that film's `attributions/<film>/PROVENANCE.txt`. A
     *   missing copy fails the test. A file and text check; no video is decoded or played, and no
     *   dimension is read.
     * TA2 (user-observable): The film a listener sees, on the 4K path or on the 1080p copy a device
     *   falls back to when its decoder refuses the 4K file, is the film the attribution record
     *   describes. If a clip is re-encoded or swapped without the record being updated, the
     *   licence and source statement shipped with the app no longer matches the video on screen.
     *   This test does not witness the picture.
     * TA3 (semantics): Preserves the rule that each shipped film carries a provenance record
     *   naming its source, licence and SHA-256 (the attributions folder convention); no
     *   governing-document clause is cited because none states this rule beyond that convention.
     */
    @Test
    fun provenanceRecordsSha256OfEachShippedFilm() {
        val films = listOf(
            Triple("singularity", "ambient/singularity/singularity_compound.mp4", "attributions/singularity/PROVENANCE.txt"),
            Triple("glass_vigil", "ambient/glass_vigil/glass_vigil_compound.mp4", "attributions/glass_vigil/PROVENANCE.txt"),
            Triple("vesper_smoke", "ambient/vesper_smoke/vesper_smoke_compound.mp4", "attributions/vesper_smoke/PROVENANCE.txt"),
            Triple("noospherica", "ambient/noospherica/noospherica_compound.mp4", "attributions/noospherica/PROVENANCE.txt"),
            Triple("aetheric_motes", "ambient/aetheric_motes/aetheric_motes_compound.mp4", "attributions/aetheric_motes/PROVENANCE.txt"),
            Triple("lightfall", "ambient/lightfall/lightfall_compound.mp4", "attributions/lightfall/PROVENANCE.txt"),
        )
        val shipped = films.flatMap { (film, assetPath, provenancePath) ->
            listOf(
                Triple(film, assetPath, provenancePath),
                Triple("$film (1080p copy)", assetPath.replace("_compound.mp4", "_1080.mp4"), provenancePath),
            )
        }
        for ((film, assetPath, provenancePath) in shipped) {
            val asset = listOf(File("src/main/assets/$assetPath"), File("app/src/main/assets/$assetPath"))
                .firstOrNull { it.exists() } ?: error("$film: shipped asset $assetPath not found")
            val provenance = listOf(File(provenancePath), File("../$provenancePath"))
                .firstOrNull { it.exists() } ?: error("$film: $provenancePath not found")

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
                "$film: PROVENANCE.txt must contain the SHA-256 of the shipped asset ($sha256)",
                provenance.readText().contains(sha256),
            )
        }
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
        assertEquals(
            "VESPER_SMOKE must route to CINEMATIC",
            AmbientCategory.CINEMATIC,
            categoryOf(AmbientStyle.VESPER_SMOKE),
        )
        assertEquals(
            "NOOSPHERICA must route to CINEMATIC",
            AmbientCategory.CINEMATIC,
            categoryOf(AmbientStyle.NOOSPHERICA),
        )
        assertEquals(
            "AETHERIC_MOTES must route to CINEMATIC",
            AmbientCategory.CINEMATIC,
            categoryOf(AmbientStyle.AETHERIC_MOTES),
        )
        assertEquals(
            "LIGHTFALL must route to CINEMATIC",
            AmbientCategory.CINEMATIC,
            categoryOf(AmbientStyle.LIGHTFALL),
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
            AmbientStyle.SINGULARITY, AmbientStyle.GLASS_VIGIL, AmbientStyle.VESPER_SMOKE,
            AmbientStyle.NOOSPHERICA, AmbientStyle.AETHERIC_MOTES, AmbientStyle.LIGHTFALL,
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

    /**
     * TA1 (what tested): Derives the Cinematic set as every `AmbientStyle.entries` member whose
     *   `categoryOf` is CINEMATIC and asserts it is non-empty with 6 members. Reads
     *   `NowPlayingScreen.kt` as text with comments stripped, takes the body of `AmbientStyleMenu`,
     *   finds its one `AnimatedVisibility(visible = openCategory == AmbientCategory.CINEMATIC, ...)`
     *   and the content lambda that follows it, and collects every `AmbientStyleMenuItem(
     *   AmbientStyle.<NAME>, ...` row inside that lambda. Asserts the rows name each Cinematic style
     *   exactly once and name no other style. A source text check; no composable runs.
     * TA2 (user-observable): Opening the Cinematic section of the ambient picker lists every filmed
     *   style (Singularity, Glass Vigil, Vesper Smoke, Noospherica, Aetheric Motes, Lightfall), each
     *   once. A deleted, duplicated or misplaced row would leave a style that can never be chosen,
     *   or chosen from the wrong section, while every other test stays green. This test does not
     *   witness the menu's layout or its open and close motion.
     * TA3 (semantics): `categoryOf` is the one source of each style's picker section, and the
     *   picker offers every style in the section `categoryOf` names (AmbientStyleMenu accordion).
     */
    @Test
    fun cinematicAccordion_listsEveryCinematicStyleExactlyOnce() {
        val cinematic = AmbientStyle.entries.filter { categoryOf(it) == AmbientCategory.CINEMATIC }.map { it.name }
        assertTrue("categoryOf must route at least one AmbientStyle to CINEMATIC", cinematic.isNotEmpty())
        assertEquals("categoryOf must route 6 AmbientStyle entries to CINEMATIC today: $cinematic", 6, cinematic.size)

        val code = stripCommentLines(readScreenSource("NowPlayingScreen.kt"))
        val menuAt = code.indexOf("internal fun AmbientStyleMenu(")
        assertTrue("NowPlayingScreen.kt must declare internal fun AmbientStyleMenu(...)", menuAt >= 0)
        val menu = code.substring(menuAt)
        val gate = Regex("""visible\s*=\s*openCategory\s*==\s*AmbientCategory\.CINEMATIC\b""")
        assertEquals(
            "AmbientStyleMenu must hold exactly one AnimatedVisibility gated on the Cinematic section",
            1,
            gate.findAll(menu).count(),
        )
        val gateAt = gate.find(menu)!!.range.first
        val callAt = menu.lastIndexOf("AnimatedVisibility(", gateAt)
        assertTrue("the Cinematic gate must sit in an AnimatedVisibility(...) call", callAt >= 0)
        val args = balancedArgs(menu.substring(callAt), "AnimatedVisibility(")
            ?: error("unbalanced AnimatedVisibility( call in AmbientStyleMenu")
        val argsEnd = callAt + "AnimatedVisibility(".length + args.length
        val open = menu.indexOf('{', argsEnd)
        assertTrue("the Cinematic AnimatedVisibility must have a content lambda", open >= 0)
        assertEquals(
            "the Cinematic content lambda must follow the AnimatedVisibility arguments directly",
            "){",
            menu.substring(argsEnd, open + 1).replace(Regex("""\s+"""), ""),
        )
        var depth = 0
        var close = -1
        for (i in open until menu.length) {
            when (menu[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) { close = i; break }
            }
        }
        assertTrue("unbalanced Cinematic content lambda in AmbientStyleMenu", close > open)
        val section = menu.substring(open, close + 1)

        val rows = Regex("""\bAmbientStyleMenuItem\(\s*AmbientStyle\.(\w+)\b""")
            .findAll(section).map { it.groupValues[1] }.toList()
        for (name in cinematic) {
            assertEquals(
                "the Cinematic section must hold exactly one AmbientStyleMenuItem(AmbientStyle.$name, ...) row; rows: $rows",
                1,
                rows.count { it == name },
            )
        }
        assertEquals(
            "the Cinematic section must name no style outside the CINEMATIC category; rows: $rows",
            cinematic.sorted(),
            rows.sorted(),
        )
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

    // ── drift fit: the drift translation never exceeds the slack the zoomed picture has ──

    /** The ZOOM-fill scale `applyTransform` computes for a view, as (sx, sy). */
    private fun zoomFillScale(srcW: Int, srcH: Int, viewW: Int, viewH: Int): Pair<Double, Double> {
        val viewAspect = viewW.toDouble() / viewH
        val srcAspect = srcW.toDouble() / srcH
        return if (srcAspect > viewAspect) (srcAspect / viewAspect) to 1.0 else 1.0 to (viewAspect / srcAspect)
    }

    /** The visible source width the composables derive from the screen, as they derive it. */
    private fun visibleSrc(srcW: Int, srcH: Int, screenW: Int, screenH: Int): Pair<Int, Int> {
        val scale = maxOf(screenW.toDouble() / srcW, screenH.toDouble() / srcH)
        return (screenW / scale).toInt().coerceAtMost(srcW) to (screenH / scale).toInt().coerceAtMost(srcH)
    }

    /** The slack on X: how far the zoomed picture overhangs the view on one side, in view pixels. */
    private fun slackX(sx: Double, viewW: Int): Double = (sx - 1.0) * viewW / 2.0

    /** The largest X translation a film's drift asks for, in view pixels, for a source-pixel amplitude. */
    private fun amplitudeViewPx(ax: Int, srcW: Int, viewW: Int, sx: Double): Double = ax.toDouble() / srcW * viewW * sx

    @Test
    fun driftFitFactor_isOneWhenSlackCoversAmplitude() {
        assertEquals(1.0, driftFitFactor(amplitudePx = 100.0, slackPx = 100.0), 0.0)
        assertEquals(1.0, driftFitFactor(amplitudePx = 100.0, slackPx = 250.0), 0.0)
    }

    @Test
    fun driftFitFactor_scalesProportionallyBelowTheAmplitude() {
        assertEquals(0.5, driftFitFactor(amplitudePx = 100.0, slackPx = 50.0), 1e-12)
        assertEquals(0.25, driftFitFactor(amplitudePx = 1200.0, slackPx = 300.0), 1e-12)
    }

    @Test
    fun driftFitFactor_isZeroWithNoSlackAndNeverNegative() {
        assertEquals(0.0, driftFitFactor(amplitudePx = 100.0, slackPx = 0.0), 0.0)
        assertEquals(0.0, driftFitFactor(amplitudePx = 100.0, slackPx = -5.0), 0.0)
    }

    @Test
    fun driftFitFactor_isOneForNoAmplitude() {
        assertEquals(1.0, driftFitFactor(amplitudePx = 0.0, slackPx = 0.0), 0.0)
        assertEquals(1.0, driftFitFactor(amplitudePx = 0.0, slackPx = 40.0), 0.0)
        assertEquals(1.0, driftFitFactor(amplitudePx = -3.0, slackPx = 40.0), 0.0)
    }

    /**
     * Portrait: the G8 view (1440 x 2668 px in a 1440 x 3120 screen) and a phone view (1080 x 1920 px, full screen).
     * Glass Vigil amplitude is 1208 source px on the G8 (996 visible) and 1115 on the phone (1215 visible); the view-pixel
     * amplitude is 1492 against 1652 of slack, and 991 against 1167. Singularity's X amplitude is the same figure.
     */
    @Test
    fun portraitViewsKeepTheirFullDrift() {
        for ((viewW, viewH, screenW, screenH) in listOf(
            listOf(1440, 2668, 1440, 3120),
            listOf(1080, 1920, 1080, 1920),
        )) {
            val (sx, _) = zoomFillScale(GLASS_VIGIL_SRC_WIDTH, GLASS_VIGIL_SRC_HEIGHT, viewW, viewH)
            val (visW, _) = visibleSrc(GLASS_VIGIL_SRC_WIDTH, GLASS_VIGIL_SRC_HEIGHT, screenW, screenH)
            val ax = computeGlassVigilAmplitude(srcVisibleW = visW)
            assertTrue("amplitude on ${viewW}x$viewH should be positive: $ax", ax > 0)
            val amp = amplitudeViewPx(ax, GLASS_VIGIL_SRC_WIDTH, viewW, sx)
            val slack = slackX(sx, viewW)
            assertTrue("Glass Vigil slack $slack must cover amplitude $amp on ${viewW}x$viewH", slack >= amp)
            assertEquals(1.0, driftFitFactor(amp, slack), 0.0)

            val (sVisW, sVisH) = visibleSrc(SINGULARITY_SRC_WIDTH, SINGULARITY_SRC_HEIGHT, screenW, screenH)
            val amps = computeSingularityAmplitudes(srcVisibleW = sVisW, srcVisibleH = sVisH)
            val sAmp = amplitudeViewPx(amps.ax, SINGULARITY_SRC_WIDTH, viewW, sx)
            assertTrue("Singularity slack $slack must cover amplitude $sAmp on ${viewW}x$viewH", slack >= sAmp)
            assertEquals(1.0, driftFitFactor(sAmp, slack), 0.0)
        }
    }

    /** Tablet landscape (view 1920 x 994 px, screen 1920 x 1200): the view is wider than 16:9, so X has no slack. */
    @Test
    fun tabletLandscapeHasNoHorizontalSlackAndTheFactorIsZero() {
        val viewW = 1920
        val viewH = 994
        val (sx, _) = zoomFillScale(GLASS_VIGIL_SRC_WIDTH, GLASS_VIGIL_SRC_HEIGHT, viewW, viewH)
        val slack = slackX(sx, viewW)
        assertEquals("slack on X", 0.0, slack, 0.0)

        val (visW, _) = visibleSrc(GLASS_VIGIL_SRC_WIDTH, GLASS_VIGIL_SRC_HEIGHT, 1920, 1200)
        val ax = computeGlassVigilAmplitude(srcVisibleW = visW)
        assertTrue("the unfitted amplitude is what panned off the edge: $ax", ax > 0)
        val amp = amplitudeViewPx(ax, GLASS_VIGIL_SRC_WIDTH, viewW, sx)
        val factor = driftFitFactor(amp, slack)
        assertEquals(0.0, factor, 0.0)
        assertTrue("fitted translation ${amp * factor} must not exceed slack $slack", amp * factor <= slack)

        val (sVisW, sVisH) = visibleSrc(SINGULARITY_SRC_WIDTH, SINGULARITY_SRC_HEIGHT, 1920, 1200)
        val amps = computeSingularityAmplitudes(srcVisibleW = sVisW, srcVisibleH = sVisH)
        val sAmp = amplitudeViewPx(amps.ax, SINGULARITY_SRC_WIDTH, viewW, sx)
        assertEquals(0.0, driftFitFactor(sAmp, slack), 0.0)
    }

    /** Each film's view clips to its bounds, and each holder fits its drift translation before it sets the matrix. */
    @Test
    fun filmViewsClipAndTransformsFitTheirDrift() {
        for (fileName in listOf("AmbientStyleGlassVigil.kt", "AmbientStyleSingularity.kt")) {
            val code = stripCommentLines(readComponentSource(fileName))
            val viewArgs = balancedArgs(code, "AndroidView(") ?: error("$fileName has no AndroidView call")
            assertTrue("$fileName AndroidView must carry clipToBounds()", viewArgs.contains("clipToBounds()"))

            val at = code.indexOf("fun applyTransform(")
            assertTrue("$fileName has no applyTransform", at >= 0)
            val body = code.substring(at)
            val fit = body.indexOf("driftFitFactor(")
            val set = body.indexOf("setTransform(")
            assertTrue("$fileName applyTransform must call driftFitFactor", fit >= 0)
            assertTrue("$fileName applyTransform must fit the drift before setTransform", set > fit)
        }
    }

    /** The Singularity ship's drift offsets multiply by the holder's per-axis fit factors, so the ship never leaves the fitted picture's drift. */
    @Test
    fun singularityShipDriftUsesTheHoldersFitFactors() {
        val code = stripCommentLines(readComponentSource("AmbientStyleSingularity.kt"))
        val x = Regex("""val driftXDp\b[^\n]*""").find(code)?.value ?: error("no driftXDp computation")
        val y = Regex("""val driftYDp\b[^\n]*""").find(code)?.value ?: error("no driftYDp computation")
        assertTrue("driftXDp must multiply by holder.driftFitX: $x", x.contains("driftFitX"))
        assertTrue("driftYDp must multiply by holder.driftFitY: $y", y.contains("driftFitY"))
    }

    private fun readComponentSource(fileName: String): String {
        val dir = "src/main/java/com/voxmachinaaudio/player/ui/components"
        val file = listOf(File("$dir/$fileName"), File("app/$dir/$fileName"))
            .firstOrNull { it.exists() }
            ?: error("$fileName not found; cwd=${File(".").absolutePath}")
        return file.readText()
    }

    private fun readScreenSource(fileName: String): String {
        val dir = "src/main/java/com/voxmachinaaudio/player/ui/screens"
        val file = listOf(File("$dir/$fileName"), File("app/$dir/$fileName"))
            .firstOrNull { it.exists() }
            ?: error("$fileName not found; cwd=${File(".").absolutePath}")
        return file.readText()
    }

    /**
     * The text between the parenthesis that ends [opener] (its first occurrence in [src]) and the
     * one that closes it, or null when absent or unbalanced. String literals holding parentheses
     * are not expected in the scanned calls.
     */
    private fun balancedArgs(src: String, opener: String): String? {
        val at = src.indexOf(opener)
        if (at < 0) return null
        val open = at + opener.length - 1
        var depth = 0
        for (i in open until src.length) {
            when (src[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return src.substring(open + 1, i)
            }
        }
        return null
    }

    /** Splits a parameter or argument list at its top-level commas, trimmed, blanks dropped. */
    private fun splitTopLevel(list: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        val cur = StringBuilder()
        for ((i, c) in list.withIndex()) {
            when {
                c in "(<[{" -> depth++
                c == '>' && i > 0 && list[i - 1] == '-' -> Unit
                c in ")>]}" -> depth--
            }
            if (c == ',' && depth == 0) { out += cur.toString(); cur.clear() } else cur.append(c)
        }
        out += cur.toString()
        return out.map { it.replace(Regex("""\s+"""), " ").trim() }.filter { it.isNotEmpty() }
    }

    /** Drops KDoc and `//` comment lines so a grep sees code only. */
    private fun stripCommentLines(src: String): String = src.lineSequence()
        .filterNot { it.trimStart().startsWith("//") }
        .filterNot { it.trimStart().startsWith("*") }
        .filterNot { it.trimStart().startsWith("/*") }
        .joinToString("\n")
}
