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

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFieldComparison
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewCandidate
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose test for [DiscogsVerdictDetailScreen]'s own
 * [SelectAllClearAllHeaderRow] wiring — Rite of the Ready Hand, Gate 1 [P0,
 * Logis/Scrutator] Veritas remediation. `memory/proposed/
 * campaign_rite_of_the_ready_hand.md` §G1. Mirrors
 * [EnrichmentVerdictDetailScreenComposeTest]'s own "Ready Hand G1" section
 * (both-legs parity) plus the Discogs-only FC-INV-8 pre-pick-lock case the
 * AcoustID leg has no analog for (its rows are never edition-gated).
 */
@RunWith(AndroidJUnit4::class)
class DiscogsVerdictDetailScreenComposeTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    /** Single-candidate (no edition pick needed) — LABEL/CATALOG_NUMBER both
     *  actionable (LABEL a plain FILL, CATALOG_NUMBER a CONFLICT), mirroring
     *  [DiscogsReviewViewModelTest]'s own "Ready Hand G1" fixture shape. */
    private fun singleCandidate() = DiscogsReviewCandidate(
        songId = 1L,
        songTitle = "Roygbiv",
        songArtist = "Boards Of Canada",
        discogsReleaseId = 104L,
        candidateTitle = "Boards Of Canada - Music Has The Right To Children",
        comparisons = listOf(
            DiscogsFieldComparison(EnrichmentField.LABEL, null, "Warp Records"),
            DiscogsFieldComparison(EnrichmentField.CATALOG_NUMBER, "OLDCAT", "WARPCD55"),
        ),
        relevance = 0.9,
        isExactMatch = true,
        genres = "Electronic",
        styles = "IDM",
        labels = "Warp Records",
        catalogNumber = "WARPCD55",
        country = "UK",
    )

    /** Genuinely multi-candidate, NO pick supplied — [DiscogsReviewViewModel.requiresPick]
     *  resolves `true`, the FC-INV-8 pre-pick lock this header's own
     *  [enabled] gate must mirror. */
    private fun needsPickCandidate() = singleCandidate().copy(
        candidates = listOf(
            DiscogsCandidateEntity(
                songId = 1L, discogsReleaseId = 104L, title = "Music Has The Right To Children (2xLP)",
                year = "1998", genres = "Electronic", styles = "IDM", labels = "Warp Records",
                catalogNumber = "WARPLP55", country = "UK", relevance = 0.82, isExactMatch = false, rank = 0,
            ),
            DiscogsCandidateEntity(
                songId = 1L, discogsReleaseId = 105L, title = "Music Has The Right To Children (CD)",
                year = "2008", genres = "Electronic", styles = "IDM", labels = "Warp Records",
                catalogNumber = "WARPCD55R", country = "US", relevance = 0.70, isExactMatch = false, rank = 1,
            ),
        ),
    )

    /** Nothing actionable, no candidates at all — the genuine no-match
     *  premise [SelectAllClearAllHeaderRow]'s own suppression gate targets. */
    private fun noMatchCandidate() = DiscogsReviewCandidate(
        songId = 1L,
        songTitle = "Roygbiv",
        songArtist = "Boards Of Canada",
        discogsReleaseId = 0L,
        candidateTitle = null,
        comparisons = emptyList(),
        relevance = 0.0,
        isExactMatch = false,
        genres = "",
        styles = "",
        labels = "",
        catalogNumber = null,
        country = null,
    )

    private fun render(
        candidate: DiscogsReviewCandidate,
        fieldAcceptState: Map<EnrichmentField, Boolean> = emptyMap(),
        onToggleField: (EnrichmentField) -> Unit = {},
        onSelectAll: () -> Unit = {},
        onClearAll: () -> Unit = {},
        onKeepAsIs: () -> Unit = {},
        selectedCandidateRank: Int? = null,
    ) {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                DiscogsVerdictDetailScreen(
                    candidate = candidate,
                    fieldAcceptState = fieldAcceptState,
                    writeState = WriteVisibleState.Idle,
                    onToggleField = onToggleField,
                    onAccept = {},
                    onKeepAsIs = onKeepAsIs,
                    onSelectAll = onSelectAll,
                    onClearAll = onClearAll,
                    onRetry = {},
                    onBack = {},
                    selectedCandidateRank = selectedCandidateRank,
                    discogsEgressConsentEnabled = false,
                )
            }
        }
    }

    @Test
    fun selectAllHeader_checksEveryActionableField_clearAllUnchecksThem_withoutCallingOnKeepAsIs() {
        // **Deliberately NOT routed through the [render] helper** — that
        // helper's own `fieldAcceptState` is a plain function PARAMETER,
        // captured once at the call site; a `var ... by mutableStateOf`
        // passed THROUGH it would be frozen at its value at call time and
        // never re-read on recomposition. This test drives live state, so
        // it calls [DiscogsVerdictDetailScreen] directly inside
        // `setContent`, reading the delegate live (mirrors
        // [EnrichmentVerdictDetailScreenComposeTest]'s own equivalent test).
        var fieldAcceptState by mutableStateOf(emptyMap<EnrichmentField, Boolean>())
        var keepAsIsCalled = false
        val c = singleCandidate()

        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                DiscogsVerdictDetailScreen(
                    candidate = c,
                    fieldAcceptState = fieldAcceptState,
                    writeState = WriteVisibleState.Idle,
                    onToggleField = { field ->
                        fieldAcceptState = fieldAcceptState + (field to !(fieldAcceptState[field] ?: false))
                    },
                    onAccept = {},
                    onKeepAsIs = { keepAsIsCalled = true },
                    onSelectAll = { fieldAcceptState = mapOf(EnrichmentField.LABEL to true, EnrichmentField.CATALOG_NUMBER to true) },
                    onClearAll = { fieldAcceptState = mapOf(EnrichmentField.LABEL to false, EnrichmentField.CATALOG_NUMBER to false) },
                    onRetry = {},
                    onBack = {},
                    discogsEgressConsentEnabled = false,
                )
            }
        }

        composeTestRule.onNodeWithContentDescription(DiscogsReviewCopy.SELECT_ALL_FIELDS_LABEL).performClick()
        composeTestRule.onNodeWithContentDescription("Use the new Label value").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Use the new Catalog Number value").assertIsDisplayed()

        composeTestRule.onNodeWithText(DiscogsReviewCopy.CLEAR_ALL_FIELDS_LABEL).performClick()
        composeTestRule.onNodeWithContentDescription("Keep your current Label value").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Keep your current Catalog Number value").assertIsDisplayed()
        assertFalse(
            "the header's 'Clear all' must NEVER call onKeepAsIs — it must resolve through " +
                "onClearAll only, mirroring the AcoustID leg's own remediation",
            keepAsIsCalled,
        )
    }

    /**
     * **[P1, Logis] FC-INV-8 pre-pick lock remediation — behavioral proof.**
     * A genuinely multi-candidate, not-yet-picked row locks every field
     * row's own toggle (`toggleEnabled = !needsPick`); pre-fixup the header
     * had no matching gate and stayed live, a side door around that lock.
     * [VoxCheckbox]'s own disabled contract (this component's own KDoc,
     * mirroring [EnrichmentFieldComparisonRow]'s) does not surface as a
     * standard Compose semantics `Disabled` property on this project's
     * Checkbox wrapping (verified by direct semantics-tree inspection this
     * gate), so the behavioral contract is asserted directly instead:
     * tapping the header's master checkbox while a pick is pending must
     * reach NEITHER [DiscogsReviewViewModel.selectAll]'s nor
     * [DiscogsReviewViewModel.clearAll]'s forward.
     */
    @Test
    fun needsPickRow_tappingTheSelectAllHeaderHasNoEffect() {
        var selectAllCalled = false
        var clearAllCalled = false
        render(
            candidate = needsPickCandidate(),
            selectedCandidateRank = null,
            onSelectAll = { selectAllCalled = true },
            onClearAll = { clearAllCalled = true },
        )

        composeTestRule.onNodeWithContentDescription(DiscogsReviewCopy.SELECT_ALL_FIELDS_LABEL).performClick()

        assertFalse("a pre-pick tap must never reach onSelectAll — FC-INV-8's own lock", selectAllCalled)
        assertFalse("a pre-pick tap must never reach onClearAll — FC-INV-8's own lock", clearAllCalled)
    }

    /** Once the edition is picked, the header re-enables (same `toggleEnabled`
     *  gate the field rows themselves already flip on a pick) — the direct
     *  behavioral counterpart to [needsPickRow_tappingTheSelectAllHeaderHasNoEffect]:
     *  the SAME tap now DOES reach [DiscogsReviewViewModel.selectAll]'s forward. */
    @Test
    fun pickedRow_tappingTheSelectAllHeaderReachesOnSelectAll() {
        var selectAllCalled = false
        render(
            candidate = needsPickCandidate(),
            selectedCandidateRank = 0,
            onSelectAll = { selectAllCalled = true },
        )

        composeTestRule.onNodeWithContentDescription(DiscogsReviewCopy.SELECT_ALL_FIELDS_LABEL).performClick()

        assertTrue("a picked row's header must be interactive — the tap must reach onSelectAll", selectAllCalled)
    }

    @Test
    fun emptyActionableCandidate_suppressesTheSelectAllHeaderEntirely() {
        render(candidate = noMatchCandidate())

        composeTestRule.onNodeWithContentDescription(DiscogsReviewCopy.SELECT_ALL_FIELDS_LABEL).assertDoesNotExist()
    }
}
