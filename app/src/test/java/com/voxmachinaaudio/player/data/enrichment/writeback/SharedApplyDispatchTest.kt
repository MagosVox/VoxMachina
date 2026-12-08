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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.net.Uri
import android.provider.DocumentsContract
import com.voxmachinaaudio.player.ui.screens.GrantedTreeStrings
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * **Shared truth-table helper — B-G2 remediation (Reductor P1).** Both arms'
 * `classifyWriteOutcome` truth-table tests
 * ([com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModelPureTest]
 * / [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModelTest])
 * fed this same 9-entry [WriteBackOutcome] → [WriteVisibleState] table with
 * every outcome hand-duplicated; now both feed THIS one table, each passing
 * its own arm's `classify` delegate + message constants — a divergence in
 * either arm's constants (or a future outcome type) fails here, in ONE
 * place, rather than in two independently-maintained copies.
 */
fun assertWriteOutcomeTruthTable(
    classify: (WriteBackOutcome) -> WriteVisibleState,
    retryMessage: String,
    noRetryMessage: String,
    changedUnverifiedMessage: String,
) {
    val staleSongId = 42L
    val orphanUri = Uri.EMPTY
    val table = mapOf<WriteBackOutcome, WriteVisibleState>(
        WriteBackOutcome.Success(1L, 1L) to WriteVisibleState.Applied,
        WriteBackOutcome.WitnessUnavailable to
            WriteVisibleState.RetryableFailure(retryMessage),
        WriteBackOutcome.AbortedWriteFailed to
            WriteVisibleState.RetryableFailure(retryMessage),
        WriteBackOutcome.AbortedNoBackup to
            WriteVisibleState.RetryableFailure(retryMessage),
        WriteBackOutcome.AbortedFieldMergeFailed to
            WriteVisibleState.RetryableFailure(retryMessage),
        WriteBackOutcome.AbortedWitnessFailed to
            WriteVisibleState.DoNotRetryFailure(noRetryMessage),
        WriteBackOutcome.AbortedFencedFormat to
            WriteVisibleState.DoNotRetryFailure(noRetryMessage),
        WriteBackOutcome.SwapOrphaned(orphanUri) to
            WriteVisibleState.DoNotRetryFailure(changedUnverifiedMessage),
        WriteBackOutcome.WriteLandedRebindIncomplete(staleSongId) to
            WriteVisibleState.DoNotRetryFailure(changedUnverifiedMessage),
    )
    for ((outcome, expected) in table) {
        assertEquals("$outcome", expected, classify(outcome))
    }
}

/**
 * Campaign B — Rite of the Common Hand, Gate 2 (AcoustID arm). `memory/
 * proposed/campaign_rite_of_the_common_hand.md` §3, §6 CH-INV-1.
 *
 * Proves [SharedApplyDispatch]'s two extracted functions ([SharedApplyDispatch.requiresPick],
 * [SharedApplyDispatch.deriveDocumentUri]) are byte-equivalent to the two
 * arms' own PRIOR per-arm copies (`EnrichmentReviewViewModel.requiresPick`/
 * `.performAccept`'s inline documentUri block, and
 * `DiscogsReviewViewModel.requiresPick`/`.performAccept`'s own copy) —
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModelPureTest]'s
 * own `requiresPick`-family tests (unchanged, still calling the companion
 * delegate) are the characterization proof that the AcoustID arm's public
 * API stayed source- AND behavior-compatible after this extraction; this
 * suite is the shared function's OWN direct coverage.
 *
 * `@RunWith(RobolectricTestRunner::class)` — [Uri.parse]/[DocumentsContract.buildDocumentUriUsingTree]
 * are unusable against the default unit-test Android stub jar, same
 * reason [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModelPureTest]
 * runs under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SharedApplyDispatchTest {

    // TA: the read-only grant line reads "Saving tags needs write access to this
    // folder." and its button reads "Allow writing"; the library-roots button
    // stays "Direct the Engine".
    @Test
    fun `read-only grant message and its button wording are pinned`() {
        assertEquals("Saving tags needs write access to this folder.", SharedApplyDispatch.READ_ONLY_GRANT_MESSAGE)
        assertEquals("Allow writing", GrantedTreeStrings.CTA_ALLOW_WRITING)
        assertEquals("Direct the Engine", GrantedTreeStrings.CTA_GRANT)
    }

    // ---- requiresPick — mirrors both arms' prior `count > 1 && selectedRank
    // == null` shape (EnrichmentReviewViewModel's own `candidateCount`,
    // DiscogsReviewViewModel's own `candidates.size`), now Int-parameterized. ----

    @Test
    fun `requiresPick is true for count greater than 1 with no selectedRank`() {
        assert(SharedApplyDispatch.requiresPick(candidateCount = 2, selectedRank = null))
    }

    @Test
    fun `requiresPick is false once a selectedRank is supplied, regardless of count`() {
        assert(!SharedApplyDispatch.requiresPick(candidateCount = 2, selectedRank = 1))
        assert(!SharedApplyDispatch.requiresPick(candidateCount = 5, selectedRank = 0))
    }

    @Test
    fun `requiresPick is false for a single-candidate or zero-candidate count regardless of selectedRank`() {
        assert(!SharedApplyDispatch.requiresPick(candidateCount = 1, selectedRank = null))
        assert(!SharedApplyDispatch.requiresPick(candidateCount = 0, selectedRank = null))
        assert(!SharedApplyDispatch.requiresPick(candidateCount = 1, selectedRank = 3))
    }

    // ---- deriveDocumentUri — Rite of the Reachable File, Gate 3's own
    // derivation, shared verbatim between both arms' performAccept. ----

    private val parentDocumentUri: Uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic")

    @Test
    fun `deriveDocumentUri returns the parsed URI as-is for a document-shaped songUri`() {
        val documentShapedUri = "content://com.android.externalstorage.documents/document/primary%3AMusic%2FTrack.flac"
        val result = SharedApplyDispatch.deriveDocumentUri(
            songUri = documentShapedUri,
            parentDocId = null,
            fileName = "Track.flac",
            parentDocumentUri = parentDocumentUri,
            songId = 1L,
            logTag = "Test",
        )
        assertEquals(Uri.parse(documentShapedUri), result)
    }

    @Test
    fun `deriveDocumentUri derives the child document URI for a non-document-shaped uri with valid coordinates`() {
        val result = SharedApplyDispatch.deriveDocumentUri(
            songUri = "content://media/external/audio/media/123",
            parentDocId = "primary:Music/Artist",
            fileName = "Track3.flac",
            parentDocumentUri = parentDocumentUri,
            songId = 3L,
            logTag = "Test",
        )
        val expected = DocumentsContract.buildDocumentUriUsingTree(parentDocumentUri, "primary:Music/Artist/Track3.flac")
        assertEquals(expected, result)
    }

    @Test
    fun `deriveDocumentUri fails closed (null) when parentDocId is missing`() {
        val result = SharedApplyDispatch.deriveDocumentUri(
            songUri = "content://media/external/audio/media/456",
            parentDocId = null,
            fileName = "Track4.flac",
            parentDocumentUri = parentDocumentUri,
            songId = 4L,
            logTag = "Test",
        )
        assertNull(result)
    }

    @Test
    fun `deriveDocumentUri fails closed (null) when parentDocId is blank`() {
        val result = SharedApplyDispatch.deriveDocumentUri(
            songUri = "content://media/external/audio/media/456",
            parentDocId = "   ",
            fileName = "Track4.flac",
            parentDocumentUri = parentDocumentUri,
            songId = 4L,
            logTag = "Test",
        )
        assertNull(result)
    }

    @Test
    fun `deriveDocumentUri fails closed (null) when fileName is blank`() {
        val result = SharedApplyDispatch.deriveDocumentUri(
            songUri = "content://media/external/audio/media/456",
            parentDocId = "primary:Music/Artist",
            fileName = "",
            parentDocumentUri = parentDocumentUri,
            songId = 4L,
            logTag = "Test",
        )
        assertNull(result)
    }

    // ---- classifyWriteOutcome — B-G2 remediation (Reductor P1). Direct
    // coverage of the extracted shared function against arbitrary message
    // constants (never a real arm's own strings, so this test can never be
    // confused with either arm's own byte-equivalence pin, which lives in
    // EnrichmentReviewViewModelPureTest / DiscogsReviewViewModelTest via
    // assertWriteOutcomeTruthTable feeding each arm's REAL constants). ----

    @Test
    fun `classifyWriteOutcome full truth-table against arbitrary message constants`() {
        assertWriteOutcomeTruthTable(
            classify = { outcome ->
                SharedApplyDispatch.classifyWriteOutcome(
                    outcome = outcome,
                    retryMessage = "arbitrary-retry",
                    noRetryMessage = "arbitrary-no-retry",
                    changedUnverifiedMessage = "arbitrary-changed-unverified",
                )
            },
            retryMessage = "arbitrary-retry",
            noRetryMessage = "arbitrary-no-retry",
            changedUnverifiedMessage = "arbitrary-changed-unverified",
        )
    }

    // ---- checkNotActivelyPlaying — Rite of the Stayed Hand, Gate 1 (v2
    // shared-extraction shape). Both arms ([EnrichmentReviewViewModel],
    // [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel])
    // call this ONE predicate at their own `performAccept`; direct coverage
    // here proves SH-INV-1 (positive match defers) and SH-INV-2 (null/no
    // match fails open) for the shared logic itself, so neither arm needs
    // to re-prove the comparison — only its own wiring. ----

    @Test
    fun `checkNotActivelyPlaying defers with RetryableFailure on a positive songId match (SH-INV-1)`() {
        val result = SharedApplyDispatch.checkNotActivelyPlaying(
            activePlaybackSongId = { 7L },
            songId = 7L,
            logTag = "Test",
        )
        assertEquals(
            WriteVisibleState.RetryableFailure(SharedApplyDispatch.DEFERRED_PLAYBACK_MESSAGE),
            result,
        )
    }

    @Test
    fun `checkNotActivelyPlaying fails open (null) when nothing is playing (SH-INV-2)`() {
        val result = SharedApplyDispatch.checkNotActivelyPlaying(
            activePlaybackSongId = { null },
            songId = 7L,
            logTag = "Test",
        )
        assertNull(result)
    }

    @Test
    fun `checkNotActivelyPlaying fails open (null) when a different song is playing`() {
        val result = SharedApplyDispatch.checkNotActivelyPlaying(
            activePlaybackSongId = { 99L },
            songId = 7L,
            logTag = "Test",
        )
        assertNull(result)
    }
}
