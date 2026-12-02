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
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdict
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldComparison
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose test for [EnrichmentVerdictDetailScreen] — the ONE novel surface of
 * Gate 7, and (until this file) the only Gate 7 screen with no rendered-output
 * coverage (Logis/Scrutator P0 UI-boundary gap, closed here alongside the
 * consistent match-outcome tier rename, Regent directive 2026-08-03).
 *
 * Verifies the header renders the tier label ([EnrichmentReviewCopy.tierCopy]),
 * the meaning-cue, and — INV-15 — the raw AcoustID confidence line surfaced
 * SEPARATELY and uniformly for every non-silent tier, present iff there is a
 * score to show.
 */
@RunWith(AndroidJUnit4::class)
class EnrichmentVerdictDetailScreenComposeTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun candidate(
        tier: EnrichmentVerdictTier,
        matchScore: Double?,
    ) = EnrichmentCandidate(
        songId = 1L,
        title = "A Song",
        artist = "An Artist",
        verdict = EnrichmentVerdict(tier = tier, fills = emptyList(), conflicts = emptyList()),
        comparisons = listOf(
            FieldComparison(EnrichmentField.TITLE, existingFileValue = "A Song", fetchedValue = "A Song"),
        ),
        artLocator = null,
        matchScore = matchScore,
    )

    private fun render(candidate: EnrichmentCandidate, showBack: Boolean = true) {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                EnrichmentVerdictDetailScreen(
                    candidate = candidate,
                    fieldAcceptState = emptyMap(),
                    writeState = WriteVisibleState.Idle,
                    onToggleField = {},
                    onAcceptToggled = {},
                    onKeepAsIs = {},
                    onRetry = {},
                    onBack = {},
                    showBack = showBack,
                )
            }
        }
    }

    @Test
    fun attestedCandidate_rendersStrongMatchLabelCueAndConfidenceLine() {
        render(candidate(EnrichmentVerdictTier.ATTESTED, matchScore = 0.92))

        composeTestRule.onNodeWithText("Strong match").assertIsDisplayed()
        composeTestRule.onNodeWithText("Firm and complete").assertIsDisplayed()
        // INV-15 — the raw confidence percentage is its OWN line, not folded
        // into the cue.
        composeTestRule.onNodeWithText("AcoustID match: 92%").assertIsDisplayed()
    }

    @Test
    fun contestedCandidate_rendersConfidenceLineUniformly_notFoldedIntoCue() {
        // The prior pass appended the confidence qualifier inline for CONTESTED
        // only; INV-15 requires it surfaced the SAME way as every other tier —
        // a separate line, with the cue left clean.
        render(candidate(EnrichmentVerdictTier.CONTESTED, matchScore = 0.5))

        composeTestRule.onNodeWithText("Conflicting match").assertIsDisplayed()
        composeTestRule.onNodeWithText("Yours to resolve").assertIsDisplayed()
        composeTestRule.onNodeWithText("AcoustID match: 50%").assertIsDisplayed()
    }

    @Test
    fun silentCandidate_rendersNoMatch_andNoConfidenceLine() {
        render(candidate(EnrichmentVerdictTier.SILENT, matchScore = null))

        composeTestRule.onNodeWithText("No match").assertIsDisplayed()
        composeTestRule.onNodeWithText("No record found").assertIsDisplayed()
        // No score → no AcoustID line at all.
        composeTestRule.onNodeWithText("AcoustID match: ", substring = true).assertDoesNotExist()
    }

    // Rite of the Paired Nave — the two-pane right pane passes showBack=false
    // (the queue list is adjacent, so the header back glyph is redundant).

    @Test
    fun showBackTrue_rendersHeaderBackGlyph() {
        render(candidate(EnrichmentVerdictTier.ATTESTED, matchScore = 0.92), showBack = true)
        composeTestRule.onNodeWithContentDescription("Back").assertIsDisplayed()
    }

    @Test
    fun showBackFalse_suppressesHeaderBackGlyph() {
        render(candidate(EnrichmentVerdictTier.ATTESTED, matchScore = 0.92), showBack = false)
        composeTestRule.onNodeWithContentDescription("Back").assertDoesNotExist()
        // The song title header still renders — only the back affordance is gone.
        composeTestRule.onNodeWithText("Strong match").assertIsDisplayed()
    }

    // Rite of the Fuller Witness, Gate 4 — GENRE/ISRC/COMPOSER comparison
    // rows render through the SAME generic FieldRow/EnrichmentFieldComparisonRow
    // machinery every other field already uses (no new render branch — G3's
    // `buildFieldComparisons`/`fieldLabel` wiring is the whole mechanism);
    // this asserts that render, not a new code path.
    private fun fullerWitnessCandidate() = EnrichmentCandidate(
        songId = 6L,
        title = "A Song",
        artist = "An Artist",
        verdict = EnrichmentVerdict(
            tier = EnrichmentVerdictTier.ATTESTED,
            fills = listOf(EnrichmentField.GENRE, EnrichmentField.ISRC),
            conflicts = emptyList(),
            // TITLE renders as an explicit MATCH (see the fixture below —
            // existing == fetched) rather than falling through to the same
            // "Not checked yet" text COMPOSER's honest-absence assertion
            // targets below — kept unambiguous per-node.
            matches = listOf(EnrichmentField.TITLE),
        ),
        comparisons = listOf(
            FieldComparison(EnrichmentField.TITLE, existingFileValue = "A Song", fetchedValue = "A Song"),
            // GENRE/ISRC — file blank, MB harvested a value: FILL, actionable.
            FieldComparison(EnrichmentField.GENRE, existingFileValue = null, fetchedValue = "Ambient"),
            FieldComparison(EnrichmentField.ISRC, existingFileValue = null, fetchedValue = "USRC17607839"),
            // COMPOSER — nothing harvested (sparse MB coverage, FW-INV-1):
            // honest absence, never a fabricated blank row.
            FieldComparison(EnrichmentField.COMPOSER, existingFileValue = null, fetchedValue = null),
        ),
        artLocator = null,
        matchScore = 0.94,
    )

    @Test
    fun fullerWitnessFields_genreAndIsrc_renderLabelsAndFetchedValues() {
        render(fullerWitnessCandidate())

        composeTestRule.onNodeWithText("Genre").assertIsDisplayed()
        composeTestRule.onNodeWithText("→ Ambient").assertIsDisplayed()
        composeTestRule.onNodeWithText("ISRC").assertIsDisplayed()
        composeTestRule.onNodeWithText("→ USRC17607839").assertIsDisplayed()
    }

    /**
     * **Veritas re-audit, E-G2 (Regent-ruled SPLIT), Juris P0 fixup.** This
     * assertion targeted the PRE-re-audit semantics — a NO_DATA field on a
     * non-SILENT (ATTESTED) song fell to [EnrichmentReviewCopy.NOT_CHECKED]
     * under the original song-tier-gated `noMatchFound` derivation. The
     * re-audit corrected that derivation to a PURE per-field one
     * (`EnrichmentVerdictDetailScreen.kt`'s `FieldRow`: `noMatchFound =
     * classifyField(comparison) == FieldOutcome.NO_DATA`, no tier gate) —
     * COMPOSER's own comparison (`existingFileValue = null, fetchedValue =
     * null`) resolves NO_DATA regardless of tier, so it now honestly renders
     * [EnrichmentReviewCopy.NO_MATCH_FOUND_FIELD] ("Checked — nothing found
     * online") — it WAS checked (the RELEASE stage ran, MB coverage was
     * simply sparse, FW-INV-1), not "never checked". Still FW-INV-1's own
     * point either way: absent is never a fabricated blank row.
     */
    @Test
    fun fullerWitnessFields_composerWithNoFetchedData_rendersHonestNoMatchFound_notBlankRow() {
        render(fullerWitnessCandidate())

        composeTestRule.onNodeWithText("Composer").assertIsDisplayed()
        composeTestRule.onNodeWithText(EnrichmentReviewCopy.NO_MATCH_FOUND_FIELD).assertIsDisplayed()
    }

    /**
     * **Veritas re-audit, E-G2 (Logis P1) — text-node parity with the
     * NO_DATA fix above.** A soft field whose file value and fetched value
     * BOTH exist and DIFFER resolves
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldOutcome.KEEP_MINE]
     * — genuinely checked and compared, the file's own value silently wins
     * (INV-2), never a fabricated conflict (GENRE is soft, `isHardKey =
     * false`). Mirrors
     * `EnrichmentFullerWitnessPreviews.kt`'s own `keepMineGenreCandidate()`
     * fixture shape (previously golden-only coverage; this gives it the
     * SAME text-node rigor [fullerWitnessFields_composerWithNoFetchedData_rendersHonestNoMatchFound_notBlankRow]
     * already has for NO_DATA). Asserts the distinct
     * [EnrichmentReviewCopy.KEEP_MINE_CAPTION] renders AND that the generic
     * [EnrichmentReviewCopy.NOT_CHECKED] does NOT — KEEP_MINE must never
     * fall through to the "never checked" lie.
     */
    private fun keepMineCandidate() = EnrichmentCandidate(
        songId = 7L,
        title = "Quiet Harbor",
        artist = "Lantern & Coal",
        verdict = EnrichmentVerdict(
            tier = EnrichmentVerdictTier.ATTESTED,
            fills = emptyList(),
            conflicts = emptyList(),
        ),
        comparisons = listOf(
            FieldComparison(EnrichmentField.TITLE, existingFileValue = "Quiet Harbor", fetchedValue = "Quiet Harbor"),
            // GENRE — file AND fetched both present, DIFFERING: KEEP_MINE
            // (soft field, never escalates to CONFLICT).
            FieldComparison(EnrichmentField.GENRE, existingFileValue = "Post-Rock", fetchedValue = "Ambient"),
        ),
        artLocator = null,
        matchScore = 0.61,
    )

    @Test
    fun keepMineField_rendersDistinctCaption_neverFallsToNotChecked() {
        render(keepMineCandidate())

        composeTestRule.onNodeWithText("Genre").assertIsDisplayed()
        composeTestRule.onNodeWithText(EnrichmentReviewCopy.KEEP_MINE_CAPTION).assertIsDisplayed()
        composeTestRule.onNodeWithText(EnrichmentReviewCopy.NOT_CHECKED).assertDoesNotExist()
    }

    // =========================================================================
    // Rite of the Ready Hand, Gate 1 [P0, Logis/Scrutator] Veritas remediation
    // — the header interaction was previously VM-only tested (bypassing the
    // composable entirely). These drive the real [SelectAllClearAllHeaderRow]
    // through [EnrichmentVerdictDetailScreen] with a locally-simulated
    // fieldAcceptState map (mirrors the real MainActivity Route's own
    // vm.fieldAcceptState `by collectAsStateWithLifecycle()` plumbing at
    // composable granularity, without standing up a full ViewModel/Room
    // harness in an instrumented test).
    // =========================================================================

    @Test
    fun selectAllHeader_checksEveryActionableField_clearAllUnchecksThem_withoutCallingOnKeepAsIs() {
        var fieldAcceptState by mutableStateOf(emptyMap<EnrichmentField, Boolean>())
        var keepAsIsCalled = false
        val c = fullerWitnessCandidate()

        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                EnrichmentVerdictDetailScreen(
                    candidate = c,
                    fieldAcceptState = fieldAcceptState,
                    writeState = WriteVisibleState.Idle,
                    onToggleField = { field ->
                        fieldAcceptState = fieldAcceptState + (field to !(fieldAcceptState[field] ?: false))
                    },
                    onAcceptToggled = {},
                    // "Retain Current" (bottom footer) — deliberately UNCHANGED,
                    // stays wired to keepAsIs. This test asserts the HEADER's
                    // "Clear all" never reaches this callback.
                    onKeepAsIs = { keepAsIsCalled = true },
                    onSelectAll = { fieldAcceptState = mapOf(EnrichmentField.GENRE to true, EnrichmentField.ISRC to true) },
                    onClearAll = { fieldAcceptState = mapOf(EnrichmentField.GENRE to false, EnrichmentField.ISRC to false) },
                    onRetry = {},
                    onBack = {},
                )
            }
        }

        // GENRE/ISRC (the two actionable fields on this fixture) start
        // unchecked.
        composeTestRule.onNodeWithContentDescription("Keep your current Genre value").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Keep your current ISRC value").assertIsDisplayed()

        composeTestRule.onNodeWithContentDescription(EnrichmentReviewCopy.SELECT_ALL_FIELDS_LABEL).performClick()

        composeTestRule.onNodeWithContentDescription("Use the new Genre value").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Use the new ISRC value").assertIsDisplayed()

        composeTestRule.onNodeWithText(EnrichmentReviewCopy.CLEAR_ALL_FIELDS_LABEL).performClick()

        composeTestRule.onNodeWithContentDescription("Keep your current Genre value").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Keep your current ISRC value").assertIsDisplayed()
        assertFalse(
            "the header's 'Clear all' must NEVER call onKeepAsIs (the pre-fixup wiring that " +
                "silently stamped reviewedAtMs/dropped the row from the queue) — it must resolve " +
                "through onClearAll only",
            keepAsIsCalled,
        )
    }

    @Test
    fun emptyActionableCandidate_suppressesTheSelectAllHeaderEntirely() {
        // The base fixture (fills/conflicts both empty) has nothing to
        // select — SelectAllClearAllHeaderRow's own KDoc contract.
        render(candidate(EnrichmentVerdictTier.ATTESTED, matchScore = 0.92))

        composeTestRule.onNodeWithContentDescription(EnrichmentReviewCopy.SELECT_ALL_FIELDS_LABEL).assertDoesNotExist()
    }
}
