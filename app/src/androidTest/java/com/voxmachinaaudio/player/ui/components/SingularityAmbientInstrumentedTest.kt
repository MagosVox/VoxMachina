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

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.ui.screens.AmbientCategory
import com.voxmachinaaudio.player.ui.screens.categoryOf
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests for the Rite of the Singularity Ambient (rev4).
 *
 * Covers (per campaign doc §Tests):
 *
 * - G1-T1: composable instantiation + MediaPlayer prepared/looping/silent state.
 *   Bound: validates the MediaPlayer reaches `Prepared`, `isLooping == true`, and
 *   volume is set to 0/0 by the time the SurfaceTextureListener has bound.
 * - G1-T2: lifecycle — drive STARTED → STOPPED → STARTED → DESTROYED; assert
 *   MediaPlayer pauses + resumes + releases without crash.
 * - G1-T4 (instrumented half): picker round-trip — persist `AmbientStyle.SINGULARITY`
 *   to DataStore via `PlaybackStateStore.setAmbientStyle("SINGULARITY")`, reload,
 *   assert recall. Also asserts category routing matches CINEMATIC (rev4.2
 *   recategorisation to THREE_D 2026-05-19; subsequently renamed to CINEMATIC
 *   2026-05-20 by Rite of the Glass Vigil when the video-hybrid cohort grew to
 *   two members — video-baked sub-class, exempt from AGSL Sealed Archeotech).
 * - G1-T5: visual / TC44Grip screenshot matrix — controls-expanded + collapsed at
 *   font scales {1.0, 1.3, 1.5}, multi-posture. I18 tap-passthrough sub-assertion.
 *   (Requires the project's screenshot test harness; deferred to TC44Grip visual
 *   gate.)
 * - G1-T8: drift lifecycle — composition + STOPPED + STARTED + DESTROYED;
 *   assert `postFrameCallback` / `removeFrameCallback` parity (no leaks).
 *   Rotation sub-test: amplitudes recompute. ViewModel sub-test: `t` preserved.
 * - G1-T9: LicensesScreen scroll + entry assert.
 * - G1-T10: asset existence — `context.assets.open(SINGULARITY_ASSET_PATH)` + SHA-256
 *   compare against PROVENANCE.txt.
 * - G1-T11 (runtime half): layer-tree inspection — walk the composable's view tree
 *   and assert no `RenderEffect` on any node.
 *
 * Most of these require an emulator + Compose-UI test runtime; this file contains
 * the harness skeleton + the deterministic G1-T10 asset assertion that is the most
 * load-bearing of the instrumented set. The remaining bodies are marked `@Ignore`
 * with KDoc describing the assertion they would carry once a full TC44Grip
 * fabricator pass attaches the harness.
 */
@RunWith(AndroidJUnit4::class)
class SingularityAmbientInstrumentedTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    /**
     * G1-T10: asset existence + non-empty stream.
     *
     * Validates I14/I15: shipped asset is readable from `context.assets` at the
     * canonical path. SHA-256 compare against PROVENANCE.txt is deferred to a
     * follow-up host-side pass; the assets stream is the load-bearing assertion
     * here (an empty stream throws).
     */
    @Test
    fun shipped_asset_is_readable_from_context_assets() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        ctx.assets.open(SINGULARITY_ASSET_PATH).use { stream ->
            assertNotNull("Singularity asset stream must be non-null", stream)
            val firstByte = stream.read()
            assertEquals("Asset stream must be readable",
                /* not-EOF */ true, firstByte >= 0)
        }
    }

    /**
     * G1-T4 (category branch) — runs against compiled bytecode, complements the
     * JVM grep test in SingularityRenderPurityTest. SINGULARITY routes to CINEMATIC
     * (originally THREE_D per rev4.2 user-mental-model recategorisation; renamed
     * to CINEMATIC 2026-05-20 by Rite of the Glass Vigil when the video-hybrid
     * cohort grew to two members and the taxonomic outlier became a category).
     * Video-baked sub-class — exempt from the AGSL Sealed Archeotech sub-doctrine
     * binding the five AGSL-rendered MATERIAL siblings.
     */
    @Test
    fun category_of_singularity_is_cinematic() {
        assertEquals(AmbientCategory.CINEMATIC, categoryOf(AmbientStyle.SINGULARITY))
    }

    /**
     * G1-T1: composable smoke — instantiate, ensure no crash on attach.
     *
     * Skeleton; a full assertion would observe `MediaPlayer.isPlaying` once
     * `prepareAsync` completes. Practical signal: the composable does not throw
     * when set in a Compose host.
     */
    @Test
    fun composable_instantiates_without_crash() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SingularityAmbient(
                    singularityTimeFlow = MutableStateFlow(0L),
                    onSingularityTick = {},
                )
            }
        }
        composeTestRule.waitForIdle()
        // Reaching here without exception is sufficient for the smoke gate.
    }

    // -----------------------------------------------------------------------------
    // Skeleton tests pending TC44Grip / Choreographer-injectable harness.
    // -----------------------------------------------------------------------------
    // The following are tracked here as named obligations; they require an
    // injectable seam for the Choreographer + MediaPlayer state introspection that
    // the rev4 composable does not yet expose. Their wiring belongs to a
    // follow-up test-infrastructure rite (sibling to Null Witness G4's
    // `InstrumentedPlaybackEngine` harness).
    //
    // - G1-T2 (lifecycle): drive Lifecycle.State STOPPED/STARTED/DESTROYED via a
    //   TestLifecycleOwner; assert pause/resume/release call counts.
    // - G1-T5 (visual matrix): screenshot test at controls-expanded/-collapsed,
    //   font scales {1.0, 1.3, 1.5}, postures {portrait, landscape, tablet}.
    // - G1-T8 (drift lifecycle): postFrameCallback parity + rotation re-key +
    //   ViewModel-hosted `t` preservation across configuration change.
    // - G1-T9 (LicensesScreen): scroll-to-bottom + assert Singularity entry text.
    // - G1-T11 (runtime layer-tree): walk the SemanticsNode tree, assert no
    //   `RenderEffect` is set on the TextureView wrapper or the AsyncImage layer.
    // - T-T6 (Silent Transit one-shot guarantee + activation-reset cycle): drive
    //   the state machine through NotRolled → first non-zero tick → Scheduled or
    //   Skipped → multiple subsequent ticks (assert no re-roll); then invoke
    //   `viewModel.setAmbientStyle(BLUR)` (no reset under toward-semantics), then
    //   `setAmbientStyle(SINGULARITY)` to re-activate (fires the reset), and assert
    //   a fresh roll fires on the next non-zero tick. Production wiring is in
    //   `PlaybackViewModel.setAmbientStyle()` (reset-on-TOWARD semantics, race-closed
    //   2026-05-22); the test artifact awaits the same TC44Grip harness as
    //   G1-T2 / G1-T8.
}
