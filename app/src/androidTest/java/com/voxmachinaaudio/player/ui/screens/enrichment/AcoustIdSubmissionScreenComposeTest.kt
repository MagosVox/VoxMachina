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

package com.voxmachinaaudio.player.ui.screens.enrichment

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.enrichment.SubmittableFingerprintCandidate
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmitUiState
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose test for [AcoustIdSubmissionScreen]'s [CandidateListBody] — G1
 * second-remediation FIX 2 (Ergonomicus P0 gate-close fixup, `memory/
 * proposed/campaign_rite_of_the_retired_offering.md`).
 *
 * **The coverage gap this closes.** The pre-fixup `CandidateListBody` had an
 * early `return` on `candidates.isEmpty()` BEFORE the `when(submitState)`
 * block — so a full-batch Contribute (the common Select-all case, which
 * empties the whole visible Unsubmitted list) landed on
 * `submitState == Queued` with `candidates == []` simultaneously, and the
 * screen rendered the misleading "genuinely empty" copy instead of the
 * Queued confirmation + Dismiss button, with no way to clear `submitState`
 * from this screen. No prior test exercised `candidates == []` crossed with
 * a non-`Idle` `submitState` — this file is that missing cross product.
 */
@RunWith(AndroidJUnit4::class)
class AcoustIdSubmissionScreenComposeTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun candidate(songId: Long) = SubmittableFingerprintCandidate(
        songId = songId,
        fingerprint = "fp-$songId",
        durationSeconds = 200,
        title = "Song $songId",
        artist = "Artist $songId",
        album = "Album $songId",
    )

    private fun render(
        candidates: List<SubmittableFingerprintCandidate>,
        submitState: AcoustIdSubmitUiState,
        onDismissSubmitResult: () -> Unit = {},
    ) {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                AcoustIdSubmissionScreen(
                    userKeyPresent = true,
                    onSaveKey = {},
                    onRemoveKey = {},
                    candidates = candidates,
                    selectedSongIds = emptySet(),
                    onToggleSelected = { _, _ -> },
                    onSelectAll = {},
                    onSelectNone = {},
                    submitState = submitState,
                    onConfirmSubmit = {},
                    onDismissSubmitResult = onDismissSubmitResult,
                    onBack = {},
                )
            }
        }
    }

    @Test
    fun queuedStateWithEmptyCandidateList_stillRendersQueuedConfirmationAndDismiss() {
        // The exact regression scenario: a full-batch Contribute emptied the
        // whole visible list AND left submitState at Queued in the same
        // recomposition — this is what the caller's real state shape looks
        // like immediately after a Select-all Contribute tap.
        render(candidates = emptyList(), submitState = AcoustIdSubmitUiState.Queued)

        composeTestRule.onNodeWithText(AcoustIdSubmissionCopy.SUBMIT_QUEUED_MESSAGE).assertIsDisplayed()
        composeTestRule.onNodeWithText(AcoustIdSubmissionCopy.DISMISS_RESULT_ACTION).assertIsDisplayed()
    }

    @Test
    fun queuedStateWithEmptyCandidateList_dismissClearsSubmitState() {
        var dismissed = false
        render(
            candidates = emptyList(),
            submitState = AcoustIdSubmitUiState.Queued,
            onDismissSubmitResult = { dismissed = true },
        )

        composeTestRule.onNodeWithText(AcoustIdSubmissionCopy.DISMISS_RESULT_ACTION).performClick()

        assertTrue("Dismiss must still be wired through when the list emptied", dismissed)
    }

    @Test
    fun idleStateWithEmptyCandidateList_rendersGenuineEmptyState_noQueuedMessage() {
        // The OTHER half of the fix — the genuine "nothing to send, never
        // submitted" empty state must still render its own copy, not the
        // Queued confirmation, when submitState really is Idle.
        render(candidates = emptyList(), submitState = AcoustIdSubmitUiState.Idle)

        composeTestRule.onNodeWithText(AcoustIdSubmissionCopy.emptyListBody(upstreamTogglesOn = true)).assertIsDisplayed()
        composeTestRule.onNodeWithText(AcoustIdSubmissionCopy.SUBMIT_QUEUED_MESSAGE).assertDoesNotExist()
    }

    @Test
    fun queuedStateWithNonEmptyCandidateList_alsoRendersQueuedConfirmation() {
        // Sanity: the non-empty case (already covered structurally before
        // this fixup) must keep working — the fix moved the guard, it must
        // not have broken the ordinary case.
        render(candidates = listOf(candidate(1L), candidate(2L)), submitState = AcoustIdSubmitUiState.Queued)

        composeTestRule.onNodeWithText(AcoustIdSubmissionCopy.SUBMIT_QUEUED_MESSAGE).assertIsDisplayed()
        composeTestRule.onNodeWithText(AcoustIdSubmissionCopy.DISMISS_RESULT_ACTION).assertIsDisplayed()
    }

    @Test
    fun queuedStateWithEmptyCandidateList_neverStacksTheEmptyStateCopy() {
        // G1 third-remediation FIX A (Ergonomicus P1) — the exact stacked-copy
        // regression: candidates == [] AND submitState == Queued at once (the
        // real shape immediately after a full Select-all Contribute). The
        // "Nothing to send right now" empty-state message must NOT co-render
        // alongside the Queued confirmation — they are mutually exclusive.
        render(candidates = emptyList(), submitState = AcoustIdSubmitUiState.Queued)

        composeTestRule.onNodeWithText(AcoustIdSubmissionCopy.SUBMIT_QUEUED_MESSAGE).assertIsDisplayed()
        composeTestRule.onNodeWithText(AcoustIdSubmissionCopy.emptyListBody(upstreamTogglesOn = true)).assertDoesNotExist()
    }
}
