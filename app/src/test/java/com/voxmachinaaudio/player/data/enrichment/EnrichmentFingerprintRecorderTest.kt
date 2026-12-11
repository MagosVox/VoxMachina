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

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [EnrichmentFingerprintRecorder] — Rite of the Attested Identity, Gate 2
 * ("Fingerprint tap, native"). `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G2, §7 INV-8.
 *
 * Exercises the class against a [FakePendingEnrichmentDao] — no Room, no
 * Robolectric, mirrors the codebase's existing fake-DAO idiom (e.g.
 * [com.voxmachinaaudio.player.data.sanctum.SanctumReconcilerTest]'s
 * `FakeMemoDao`/`FakeLogicalSongDao`).
 */
class EnrichmentFingerprintRecorderTest {

    private class FakePendingEnrichmentDao : PendingEnrichmentDao {
        val rows: MutableMap<Long, PendingEnrichmentEntity> = mutableMapOf()

        override suspend fun findBySongId(songId: Long): PendingEnrichmentEntity? = rows[songId]

        override suspend fun upsert(row: PendingEnrichmentEntity) {
            rows[row.songId] = row
        }

        override suspend fun findByStagePage(stage: EnrichmentStage, afterId: Long, limit: Int): List<PendingEnrichmentEntity> = emptyList()
        override suspend fun pendingPage(afterId: Long, limit: Int): List<PendingEnrichmentEntity> = emptyList()
        override suspend fun submittableFingerprintCandidatesPage(afterId: Long, limit: Int): List<SubmittableFingerprintCandidate> = emptyList()
        override fun unsubmittedCandidatesTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override suspend fun attestedUnsentCandidatesPage(afterId: Long, limit: Int): List<AttestedContributionCandidate> = emptyList()
        override suspend fun pollableSubmissionsPage(afterId: Long, limit: Int): List<PollableSubmission> = emptyList()
        override suspend fun submittedRowsPage(afterId: Long, limit: Int): List<SubmittedContributionRow> = emptyList()
        override fun submittedRowsTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override fun pendingChangeTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override suspend fun findByStage(stage: EnrichmentStage): List<PendingEnrichmentEntity> =
            rows.values.filter { it.stage == stage }

        override suspend fun countByStage(stage: EnrichmentStage): Int =
            rows.values.count { it.stage == stage }

        override suspend fun advanceStage(songId: Long, newStage: EnrichmentStage, updatedAtMs: Long) {
            val existing = rows[songId] ?: return
            rows[songId] = existing.copy(stage = newStage, attemptCount = 0, updatedAtMs = updatedAtMs)
        }

        override suspend fun recordFingerprintAndAdvance(
            songId: Long,
            fingerprint: String,
            newStage: EnrichmentStage,
            updatedAtMs: Long,
        ) {
            // Rite of the Unstranded Witness, Gate 1 (G1-3) — INSERT-OR-UPDATE,
            // never a blind no-op-if-absent UPDATE. Mirrors the real DAO's
            // `INSERT ... ON CONFLICT(songId) DO UPDATE SET` shape: an absent
            // row is BORN here (at the outcome), an existing row's sibling
            // columns (readmitCount, reviewedAtMs, attestedAtMs, ...) survive
            // untouched.
            val existing = rows[songId]
            rows[songId] = if (existing != null) {
                existing.copy(
                    fingerprint = fingerprint,
                    stage = newStage,
                    attemptCount = 0,
                    failureReason = null,
                    updatedAtMs = updatedAtMs,
                )
            } else {
                PendingEnrichmentEntity(
                    songId = songId,
                    stage = newStage,
                    fingerprint = fingerprint,
                    attemptCount = 0,
                    failureReason = null,
                    createdAtMs = updatedAtMs,
                    updatedAtMs = updatedAtMs,
                )
            }
        }

        override suspend fun recordAttemptFailure(songId: Long, attemptAtMs: Long, failureReason: String?) {
            val existing = rows[songId] ?: return
            rows[songId] = existing.copy(
                attemptCount = existing.attemptCount + 1,
                lastAttemptAtMs = attemptAtMs,
                failureReason = failureReason,
            )
        }

        override suspend fun recordFingerprintFailureAndAdvance(
            songId: Long,
            attemptAtMs: Long,
            failureReason: String?,
            newStage: EnrichmentStage,
            updatedAtMs: Long,
        ) {
            // Rite of the Unstranded Witness, Gate 1 (G1-3) — INSERT-OR-UPDATE,
            // the load-bearing anti-livelock write: a genuine decode failure
            // against an absent row must still land a durable FAILED row.
            val existing = rows[songId]
            rows[songId] = if (existing != null) {
                existing.copy(
                    attemptCount = 0,
                    lastAttemptAtMs = attemptAtMs,
                    failureReason = failureReason,
                    stage = newStage,
                    updatedAtMs = updatedAtMs,
                )
            } else {
                PendingEnrichmentEntity(
                    songId = songId,
                    stage = newStage,
                    attemptCount = 0,
                    lastAttemptAtMs = attemptAtMs,
                    failureReason = failureReason,
                    createdAtMs = updatedAtMs,
                    updatedAtMs = updatedAtMs,
                )
            }
        }

        override suspend fun recordRecordingMbidAndAdvance(
            songId: Long,
            recordingMbid: String,
            score: Double?,
            newStage: EnrichmentStage,
            updatedAtMs: Long,
        ) {
            val existing = rows[songId] ?: return
            rows[songId] = existing.copy(
                recordingMbid = recordingMbid,
                score = score,
                stage = newStage,
                attemptCount = 0,
                updatedAtMs = updatedAtMs,
            )
        }

        override suspend fun recordReleaseMbidAndAdvance(
            songId: Long,
            fetchedTitle: String?,
            fetchedArtist: String?,
            newStage: EnrichmentStage,
            updatedAtMs: Long,
            fetchedGenre: String?,
            fetchedIsrc: String?,
            fetchedComposer: String?,
            fetchedProducer: String?,
            fetchedMixer: String?,
            fetchedEngineer: String?,
        ) {
            val existing = rows[songId] ?: return
            rows[songId] = existing.copy(
                fetchedTitle = fetchedTitle,
                fetchedArtist = fetchedArtist,
                fetchedGenre = fetchedGenre,
                fetchedIsrc = fetchedIsrc,
                fetchedComposer = fetchedComposer,
                fetchedProducer = fetchedProducer,
                fetchedMixer = fetchedMixer,
                fetchedEngineer = fetchedEngineer,
                stage = newStage,
                attemptCount = 0,
                updatedAtMs = updatedAtMs,
            )
        }

        override suspend fun recordTerminalFailureAndAdvance(
            songId: Long,
            attemptAtMs: Long,
            failureReason: String?,
            newStage: EnrichmentStage,
            updatedAtMs: Long,
        ) {
            val existing = rows[songId] ?: return
            rows[songId] = existing.copy(
                attemptCount = 0,
                lastAttemptAtMs = attemptAtMs,
                failureReason = failureReason,
                stage = newStage,
                updatedAtMs = updatedAtMs,
            )
        }

        override suspend fun deleteAllForRestart() {
            for ((songId, row) in rows.toMap()) {
                if (row.attestedAtMs != null) continue
                rows.remove(songId)
            }
        }

        override suspend fun sweepStrandedFingerprintRows() {
            for ((songId, row) in rows.toMap()) {
                if (row.stage == EnrichmentStage.FINGERPRINT && row.attestedAtMs == null) {
                    rows.remove(songId)
                }
            }
        }

        override suspend fun countEligibleForRestart(): Int = rows.values.count { it.attestedAtMs == null }

        override suspend fun markReviewed(songId: Long, reviewedAtMs: Long) {
            rows[songId]?.let { rows[songId] = it.copy(reviewedAtMs = reviewedAtMs) }
        }

        override suspend fun deleteBySongId(songId: Long) {
            rows.remove(songId)
        }

        override suspend fun count(): Int = rows.size

        override fun observeAll(): kotlinx.coroutines.flow.Flow<List<PendingEnrichmentEntity>> =
            kotlinx.coroutines.flow.flowOf(rows.values.toList())

        override suspend fun submittableFingerprintCandidates(): List<SubmittableFingerprintCandidate> = emptyList()

        override fun observeUnsubmittedCandidates(): kotlinx.coroutines.flow.Flow<List<SubmittableFingerprintCandidate>> =
            kotlinx.coroutines.flow.flowOf(emptyList())

        override suspend fun recordAttested(songIds: List<Long>, attestedAtMs: Long) {}

        override suspend fun recordSubmissionAck(songId: Long, submissionId: String?, submissionStatus: String, submittedAtMs: Long) {}

        override suspend fun recordSubmissionStatus(songId: Long, submissionStatus: String) {}

        override suspend fun recordPollAttempt(songId: Long, atMs: Long) {}

        override suspend fun attestedUnsentCandidates(): List<com.voxmachinaaudio.player.data.enrichment.AttestedContributionCandidate> = emptyList()

        override suspend fun pollableSubmissions(): List<com.voxmachinaaudio.player.data.enrichment.PollableSubmission> = emptyList()

        override fun observeSubmittedRows(): kotlinx.coroutines.flow.Flow<List<com.voxmachinaaudio.player.data.enrichment.SubmittedContributionRow>> =
            kotlinx.coroutines.flow.flowOf(emptyList())
    }

    @Test
    fun `a successful fingerprint BORN AT THE OUTCOME — no pre-existing row required (US-INV-1)`() = runTest {
        val dao = FakePendingEnrichmentDao()
        val recorder = EnrichmentFingerprintRecorder(dao)

        // No row exists for this song beforehand — Rite of the Unstranded
        // Witness, Gate 1: ensureQueued is DELETED, the row is now born only
        // at the outcome.
        recorder.recordOutcome(songId = 7L, fingerprint = "AQADtEmybUFqRfKMnnGO_" /* fake compact form */)

        val row = dao.rows[7L]
        assertNotNull("a row must be inserted, not merely updated against an absent one", row)
        assertEquals(EnrichmentStage.MBID, row!!.stage)
        assertNull(row.failureReason)
        // Coordinator fold: the fingerprint string is now durably persisted
        // (PendingEnrichmentEntity.fingerprint, MIGRATION_30_31 amended) in
        // the SAME statement as the stage advance.
        assertEquals("AQADtEmybUFqRfKMnnGO_", row.fingerprint)
    }

    @Test
    fun `a null fingerprint (compute failed) BORN AT FAILED — the anti-livelock insert (US-INV-1, campaign G1-2)`() = runTest {
        val dao = FakePendingEnrichmentDao()
        val recorder = EnrichmentFingerprintRecorder(dao)

        // No row exists beforehand — this is the load-bearing case: if the
        // failure write stayed a blind UPDATE, this would silently no-op,
        // leaving fingerprintCandidates() re-selecting the song forever.
        recorder.recordOutcome(songId = 9L, fingerprint = null)

        val row = dao.rows[9L]
        assertNotNull("a genuine decode failure must land a durable FAILED row even with no pre-existing row", row)
        assertEquals(EnrichmentStage.FAILED, row!!.stage)
        assertEquals(
            EnrichmentFingerprintRecorder.FAILURE_REASON_FINGERPRINT_COMPUTE_FAILED,
            row.failureReason,
        )
        // recordFingerprintFailureAndAdvance resets attemptCount to 0 as part
        // of its ONE atomic INSERT-OR-UPDATE (single statement, not the prior
        // two-call recordAttemptFailure-then-advanceStage shape).
        assertEquals(0, row.attemptCount)
        // A failed compute never writes a fingerprint — only
        // recordFingerprintAndAdvance touches that column, and only on the
        // success path.
        assertNull(row.fingerprint)
    }

    @Test
    fun `recordOutcome failure path is a single atomic write — no intermediate state observable`() = runTest {
        val dao = FakePendingEnrichmentDao()
        val recorder = EnrichmentFingerprintRecorder(dao)

        // P1 fold regression guard: recordOutcome(null) must route through
        // ONE combined DAO call (recordFingerprintFailureAndAdvance), never
        // the separate recordAttemptFailure + advanceStage pair — asserted
        // here by checking the terminal state lands in one shot with the
        // exact expected values, mirroring what a crash-between-two-writes
        // bug would otherwise be unable to guarantee.
        recorder.recordOutcome(songId = 11L, fingerprint = null)

        val row = dao.rows[11L]!!
        assertEquals(EnrichmentStage.FAILED, row.stage)
        assertEquals(0, row.attemptCount)
        assertEquals(
            EnrichmentFingerprintRecorder.FAILURE_REASON_FINGERPRINT_COMPUTE_FAILED,
            row.failureReason,
        )
    }

    @Test
    fun `insert-or-update, not REPLACE — an existing row's sibling columns survive the outcome write (US-INV-4)`() = runTest {
        val dao = FakePendingEnrichmentDao()
        dao.rows[42L] = PendingEnrichmentEntity(
            songId = 42L,
            stage = EnrichmentStage.FINGERPRINT,
            createdAtMs = 1L,
            updatedAtMs = 1L,
            readmitCount = 3,
            reviewedAtMs = 5_000L,
        )
        val recorder = EnrichmentFingerprintRecorder(dao)

        recorder.recordOutcome(songId = 42L, fingerprint = "AQADtEmybUFqRfKMnnGO_")

        val row = dao.rows[42L]!!
        assertEquals(EnrichmentStage.MBID, row.stage)
        assertEquals(
            "a full-row REPLACE would have blanked readmitCount back to its entity default (0)",
            3,
            row.readmitCount,
        )
        assertEquals(
            "a full-row REPLACE would have blanked reviewedAtMs back to null",
            5_000L,
            row.reviewedAtMs,
        )
        // createdAtMs must also survive an update against an EXISTING row —
        // never reset to the outcome's own updatedAtMs (that reset only
        // happens on the INSERT branch, for a brand-new row).
        assertEquals(1L, row.createdAtMs)
    }

    @Test
    fun `insert-or-update on the FAILURE path — an existing row's sibling columns also survive (US-INV-4)`() = runTest {
        val dao = FakePendingEnrichmentDao()
        dao.rows[43L] = PendingEnrichmentEntity(
            songId = 43L,
            stage = EnrichmentStage.FINGERPRINT,
            createdAtMs = 1L,
            updatedAtMs = 1L,
            readmitCount = 2,
            reviewedAtMs = 9_000L,
        )
        val recorder = EnrichmentFingerprintRecorder(dao)

        recorder.recordOutcome(songId = 43L, fingerprint = null)

        val row = dao.rows[43L]!!
        assertEquals(EnrichmentStage.FAILED, row.stage)
        assertEquals(2, row.readmitCount)
        assertEquals(9_000L, row.reviewedAtMs)
        assertEquals(1L, row.createdAtMs)
    }
}
