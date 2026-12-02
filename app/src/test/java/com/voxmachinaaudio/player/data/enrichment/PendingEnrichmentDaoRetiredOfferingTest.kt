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
import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [PendingEnrichmentDao]'s Rite of the Retired Offering, Gate 1 writes and
 * queries — `memory/proposed/campaign_rite_of_the_retired_offering.md` §2
 * G1, §3 RO-INV-1/2/8/9/10.
 *
 * Real in-memory Room (mirrors [PendingEnrichmentDaoSubmittableCandidateTest]'s
 * own idiom). Covers: the migration adds the four columns (readable as
 * `null` on a fresh row — the entity/DAO-layer half of
 * [com.voxmachinaaudio.player.data.db.Migration33_34RetiredOfferingColumnsSourceTest]'s
 * own source-structural half); [PendingEnrichmentDao.recordAttested]'s
 * set-based guard; the worker drain query's ordering and its
 * `attestedAtMs IS NOT NULL AND submittedAtMs IS NULL` firewall; the poll
 * query's `pending`-only filter; and the Submitted ledger's
 * folder-exclusion-free read (campaign §4.1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PendingEnrichmentDaoRetiredOfferingTest {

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

    private fun song(id: Long, canonicalLocation: String = "/storage/x/$id") = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist $id",
        album = "Album $id",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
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

    private fun submittableRow(songId: Long, createdAtMs: Long = 0L) = PendingEnrichmentEntity(
        songId = songId,
        stage = EnrichmentStage.FAILED,
        fingerprint = "fp-$songId",
        failureReason = EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH,
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

    @Test
    fun `a fresh submittable row reads null for all four Retired Offering columns`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))

        val row = db.pendingEnrichmentDao().findBySongId(1L)!!

        assertNull(row.attestedAtMs)
        assertNull(row.submittedAtMs)
        assertNull(row.submissionId)
        assertNull(row.submissionStatus)
    }

    // ---- recordAttested guard ----

    @Test
    fun `recordAttested stamps every songId in the set that is currently submittable`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().upsert(submittableRow(2L))

        db.pendingEnrichmentDao().recordAttested(listOf(1L, 2L), attestedAtMs = 500L)

        assertEquals(500L, db.pendingEnrichmentDao().findBySongId(1L)!!.attestedAtMs)
        assertEquals(500L, db.pendingEnrichmentDao().findBySongId(2L)!!.attestedAtMs)
    }

    @Test
    fun `recordAttested never re-stamps a row already submitted`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = 100L)
        db.pendingEnrichmentDao().recordSubmissionAck(1L, "sub-1", "pending", submittedAtMs = 200L)

        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = 999L)

        assertEquals(
            "write-once — a submitted row's attestedAtMs never changes",
            100L,
            db.pendingEnrichmentDao().findBySongId(1L)!!.attestedAtMs,
        )
    }

    @Test
    fun `recordAttested silently no-ops a songId that is not currently submittable`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.MBID, createdAtMs = 0L, updatedAtMs = 0L),
        )

        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = 500L)

        assertNull(db.pendingEnrichmentDao().findBySongId(1L)!!.attestedAtMs)
    }

    // ---- worker drain query — RO-INV-1 firewall ----

    @Test
    fun `attestedUnsentCandidates returns ONLY rows with attestedAtMs set and submittedAtMs null, ORDER BY songId`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        db.pendingEnrichmentDao().upsert(submittableRow(3L))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().upsert(submittableRow(2L))
        // 1: never attested. 2: attested, unsent (eligible). 3: attested AND
        // already submitted (must NOT reappear).
        db.pendingEnrichmentDao().recordAttested(listOf(2L, 3L), attestedAtMs = 100L)
        db.pendingEnrichmentDao().recordSubmissionAck(3L, "sub-3", "pending", submittedAtMs = 200L)

        val drain = db.pendingEnrichmentDao().attestedUnsentCandidates()

        assertEquals(
            "the OS-INV-4/RO-INV-1 firewall — a never-attested row is never sent",
            listOf(2L),
            drain.map { it.songId },
        )
    }

    @Test
    fun `attestedUnsentCandidates orders deterministically by songId`() = runBlocking {
        db.songDao().upsert(listOf(song(5L), song(1L), song(3L)))
        listOf(5L, 1L, 3L).forEach { db.pendingEnrichmentDao().upsert(submittableRow(it)) }
        db.pendingEnrichmentDao().recordAttested(listOf(5L, 1L, 3L), attestedAtMs = 100L)

        val drain = db.pendingEnrichmentDao().attestedUnsentCandidates()

        assertEquals(listOf(1L, 3L, 5L), drain.map { it.songId })
    }

    @Test
    fun `attestedUnsentCandidates carries the bound-check fields alongside the submission payload`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L, createdAtMs = 42L))
        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = 100L)
        db.pendingEnrichmentDao().recordPollAttempt(1L, atMs = 55L)

        val candidate = db.pendingEnrichmentDao().attestedUnsentCandidates().single()

        assertEquals(1, candidate.attemptCount)
        assertEquals(55L, candidate.lastAttemptAtMs)
        assertEquals(42L, candidate.createdAtMs)
        assertEquals("fp-1", candidate.fingerprint)
    }

    // ---- recordSubmissionAck / recordSubmissionStatus ----

    @Test
    fun `recordSubmissionAck writes submissionId, submissionStatus, and submittedAtMs together`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))

        db.pendingEnrichmentDao().recordSubmissionAck(1L, submissionId = "sub-1", submissionStatus = "pending", submittedAtMs = 777L)

        val row = db.pendingEnrichmentDao().findBySongId(1L)!!
        assertEquals("sub-1", row.submissionId)
        assertEquals("pending", row.submissionStatus)
        assertEquals(777L, row.submittedAtMs)
    }

    @Test
    fun `recordSubmissionAck accepts a null submissionId — the terminal null-id ack shape`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))

        db.pendingEnrichmentDao().recordSubmissionAck(1L, submissionId = null, submissionStatus = "sent", submittedAtMs = 777L)

        val row = db.pendingEnrichmentDao().findBySongId(1L)!!
        assertNull(row.submissionId)
        assertEquals("sent", row.submissionStatus)
    }

    @Test
    fun `recordSubmissionStatus advances the status without touching submissionId or submittedAtMs`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().recordSubmissionAck(1L, "sub-1", "pending", submittedAtMs = 777L)

        db.pendingEnrichmentDao().recordSubmissionStatus(1L, "imported")

        val row = db.pendingEnrichmentDao().findBySongId(1L)!!
        assertEquals("imported", row.submissionStatus)
        assertEquals("sub-1", row.submissionId)
        assertEquals(777L, row.submittedAtMs)
    }

    // ---- poll query ----

    @Test
    fun `pollableSubmissions returns only submissionId-present, status=pending rows`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        listOf(1L, 2L, 3L).forEach { db.pendingEnrichmentDao().upsert(submittableRow(it)) }
        db.pendingEnrichmentDao().recordSubmissionAck(1L, "sub-1", "pending", submittedAtMs = 1L)
        db.pendingEnrichmentDao().recordSubmissionAck(2L, "sub-2", "imported", submittedAtMs = 1L)
        db.pendingEnrichmentDao().recordSubmissionAck(3L, null, "sent", submittedAtMs = 1L)

        val pollable = db.pendingEnrichmentDao().pollableSubmissions()

        assertEquals(listOf(1L), pollable.map { it.songId })
        assertEquals("sub-1", pollable.single().submissionId)
    }

    @Test
    fun `recordPollAttempt bumps attemptCount and lastAttemptAtMs`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().recordSubmissionAck(1L, "sub-1", "pending", submittedAtMs = 1L)

        db.pendingEnrichmentDao().recordPollAttempt(1L, atMs = 10L)
        db.pendingEnrichmentDao().recordPollAttempt(1L, atMs = 20L)

        val pollable = db.pendingEnrichmentDao().pollableSubmissions().single()
        assertEquals(2, pollable.attemptCount)
        assertEquals(20L, pollable.lastAttemptAtMs)
    }

    // ---- Submitted ledger — RO-INV-2, campaign §4.1 ----

    @Test
    fun `observeSubmittedRows returns a submitted row even under an excluded folder — history ignores folder exclusion`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, canonicalLocation = "/storage/emulated/0/Music/Podcasts/ep1")))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.excludedFingerprintFolderDao().exclude(
            com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity(folderPath = "/storage/emulated/0/Music/Podcasts"),
        )
        // RO-INV-2 AMENDED — a row must be ATTESTED (not merely acked) to
        // satisfy the widened `attestedAtMs IS NOT NULL` predicate; attest
        // before ack, mirroring the real write order (Contribute-confirm
        // stamps attestedAtMs first, the worker's ack follows later).
        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = 400L)
        db.pendingEnrichmentDao().recordSubmissionAck(1L, "sub-1", "pending", submittedAtMs = 500L)

        val submitted = db.pendingEnrichmentDao().observeSubmittedRows().first()

        assertEquals(
            "campaign §4.1 — a sent contribution is history, not folder-scope-gated",
            listOf(1L),
            submitted.map { it.songId },
        )
    }

    // ---- readmitFailedRow (+ its atomic attestedAtMs guard) — RETIRED,
    // Rite of the Unwearied Witness, Gate D (2026-08-16). The method and its
    // two Room-level regression tests are deleted wholesale — no successor
    // consumes the guard the retired coverage exercised.

    @Test
    fun `observeSubmittedRows excludes a never-attested row and orders newest-first by send time`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        listOf(1L, 2L, 3L).forEach { db.pendingEnrichmentDao().upsert(submittableRow(it)) }
        db.pendingEnrichmentDao().recordAttested(listOf(1L, 2L), attestedAtMs = 50L)
        db.pendingEnrichmentDao().recordSubmissionAck(1L, "sub-1", "pending", submittedAtMs = 100L)
        db.pendingEnrichmentDao().recordSubmissionAck(2L, "sub-2", "imported", submittedAtMs = 300L)
        // songId 3 never attested, never submitted.

        val submitted = db.pendingEnrichmentDao().observeSubmittedRows().first()

        assertEquals(listOf(2L, 1L), submitted.map { it.songId })
        assertTrue(submitted.none { it.songId == 3L })
    }

    // ---- RO-INV-2 AMENDED — G2 gate-close remediation (Ergonomicus P1) ----

    @Test
    fun `observeSubmittedRows admits an attested-but-unsent row as queued, sorted by attestedAtMs fallback`() = runBlocking {
        // The finding this closes: the ORIGINAL predicate
        // (submittedAtMs IS NOT NULL) excluded an attested-but-unacked row
        // from BOTH the Unsubmitted tab (already gone — attestedAtMs set)
        // AND the Submitted tab (submittedAtMs still null) — an invisible
        // window right after Contribute. The widened `attestedAtMs IS NOT
        // NULL` predicate admits it here, with submittedAtMs/submissionStatus
        // both null (the UI layer's own queued signal) and sorted by its
        // attestedAtMs as the COALESCE fallback.
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().upsert(submittableRow(2L))
        // songId 2 attested AND acked (sent, newer send time).
        db.pendingEnrichmentDao().recordAttested(listOf(2L), attestedAtMs = 10L)
        db.pendingEnrichmentDao().recordSubmissionAck(2L, "sub-2", "pending", submittedAtMs = 500L)
        // songId 1 attested only — never acked. Newer attest time than
        // songId 2's, but has no send time to sort by, so it falls back to
        // its own attestedAtMs (600L) — still newest-first ahead of songId 2's
        // 500L send time.
        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = 600L)

        val submitted = db.pendingEnrichmentDao().observeSubmittedRows().first()

        assertEquals(
            "queued row (fallback sort key 600L) sorts ahead of the sent row (sort key 500L)",
            listOf(1L, 2L),
            submitted.map { it.songId },
        )
        val queuedRow = submitted.single { it.songId == 1L }
        assertNull("a queued row has no send time yet", queuedRow.submittedAtMs)
        assertNull("a queued row's submissionStatus stays null until the worker's own ack", queuedRow.submissionStatus)
        assertEquals(600L, queuedRow.attestedAtMs)
    }
}
