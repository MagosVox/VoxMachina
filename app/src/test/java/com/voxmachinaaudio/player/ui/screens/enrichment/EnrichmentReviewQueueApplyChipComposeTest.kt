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

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate
import com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow
import com.voxmachinaaudio.player.data.enrichment.review.buildCandidate
import com.voxmachinaaudio.player.ui.components.ENRICHMENT_MANIFEST_DIALOG_CONTENT_TAG
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The queue's "Apply to all shown" chip is composed whenever a tier is selected and is enabled only while the
 * shown rows hold something the batch would write.
 *
 * Pins: (a) tier selected + a dispatchable row -> the chip exists, is enabled, and a click opens the manifest
 * dialog (the positive control that makes (b) meaningful); (b) tier selected + no dispatchable row -> the chip
 * exists, is not enabled, and a click opens no dialog; (c) no tier selected -> no chip.
 * NOT covered: the dimmed label colour and the vertical placement (pinned by the screenshot goldens).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EnrichmentReviewQueueApplyChipComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private fun song(id: Long, title: String) = SongEntity(
        id = id,
        title = title,
        artist = "Original Artist",
        album = "Original Album",
        albumId = 1L,
        durationMs = 180_000L,
        uri = "content://fake/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "loc/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        albumArtist = null,
        releaseYear = null,
    )

    private fun pending(id: Long, fetchedTitle: String, fetchedArtist: String?) = PendingEnrichmentEntity(
        songId = id,
        stage = EnrichmentStage.DONE,
        recordingMbid = "rec-$id",
        score = 0.9,
        fetchedTitle = fetchedTitle,
        fetchedArtist = fetchedArtist,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    private fun candidates(id: Long) = listOf(
        EnrichmentCandidateEntity(
            songId = id,
            releaseMbid = "rel-$id",
            fetchedAlbum = null,
            fetchedAlbumArtist = "New Album Artist",
            fetchedYear = "1999",
            artLocator = null,
            rank = 0,
        ),
    )

    // A clean FILL row: its default toggles are on, so the batch would write it.
    private fun dispatchableCandidate() = buildCandidate(
        pending(1L, "Original Title", "Original Artist"),
        song(1L, "Original Title"),
        candidates(1L),
    )

    // A title conflict on an identity-suspect row: every field defaults off, so the batch would write nothing.
    private fun nonDispatchableCandidate() = buildCandidate(
        pending(2L, "Different Title", null),
        song(2L, "My Title"),
        candidates(2L),
    )

    private fun show(candidate: EnrichmentCandidate) {
        rule.setContent {
            VoxMachinaSecundusTheme {
                EnrichmentReviewQueueScreen(
                    rows = listOf<ReviewQueueRow>(ReviewQueueRow.Ready(candidate)),
                    rowStates = emptyMap(),
                    onOpenDetail = {},
                    onSingleVerdictAccept = {},
                    onAcceptTier = {},
                    onBack = {},
                )
            }
        }
    }

    private fun selectTierOf(candidate: EnrichmentCandidate) {
        val label = EnrichmentReviewCopy.tierCopy(candidate.verdict.tier).label
        rule.onNodeWithText("$label · 1").performClick()
        rule.waitForIdle()
    }

    @Test
    fun `tier selected with a dispatchable row - apply chip exists, is enabled and opens the manifest`() {
        val candidate = dispatchableCandidate()
        show(candidate)
        selectTierOf(candidate)

        val apply = rule.onNodeWithText(EnrichmentReviewCopy.ACCEPT_TIER_LABEL)
        apply.assertExists()
        apply.assertIsEnabled()
        apply.performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ENRICHMENT_MANIFEST_DIALOG_CONTENT_TAG).assertExists()
    }

    @Test
    fun `tier selected with no dispatchable row - apply chip exists, is disabled and a click opens nothing`() {
        val candidate = nonDispatchableCandidate()
        show(candidate)
        selectTierOf(candidate)

        val apply = rule.onNodeWithText(EnrichmentReviewCopy.ACCEPT_TIER_LABEL)
        apply.assertExists()
        apply.assertIsNotEnabled()
        apply.performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ENRICHMENT_MANIFEST_DIALOG_CONTENT_TAG).assertDoesNotExist()
    }

    @Test
    fun `no tier selected - apply chip is absent`() {
        show(dispatchableCandidate())
        rule.waitForIdle()

        rule.onNodeWithText(EnrichmentReviewCopy.ACCEPT_TIER_LABEL).assertDoesNotExist()
    }
}
