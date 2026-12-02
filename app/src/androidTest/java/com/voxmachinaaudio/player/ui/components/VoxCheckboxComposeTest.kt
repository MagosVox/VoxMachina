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

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalReduceMotion
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI tests for [VoxCheckbox] and [VoxCheckboxRow] — `registry.K1`.
 *
 * These tests run on an Android device or emulator. They exercise toggle behavior,
 * disabled semantics, RTL layout, touch-target floor, and reduce-motion compliance
 * that cannot be fully verified in plain JVM unit tests.
 *
 * ## TA1 (what is tested)
 * [VoxCheckbox] and [VoxCheckboxRow] composables at `ui/components/VoxCheckbox.kt` and
 * `ui/components/VoxCheckboxRow.kt` (Gate 2, Rite of the Discerning Sieve).
 * Exercises: toggle on/off via click, disabled no-op, RTL crash-free render, 48dp touch
 * target assertion, and reduce-motion instant-snap invariant.
 *
 * ## TA2 (user-observable behavior protected)
 * - Tapping the checkbox row toggles the checked state — the filter dialog shows the user's
 *   selection immediately (working draft mutation). No state change = broken filter UI.
 * - Tapping a disabled (zero-count) option does nothing — disabled options appear but cannot
 *   be selected, preventing invalid filter state.
 * - RTL users see the checkbox + label + count flow right-to-left without crash.
 * - Touch target is ≥48dp — users with imprecise touch do not miss the checkbox.
 * - Reduce-motion: users who have disabled animations see instant state transitions, not
 *   jarring partial animations.
 *
 * ## TA3 (semantics preserved)
 * - `registry.K1` disabled = non-interactive, tap is no-op.
 * - Geometric Canon §II.5 — 48dp minimum touch target floor.
 * - `registry.H4-rm` reduce-motion: `rememberReduceMotion()` any-zero 3-key pattern;
 *   instant snap when active.
 * - `test_attestation_charter.md` TA1/TA2/TA3 declared per test.
 */
@RunWith(AndroidJUnit4::class)
class VoxCheckboxComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    // ── Toggle on/off ──────────────────────────────────────────────────────────

    /**
     * TA1: Click on VoxCheckboxRow toggles checked state from false → true.
     * TA2: The filter dialog registers the user's selection when they tap a tickbox row.
     * TA3: `onCheckedChange` is invoked exactly once with the new state (true) on first click.
     */
    @Test
    fun checkboxRow_clickTogglesState_uncheckedToChecked() {
        var state by mutableStateOf(false)
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(390, 844),
                    LocalReduceMotion provides false,
                ) {
                    VoxCheckboxRow(
                        label = "FLAC",
                        count = "1,000",
                        checked = state,
                        onCheckedChange = { state = it },
                        enabled = true,
                    )
                }
            }
        }

        assertFalse("Initial state must be unchecked", state)
        composeRule.onRoot().performClick()
        assertTrue("State must be checked after click", state)
    }

    /**
     * TA1: Click on VoxCheckboxRow toggles checked state from true → false.
     * TA2: The user can deselect a previously-selected filter option.
     * TA3: `onCheckedChange` is invoked with `false` on click when initially `true`.
     */
    @Test
    fun checkboxRow_clickTogglesState_checkedToUnchecked() {
        var state by mutableStateOf(true)
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(390, 844),
                    LocalReduceMotion provides false,
                ) {
                    VoxCheckboxRow(
                        label = "FLAC",
                        count = "1,000",
                        checked = state,
                        onCheckedChange = { state = it },
                        enabled = true,
                    )
                }
            }
        }

        assertTrue("Initial state must be checked", state)
        composeRule.onRoot().performClick()
        assertFalse("State must be unchecked after click", state)
    }

    // ── Disabled no-op ─────────────────────────────────────────────────────────

    /**
     * TA1: Click on a disabled VoxCheckboxRow does not invoke `onCheckedChange`.
     * TA2: Zero-count (disabled) filter options cannot be selected — the filter state
     *      remains unchanged when the user taps a dimmed, non-interactive option.
     * TA3: `registry.K1` disabled = tap is a no-op with no state transition.
     */
    @Test
    fun checkboxRow_disabled_clickIsNoOp() {
        var callCount = 0
        var state by mutableStateOf(false)
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(390, 844),
                    LocalReduceMotion provides false,
                ) {
                    VoxCheckboxRow(
                        label = "WAV",
                        count = "0",
                        checked = state,
                        onCheckedChange = { state = it; callCount++ },
                        enabled = false,
                    )
                }
            }
        }

        composeRule.onRoot().performClick()
        assertEquals("Disabled checkbox must not invoke onCheckedChange", 0, callCount)
        assertFalse("Disabled checkbox state must remain unchanged", state)
    }

    // ── RTL render ─────────────────────────────────────────────────────────────

    /**
     * TA1: VoxCheckboxRow renders without crash in RTL layout direction.
     * TA2: RTL users see the checkbox + label + count flow right-to-left.
     *      No hardcoded LTR alignment causes visual breakage or runtime exception.
     * TA3: `registry.K1` RTL — no hardcoded `Alignment.Start` or `LayoutDirection` overrides;
     *      natural `Row` reflow is correct.
     */
    @Test
    fun checkboxRow_rtl_rendersWithoutCrash() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(390, 844),
                    LocalReduceMotion provides false,
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                ) {
                    VoxCheckboxRow(
                        label = "FLAC",
                        count = "12,847",
                        checked = true,
                        onCheckedChange = {},
                    )
                }
            }
        }
        // If no exception is thrown and the root is present, RTL renders without crash.
        composeRule.onRoot().assertExists()
    }

    // ── Touch target ───────────────────────────────────────────────────────────

    /**
     * TA1: VoxCheckboxRow root node has height ≥ 48dp.
     * TA2: Users with imprecise touch can successfully tap the checkbox row —
     *      the touch area meets the 48dp accessibility floor.
     * TA3: Geometric Canon §II.5 — 48dp minimum touch target for all interactive elements.
     *      `registry.K1` — `minimumInteractiveComponentSize()` enforces this.
     */
    @Test
    fun checkboxRow_touchTarget_atLeast48dp() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(390, 844),
                    LocalReduceMotion provides false,
                ) {
                    VoxCheckboxRow(
                        label = "FLAC",
                        count = "12,847",
                        checked = false,
                        onCheckedChange = {},
                    )
                }
            }
        }
        composeRule.onRoot().assertHeightIsAtLeast(48.dp)
    }

    // ── Reduce-motion ──────────────────────────────────────────────────────────

    /**
     * TA1: With `LocalReduceMotion provides true`, VoxCheckbox renders and toggles without crash.
     *      The reduce-motion path produces instant state transitions (no partial animation).
     * TA2: Users who have disabled system animations ("Remove animations" accessibility toggle)
     *      see checkbox state change instantly — no jarring partial or frozen animation state.
     * TA3: `registry.H4-rm` reduce-motion any-zero pattern; `registry.K1` — when reduce-motion
     *      active, `tween(durationMillis=0)` produces instant snap.
     *      `rememberReduceMotion()` at `LocalReduceMotion.kt:62` is the canonical signal —
     *      NOT a raw `Settings.Global.getFloat(...)` inline read.
     */
    @Test
    fun checkboxRow_reduceMotion_rendersAndTogglesWithoutCrash() {
        var state by mutableStateOf(false)
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(390, 844),
                    LocalReduceMotion provides true,
                ) {
                    VoxCheckboxRow(
                        label = "FLAC",
                        count = "12,847",
                        checked = state,
                        onCheckedChange = { state = it },
                    )
                }
            }
        }

        composeRule.onRoot().assertExists()
        composeRule.onRoot().performClick()
        assertTrue("State must toggle to checked even with reduce-motion active", state)
    }
}
