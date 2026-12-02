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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * JVM unit tests for the Rite of the Antiphon mapping family.
 *
 * Five pure-function tests covering:
 * - T1 boundary mapping of [resolveVignetteAlphaFromScrim]
 * - T2 doctrinal-coupling guard (helper divisor == [restOpenScrimAlpha])
 * - T3 continuous-handoff invariant (vignette + normalised-scrim ≈ 1 across full transition)
 * - T5 SDK-branch selector ([selectVignetteMapping])
 * - T6 terminal-frame pixel-match guard at progress=0 composition removal
 *
 * The instrumented onProgress test (T4) is deferred to a separate Compose UI test
 * file; this file is JVM-only.
 *
 * See: memory/proposed/campaign_rite_of_the_antiphon.md § Tests.
 */
class AntiphonMappingTest {

    private val delta = 0.0001f

    /**
     * T1 — boundary mapping of [resolveVignetteAlphaFromScrim].
     *
     * TA1: scrimAlpha → vignetteAlpha at four boundary samples.
     * TA2: vignette and scrim sum to ~constant perceived dimming during transition —
     *      no perceptual brightness gap during obscura entry/exit.
     * TA3: monotone decreasing, coerced into [0,1]. At rest closed (scrim=0) vignette=1;
     *      at rest open (scrim=0.7) vignette=0; halfway (scrim=0.35) vignette=0.5;
     *      overflow (scrim=1.4) coerces to vignette=0.
     */
    @Test
    fun `resolveVignetteAlphaFromScrim maps boundary samples`() {
        assertEquals(1f,   resolveVignetteAlphaFromScrim(0f),    delta)
        assertEquals(0f,   resolveVignetteAlphaFromScrim(0.7f),  delta)
        assertEquals(0.5f, resolveVignetteAlphaFromScrim(0.35f), delta)
        assertEquals(0f,   resolveVignetteAlphaFromScrim(1.4f),  delta) // post-coercion
    }

    /**
     * T2 — doctrinal-coupling guard.
     *
     * TA1: numerical agreement between the helper's 0.7f divisor and the
     *      [restOpenScrimAlpha] constant in CantorDissolution.kt.
     * TA2: protects against silent drift — if a future change moves
     *      [restOpenScrimAlpha] without updating the antiphon helper, the
     *      vignette and scrim no longer share a single dimming budget and
     *      the open-path gap (the original Regent hardware artifact) returns.
     * TA3: the helper at scrim=[restOpenScrimAlpha] must yield exactly 0
     *      (the only point at which the antiphon's complementary identity
     *      pins the divisor — any divisor mismatch produces a non-zero residual).
     */
    @Test
    fun `antiphon helper divisor agrees with restOpenScrimAlpha`() {
        assertEquals(0f, resolveVignetteAlphaFromScrim(restOpenScrimAlpha), delta)
        // Direct constant assertion — fails-loud if either the helper's literal
        // or the doctrinal scrim ceiling moves without the other.
        assertEquals(0.7f, restOpenScrimAlpha, delta)
    }

    /**
     * T3 — continuous-handoff mathematical invariant.
     *
     * TA1: across 100 progress samples in [0,1], vignette + (scrim/0.7) ≈ 1
     *      everywhere the scrim is non-zero. (For progress < 0.5 the scrim
     *      is zero by the late-rise design and the vignette is at 1; the
     *      identity holds trivially in that half.)
     * TA2: no edge-region brightness gap during obscura entry/exit. The
     *      original hardware artifact ("gradually brighter then settles")
     *      came from a 100ms window where vignette=0 and scrim=0
     *      simultaneously; this invariant prevents that condition.
     *      NOTE: TA2 is the corner/edge-region gap closure, not a
     *      pixel-level whole-panel luminance equivalence — the middle scrim
     *      covers the panel uniformly while the vignette only covers
     *      the corners via radial falloff.
     * TA3: shared dimming budget conserved as a scalar identity over
     *      normalised alpha values, not a pixel-level perceptual equivalence.
     */
    @Test
    fun `vignette and normalised scrim sum to approximately one across full transition`() {
        for (i in 0..100) {
            val progress = i / 100f
            val scrim = rackFocusMiddleAlpha(progress)
            val vignette = resolveVignetteAlphaFromScrim(scrim)
            val sum = vignette + (scrim / restOpenScrimAlpha)
            assertTrue(
                "sum out of band at progress=$progress: vignette=$vignette scrim=$scrim sum=$sum",
                abs(sum - 1f) < 0.001f,
            )
        }
    }

    /**
     * T5 — SDK-branch selector.
     *
     * TA1: [selectVignetteMapping] returns [VignetteMappingMode.Antiphon] at sdkInt 31
     *      and also at sdkInt 29 and 30, as of the Rite of the Dark Veil campaign.
     * TA2: legacy-curtain devices (API 29-30) now join the Antiphon mapping family —
     *      the legacy path gained a real scrim layer (`legacyCurtainScrimAlpha`) in
     *      the Rite of the Dark Veil campaign, so [resolveVignetteAlphaFromScrim] is
     *      the correct mapping for both tiers. The Suppression mapping is retained
     *      (tests and future non-scrim paths may reference it) but is no longer selected
     *      by this function.
     * TA3: selector returns Antiphon for all supported SDK levels.
     */
    @Test
    fun `selectVignetteMapping picks antiphon on all API levels after Rite of the Dark Veil`() {
        assertEquals(VignetteMappingMode.Antiphon, selectVignetteMapping(29))
        assertEquals(VignetteMappingMode.Antiphon, selectVignetteMapping(30))
        assertEquals(VignetteMappingMode.Antiphon, selectVignetteMapping(31))
        assertEquals(VignetteMappingMode.Antiphon, selectVignetteMapping(34))
    }

    /**
     * T6 — terminal-frame pixel-match guard at composition removal.
     *
     * TA1: at progress=0 (the dissolution's terminal frame just before composition
     *      removal), the bottom-layer vignette-tint alpha and the real-art vignette
     *      alpha are exactly equal.
     * TA2: no "vignette lands" un-occlude pop on obscura close — the close-path
     *      artifact 3 from the Regent's hardware feel-check.
     * TA3: the antiphon's S4(b) bottom-layer vignette-tint and the real-art
     *      [AlbumArtVignette] are pixel-matched at the composition-removal boundary.
     *      This is the load-bearing protection for S4(b)'s correctness.
     */
    @Test
    fun `bottom-tint and real-art vignette agree at terminal frame`() {
        val tintAtTerminal = resolveVignetteAlphaFromScrim(rackFocusMiddleAlpha(0f))
        val realArtAtRest = resolveVignetteTargetAlpha(showingObscura = false, modeSwapPending = false)
        assertEquals(1f, tintAtTerminal, delta)
        assertEquals(1f, realArtAtRest,  delta)
        assertEquals(tintAtTerminal, realArtAtRest, delta)
    }

    /**
     * T7 — continuous-handoff invariant on the legacy-curtain path (I4, Rite of the Dark Veil).
     *
     * TA1: exercises invariant I4 of the Rite of the Dark Veil on the legacy path.
     *      Across 101 progress samples in [0,1], `resolveVignetteAlphaFromScrim(legacyCurtainScrimAlpha(p))
     *      + legacyCurtainScrimAlpha(p) / restOpenScrimAlpha` must equal `1f` within
     *      floating-point tolerance (abs < 0.001f).
     * TA2: [legacyCurtainScrimAlpha] is a linear lerp to [restOpenScrimAlpha]; the complementary
     *      identity `vignette + (scrim / restOpenScrimAlpha) == 1` holds algebraically on this path
     *      for the same reason it holds on the modern rack-focus path in T3. This test provides
     *      the required JVM path-level proof artifact for the legacy scrim path.
     * TA3: confirms that the Antiphon mapping and the legacy scrim are doctrinally coupled —
     *      any drift of [legacyCurtainScrimAlpha]'s ceiling away from [restOpenScrimAlpha]
     *      will be caught here before it reaches hardware.
     */
    @Test
    fun `vignette and normalised legacy scrim sum to approximately one across full transition`() {
        for (i in 0..100) {
            val progress = i / 100f
            val scrim = legacyCurtainScrimAlpha(progress)
            val vignette = resolveVignetteAlphaFromScrim(scrim)
            val sum = vignette + (scrim / restOpenScrimAlpha)
            assertTrue(
                "sum out of band at progress=$progress: vignette=$vignette scrim=$scrim sum=$sum",
                abs(sum - 1f) < 0.001f,
            )
        }
    }
}
