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

package com.voxmachinaaudio.player.data.enrichment.revert

import com.voxmachinaaudio.player.data.enrichment.rawBackup
import com.voxmachinaaudio.player.data.enrichment.EnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.rawEnrichment
import com.voxmachinaaudio.player.data.enrichment.seedEnrichment
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.writeback.AudioPayloadWitness
import com.voxmachinaaudio.player.data.enrichment.writeback.DocumentWritePort
import com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort
import com.voxmachinaaudio.player.data.enrichment.writeback.SafDocumentWritePort
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWorkerPort
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * [FieldRevertOrchestrator] — Rite of the Attested Identity, Gate 6 Phase B
 * ("field-level revert"). `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G6, §11 G6·B. Reopened once
 * by its own Concillium (debugger + architect-reviewer + Scrutator + Magos
 * Juris, 2026-08-03) — see [FieldRevertOrchestrator]'s own class KDoc for
 * the [P0]/[P1-a]/[P1-b] folds this suite now covers.
 *
 * Drives the REAL [TagWriteBackOrchestrator] (the sealed motion this class
 * wraps, unmodified in its OWN public contract) against fakes for every
 * port — same shape as [RevertOrchestratorTest], duplicated locally rather
 * than shared (that suite's fakes are file-private). [FieldRevertFakeTagWorkerPort]
 * fakes `mergeTagBlobs` and records every call's arguments so tests can
 * assert exactly what [TagWriteBackOrchestrator] merges against — the [P1-a]
 * fold means `mergeTagBlobs` is now called BY [TagWriteBackOrchestrator]
 * itself (under its own lock), never directly by [FieldRevertOrchestrator],
 * but the SAME fake instance is wired into both, so this suite's assertions
 * about capture/merge/write call counts and arguments still hold.
 *
 * **`mergeTagBlobs` is NEVER dispatched with the native code's real
 * field-code semantics here** — this suite proves the ORCHESTRATION (which
 * ports get called, in what order, with what data, and how each outcome
 * maps to a [FieldRevertOutcome]), not the native merge itself (that is
 * `taglib_merge_tests.cpp`'s job, an on-device gtest against the real
 * `voxtaglib::MergeTagBlobs`). [FieldRevertFakeTagWorkerPort.mergeResult] is
 * caller-configured per test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FieldRevertOrchestratorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var tagWorker: FieldRevertFakeTagWorkerPort
    private lateinit var documents: FieldRevertFakeDocumentWritePort
    private lateinit var reRead: FieldRevertFakeLibraryReReadPort
    private lateinit var writeBackOrchestrator: TagWriteBackOrchestrator
    private lateinit var fieldRevertOrchestrator: FieldRevertOrchestrator

    private val parentUri = Uri.parse("content://fake/document/parent")

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        // DataStore's preferencesDataStore delegate is a process-wide,
        // file-name-keyed singleton cache that outlives one Robolectric test
        // method/class -- see PendingSwapStore.clearAllForTest's own KDoc.
        runBlocking { com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()

        tagWorker = FieldRevertFakeTagWorkerPort()
        documents = FieldRevertFakeDocumentWritePort(tempFolder.newFolder("saf"))
        reRead = FieldRevertFakeLibraryReReadPort(LibraryReReadPort.ReReadResult.Found(1L))

        writeBackOrchestrator = TagWriteBackOrchestrator(
            tagWorkerPort = tagWorker,
            enrichmentDao = db.enrichmentDao(),
            loudnessMeasurementDao = db.loudnessMeasurementDao(),
            documentWritePort = documents,
            audioPayloadWitness = FieldRevertFakeAudioPayloadWitness(),
            libraryReReadPort = reRead,
            writeBackLock = WriteBackLock(),
            // INV-11 durable marker ledger -- real DataStore-backed store (this
            // suite asserts nothing about marker lifecycle; TagWriteBackOrchestratorTest
            // owns that coverage with an in-memory fake).
            pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            clock = { 77_000L },
        )
        // [P1-a] fold: FieldRevertOrchestrator no longer takes its own
        // documentWritePort/tagWorkerPort -- TagWriteBackOrchestrator owns
        // both the capture AND the merge now, under its own lock.
        fieldRevertOrchestrator = FieldRevertOrchestrator(
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            clock = { 99_000L },
        )
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun songUri(songId: Long) = Uri.parse("content://fake/document/$songId")

    /** Settled Ledger G2 [P2] dedup fold — [FieldRevertOrchestrator.revertFields]
     *  no longer re-reads [SongEntity] itself; every call site in this suite
     *  now threads its own already-built entity through, same as the
     *  production caller does (`EnrichmentReviewViewModel.dispatchFieldRevert`/
     *  `revertMixedFields`). Extracted as its own pure builder (was inlined
     *  in [seedSong]) so a test can also build a variant entity (e.g. a null
     *  `mimeType`) without a DB round trip. */
    private fun buildSong(songId: Long) = SongEntity(
        id = songId,
        title = "Title $songId",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 180_000L,
        uri = songUri(songId).toString(),
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/x/$songId",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = "audio/flac",
        fileName = "Track$songId.flac",
        fileSize = 40_000_000L,
    )

    private fun seedSong(songId: Long) {
        val entity = buildSong(songId)
        runBlocking { db.songDao().upsert(listOf(entity)) }
        val file = File(tempFolder.root, "song-$songId-current-bytes").apply { writeText("current-on-disk-bytes-$songId") }
        documents.registerFile(songUri(songId), file)
    }

    private suspend fun seedEnrichmentRow(
        songId: Long,
        backupBytes: String = "original-backup-bytes-$songId",
        appliedFieldsJson: String? = """{"title":"enriched"}""",
        appliedProvenanceJson: String? = null,
    ) {
        db.seedEnrichment(
            EnrichmentEntity(
                songId = songId,
                fingerprint = "a song|an artist|180000",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 40_000_000L,
                backupTagBlob = backupBytes.toByteArray(),
                backupCapturedAtMs = 1_000L,
                appliedFieldsJson = appliedFieldsJson,
                appliedProvenanceJson = appliedProvenanceJson,
                appliedAtMs = if (appliedFieldsJson != null) 100L else null,
                batchId = null,
            ),
        )
    }

    /**
     * TA1 (what tested): A DAO whose backup read returns null while the row says it holds one; the outcome
     *   is NothingToRevert, nothing is written and the row is unchanged.
     *
     * TA2 (user-observable): A revert that finds no stored original leaves the file and the history as
     *   they were.
     *
     * TA3 (semantics): Local contract: no tag write is dispatched without the backup bytes.
     */
    @Test
    fun `revertFields reports NothingToRevert and writes nothing when the backup read finds nothing`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(songId = 1L)
        val before = db.rawEnrichment(1L)
        val dao = object : EnrichmentDao by db.enrichmentDao() {
            override suspend fun readBackupTagBlob(songId: Long): ByteArray? = null
        }
        val orchestrator = FieldRevertOrchestrator(dao, db.songDao(), writeBackOrchestrator, clock = { 99_000L })

        val outcome = orchestrator.revertFields(
            1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L),
        )

        assertEquals(FieldRevertOutcome.NothingToRevert, outcome)
        assertTrue(tagWorker.mergeCalls.isEmpty())
        assertEquals(before, db.rawEnrichment(1L))
    }

    /**
     * AW-N3 merge-readiness remediation (P0-1) defensive guard — same shape
     * as [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestratorTest]'s
     * own sibling test. [EnrichmentEntity.backupTagBlob] is nullable; a row
     * with no text-tag backup (a sidecar-carrier ART accept's minimal
     * anchoring row) has nothing for THIS class to merge fields from.
     */
    @Test
    fun `P0-1 - revertFields on a null-backupTagBlob row (sidecar-only anchor) returns NothingToRevert without merging or writing`() = runBlocking {
        seedSong(1L)
        db.seedEnrichment(
            EnrichmentEntity(
                songId = 1L,
                fingerprint = "a song|an artist|180000",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 40_000_000L,
                backupTagBlob = null,
                backupCapturedAtMs = null,
                appliedFieldsJson = """{"art":"sidecar"}""",
                appliedAtMs = 100L,
            ),
        )

        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.ART), parentUri, songUri(1L), buildSong(1L))

        assertEquals(FieldRevertOutcome.NothingToRevert, outcome)
        assertTrue("mergeTagBlobs must never be called for a null-backup row", tagWorker.mergeCalls.isEmpty())
    }

    // =========================================================================
    // Happy path — merge -> write, in order, with the right data. Capture now
    // happens inside writeBackOrchestrator itself ([P1-a] fold) -- exactly
    // ONE captureCompleteTag call per revertFields call (not two, as the
    // pre-fold shape produced).
    // =========================================================================

    @Test
    fun `revertFields merges the row's backup against writeBack's own single capture, then dispatches the merged blob`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(1L, backupBytes = "the-backup-blob")
        tagWorker.captureResult = TagWorkerClient.CaptureOutcome.Success("the-current-blob".toByteArray())
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("the-merged-blob".toByteArray())

        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.ARTIST), parentUri, songUri(1L), buildSong(1L))

        assertTrue(outcome is FieldRevertOutcome.Reverted)
        assertEquals("exactly ONE capture -- the P1-a fold's whole point", 1, tagWorker.capturedPfds.size)
        assertEquals(1, tagWorker.mergeCalls.size)
        val (current, backup, codes) = tagWorker.mergeCalls.single()
        assertEquals("the-current-blob", String(current))
        assertEquals("the-backup-blob", String(backup))
        assertEquals(listOf(1), codes.toList()) // ARTIST -> code 1, per FieldRevertCodes
        assertEquals("the-merged-blob", String(tagWorker.writtenBlobs.single()))
    }

    @Test
    fun `revertFields stamps lastRevertedAtMs on success`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(1L, appliedFieldsJson = """{"title":"enriched"}""")
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged".toByteArray())

        fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))

        val row = db.enrichmentDao().findBySongId(1L)!!
        assertEquals(99_000L, row.lastRevertedAtMs)
    }

    @Test
    fun `codesOf maps the full selected field set correctly and in a stable order`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(1L)
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged".toByteArray())

        fieldRevertOrchestrator.revertFields(
            1L,
            setOf(EnrichmentField.TITLE, EnrichmentField.ALBUM_ARTIST, EnrichmentField.ART),
            parentUri,
            songUri(1L),
            buildSong(1L),
        )

        val codes = tagWorker.mergeCalls.single().third.toSet()
        assertEquals(setOf(0, 3, 7), codes) // TITLE=0, ALBUM_ARTIST=3, ART=7
    }

    // =========================================================================
    // [P0] fold — backup is IMMUTABLE. The core regression test: sequential
    // PARTIAL field reverts must each read the SAME pristine original, never
    // a decayed backup left behind by an earlier revert's own step-3 capture.
    // =========================================================================

    @Test
    fun `P0 sequential field reverts each restore the PRISTINE original, backup never decays`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(
            1L,
            backupBytes = "true-original-tags",
            appliedFieldsJson = """{"title":"enriched","album":"enriched"}""",
        )
        // Every capture (both reverts) observes the SAME "currently enriched"
        // on-disk state -- this fake never actually mutates file bytes on
        // writeTag, so this is deliberately static; the regression under
        // test is entirely about what `row.backupTagBlob` reads as on the
        // SECOND call, not about the fake's own capture fidelity.
        tagWorker.captureResult = TagWorkerClient.CaptureOutcome.Success("current-enriched-state".toByteArray())
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged-output".toByteArray())

        // --- First revert: TITLE ---
        val first = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))
        assertTrue(first is FieldRevertOutcome.Reverted)

        val afterFirst = db.enrichmentDao().findBySongId(1L)!!
        assertEquals(
            "step 3 must NOT overwrite backupTagBlob on an existing row -- the P0 fix",
            "true-original-tags",
            String(db.rawBackup(1L)!!),
        )

        // --- Second revert: ALBUM. Pre-P0-fix, this would have read a
        // DECAYED backup (whatever the first revert's own step-3 capture
        // overwrote backupTagBlob with) -- the exact fidelity-truth bug the
        // Concillium's [P0] fold exists to close. ---
        val second = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.ALBUM), parentUri, songUri(1L), buildSong(1L))
        assertTrue(second is FieldRevertOutcome.Reverted)

        assertEquals(2, tagWorker.mergeCalls.size)
        val secondCallBackupArg = tagWorker.mergeCalls[1].second
        assertEquals(
            "the SECOND revert's merge must read the SAME pristine original the FIRST one did, " +
                "not a backup decayed by the first revert's own write",
            "true-original-tags",
            String(secondCallBackupArg),
        )

        val afterSecond = db.enrichmentDao().findBySongId(1L)!!
        assertEquals(
            "backup must STILL be pristine after a second successful revert",
            "true-original-tags",
            String(db.rawBackup(1L)!!),
        )
    }

    @Test
    fun `P0 first-ever apply (no existing row) still captures the backup as normal -- immutability only applies once a row exists`() = runBlocking {
        // No seedEnrichmentRow -- this IS the first-ever-apply path
        // TagWriteBackOrchestrator's own class KDoc says is unchanged by
        // the P0 fold. Exercised here via a whole-blob RevertOrchestrator-
        // shaped request would not apply (nothing to revert pre-row) --
        // instead prove it through FieldRevertOrchestrator's own
        // NothingToRevert gate: no row exists, so no write is even attempted,
        // and the row-creation path itself remains TagWriteBackOrchestrator's
        // own concern (covered by that class's forward-apply tests).
        seedSong(1L)
        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))
        assertEquals(FieldRevertOutcome.NothingToRevert, outcome)
    }

    // =========================================================================
    // [P1-b] fold — provenance PRUNE, not wholesale-null.
    // =========================================================================

    @Test
    fun `P1-b reverting one of two applied fields prunes only that field's key -- row stays applied and revertable`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(
            1L,
            appliedFieldsJson = """{"title":"t-value","album":"a-value"}""",
            appliedProvenanceJson = """{"title":"ACOUSTID","album":"ACOUSTID"}""",
        )
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged".toByteArray())

        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))
        assertTrue(outcome is FieldRevertOutcome.Reverted)

        val row = db.enrichmentDao().findBySongId(1L)!!
        assertTrue("the OTHER field's key must survive pruning", row.appliedFieldsJson!!.contains("album"))
        assertTrue("the REVERTED field's key must be removed", !row.appliedFieldsJson!!.contains("title"))
        assertTrue(row.appliedProvenanceJson!!.contains("album"))
        assertTrue(!row.appliedProvenanceJson!!.contains("title"))

        // Functional consequence (INV-6 + queue-visibility): the row is
        // STILL applied -- it must remain reachable via allApplied/countApplied,
        // not silently drop out because ONE of its fields was reverted.
        assertEquals(1, db.enrichmentDao().countApplied())
        assertTrue(db.enrichmentDao().allApplied().any { it.songId == 1L })
    }

    @Test
    fun `P1-b reverting the ONLY applied field prunes to null, row correctly leaves allApplied`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(
            1L,
            appliedFieldsJson = """{"title":"t-value"}""",
            appliedProvenanceJson = """{"title":"ACOUSTID"}""",
        )
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged".toByteArray())

        fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))

        val row = db.enrichmentDao().findBySongId(1L)!!
        assertNull("pruning the only key must null the WHOLE column, not leave an empty {}", row.appliedFieldsJson)
        assertNull(row.appliedProvenanceJson)
        assertEquals(0, db.enrichmentDao().countApplied())
    }

    @Test
    fun `P1-b reverting a field with no prior applied overlay leaves appliedFieldsJson null, not a crash`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(1L, appliedFieldsJson = null)
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged".toByteArray())

        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))

        assertTrue(outcome is FieldRevertOutcome.Reverted)
        assertNull(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson)
    }

    @Test
    fun `P2 pruneJsonKeys fails open on malformed appliedFieldsJson -- returns null, no crash, write still lands`() = runBlocking {
        // Logis [P2] fold (2026-08-03): pruneJsonKeys's `catch (JSONException)
        // -> return null` fail-open path had no test proving it — a row
        // whose appliedFieldsJson is corrupt (not valid JSON) must not crash
        // revertFields; it should fail open to null (documented behavior:
        // "an unparseable applied-overlay column is itself already a
        // data-integrity anomaly this method should not paper over").
        seedSong(1L)
        seedEnrichmentRow(
            1L,
            appliedFieldsJson = "{not valid json at all",
            appliedProvenanceJson = "also not valid { json",
        )
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged".toByteArray())

        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))

        assertTrue("malformed applied-overlay JSON must never crash the revert", outcome is FieldRevertOutcome.Reverted)
        val row = db.enrichmentDao().findBySongId(1L)!!
        assertNull("fails open to null, never propagates the malformed string untouched", row.appliedFieldsJson)
        assertNull(row.appliedProvenanceJson)
    }

    // =========================================================================
    // Failure legs — each aborts BEFORE the next step, never a partial write.
    // =========================================================================

    @Test
    fun `revertFields with an empty field set is a no-op, never captures or merges`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(1L)

        val outcome = fieldRevertOrchestrator.revertFields(1L, emptySet(), parentUri, songUri(1L), buildSong(1L))

        assertEquals(FieldRevertOutcome.NothingToRevert, outcome)
        assertTrue(tagWorker.capturedPfds.isEmpty())
        assertTrue(tagWorker.mergeCalls.isEmpty())
    }

    @Test
    fun `revertFields with no enrichment row at all is a no-op -- no backup exists to merge from`() = runBlocking {
        seedSong(1L)

        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))

        assertEquals(FieldRevertOutcome.NothingToRevert, outcome)
        assertTrue(tagWorker.capturedPfds.isEmpty())
    }

    @Test
    fun `revertFields is usable even when nothing is currently forward-applied -- narrower gate than G6·A`() = runBlocking {
        // A row whose appliedFieldsJson is null (never forward-applied) still
        // has a backupTagBlob (row existence implies backup existence) -- a
        // manual field-level restore against it is a legitimate call, unlike
        // RevertOrchestrator's own NothingToRevert gate.
        seedSong(1L)
        seedEnrichmentRow(1L, backupBytes = "backup-only", appliedFieldsJson = null)
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged".toByteArray())

        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))

        assertTrue(outcome is FieldRevertOutcome.Reverted)
    }

    // Settled Ledger G2 [P2] dedup fold — [FieldRevertOrchestrator.revertFields]
    // no longer looks up the [SongEntity] itself (the caller now supplies
    // it, already-loaded), so "the song is missing from the library
    // entirely" is no longer a case THIS class can detect on its own —
    // that gate moved to the caller
    // ([com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.dispatchFieldRevert]'s
    // own `songDao.findSongById(songId) ?: return ... SONG_MISSING_MESSAGE`
    // leg, covered by `EnrichmentReviewViewModelAcceptTest`). The ONE
    // [FieldRevertOutcome.SongMissing] cause this class still owns is a
    // caller-supplied song with a null `mimeType` — covered below (was
    // previously covered, by coincidence, by the exact same assertion this
    // test used to make against a wholly-absent song row).
    @Test
    fun `revertFields fails closed when the caller-supplied song carries a null mimeType`() = runBlocking {
        seedEnrichmentRow(1L)
        val songWithNoMimeType = buildSong(1L).copy(mimeType = null)
        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), songWithNoMimeType)
        assertEquals(FieldRevertOutcome.SongMissing, outcome)
        assertTrue(tagWorker.capturedPfds.isEmpty())
    }

    @Test
    fun `revertFields surfaces a capture failure as WriteBackFailed(AbortedNoBackup) -- CaptureFailed no longer exists (P1-a)`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(1L)
        tagWorker.captureResult = TagWorkerClient.CaptureOutcome.Failed

        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))

        assertTrue(outcome is FieldRevertOutcome.WriteBackFailed)
        assertEquals(
            com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome.AbortedNoBackup,
            (outcome as FieldRevertOutcome.WriteBackFailed).outcome,
        )
        assertTrue("a failed capture must never reach the merge step", tagWorker.mergeCalls.isEmpty())
        assertTrue(tagWorker.writtenBlobs.isEmpty())
    }

    @Test
    fun `revertFields reports MergeFailed and NEVER dispatches a write when the merge fails`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(1L)
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Failed

        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))

        assertEquals(FieldRevertOutcome.MergeFailed, outcome)
        assertEquals(1, tagWorker.mergeCalls.size) // the merge WAS attempted
        assertTrue(
            "a failed merge must never fall back to an unmerged/partial write",
            tagWorker.writtenBlobs.isEmpty(),
        )
        // Nothing in Room either -- writeBack's own AbortedFieldMergeFailed
        // fires before step 3 (backup-commit).
        val row = db.enrichmentDao().findBySongId(1L)!!
        assertNull(row.lastRevertedAtMs)
    }

    @Test
    fun `revertFields reports MergeFailed on a worker crash during merge too`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(1L)
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.WorkerCrashed

        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))

        assertEquals(FieldRevertOutcome.MergeFailed, outcome)
        assertTrue(tagWorker.writtenBlobs.isEmpty())
    }

    @Test
    fun `revertFields surfaces WriteBackFailed when the sealed write motion itself aborts`() = runBlocking {
        seedSong(1L)
        seedEnrichmentRow(1L)
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged".toByteArray())
        tagWorker.writeResult = TagWorkerClient.WriteOutcome.Failed

        val outcome = fieldRevertOrchestrator.revertFields(1L, setOf(EnrichmentField.TITLE), parentUri, songUri(1L), buildSong(1L))

        assertTrue(outcome is FieldRevertOutcome.WriteBackFailed)
        // The row must NOT be stamp-reverted on a failed write.
        assertNull(db.enrichmentDao().findBySongId(1L)!!.lastRevertedAtMs)
    }
}

// =============================================================================
// Fakes — this project carries no mocking framework (verified against
// app/build.gradle.kts; see TagWorkerPort's own KDoc).
// =============================================================================

private class FieldRevertFakeTagWorkerPort(
    var captureResult: TagWorkerClient.CaptureOutcome = TagWorkerClient.CaptureOutcome.Success("captured-current-blob".toByteArray()),
    var writeResult: TagWorkerClient.WriteOutcome = TagWorkerClient.WriteOutcome.Success,
    var mergeResult: TagWorkerClient.MergeOutcome = TagWorkerClient.MergeOutcome.Success("merged-blob".toByteArray()),
) : TagWorkerPort {
    val capturedPfds = mutableListOf<ParcelFileDescriptor>()
    val writtenBlobs = mutableListOf<ByteArray>()
    val mergeCalls = mutableListOf<Triple<ByteArray, ByteArray, IntArray>>()

    override suspend fun captureCompleteTag(pfd: ParcelFileDescriptor): TagWorkerClient.CaptureOutcome {
        capturedPfds += pfd
        runCatching { pfd.close() } // mirrors TagWorkerClient's own unconditional close (jni.fd5)
        return captureResult
    }

    override suspend fun writeTag(pfd: ParcelFileDescriptor, blob: ByteArray): TagWorkerClient.WriteOutcome {
        writtenBlobs += blob
        runCatching { pfd.close() }
        return writeResult
    }

    override suspend fun mergeTagBlobs(
        currentBlob: ByteArray,
        backupBlob: ByteArray,
        fieldCodes: IntArray,
    ): TagWorkerClient.MergeOutcome {
        mergeCalls += Triple(currentBlob, backupBlob, fieldCodes)
        return mergeResult
    }
}

private class FieldRevertFakeDocumentWritePort(private val tempDir: File) : DocumentWritePort {
    private val files = mutableMapOf<String, File>()
    private var counter = 0

    fun registerFile(uri: Uri, file: File) {
        files[uri.toString()] = file
    }

    override suspend fun createAndCopy(
        parentDocumentUri: Uri,
        originalUri: Uri,
        originalDisplayName: String,
        mimeType: String,
    ): DocumentWritePort.TempDocument? {
        val original = files[originalUri.toString()] ?: return null
        val tempFile = File(tempDir, "${originalDisplayName}${SafDocumentWritePort.TEMP_SUFFIX}-${counter++}")
        original.copyTo(tempFile, overwrite = true)
        val tempUri = Uri.parse("content://fake/temp/${tempFile.name}")
        files[tempUri.toString()] = tempFile
        return DocumentWritePort.TempDocument(tempUri, originalDisplayName + SafDocumentWritePort.TEMP_SUFFIX)
    }

    // AW-N2 addition (SidecarArtWritePort's own primitive) -- unused by this
    // suite, which exercises the tag-write path only.
    override suspend fun createAndWrite(
        parentDocumentUri: Uri,
        displayName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri? = null

    override fun openForRead(uri: Uri): ParcelFileDescriptor? =
        files[uri.toString()]?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }

    override fun openForWrite(uri: Uri): ParcelFileDescriptor? =
        files[uri.toString()]?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_WRITE) }

    override fun reap(tempUri: Uri): Boolean = files.remove(tempUri.toString()) != null

    // Gate 2 "Kept Hand" (Shape B) — durability fsync; this suite doesn't
    // exercise the abort branch, so always-succeed.
    override fun fsync(uri: Uri): Boolean = true

    override fun swap(originalUri: Uri, tempUri: Uri, finalDisplayName: String): DocumentWritePort.SwapOutcome {
        val tempFile = files[tempUri.toString()] ?: return DocumentWritePort.SwapOutcome.OriginalUntouched
        files.remove(originalUri.toString())
        files.remove(tempUri.toString())
        files[originalUri.toString()] = tempFile
        return DocumentWritePort.SwapOutcome.Promoted(originalUri)
    }

    override suspend fun recoverOrphanedTemps(parentDocumentUris: List<Uri>): DocumentWritePort.RecoveryReport =
        DocumentWritePort.RecoveryReport(emptyList(), emptyList())

    // Unused by this suite -- SwapMarkerRecoveryTest exercises documentNamed
    // against SafDocumentWritePort's real listChildren-backed implementation.
    override suspend fun documentNamed(parentDocumentUri: Uri, displayName: String): DocumentWritePort.DocumentLookupResult =
        DocumentWritePort.DocumentLookupResult.Absent
}

private class FieldRevertFakeAudioPayloadWitness : AudioPayloadWitness {
    override suspend fun checksumOf(documentUri: Uri): String? = "checksum"
    override suspend fun verify(originalUri: Uri, tempUri: Uri): AudioPayloadWitness.Verdict =
        AudioPayloadWitness.Verdict.Equal
}

private class FieldRevertFakeLibraryReReadPort(var result: LibraryReReadPort.ReReadResult) : LibraryReReadPort {
    override suspend fun reReadAfterSwap(swappedDocumentUri: Uri): LibraryReReadPort.ReReadResult = result
}
