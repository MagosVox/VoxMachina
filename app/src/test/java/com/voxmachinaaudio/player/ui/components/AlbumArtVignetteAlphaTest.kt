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
import org.junit.Test

/**
 * Unit tests for the target-alpha mapping of [AlbumArtVignette].
 *
 * The vignette composable delegates its alpha resolution to the pure function
 * [resolveVignetteTargetAlpha]. These tests verify that mapping without any Compose
 * runtime — pure JVM, no emulator required.
 *
 * **Scope:** all four corners of the suppression truth table.
 * The suppression condition is a logical OR of two inputs:
 * - [showingObscura]: the Cantor Obscura panel is open.
 * - [modeSwapPending]: when true, the vignette is hidden whatever [showingObscura] holds
 *   (no production caller passes it; the ALBUM↔ARTIST toggle never writes [showingObscura] false).
 *
 * **TA1 (what is tested — all four corners):**
 * [resolveVignetteTargetAlpha] with each combination of `showingObscura` and `modeSwapPending`.
 *
 * **TA2 (what user-observable behavior is protected):**
 * - At rest closed (both false): vignette is fully visible — radial darkening present on artwork.
 * - Obscura open (showingObscura=true): vignette is fully hidden — no frame artifact over panel.
 * - modeSwapPending=true: vignette hidden even when showingObscura is false
 *   — the OR term holds on its own.
 * - Both active simultaneously: vignette hidden (defensive; mid-swap state with obscura open).
 *
 * **TA3 (what semantics are preserved):**
 * Suppression is a logical OR — either condition independently hides the vignette. The function
 * has no memory, no side effects, and no dependency on animation state; it is a pure Boolean
 * combinator. Animating the result is the caller's responsibility.
 */
class AlbumArtVignetteAlphaTest {

    private val delta = 0.0001f

    /**
     * TA1: [resolveVignetteTargetAlpha] with showingObscura=false, modeSwapPending=false.
     *
     * TA2 (load-bearing): at rest closed (neither condition active), the vignette is fully
     * visible — the radial darkening is present on the artwork as intended. This is the
     * nominal rest state; the vignette should NOT be suppressed without cause.
     *
     * TA3: OR-combinator returns 1f when both inputs are false.
     */
    @Test
    fun `resolveVignetteTargetAlpha returns 1f when rest closed and no mode swap`() {
        val result = resolveVignetteTargetAlpha(
            showingObscura = false,
            modeSwapPending = false,
        )
        assertEquals(1f, result, delta)
    }

    /**
     * TA1: [resolveVignetteTargetAlpha] with showingObscura=true, modeSwapPending=false.
     *
     * TA2 (load-bearing): when the Cantor Obscura panel is open, the vignette is fully
     * hidden — no rectangular or radial darkening frame appears over the dissolution panel.
     * The vignette must be gone before the rack-focus middle scrim begins its mid-dissolve
     * rise (~250 ms in) per the timing-budget discipline (Mission of the True Vignette §Timing).
     *
     * TA3: OR-combinator returns 0f when showingObscura is true, regardless of modeSwapPending.
     */
    @Test
    fun `resolveVignetteTargetAlpha returns 0f when obscura is open`() {
        val result = resolveVignetteTargetAlpha(
            showingObscura = true,
            modeSwapPending = false,
        )
        assertEquals(0f, result, delta)
    }

    /**
     * TA1: [resolveVignetteTargetAlpha] with showingObscura=false, modeSwapPending=true.
     *
     * TA2 (load-bearing): modeSwapPending=true hides the vignette with showingObscura=false.
     * The ALBUM↔ARTIST toggle (NowPlayingScreen.kt `onModeSwap`) commits content directly
     * and never writes showingObscura false, so no production caller passes
     * modeSwapPending=true; this test pins the function's OR term alone:
     * the result MUST be 0f.
     *
     *
     * TA3: OR-combinator returns 0f when modeSwapPending is true, regardless of showingObscura.
     */
    @Test
    fun `resolveVignetteTargetAlpha returns 0f during mode-swap gap (showingObscura false, modeSwapPending true)`() {
        val result = resolveVignetteTargetAlpha(
            showingObscura = false,
            modeSwapPending = true,
        )
        assertEquals(0f, result, delta)
    }

    /**
     * TA1: [resolveVignetteTargetAlpha] with showingObscura=true, modeSwapPending=true.
     *
     * TA2 (defensive): mid-swap state where the obscura is still open while a mode-swap
     * is also in flight. Vignette must be hidden — no partial re-materialisation or
     * flicker in this compound state.
     *
     * TA3: OR-combinator returns 0f when both inputs are true. The suppression is
     * monotone — adding more true inputs cannot change a 0f result to 1f.
     */
    @Test
    fun `resolveVignetteTargetAlpha returns 0f when both obscura open and mode swap pending`() {
        val result = resolveVignetteTargetAlpha(
            showingObscura = true,
            modeSwapPending = true,
        )
        assertEquals(0f, result, delta)
    }
}
