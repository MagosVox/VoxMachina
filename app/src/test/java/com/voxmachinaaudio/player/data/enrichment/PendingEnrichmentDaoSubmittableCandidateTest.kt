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

package com.voxmachinaaudio.player.data.enrichment

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity
import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [PendingEnrichmentDao.submittableFingerprintCandidates] — Rite of the
 * Offered Signature, Gate 1 ("Submission plumbing, ships DORMANT").
 * `memory/proposed/campaign_rite_of_the_offered_signature.md` §3, §6 G1, §7
 * OS-INV-5/OS-INV-6.
 *
 * Room-instrumented (real in-memory database) — mirrors
 * [FingerprintCandidateDaoTest]'s own idiom, including its Elected-Ground
 * exclusion coverage (same `excluded_fingerprint_folders` fixture shape).
 * Proves the three independent axes the query composes:
 * 1. **Cohort gate** — `stage = FAILED` ∧ `failureReason =
 *    acoustid_no_match` ∧ `fingerprint IS NOT NULL`, no more and no less.
 * 2. **No identity floor (OS-INV-5)** — a candidate with blank/generic
 *    title-artist-album is STILL returned; nothing here filters on metadata.
 * 3. **Elected-Ground exclusion (OS-INV-6)** — a song under an excluded
 *    folder is never submittable, even once it has a genuinely no-match
 *    `pending_enrichment` row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PendingEnrichmentDaoSubmittableCandidateTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun song(
        id: Long,
        title: String = "Title $id",
        artist: String = "Artist $id",
        album: String = "Album $id",
        durationMs: Long = 200_000L,
        canonicalLocation: String = "/storage/x/$id",
        albumArtUri: String? = null,
    ): SongEntity = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = 0L,
        durationMs = durationMs,
        uri = "content://stub/$id",
        albumArtUri = albumArtUri,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
        compressionType = null,
    )

    private fun row(
        songId: Long,
        stage: EnrichmentStage = EnrichmentStage.FAILED,
        failureReason: String? = EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH,
        fingerprint: String? = "fp-$songId",
    ) = PendingEnrichmentEntity(
        songId = songId,
        stage = stage,
        fingerprint = fingerprint,
        failureReason = failureReason,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    @Test
    fun `a fully fingerprinted, queried, no-match row is submittable`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(row(1L))

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertEquals(listOf(1L), candidates.map { it.songId })
    }

    @Test
    fun `the submitted projection carries the portable fingerprint-duration pair and recording metadata`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, title = "T", artist = "A", album = "Al", durationMs = 245_000L)))
        db.pendingEnrichmentDao().upsert(row(1L, fingerprint = "AQADtEmy"))

        val candidate = db.pendingEnrichmentDao().submittableFingerprintCandidates().single()

        assertEquals("AQADtEmy", candidate.fingerprint)
        assertEquals(245, candidate.durationSeconds)
        assertEquals("T", candidate.title)
        assertEquals("A", candidate.artist)
        assertEquals("Al", candidate.album)
    }

    @Test
    fun `the submittable projection carries the song's non-null album-art uri through both queries`() = runBlocking {
        // Rite of the Retired Offering, Gate 2 (candidate-row parity) — asserts a
        // NON-null albumArtUri actually round-trips the `songs.albumArtUri AS
        // albumArtUri` projection into SubmittableFingerprintCandidate.albumArtUri.
        // A typo'd alias would pass every other test (all fixtures were null); this
        // one catches it, for BOTH the one-shot and the reactive query.
        db.songDao().upsert(listOf(song(1L, albumArtUri = "content://media/audio/albumart/42")))
        db.pendingEnrichmentDao().upsert(row(1L))

        val oneShot = db.pendingEnrichmentDao().submittableFingerprintCandidates().single()
        assertEquals("content://media/audio/albumart/42", oneShot.albumArtUri)

        val reactive = db.pendingEnrichmentDao().observeUnsubmittedCandidates().first().single()
        assertEquals("content://media/audio/albumart/42", reactive.albumArtUri)
    }

    @Test
    fun `a row still at FINGERPRINT (not yet queried) is excluded`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(row(1L, stage = EnrichmentStage.FINGERPRINT, failureReason = null, fingerprint = null))

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertTrue(candidates.isEmpty())
    }

    @Test
    fun `a row still mid-pipeline (MBID, RELEASE, ART) is excluded`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        db.pendingEnrichmentDao().upsert(row(1L, stage = EnrichmentStage.MBID, failureReason = null))
        db.pendingEnrichmentDao().upsert(row(2L, stage = EnrichmentStage.RELEASE, failureReason = null))
        db.pendingEnrichmentDao().upsert(row(3L, stage = EnrichmentStage.ART, failureReason = null))

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertTrue(candidates.isEmpty())
    }

    @Test
    fun `a DONE row (matched, not no-match) is excluded`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(row(1L, stage = EnrichmentStage.DONE, failureReason = null))

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertTrue(candidates.isEmpty())
    }

    @Test
    fun `a FAILED row with a DIFFERENT failure reason such as orphaned-song is excluded`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(
            row(1L, stage = EnrichmentStage.FAILED, failureReason = EnrichmentFetchPass.FAILURE_REASON_ORPHANED_SONG),
        )

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertTrue(
            "an orphaned-song FAILED row never reached a stable no-match verdict — must not be submittable",
            candidates.isEmpty(),
        )
    }

    @Test
    fun `a FAILED no-match row with a null fingerprint is excluded — nothing to submit`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(row(1L, fingerprint = null))

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertTrue(candidates.isEmpty())
    }

    @Test
    fun `no identity floor — blank-metadata (generic filename-derived) rows are still submittable — OS-INV-5`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, title = "", artist = "", album = "")))
        db.pendingEnrichmentDao().upsert(row(1L))

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertEquals(
            "a bare fingerprint+duration with blank metadata is legitimate raw material — " +
                "the user warrants their own contribution, this query vets nothing",
            listOf(1L),
            candidates.map { it.songId },
        )
    }

    @Test
    fun `an orphaned row whose song no longer exists is silently excluded, not an error`() = runBlocking {
        // No songDao().upsert() call — pending_enrichment row exists with no
        // matching songs row (INNER JOIN semantics).
        db.pendingEnrichmentDao().upsert(row(99L))

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertTrue(candidates.isEmpty())
    }

    // ---- Elected-Ground exclusion (OS-INV-6) ----

    @Test
    fun `a no-match song under an excluded folder is never submittable`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, canonicalLocation = "/storage/emulated/0/Music/Podcasts/ep1"),
                song(2L, canonicalLocation = "/storage/emulated/0/Music/Albums/x"),
            ),
        )
        db.pendingEnrichmentDao().upsert(row(1L))
        db.pendingEnrichmentDao().upsert(row(2L))
        db.excludedFingerprintFolderDao().exclude(
            ExcludedFingerprintFolderEntity(folderPath = "/storage/emulated/0/Music/Podcasts"),
        )

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertEquals(listOf(2L), candidates.map { it.songId })
    }

    @Test
    fun `excluding a folder excludes its whole subtree, matching FingerprintCandidateDao's own EG-INV-3 semantics`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, canonicalLocation = "/storage/x/Downloads"),
                song(2L, canonicalLocation = "/storage/x/Downloads/sub/deep"),
                song(3L, canonicalLocation = "/storage/x/DownloadsArchive"),
            ),
        )
        listOf(1L, 2L, 3L).forEach { db.pendingEnrichmentDao().upsert(row(it)) }
        db.excludedFingerprintFolderDao().exclude(
            ExcludedFingerprintFolderEntity(folderPath = "/storage/x/Downloads"),
        )

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertEquals(
            "only the sibling folder whose name merely shares a string prefix survives",
            listOf(3L),
            candidates.map { it.songId },
        )
    }

    @Test
    fun `the read cap is dissolved — every eligible row is returned, past the retired 500 ceiling scale`() = runBlocking {
        // Rite of the Retired Offering, Gate 1 — campaign §4.2 "Read cap
        // removed; the 500 ceiling is dissolved". A modest count here (not
        // literally 501) proves the SAME thing at test scale: no `LIMIT`
        // clause truncates the result regardless of how many rows exist.
        db.songDao().upsert((1L..25L).map { song(it) })
        (1L..25L).forEach { db.pendingEnrichmentDao().upsert(row(it)) }

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertEquals(25, candidates.size)
    }

    @Test
    fun `an empty queue returns an empty list, never throws`() = runBlocking {
        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()
        assertTrue(candidates.isEmpty())
    }

    // ---- RO-INV-2 — the drain half of "Unsubmitted" ----

    @Test
    fun `a row already submitted (submittedAtMs set) never reappears — the pool honestly drains`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(row(1L))
        db.pendingEnrichmentDao().upsert(row(2L))
        db.pendingEnrichmentDao().recordSubmissionAck(
            songId = 1L,
            submissionId = "sub-1",
            submissionStatus = "pending",
            submittedAtMs = 1_000L,
        )

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertEquals(
            "known-issues/project_offered_signature_incomplete_no_drain.md — the literal fix",
            listOf(2L),
            candidates.map { it.songId },
        )
    }

    @Test
    fun `a just-attested row (attestedAtMs set, submittedAtMs still null) is absent from the Unsubmitted query — Ergonomicus P1 gate-close fixup`() = runBlocking {
        // Rite of the Retired Offering, Gate 1 — RO-INV-2 restated: a row
        // leaves the Unsubmitted pool at ATTESTATION, not at send. Without
        // this the list kept showing a row the "Queued" toast had already
        // told the listener was handled, inviting a redundant re-tap.
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(row(1L))
        db.pendingEnrichmentDao().upsert(row(2L))
        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = 100L)
        // song 2 stays never-attested — the control.

        val candidates = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertEquals(
            "the just-attested row (1) is gone from Unsubmitted even though submittedAtMs is still null",
            listOf(2L),
            candidates.map { it.songId },
        )
    }

    @Test
    fun `observeUnsubmittedCandidates mirrors the suspend query's own predicate`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(row(1L))

        val flowResult = db.pendingEnrichmentDao().observeUnsubmittedCandidates()
        val suspendResult = db.pendingEnrichmentDao().submittableFingerprintCandidates()

        assertEquals(suspendResult.map { it.songId }, flowResult.first().map { it.songId })
    }
}
