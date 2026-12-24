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

import com.voxmachinaaudio.player.data.loudness.TempoDecodeTap
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestratorClosedFenceTest
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * INV-14 proven against the REAL production shared wiring —
 * [EnrichmentFingerprintTapWiring] — not just the isolated
 * [EnrichmentFingerprintGate] predicate. Rite of the Attested Identity,
 * Gate 2 close-out fold (Scrutator P1: "at the QueueDomainScanner/
 * BackfillWorker (or shared-helper) level"). `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G2, §7 INV-14.
 *
 * [EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap] is the
 * SAME function [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner.measureOne]
 * and [com.voxmachinaaudio.player.data.loudness.scan.BackfillPass]'s
 * `measureOneBackfillTrack` both call — exercising it here covers both real
 * call sites without needing either class's full scan/backfill machinery.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentFingerprintTapWiringTest {

    private class FakePendingEnrichmentDao : PendingEnrichmentDao {
        val rows: MutableMap<Long, PendingEnrichmentEntity> = mutableMapOf()
        var failOnUpsert = false

        /** Rite of the Unstranded Witness, Gate 1 test seam — simulates a
         *  read failure on the pre-tap `findBySongId` admission check (G1-1/
         *  G1-5), the successor to the retired `ensureQueued`-write failure
         *  test seam. Fault-isolated exactly like the toggle/folder/format
         *  gates above: must degrade to NOT admitted, never propagate. */
        var throwOnFindBySongId = false

        /** Doze-eviction cure FIX 2 test seam — simulates the coroutine being
         *  cancelled while [recordOutcome]'s terminal write ([recordFingerprintAndAdvance]
         *  or [recordFingerprintFailureAndAdvance]) is in flight. Both writers
         *  honor this flag — this environment's [ChromaprintFingerprinter]
         *  never resolves a real fingerprint (no native `.so`, per
         *  [EnrichmentFingerprintTapWiringTest]'s own established comment),
         *  so only the FAILED branch is reachable here in practice. */
        var cancelOnRecordFingerprintAndAdvance = false

        override suspend fun findBySongId(songId: Long): PendingEnrichmentEntity? {
            if (throwOnFindBySongId) throw android.database.sqlite.SQLiteException("synthetic findBySongId read failure")
            return rows[songId]
        }
        override suspend fun upsert(row: PendingEnrichmentEntity) {
            if (failOnUpsert) throw android.database.sqlite.SQLiteException("synthetic write failure")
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
            rows[songId]?.let { rows[songId] = it.copy(stage = newStage, attemptCount = 0, updatedAtMs = updatedAtMs) }
        }

        /** Rite of the Unstranded Witness, Gate 1 (G1-3) — INSERT-OR-UPDATE,
         *  mirroring the real DAO's `INSERT ... ON CONFLICT(songId) DO
         *  UPDATE SET` shape (US-INV-1: the row is born HERE when absent;
         *  US-INV-4: an existing row's sibling columns survive untouched). */
        override suspend fun recordFingerprintAndAdvance(
            songId: Long, fingerprint: String, newStage: EnrichmentStage, updatedAtMs: Long,
        ) {
            if (cancelOnRecordFingerprintAndAdvance) {
                throw CancellationException("synthetic Doze-eviction cancellation")
            }
            val existing = rows[songId]
            rows[songId] = if (existing != null) {
                existing.copy(fingerprint = fingerprint, stage = newStage, attemptCount = 0, failureReason = null, updatedAtMs = updatedAtMs)
            } else {
                PendingEnrichmentEntity(
                    songId = songId, stage = newStage, fingerprint = fingerprint,
                    attemptCount = 0, failureReason = null, createdAtMs = updatedAtMs, updatedAtMs = updatedAtMs,
                )
            }
        }
        override suspend fun recordAttemptFailure(songId: Long, attemptAtMs: Long, failureReason: String?) {
            rows[songId]?.let {
                rows[songId] = it.copy(attemptCount = it.attemptCount + 1, lastAttemptAtMs = attemptAtMs, failureReason = failureReason)
            }
        }

        /** Rite of the Unstranded Witness, Gate 1 (G1-3) — INSERT-OR-UPDATE,
         *  the load-bearing anti-livelock write (campaign §3 G1-2): a genuine
         *  decode failure against an absent row must still land a durable
         *  FAILED row, never a silent no-op. */
        override suspend fun recordFingerprintFailureAndAdvance(
            songId: Long, attemptAtMs: Long, failureReason: String?, newStage: EnrichmentStage, updatedAtMs: Long,
        ) {
            if (cancelOnRecordFingerprintAndAdvance) {
                throw CancellationException("synthetic Doze-eviction cancellation")
            }
            val existing = rows[songId]
            rows[songId] = if (existing != null) {
                existing.copy(
                    attemptCount = 0, lastAttemptAtMs = attemptAtMs, failureReason = failureReason,
                    stage = newStage, updatedAtMs = updatedAtMs,
                )
            } else {
                PendingEnrichmentEntity(
                    songId = songId, stage = newStage, attemptCount = 0, lastAttemptAtMs = attemptAtMs,
                    failureReason = failureReason, createdAtMs = updatedAtMs, updatedAtMs = updatedAtMs,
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

        override suspend fun deleteBySongId(songId: Long) { rows.remove(songId) }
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

    /** Rite of the Elected Ground, G1 P0 remediation test seam — a
     *  controllable [com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao]
     *  double, so the tap-level folder-exclusion admission gate can be
     *  exercised in isolation (fixture list content, and a synthetic
     *  read-failure for the fail-closed path) without a real Room database. */
    private class FakeExcludedFingerprintFolderDao(
        private val excludedFolderPaths: List<String> = emptyList(),
        private val throwOnRead: Boolean = false,
    ) : com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao {
        override suspend fun exclude(entity: com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity) {}
        override suspend fun include(folderPath: String) {}
        override suspend fun includeAll() {}
        override fun allFlow(): kotlinx.coroutines.flow.Flow<List<com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity>> =
            kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun all(): List<com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity> {
            if (throwOnRead) throw android.database.sqlite.SQLiteException("synthetic exclusion-set read failure")
            return excludedFolderPaths.map { com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity(folderPath = it) }
        }
    }

    /** Overrides [measure] (the established
     *  [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScannerCompositionTest]
     *  seam) so this suite never opens a real Android decode pipeline —
     *  captures whether `fingerprintTap` arrived non-null, and drives it
     *  through a minimal onStart/onEnd so [EnrichmentFingerprintTapWiring]'s
     *  own post-decode `tap.fingerprint` read is exercised too. */
    private class FakeDecoder(context: android.content.Context) : LoudnessMeasurementDecoder(context) {
        var fingerprintTapWasNonNull: Boolean? = null
            private set

        override fun measure(
            uriString: String,
            displayName: String,
            requestMimeType: String?,
            producerPriority: Int,
            requestCompressionType: String?,
            durationMs: Long,
            onProgress: (Float) -> Unit,
            fingerprintTap: FingerprintDecodeTap?,
            tempoTap: TempoDecodeTap?,
        ): Result? {
            fingerprintTapWasNonNull = fingerprintTap != null
            fingerprintTap?.onStart(44_100, 2)
            fingerprintTap?.onEnd()
            return Result(integratedLufs = -14.0, truePeakDbtp = -1.0)
        }
    }

    @Test
    fun `enrichmentEnabled=false — zero admission, tap never constructed, no queue row`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 55L,
            uriString = "content://song/55",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { false },
        )

        assertNotNull(result)
        assertEquals(false, decoder.fingerprintTapWasNonNull)
        assertTrue("INV-14: toggle off must admit zero fingerprint work — no queue row ever created", dao.rows.isEmpty())
    }

    @Test
    fun `pendingEnrichmentDao=null — zero admission regardless of the toggle`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)

        EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 56L,
            uriString = "content://song/56",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = null,
            enrichmentEnabledProvider = { true }, // toggle ON, but no DAO wired at this call site
        )

        assertEquals(false, decoder.fingerprintTapWasNonNull)
    }

    @Test
    fun `defaults (no params supplied) — zero admission, mirrors every pre-fold call site`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)

        EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 57L,
            uriString = "content://song/57",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            // pendingEnrichmentDao / enrichmentEnabledProvider both omitted —
            // exercises the function's own defaults.
        )

        assertEquals(false, decoder.fingerprintTapWasNonNull)
    }

    @Test
    fun `enrichmentEnabled=true with a wired dao — admits, constructs the tap, records an outcome`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 58L,
            uriString = "content://song/58",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
        )

        assertEquals(true, decoder.fingerprintTapWasNonNull)
        val row = dao.rows[58L]
        assertNotNull("admission must ensure-queue a row before decode", row)
        // The tap constructed here is a REAL ChromaprintFingerprinter, whose
        // native handle fails to load on this JVM/Robolectric environment
        // (no .so — same documented ceiling every other native-bridge test
        // in this codebase carries), so its computed fingerprint is null and
        // recordOutcome's failure path fires — but the row's stage having
        // moved OFF FINGERPRINT (to FAILED) is exactly the observable proof
        // that admission → construct → decode → record all actually ran.
        assertNotEquals(EnrichmentStage.FINGERPRINT, row!!.stage)
    }

    /** A decoder whose [measure] always throws — used to prove the P2
     *  fault-isolation fix: a GENUINE decode failure on the admitted path
     *  must still record FAILED (no INV-8 stranding) AND re-throw unchanged
     *  so the caller's own decode-failure handling runs exactly as before. */
    private class ThrowingDecoder(context: android.content.Context) : LoudnessMeasurementDecoder(context) {
        override fun measure(
            uriString: String,
            displayName: String,
            requestMimeType: String?,
            producerPriority: Int,
            requestCompressionType: String?,
            durationMs: Long,
            onProgress: (Float) -> Unit,
            fingerprintTap: FingerprintDecodeTap?,
            tempoTap: TempoDecodeTap?,
        ): Result? {
            throw RuntimeException("synthetic decode failure")
        }
    }

    @Test
    fun `P1 — a throwing enrichmentEnabledProvider degrades to not-admitted, never propagates, loudness unaffected`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        // Simulates a corrupted DataStore preferences file with no
        // corruptionHandler — EnrichmentPreferenceStore.readEnrichmentEnabledOnce
        // would propagate exactly this shape of exception in production.
        val throwingProvider: suspend () -> Boolean = {
            throw IllegalStateException("synthetic corrupted preferences file")
        }

        // Must NOT throw — the whole point of the fix.
        val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 60L,
            uriString = "content://song/60",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = throwingProvider,
        )

        assertNotNull("decoder.measure must still run and return its Result normally", result)
        assertEquals(
            "a preference-read failure must degrade to fingerprintTap=null, never propagate into decoder.measure",
            false,
            decoder.fingerprintTapWasNonNull,
        )
        assertTrue(
            "no queue row may be created when admission itself failed to evaluate",
            dao.rows.isEmpty(),
        )
    }

    @Test
    fun `P1-residual — a findBySongId pre-tap read failure degrades to not-admitted, never propagates, loudness unaffected`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        // Rite of the Unstranded Witness, Gate 1 — the pre-decode enrichment
        // read is now findBySongId (G1-1/G1-5's own admission check, the
        // ensureQueued write's successor); a failure there must degrade to
        // NOT admitted exactly like the admission-read failure above, never
        // propagate into the loudness scan's own success/failure bookkeeping.
        val dao = FakePendingEnrichmentDao().apply { throwOnFindBySongId = true }

        val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 63L,
            uriString = "content://song/63",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
        )

        assertNotNull("decoder.measure must still run and return normally when the pre-tap read fails", result)
        assertEquals(
            "a findBySongId read failure must degrade to fingerprintTap=null, never poison the loudness scan",
            false,
            decoder.fingerprintTapWasNonNull,
        )
        assertTrue("no row is ever created when the pre-tap admission read itself failed", dao.rows.isEmpty())
    }

    // =========================================================================
    // Rite of the Unstranded Witness, Gate 1 — the strand fix itself. Cancel-
    // lation leaves no row (US-INV-1, self-heals via fingerprintCandidates()'s
    // own pe.songId IS NULL admission); the clobber lock (US-INV-8, G1-5)
    // proves a song that already holds ANY row is never re-fingerprinted or
    // stage-regressed by a loudness ride-along decode.
    // =========================================================================

    @Test
    fun `a CancellationException mid-decode leaves NO pending_enrichment row — the strand fix (US-INV-1)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = CancellingDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        var caught: Throwable? = null
        try {
            EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                decoder = decoder,
                songId = 90L,
                uriString = "content://song/90",
                displayName = "Test Track",
                requestMimeType = "audio/flac",
                producerPriority = 5,
                pendingEnrichmentDao = dao,
                enrichmentEnabledProvider = { true },
            )
        } catch (e: CancellationException) {
            caught = e
        }

        assertTrue("cancellation must propagate unchanged", caught is CancellationException)
        assertTrue(
            "US-INV-1: a decode cancelled before recordOutcome ever runs must leave NO row behind — " +
                "the pre-Gate-1 defect was ensureQueued creating this row BEFORE the cancellable decode",
            dao.rows.isEmpty(),
        )
    }

    @Test
    fun `a song already holding a RELEASE-stage row — tap skipped, stage never regressed (US-INV-8, G1-5 clobber lock)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()
        dao.rows[91L] = PendingEnrichmentEntity(
            songId = 91L,
            stage = EnrichmentStage.RELEASE,
            fingerprint = "already-fingerprinted",
            recordingMbid = "some-mbid",
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L,
        )

        val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 91L,
            uriString = "content://song/91",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
        )

        assertNotNull("the loudness decode itself must still run — G1-5 governs fingerprinting only", result)
        assertEquals(
            "a song already holding ANY pending_enrichment row must never get a fresh tap constructed",
            false,
            decoder.fingerprintTapWasNonNull,
        )
        val row = dao.rows[91L]!!
        assertEquals(
            "the pre-existing row's stage must NOT be regressed by an unconditional recordOutcome write",
            EnrichmentStage.RELEASE,
            row.stage,
        )
        assertEquals("the pre-existing fingerprint must be untouched", "already-fingerprinted", row.fingerprint)
        assertEquals("the pre-existing recordingMbid must be untouched", "some-mbid", row.recordingMbid)
    }

    @Test
    fun `a song already holding a FAILED+attested row — tap skipped, never re-fingerprinted (US-INV-8, G1-5 clobber lock)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()
        dao.rows[92L] = PendingEnrichmentEntity(
            songId = 92L,
            stage = EnrichmentStage.FAILED,
            failureReason = "acoustid_no_match",
            fingerprint = "already-fingerprinted",
            attestedAtMs = 2_000L,
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L,
        )

        EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 92L,
            uriString = "content://song/92",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
        )

        assertEquals(false, decoder.fingerprintTapWasNonNull)
        val row = dao.rows[92L]!!
        assertEquals(EnrichmentStage.FAILED, row.stage)
        assertEquals(2_000L, row.attestedAtMs)
    }

    @Test
    fun `P2 — a genuine decode exception on the admitted path records FAILED then re-throws unchanged`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = ThrowingDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        var caught: Throwable? = null
        try {
            EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                decoder = decoder,
                songId = 61L,
                uriString = "content://song/61",
                displayName = "Test Track",
                requestMimeType = "audio/flac",
                producerPriority = 5,
                pendingEnrichmentDao = dao,
                enrichmentEnabledProvider = { true },
            )
        } catch (e: Throwable) {
            caught = e
        }

        assertNotNull("the genuine decode exception must re-throw unchanged — the loudness scan's own catch must see it", caught)
        assertEquals("synthetic decode failure", caught!!.message)

        val row = dao.rows[61L]
        assertNotNull("recordFingerprintFailureAndAdvance must insert the FAILED row after the decode exception — no row is created before the decode (US-INV-1)", row)
        assertEquals(
            "INV-8: a decode exception must not strand the row at FINGERPRINT forever",
            EnrichmentStage.FAILED,
            row!!.stage,
        )
        assertNull("no fingerprint was ever computed on this path", row.fingerprint)
    }

    @Test
    fun `a genuine decode exception when NOT admitted propagates with zero dao interaction (regression safety)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = ThrowingDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        var caught: Throwable? = null
        try {
            EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                decoder = decoder,
                songId = 62L,
                uriString = "content://song/62",
                displayName = "Test Track",
                requestMimeType = "audio/flac",
                producerPriority = 5,
                pendingEnrichmentDao = dao,
                enrichmentEnabledProvider = { false },
            )
        } catch (e: Throwable) {
            caught = e
        }

        assertNotNull(caught)
        assertEquals("synthetic decode failure", caught!!.message)
        assertTrue("not-admitted path must never touch the DAO at all", dao.rows.isEmpty())
    }

    @Test
    fun `not admitted — never even reads findBySongId beyond a no-op path (dao untouched)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 59L,
            uriString = "content://song/59",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { false },
        )

        assertFalse(dao.rows.containsKey(59L))
        assertEquals(0, dao.count())
    }

    // =========================================================================
    // Doze-eviction cure FIX 2 — CancellationException must propagate
    // unchanged through measureWithOptionalFingerprintTap, never be swallowed
    // by a bare catch(Exception) and logged as a misleading "Job was
    // cancelled" failure. Structured-concurrency rule: always rethrow
    // cancellation.
    // =========================================================================

    /** A decoder whose [measure] throws [CancellationException] — simulates a
     *  Doze-evicted `doWork` coroutine cooperatively cancelled mid-decode. */
    private class CancellingDecoder(context: android.content.Context) : LoudnessMeasurementDecoder(context) {
        override fun measure(
            uriString: String,
            displayName: String,
            requestMimeType: String?,
            producerPriority: Int,
            requestCompressionType: String?,
            durationMs: Long,
            onProgress: (Float) -> Unit,
            fingerprintTap: FingerprintDecodeTap?,
            tempoTap: TempoDecodeTap?,
        ): Result? {
            throw CancellationException("synthetic Doze-eviction cancellation")
        }
    }

    @Test
    fun `a CancellationException from decoder measure propagates unchanged — never mistaken for a genuine decode failure`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = CancellingDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        var caught: Throwable? = null
        try {
            EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                decoder = decoder,
                songId = 64L,
                uriString = "content://song/64",
                displayName = "Test Track",
                requestMimeType = "audio/flac",
                producerPriority = 5,
                pendingEnrichmentDao = dao,
                enrichmentEnabledProvider = { true },
            )
        } catch (e: CancellationException) {
            caught = e
        }

        assertTrue("CancellationException must propagate unchanged, never be re-mapped to a generic Exception", caught is CancellationException)
    }

    @Test
    fun `a CancellationException from recordOutcome's terminal write propagates unchanged — the misleading-log cure`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao().apply { cancelOnRecordFingerprintAndAdvance = true }

        var caught: Throwable? = null
        try {
            EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                decoder = decoder,
                songId = 65L,
                uriString = "content://song/65",
                displayName = "Test Track",
                requestMimeType = "audio/flac",
                producerPriority = 5,
                pendingEnrichmentDao = dao,
                enrichmentEnabledProvider = { true },
            )
        } catch (e: CancellationException) {
            caught = e
        }

        assertTrue(
            "the previously-swallowed 'Failed to record fingerprint outcome ... Job was cancelled' path must " +
                "now propagate the real CancellationException instead of being logged and absorbed",
            caught is CancellationException,
        )
    }

    // =========================================================================
    // Rite of the Elected Ground, G1 P0 remediation (Scrutator) — the SINGLE
    // choke point closing both Path A (EnrichmentFingerprintWorker's SQL
    // pre-filter) and Path B (QueueDomainScanner/BackfillWorker, which never
    // touched that filter at all). Reuses
    // [com.voxmachinaaudio.player.data.LibrarySyncManager.isWithinGrantedScope]'s
    // own prefix primitive (EG-INV-5).
    // =========================================================================

    @Test
    fun `a canonicalLocation under an excluded folder — tap never constructed, no queue row`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()
        val excludedDao = FakeExcludedFingerprintFolderDao(excludedFolderPaths = listOf("/storage/x/Private"))

        val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 70L,
            uriString = "content://song/70",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
            canonicalLocation = "/storage/x/Private/track1",
            excludedFingerprintFolderDao = excludedDao,
        )

        assertNotNull("the decode itself must still run — folder exclusion governs fingerprinting only", result)
        assertEquals(
            "a folder-excluded location must never construct a tap, regardless of the INV-14 toggle",
            false,
            decoder.fingerprintTapWasNonNull,
        )
        assertTrue("no queue row may be created for an excluded-folder song", dao.rows.isEmpty())
    }

    @Test
    fun `a canonicalLocation outside every excluded folder — admits normally`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()
        val excludedDao = FakeExcludedFingerprintFolderDao(excludedFolderPaths = listOf("/storage/x/Private"))

        EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 71L,
            uriString = "content://song/71",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
            canonicalLocation = "/storage/x/Music/track2",
            excludedFingerprintFolderDao = excludedDao,
        )

        assertEquals(
            "a location outside the excluded set must be admitted exactly as if the gate were absent",
            true,
            decoder.fingerprintTapWasNonNull,
        )
        assertNotNull("admission must ensure-queue a row before decode", dao.rows[71L])
    }

    @Test
    fun `excludedFingerprintFolderDao=null — the exclusion gate is not consulted at all (inert by default)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 72L,
            uriString = "content://song/72",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
            canonicalLocation = "/storage/x/Private/track1",
            // excludedFingerprintFolderDao deliberately OMITTED — a call site
            // that has not wired the exclusion set (this function's own
            // inert-by-default shape) must never gate on it.
        )

        assertEquals(
            "with no exclusion DAO wired, admission proceeds exactly as it did before this gate existed",
            true,
            decoder.fingerprintTapWasNonNull,
        )
        assertNotNull(dao.rows[72L])
    }

    @Test
    fun `excludedFingerprintFolderDao_all() throws — degrades to EXCLUDED (fail-closed on the scope boundary)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()
        val throwingExcludedDao = FakeExcludedFingerprintFolderDao(throwOnRead = true)

        val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 73L,
            uriString = "content://song/73",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
            canonicalLocation = "/storage/x/Music/track2",
            excludedFingerprintFolderDao = throwingExcludedDao,
        )

        assertNotNull("the decode itself must still run — a scope-read failure must never poison the loudness scan", result)
        assertEquals(
            "an unreadable exclusion set must fail CLOSED (treated as excluded), never silently admit",
            false,
            decoder.fingerprintTapWasNonNull,
        )
        assertTrue("no queue row may be created when the exclusion read itself failed", dao.rows.isEmpty())
    }

    @Test
    fun `folder exclusion is consulted only when the INV-14 toggle already admits — no DAO round-trip otherwise`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()
        var allCallCount = 0
        val countingExcludedDao = object : com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao {
            override suspend fun exclude(entity: com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity) {}
            override suspend fun include(folderPath: String) {}
            override suspend fun includeAll() {}
            override fun allFlow(): kotlinx.coroutines.flow.Flow<List<com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity>> =
                kotlinx.coroutines.flow.flowOf(emptyList())
            override suspend fun all(): List<com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity> {
                allCallCount++
                return emptyList()
            }
        }

        EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 74L,
            uriString = "content://song/74",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { false }, // INV-14 toggle OFF
            canonicalLocation = "/storage/x/Music/track2",
            excludedFingerprintFolderDao = countingExcludedDao,
        )

        assertEquals(
            "the exclusion set must never be read on the already-not-admitted path (perf: no needless DAO round-trip)",
            0,
            allCallCount,
        )
    }

    // =========================================================================
    // Rite of the Fuller Witness, G1 (FW-INV-6) — the fenced-format admission
    // gate (Rite of the Whole Fence). Composes [TagWriteBackOrchestrator]'s
    // isFingerprintableFormat (MIME: a tagger-mapped, non-policy MIME; null not
    // admitted), isFencedCompressionType and isWavpackCompressionTypeUnknown,
    // so this opportunistic Path B tap admits exactly what Path A's SQL
    // work-list admits.
    // =========================================================================

    @Test
    fun `DSD mime — tap never constructed, no queue row (FW-INV-6, isFingerprintableFormat)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 80L,
            uriString = "content://song/80",
            displayName = "Test Track",
            requestMimeType = "audio/dsf",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
        )

        assertNotNull("the decode itself must still run — the fence governs fingerprinting only", result)
        assertEquals(
            "a fenced DSD mime must never construct a tap, regardless of the INV-14 toggle",
            false,
            decoder.fingerprintTapWasNonNull,
        )
        assertTrue("no queue row may be created for a fenced-format song", dao.rows.isEmpty())
    }

    /**
     * Rite of the Whole Fence (campaign §5): the tap's `formatFenced` agrees with
     * [TagWriteBackOrchestrator.isFingerprintableFormat] (and so with the SQL, per
     * [FingerprintFenceDriftGuardTest]) for every probed MIME: the found nine, the Closed Fence
     * twelve, the policy set, the wildcard, unknown, empty, null, and every map key in any case.
     * "PCM" is a SYNTHETIC non-DSD compressionType clearing the WavPack third guard, so the
     * MIME predicate is what is compared.
     */
    @Test
    fun `Whole Fence - the tap is constructed exactly for the MIMEs the fingerprint predicate admits`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val probes: List<String?> = TagWriteBackOrchestratorClosedFenceTest.PROBE_MIMES + listOf<String?>(null)

        for (mime in probes) {
            val decoder = FakeDecoder(ctx)
            val dao = FakePendingEnrichmentDao()

            val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                decoder = decoder,
                songId = 85L,
                uriString = "content://song/85",
                displayName = "Test Track",
                requestMimeType = mime,
                requestCompressionType = "PCM",
                producerPriority = 5,
                pendingEnrichmentDao = dao,
                enrichmentEnabledProvider = { true },
            )

            assertNotNull("$mime: the decode itself must still run", result)
            assertEquals(
                "$mime: tap construction must equal the fingerprint predicate",
                TagWriteBackOrchestrator.isFingerprintableFormat(mime),
                decoder.fingerprintTapWasNonNull,
            )
        }
    }

    /** The Closed Fence twelve stay unfingerprinted under the Whole Fence (now as unmapped MIMEs). */
    @Test
    fun `Closed Fence MIMEs — tap never constructed, no queue row`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()

        for (mime in TagWriteBackOrchestratorClosedFenceTest.CLOSED_FENCE_MIMES) {
            val decoder = FakeDecoder(ctx)
            val dao = FakePendingEnrichmentDao()

            val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                decoder = decoder,
                songId = 85L,
                uriString = "content://song/85",
                displayName = "Test Track",
                requestMimeType = mime,
                requestCompressionType = null,
                producerPriority = 5,
                pendingEnrichmentDao = dao,
                enrichmentEnabledProvider = { true },
            )

            assertNotNull("$mime: the decode itself must still run", result)
            assertEquals("$mime must fence the tap", false, decoder.fingerprintTapWasNonNull)
            assertTrue("$mime: no queue row", dao.rows.isEmpty())
        }
    }

    @Test
    fun `WavPack-DSD compressionType — tap never constructed (FW-INV-6, isFencedCompressionType)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()

        for (fencedCompressionType in listOf("WVDSD", "DST", "DSD")) {
            val decoder = FakeDecoder(ctx)
            val dao = FakePendingEnrichmentDao()

            EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                decoder = decoder,
                songId = 81L,
                uriString = "content://song/81",
                displayName = "Test Track",
                requestMimeType = "audio/x-wavpack",
                requestCompressionType = fencedCompressionType,
                producerPriority = 5,
                pendingEnrichmentDao = dao,
                enrichmentEnabledProvider = { true },
            )

            assertEquals(
                "compressionType=$fencedCompressionType must fence the tap",
                false,
                decoder.fingerprintTapWasNonNull,
            )
            assertTrue(dao.rows.isEmpty())
        }
    }

    @Test
    fun `WavPack mime with null compressionType — tap never constructed (FW-INV-6, isWavpackCompressionTypeUnknown, the third guard)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 82L,
            uriString = "content://song/82",
            displayName = "Test Track",
            requestMimeType = "audio/x-wavpack",
            requestCompressionType = null,
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
        )

        assertNotNull("the decode itself must still run — the fence governs fingerprinting only", result)
        assertEquals(
            "a WavPack mime with an unresolved (null) compressionType must fail closed — the third guard closing " +
                "the exact cohort isFingerprintableFormat and isFencedCompressionType both admit",
            false,
            decoder.fingerprintTapWasNonNull,
        )
        assertTrue("no queue row may be created for the fenced-unknown cohort", dao.rows.isEmpty())
    }

    /**
     * Rite of the Whole Fence: a caller that cannot resolve a MIME at all never
     * gets a tap, whatever the compressionType. A null [requestMimeType] is
     * refused first by [TagWriteBackOrchestrator.isFingerprintableFormat] (null
     * is not admitted), as the SQL's `LOWER(mimeType) IN (...)` refuses a NULL
     * MIME; the compressionType guards are not needed for it. Probed with the
     * three DSD 4CCs, a synthetic non-DSD "PCM" and null, so no compressionType
     * value can open the tap for a null MIME.
     */
    @Test
    fun `null requestMimeType — tap never constructed whatever the compressionType (Whole Fence, FW-INV-6)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()

        for (probedCompressionType in listOf<String?>("WVDSD", "DST", "DSD", "PCM", null)) {
            val decoder = FakeDecoder(ctx)
            val dao = FakePendingEnrichmentDao()

            val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                decoder = decoder,
                songId = 84L,
                uriString = "content://song/84",
                displayName = "Test Track",
                requestMimeType = null,
                requestCompressionType = probedCompressionType,
                producerPriority = 5,
                pendingEnrichmentDao = dao,
                enrichmentEnabledProvider = { true },
            )

            assertNotNull("the decode itself must still run — the fence governs fingerprinting only", result)
            assertEquals(
                "requestMimeType=null + compressionType=$probedCompressionType must fence the tap: " +
                    "isFingerprintableFormat admits no null MIME",
                false,
                decoder.fingerprintTapWasNonNull,
            )
            assertTrue(dao.rows.isEmpty())
        }
    }

    @Test
    fun `non-fenced format — tap IS constructed (FW-INV-6 regression guard)`() = runTest {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = FakeDecoder(ctx)
        val dao = FakePendingEnrichmentDao()

        EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 83L,
            uriString = "content://song/83",
            displayName = "Test Track",
            requestMimeType = "audio/flac",
            requestCompressionType = null,
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
        )

        assertEquals(
            "a non-fenced format must still admit and construct the tap exactly as before this gate existed",
            true,
            decoder.fingerprintTapWasNonNull,
        )
        assertNotNull("admission must ensure-queue a row before decode", dao.rows[83L])
    }

    // ------------------------------------------------------------------------------------------------------------
    // Rite of the Released Measure, G3a trimmed, cure C8: a null measure that ended REJECTED or CANCELLED writes
    // no terminal FAILED fingerprint row; STALLED and FAILED (or a null whose end reason was never set) still records. The end
    // reason has a private setter, so each case is produced by the REAL decoder against a small injected pool, an
    // injected clock and a blocking content provider (the same harness as LoudnessMeasurementDecoderBoundedCallsTest).
    // ------------------------------------------------------------------------------------------------------------

    private class C8Clock {
        private val ns = java.util.concurrent.atomic.AtomicLong(0L)
        fun advanceMs(ms: Long) { ns.addAndGet(ms * 1_000_000L) }
        val reader: () -> Long = { ns.get() }
    }

    private class NullWithoutReasonDecoder(context: android.content.Context) : LoudnessMeasurementDecoder(context) {
        override fun measure(
            uriString: String,
            displayName: String,
            requestMimeType: String?,
            producerPriority: Int,
            requestCompressionType: String?,
            durationMs: Long,
            onProgress: (Float) -> Unit,
            fingerprintTap: FingerprintDecodeTap?,
            tempoTap: TempoDecodeTap?,
        ): Result? = null
    }

    private fun c8Pool(clock: C8Clock, size: Int) = com.voxmachinaaudio.player.data.loudness.BoundedCallPool(
        poolSize = size, closeThreads = 2, closeQueueCap = 8, nanoTime = clock.reader, waitSliceMs = 5L,
    )

    private suspend fun c8Wire(decoder: LoudnessMeasurementDecoder, songId: Long, mime: String?, dao: FakePendingEnrichmentDao) =
        EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = songId,
            uriString = "content://vm.bounded.calls/c8-$songId.bin",
            displayName = "C8 Track",
            requestMimeType = mime,
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
        )

    private fun c8Provider() {
        org.robolectric.Robolectric.setupContentProvider(
            com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoderBoundedCallsTest.BlockingProvider::class.java,
            "vm.bounded.calls",
        )
        com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoderBoundedCallsTest.BlockingProvider.onGetType = null
        com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoderBoundedCallsTest.BlockingProvider.onOpenFile = null
    }

    // TA1: a pool of one whose only permit is held by a latch-blocked call, so the real decoder ends REJECTED; asserts the
    //      measure returned null, the decoder's end reason is REJECTED, and the admitted wiring wrote NO row at all.
    // TA2: a scan that found the pool full tried nothing; the song must stay a fingerprint candidate, not be marked FAILED.
    // TA3: C8 (REJECTED writes no terminal FAILED fingerprint row).
    @Test
    fun `C8 - a REJECTED null measure writes no FAILED fingerprint row`() = runTest {
        val clock = C8Clock()
        val pool = c8Pool(clock, size = 1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val gate = java.util.concurrent.CountDownLatch(1)
        val holder = Thread {
            pool.call<Int>(Long.MAX_VALUE, { false }) { entered.countDown(); gate.await(); 0 }
        }.apply { isDaemon = true; start() }
        assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val decoder = LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = clock.reader, calls = pool)
        val dao = FakePendingEnrichmentDao()

        val result = c8Wire(decoder, 90L, "audio/flac", dao)

        assertNull(result)
        assertEquals(com.voxmachinaaudio.player.data.loudness.MeasureEndReason.REJECTED, decoder.endReason)
        assertNull("REJECTED: no terminal FAILED row", dao.rows[90L])
        gate.countDown()
        holder.join(10_000)
    }

    // TA1: the measure is cancelled from inside a blocked MIME probe (the real decoder ends CANCELLED); asserts null,
    //      CANCELLED, and no row.
    // TA2: a skipped or superseded track is not marked FAILED for fingerprinting.
    // TA3: C8 (CANCELLED writes no terminal FAILED fingerprint row).
    @Test
    fun `C8 - a CANCELLED null measure writes no FAILED fingerprint row`() = runTest {
        c8Provider()
        val clock = C8Clock()
        val pool = c8Pool(clock, size = 2)
        val decoder = LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = clock.reader, calls = pool)
        val gate = java.util.concurrent.CountDownLatch(1)
        // Rite of the Whole Fence: a null request MIME is no longer fingerprinted. "AUDIO/FLAC" is admitted
        // (the fence folds case) yet is not taken as-is by the resolver's probe (it checks "audio/" exactly),
        // so the probe still asks the provider, which blocks here as before.
        com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoderBoundedCallsTest.BlockingProvider.onGetType =
            { decoder.cancel(); gate.await(); "audio/flac" }
        val dao = FakePendingEnrichmentDao()

        val result = c8Wire(decoder, 91L, "AUDIO/FLAC", dao)

        assertNull(result)
        assertEquals(com.voxmachinaaudio.player.data.loudness.MeasureEndReason.CANCELLED, decoder.endReason)
        assertNull("CANCELLED: no terminal FAILED row", dao.rows[91L])
        gate.countDown()
    }

    // TA1: a blocked MIME probe whose provider advances the injected clock past the open ceiling (the real decoder ends
    //      STALLED); asserts null, STALLED, and exactly one FAILED row.
    // TA2: the enrichment fingerprint worker charges no loudness ledger, so a stalling file must be recorded FAILED once or it retries every tick.
    // TA3: C8 (STALLED still records the FAILED fingerprint row; only REJECTED and CANCELLED skip it).
    @Test
    fun `C8 - a STALLED null measure still records exactly one FAILED fingerprint row`() = runTest {
        c8Provider()
        val clock = C8Clock()
        val pool = c8Pool(clock, size = 2)
        val decoder = LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = clock.reader, calls = pool)
        val gate = java.util.concurrent.CountDownLatch(1)
        // Rite of the Whole Fence: an admitted MIME the probe still asks the provider about (see above).
        com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoderBoundedCallsTest.BlockingProvider.onGetType =
            { clock.advanceMs(40_000); gate.await(); "audio/flac" }
        val dao = FakePendingEnrichmentDao()

        val result = c8Wire(decoder, 92L, "AUDIO/FLAC", dao)

        assertNull(result)
        assertEquals(com.voxmachinaaudio.player.data.loudness.MeasureEndReason.STALLED, decoder.endReason)
        val row = dao.rows[92L]
        assertNotNull("STALLED writes its terminal row", row)
        assertEquals(EnrichmentStage.FAILED, row!!.stage)
        assertNull(row.fingerprint)
        gate.countDown()
    }

    // TA1: the real decoder on an unreachable file (the open fails and returns: end reason FAILED); asserts null, FAILED,
    //      and a durable FAILED row with no fingerprint (the anti-livelock write still happens).
    // TA2: a file that genuinely cannot be decoded is recorded once, never re-decoded every tick.
    // TA3: C8 (FAILED still records); the regression guard on the cure.
    @Test
    fun `C8 - a FAILED null measure still records the FAILED fingerprint row`() = runTest {
        c8Provider()
        val clock = C8Clock()
        val pool = c8Pool(clock, size = 2)
        val decoder = LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = clock.reader, calls = pool)
        val dao = FakePendingEnrichmentDao()

        val result = EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder,
            songId = 93L,
            uriString = "content://com.example.nonexistent/unreachable.flac",
            displayName = "C8 Track",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            pendingEnrichmentDao = dao,
            enrichmentEnabledProvider = { true },
        )

        assertNull(result)
        assertEquals(com.voxmachinaaudio.player.data.loudness.MeasureEndReason.FAILED, decoder.endReason)
        val row = dao.rows[93L]
        assertNotNull("FAILED still writes its terminal row", row)
        assertEquals(EnrichmentStage.FAILED, row!!.stage)
        assertNull(row.fingerprint)
    }

    // TA1: a decoder double that returns null without ever setting its end reason (it reads MEASURED); asserts the row is
    //      still written FAILED (a null with a never-set reason is read as FAILED, as the scan arms read it).
    // TA2: a test double or legacy path that returns null with no reason keeps the anti-livelock record.
    // TA3: C8 (a null with endReason never set still records).
    @Test
    fun `C8 - a null measure whose end reason was never set still records the FAILED row`() = runTest {
        val decoder = NullWithoutReasonDecoder(RuntimeEnvironment.getApplication())
        val dao = FakePendingEnrichmentDao()

        val result = c8Wire(decoder, 94L, "audio/flac", dao)

        assertNull(result)
        assertEquals(com.voxmachinaaudio.player.data.loudness.MeasureEndReason.MEASURED, decoder.endReason)
        assertEquals(EnrichmentStage.FAILED, dao.rows[94L]?.stage)
    }
}
