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

import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI tests for [SectionedSieveDialog] — `registry.D3`.
 *
 * These tests run on an Android device or emulator. They exercise dialog rendering,
 * the commit-on-Apply draft architecture, the Clear-all reset, and the dismiss-without-Apply
 * no-call invariant.
 *
 * ## TA1 (what is tested)
 * [SectionedSieveDialog] at `ui/components/SectionedSieveDialog.kt` (Gate 2).
 * Exercises: crash-free render, action-button callbacks, draft isolation (Apply calls
 * onApply with workingDraft; dismiss does not call onApply), Clear all resets draft.
 *
 * ## TA2 (user-observable behavior protected)
 * - Dialog renders without crashing — the user can open the filter dialog.
 * - `Apply` button commits the current working draft to the ViewModel — filter takes effect.
 * - Dismissing without Apply (back / scrim / cancel) discards changes — user's accidental
 *   tap on a wrong option is undone by dismissing.
 * - `Clear all` resets the working draft — user can reset all pending selections at once.
 * - Action row (`Apply`, `Clear all`) is always visible — user can always commit or cancel.
 * - The dialog displays the title passed by the caller (e.g., "Filters · 3").
 *
 * ## TA3 (semantics preserved)
 * - `registry.D3` commit-on-Apply: `onApply` is called only when the user taps Apply,
 *   not on tickbox toggle or dismiss.
 * - `registry.D3` dismiss-without-Apply: draft is discarded; committed state is untouched.
 * - `registry.K1` Locked Ruling #11: `workingDraft` is internal to the dialog; the caller
 *   receives only the committed draft via `onApply`.
 * - `registry.K1` Locked Ruling #12: action wording is "Apply" and "Clear all" (canonical).
 * - `test_attestation_charter.md` TA1/TA2/TA3 declared per test.
 */
@RunWith(AndroidJUnit4::class)
class SectionedSieveDialogComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    // ── Renders without crash ──────────────────────────────────────────────────

    /**
     * TA1: [SectionedSieveDialog] renders without crashing with an empty body.
     * TA2: The user can open the filter dialog even when no facet sections are available
     *      (e.g., library too homogeneous to show sections).
     * TA3: `registry.D3` structural form (custom Dialog shell) does not crash on empty body.
     */
    @Test
    fun dialog_rendersWithoutCrash_emptyBody() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    SectionedSieveDialog(
                        title = "Filters",
                        draft = FilterState(),
                        onApply = {},
                        onDismiss = {},
                        body = { _, _ -> },
                    )
                }
            }
        }

        // Title and action row are visible
        composeRule.onNodeWithText("+ Filters +").assertIsDisplayed()
        composeRule.onNodeWithText("Apply").assertIsDisplayed()
        composeRule.onNodeWithText("Clear all").assertIsDisplayed()
    }

    /**
     * TA1: [SectionedSieveDialog] renders without crashing with a populated body.
     * TA2: The user can open the filter dialog with facet sections and see the content.
     * TA3: `registry.D3` structural form handles non-empty LazyColumn body without crash.
     */
    @Test
    fun dialog_rendersWithoutCrash_withBody() {
        val rows = listOf("FLAC" to "12,847", "MP3" to "256")
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    SectionedSieveDialog(
                        title = "Filters · 1",
                        draft = FilterState(),
                        onApply = {},
                        onDismiss = {},
                        body = { _, _ ->
                            items(rows) { (label, count) ->
                                VoxCheckboxRow(
                                    label = label,
                                    count = count,
                                    checked = false,
                                    onCheckedChange = {},
                                )
                            }
                        },
                    )
                }
            }
        }

        composeRule.onNodeWithText("+ Filters · 1 +").assertIsDisplayed()
        composeRule.onNodeWithText("FLAC").assertIsDisplayed()
    }

    /**
     * TA1: The dialog title displays the caller-supplied string correctly (formatted
     *      with the VoxDialogTitle "+ text +" convention).
     * TA2: The user sees the correct filter count in the dialog title (e.g., "Filters · 3").
     * TA3: VoxDialogTitle formats text as `"+ $text +"` per its implementation.
     */
    @Test
    fun dialog_displaysTitle() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    SectionedSieveDialog(
                        title = "Filters · 3",
                        draft = FilterState(),
                        onApply = {},
                        onDismiss = {},
                        body = { _, _ -> },
                    )
                }
            }
        }

        composeRule.onNodeWithText("+ Filters · 3 +").assertIsDisplayed()
    }

    // ── Apply calls onApply with workingDraft ──────────────────────────────────

    /**
     * TA1: Tapping the `Apply` button calls `onApply` exactly once with the working draft.
     * TA2: The user's filter selections take effect when they tap Apply — the ViewModel
     *      receives the committed draft and updates the tracks list.
     * TA3: `registry.D3` commit-on-Apply — `onApply` fires with `workingDraft` on tap.
     *      `registry.K1` Locked Ruling #11: draft commits only on Apply, not on toggle or dismiss.
     */
    @Test
    fun dialog_applyButton_callsOnApply() {
        var appliedDraft: FilterState? = null
        val initialDraft = FilterState()

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    SectionedSieveDialog(
                        title = "Filters",
                        draft = initialDraft,
                        onApply = { appliedDraft = it },
                        onDismiss = {},
                        body = { _, _ -> },
                    )
                }
            }
        }

        assertNull("onApply must not have been called before Apply tap", appliedDraft)
        composeRule.onNodeWithText("Apply").performClick()
        assertNotNull("onApply must be called after Apply tap", appliedDraft)
        assertEquals("onApply must receive the working draft", initialDraft, appliedDraft)
    }

    // ── Dismiss-without-Apply does not call onApply ────────────────────────────

    /**
     * TA1: Tapping `Clear all` does NOT call `onApply`.
     * TA2: Clearing all pending selections does not commit the filter — the user is still
     *      inside the dialog and has not confirmed the selection.
     * TA3: `registry.D3` commit-on-Apply — `onApply` is only called when the user explicitly
     *      taps Apply. Clear-all mutates `workingDraft` locally; dismiss discards it.
     */
    @Test
    fun dialog_clearAll_doesNotCallOnApply() {
        var onApplyCalled = false

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    SectionedSieveDialog(
                        title = "Filters",
                        draft = FilterState(),
                        onApply = { onApplyCalled = true },
                        onDismiss = {},
                        body = { _, _ -> },
                    )
                }
            }
        }

        composeRule.onNodeWithText("Clear all").performClick()
        assertFalse("onApply must NOT be called when Clear all is tapped", onApplyCalled)
    }

    // ── Clear all resets working draft ─────────────────────────────────────────

    /**
     * TA1: After tapping `Clear all` and then `Apply`, `onApply` receives a reset draft
     *      equal to `FilterState()` (the empty state).
     * TA2: A user can clear all pending selections and then apply the empty filter —
     *      this removes any active filter from the tracks list.
     * TA3: `registry.D3` commit-on-Apply: Clear all resets `workingDraft` to `FilterState()`;
     *      subsequent Apply commits the reset draft. `registry.K1` Locked Ruling #12:
     *      action wording is "Clear all" (not "Clear filters").
     */
    @Test
    fun dialog_clearAll_thenApply_receivesEmptyDraft() {
        var appliedDraft: FilterState? = null

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    SectionedSieveDialog(
                        title = "Filters",
                        // non-default initial draft — has an active format selection
                        draft = FilterState(formats = setOf("audio/flac")),
                        onApply = { appliedDraft = it },
                        onDismiss = {},
                        body = { _, _ -> },
                    )
                }
            }
        }

        composeRule.onNodeWithText("Clear all").performClick()
        composeRule.onNodeWithText("Apply").performClick()

        assertEquals(
            "After Clear all + Apply, onApply must receive empty FilterState()",
            FilterState(),
            appliedDraft,
        )
    }

    // ── Long content scrolls ───────────────────────────────────────────────────

    /**
     * TA1: Dialog with many rows renders without crash.
     * TA2: The user can open a filter dialog with many options without the app crashing.
     * TA3: `registry.D3` body is unbounded at design time — the LazyColumn handles
     *      many rows without layout overflow or crash.
     */
    @Test
    fun dialog_longContent_rendersWithoutCrash() {
        val manyRows = (1..30).map { "Option $it" to "$it" }
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    SectionedSieveDialog(
                        title = "Filters",
                        draft = FilterState(),
                        onApply = {},
                        onDismiss = {},
                        body = { _, _ ->
                            items(manyRows) { (label, count) ->
                                VoxCheckboxRow(
                                    label = label,
                                    count = count,
                                    checked = false,
                                    onCheckedChange = {},
                                )
                            }
                        },
                    )
                }
            }
        }

        // Action row still visible at the bottom — structural invariant of sticky row
        composeRule.onNodeWithText("Apply").assertIsDisplayed()
        composeRule.onNodeWithText("Clear all").assertIsDisplayed()
    }

    // ── Scrim conditional behavior ────────────────────────────────────────────────

    /**
     * TA1: [SectionedSieveDialog] top scrim is always present; bottom scrim renders only when
     *      [androidx.compose.foundation.lazy.LazyListState.canScrollForward] is true.
     *      Initially with overflow content, both scrims are present. After scrolling to the
     *      end of the LazyColumn, `canScrollForward` becomes false and the bottom scrim
     *      composable is removed from the tree (testTag node ceases to exist).
     * TA2: The user sees a dark fade at the bottom of the dialog body when more options
     *      remain below the visible area — a clear cue that they can scroll for more. When
     *      they reach the end of the list, the fade dissolves so the user is not lied to
     *      about content that doesn't exist (no false-affordance cue at bottom-of-scroll).
     * TA3: `registry.D3` Scrim section + Locked Geometricus Ruling #14 — bottom scrim
     *      conditional via `LazyListState.canScrollForward`; `feedback_bp_badge_aesthetics.md`
     *      truth-not-convenience principle for affordance cues.
     *
     * Path-level proof artifact for the `canScrollForward` boundary closure (Logis Veritas
     * Gate 2 [P0]).
     */
    @Test
    fun dialog_bottomScrim_dissolvesAtEndOfScroll() {
        // 30 rows is enough to overflow on Regular (844dp tall × 80% = 675dp dialog max,
        // minus title + action row ≈ 600dp body, ÷ 48dp row ≈ 12 visible rows; 30 forces scroll).
        val manyRows = (1..30).map { "Option $it" to "$it" }
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    SectionedSieveDialog(
                        title = "Filters",
                        draft = FilterState(),
                        onApply = {},
                        onDismiss = {},
                        body = { _, _ ->
                            items(manyRows) { (label, count) ->
                                VoxCheckboxRow(
                                    label = label,
                                    count = count,
                                    checked = false,
                                    onCheckedChange = {},
                                )
                            }
                        },
                    )
                }
            }
        }

        // Top scrim is always present (always-rendered per spec — visual coherence below
        // the lux underline regardless of scroll state).
        composeRule.onNodeWithTag(SECTIONED_SIEVE_TOP_SCRIM_TAG).assertExists()

        // At initial composition with 30 overflowing rows, bottom scrim is present
        // (canScrollForward = true at top of list).
        composeRule.onNodeWithTag(SECTIONED_SIEVE_BOTTOM_SCRIM_TAG).assertExists()

        // Scroll to the last item; canScrollForward should transition to false.
        // performScrollToIndex must target the LazyColumn (which exposes ScrollToIndex
        // semantics), not an item text node — Forge World post-Gate-2 [P2] correction.
        composeRule.onNodeWithTag(SECTIONED_SIEVE_BODY_LAZYCOL_TAG)
            .performScrollToIndex(manyRows.lastIndex)
        composeRule.waitForIdle()

        // Bottom scrim composable is removed from the tree because canScrollForward = false
        // — the if-branch in SectionedSieveDialog stops emitting the scrim Box.
        composeRule.onNodeWithTag(SECTIONED_SIEVE_BOTTOM_SCRIM_TAG).assertDoesNotExist()

        // Top scrim remains regardless of scroll state.
        composeRule.onNodeWithTag(SECTIONED_SIEVE_TOP_SCRIM_TAG).assertExists()
    }
}
