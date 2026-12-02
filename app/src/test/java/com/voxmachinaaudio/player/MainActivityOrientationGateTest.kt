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

package com.voxmachinaaudio.player

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [MainActivity.orientationForSmallestWidth] — the Twin Naves F1
 * orientation-gate predicate (Gate 1).
 *
 * Extracted as a pure, Activity-free function specifically so INV-1b (phones can
 * never reach landscape) and INV-1e (posture change mid-session re-evaluates the
 * gate, both directions) are directly unit-testable without an Activity or
 * Robolectric. `android.content.pm.ActivityInfo`'s orientation constants are
 * `public static final int` fields inlined at compile time from the SDK stub jar —
 * safe to reference in a plain JUnit test (no Robolectric needed; `ActivityInfo`
 * carries no method bodies here that would throw under `returnDefaultValues`).
 */
class MainActivityOrientationGateTest {

    // ── sw<600 — portrait-locked regardless of the landscape-unlock flag ──────

    @Test
    fun `sw599 stays portrait-locked with landscape unlocked`() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            MainActivity.orientationForSmallestWidth(smallestScreenWidthDp = 599, landscapeUnlocked = true),
        )
    }

    @Test
    fun `sw599 stays portrait-locked with landscape locked`() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            MainActivity.orientationForSmallestWidth(smallestScreenWidthDp = 599, landscapeUnlocked = false),
        )
    }

    // ── sw>=600 — gated purely on the landscape-unlock flag ────────────────────

    @Test
    fun `sw600 is unspecified when landscape unlocked`() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            MainActivity.orientationForSmallestWidth(smallestScreenWidthDp = 600, landscapeUnlocked = true),
        )
    }

    @Test
    fun `sw600 stays portrait-locked when landscape flag is off`() {
        // Twin Naves §3 D1 — release builds (LANDSCAPE_UNLOCKED == false pre-Gate-7)
        // stay portrait-locked on tablets too, by construction.
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            MainActivity.orientationForSmallestWidth(smallestScreenWidthDp = 600, landscapeUnlocked = false),
        )
    }

    // ── INV-1e — posture change re-evaluates correctly in both directions ─────

    @Test
    fun `unfolding past the sw600 threshold flips portrait to unspecified`() {
        val folded = MainActivity.orientationForSmallestWidth(smallestScreenWidthDp = 599, landscapeUnlocked = true)
        val unfolded = MainActivity.orientationForSmallestWidth(smallestScreenWidthDp = 600, landscapeUnlocked = true)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, folded)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, unfolded)
    }

    @Test
    fun `folding back below the sw600 threshold flips unspecified to portrait`() {
        val unfolded = MainActivity.orientationForSmallestWidth(smallestScreenWidthDp = 600, landscapeUnlocked = true)
        val folded = MainActivity.orientationForSmallestWidth(smallestScreenWidthDp = 599, landscapeUnlocked = true)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, unfolded)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, folded)
    }

    // ── voxOrientationFor — Twin Naves Gate 1 fixup round 2 (Juris counterexample):
    // the setContent root's VoxOrientation derivation, requiring BOTH the sw600
    // tablet gate AND OS-authoritative Configuration.orientation == LANDSCAPE. ──

    @Test
    fun `sw below 600 with landscape configuration stays Portrait`() {
        assertEquals(
            VoxOrientation.Portrait,
            MainActivity.voxOrientationFor(
                smallestScreenWidthDp = 599,
                orientation = Configuration.ORIENTATION_LANDSCAPE,
            ),
        )
    }

    @Test
    fun `sw600 with landscape configuration is Landscape`() {
        assertEquals(
            VoxOrientation.Landscape,
            MainActivity.voxOrientationFor(
                smallestScreenWidthDp = 600,
                orientation = Configuration.ORIENTATION_LANDSCAPE,
            ),
        )
    }

    @Test
    fun `sw600 with portrait configuration stays Portrait`() {
        assertEquals(
            VoxOrientation.Portrait,
            MainActivity.voxOrientationFor(
                smallestScreenWidthDp = 600,
                orientation = Configuration.ORIENTATION_PORTRAIT,
            ),
        )
    }

    @Test
    fun `sw600 with undefined configuration orientation stays Portrait`() {
        assertEquals(
            VoxOrientation.Portrait,
            MainActivity.voxOrientationFor(
                smallestScreenWidthDp = 600,
                orientation = Configuration.ORIENTATION_UNDEFINED,
            ),
        )
    }
}
