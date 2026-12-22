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
import com.voxmachinaaudio.player.data.enrichment.writeback.AudioPayloadWitness
import com.voxmachinaaudio.player.data.enrichment.writeback.DocumentWritePort
import com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort
import com.voxmachinaaudio.player.data.enrichment.writeback.SafDocumentWritePort
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWorkerPort
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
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
 * [RevertOrchestrator] — Rite of the Attested Identity, Gate 6 Phase A.
 * `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G6, §7
 * INV-3, INV-13, §11 G6 Phase A.
 *
 * Drives the REAL [TagWriteBackOrchestrator] (the sealed motion this class
 * wraps, unmodified) against fakes for its ports — same shape as
 * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestratorTest],
 * duplicated locally rather than shared because that suite's fakes are
 * file-private (Kotlin `private class` at file scope). A REAL in-memory Room
 * [AppDatabase] backs both `EnrichmentDao` and `SongDao`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RevertOrchestratorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var tagWorker: FakeTagWorkerPort
    private lateinit var documents: FakeDocumentWritePort
    private lateinit var reRead: FakeLibraryReReadPort
    private lateinit var writeBackOrchestrator: TagWriteBackOrchestrator
    private lateinit var revertOrchestrator: RevertOrchestrator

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

        tagWorker = FakeTagWorkerPort()
        documents = FakeDocumentWritePort(tempFolder.newFolder("saf"))
        reRead = FakeLibraryReReadPort(null) // default: re-read returns the SAME id (set per-test/song below)

        writeBackOrchestrator = TagWriteBackOrchestrator(
            tagWorkerPort = tagWorker,
            enrichmentDao = db.enrichmentDao(),
            loudnessMeasurementDao = db.loudnessMeasurementDao(),
            documentWritePort = documents,
            audioPayloadWitness = FakeAudioPayloadWitness(),
            libraryReReadPort = reRead,
            writeBackLock = WriteBackLock(),
            // INV-11 durable marker ledger -- real DataStore-backed store (this
            // suite asserts nothing about marker lifecycle; TagWriteBackOrchestratorTest
            // owns that coverage with an in-memory fake).
            pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            clock = { 77_000L },
        )
        revertOrchestrator = RevertOrchestrator(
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

    private fun seedSong(songId: Long, albumId: Long = 1L) {
        val entity = SongEntity(
            id = songId,
            title = "Title $songId",
            artist = "Artist",
            album = "Album",
            albumId = albumId,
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
        runBlocking { db.songDao().upsert(listOf(entity)) }
        val file = File(tempFolder.root, "song-$songId-current-bytes").apply { writeText("current-enriched-bytes-$songId") }
        documents.registerFile(songUri(songId), file)
    }

    private suspend fun seedEnrichmentRow(
        songId: Long,
        batchId: String? = null,
        appliedAtMs: Long? = 100L,
        backupBytes: String = "original-backup-bytes-$songId",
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
                appliedFieldsJson = if (appliedAtMs != null) """{"title":"enriched"}""" else null,
                appliedAtMs = appliedAtMs,
                batchId = batchId,
            ),
        )
    }

    // =========================================================================
    // revertTrack — restores the original blob, stamps lastRevertedAtMs,
    // clears the applied overlay (the revert-marking choice).
    // =========================================================================

    @Test
    fun `revertTrack dispatches the row's own backupTagBlob as the restore-write's intendedTagBlob`() = runBlocking {
        seedSong(songId = 1L)
        seedEnrichmentRow(songId = 1L, backupBytes = "the-original-tags")
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)

        val outcome = revertOrchestrator.revertTrack(1L, parentUri)

        assertTrue(outcome is RevertOutcome.Reverted)
        assertEquals("the-original-tags", String(tagWorker.writtenBlobs.single()))
    }

    @Test
    fun `revertTrack stamps lastRevertedAtMs and clears the applied overlay on success`() = runBlocking {
        seedSong(songId = 1L)
        seedEnrichmentRow(songId = 1L)
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)

        revertOrchestrator.revertTrack(1L, parentUri)

        val row = db.enrichmentDao().findBySongId(1L)!!
        assertEquals(99_000L, row.lastRevertedAtMs)
        assertNull("applied overlay cleared -- nothing currently applied post-revert", row.appliedFieldsJson)
        assertEquals(77_000L, row.appliedAtMs) // writeBack's own rebind: "a write landed", not an is-applied flag
    }

    // =========================================================================
    // Rite of the Settled Ledger, defect B parity fix — revertRow's own
    // documentUri derivation (mirrors FieldRevertOrchestrator's own suite).
    // This class ships DORMANT (class KDoc — zero production callers), but
    // gets the same fix rather than silently diverging from its live sibling.
    // =========================================================================

    @Test
    fun `Settled Ledger B parity - revertTrack on an MS-origin row derives the SAF child document URI, never dispatches content--media`() = runBlocking {
        val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic")
        val msSong = SongEntity(
            id = 7L,
            title = "Title 7",
            artist = "Artist",
            album = "Album",
            albumId = 1L,
            durationMs = 180_000L,
            uri = "content://media/external/audio/media/777",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "/storage/x/7",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            dateModified = 0L,
            mimeType = "audio/flac",
            fileName = "Track7.flac",
            fileSize = 40_000_000L,
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            treeAuthority = "com.android.externalstorage.documents",
            parentDocId = "primary:Music/Artist7",
        )
        runBlocking { db.songDao().upsert(listOf(msSong)) }
        seedEnrichmentRow(songId = 7L, backupBytes = "the-original-tags-7")
        reRead.result = LibraryReReadPort.ReReadResult.Found(7L)

        val expectedDocumentUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, "primary:Music/Artist7/Track7.flac")
        val msFile = File(tempFolder.root, "ms-7-current-bytes").apply { writeText("ms-current-enriched-bytes-7") }
        documents.registerFile(expectedDocumentUri, msFile)

        val outcome = revertOrchestrator.revertTrack(7L, treeUri)

        assertTrue(
            "the revert must reach Reverted — proof it wrote the CORRECTLY-DERIVED " +
                "SAF child document URI, not content://media (never registered here)",
            outcome is RevertOutcome.Reverted,
        )
        assertEquals("the-original-tags-7", String(tagWorker.writtenBlobs.single()))
    }

    @Test
    fun `Settled Ledger B parity - revertTrack on an MS-origin row with null coordinates fails closed, never blind-writes`() = runBlocking {
        val msSongNoCoords = SongEntity(
            id = 8L,
            title = "Title 8",
            artist = "Artist",
            album = "Album",
            albumId = 1L,
            durationMs = 180_000L,
            uri = "content://media/external/audio/media/888",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "/storage/x/8",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            dateModified = 0L,
            mimeType = "audio/flac",
            fileName = "Track8.flac",
            fileSize = 40_000_000L,
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            treeAuthority = null,
            parentDocId = null,
        )
        runBlocking { db.songDao().upsert(listOf(msSongNoCoords)) }
        seedEnrichmentRow(songId = 8L, backupBytes = "the-original-tags-8")

        val outcome = revertOrchestrator.revertTrack(8L, parentUri)

        assertEquals(
            "no (parentDocId, fileName) coordinates to derive a writable SAF document " +
                "URI -- this class's own outcome vocabulary has no dedicated derivation-failure " +
                "case, so it fails closed via the same SongMissing disposition its mimeType " +
                "null-guard already produces, never a blind write",
            RevertOutcome.SongMissing,
            outcome,
        )
        assertTrue("a fail-closed derivation must never reach the tag worker", tagWorker.capturedPfds.isEmpty())
    }

    /**
     * AW-N3 merge-readiness remediation (P0-1) defensive guard —
     * [EnrichmentEntity.backupTagBlob] is nullable: a sidecar-carrier ART
     * accept mints a minimal anchoring row with no text-tag backup
     * ([EnrichmentEntity.backupTagBlob] own KDoc). This class is a thin
     * wrapper over the tag-write motion and must never dispatch a tag write
     * with nothing to restore FROM — [RevertOrchestrator.revertTrack] on
     * such a row must fail closed as [RevertOutcome.NothingToRevert], never
     * crash or fabricate a blob.
     */
    @Test
    fun `P0-1 - revertTrack on a null-backupTagBlob row (sidecar-only anchor) returns NothingToRevert without dispatching a write`() = runBlocking {
        seedSong(songId = 1L)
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

        val outcome = revertOrchestrator.revertTrack(1L, parentUri)

        assertEquals(RevertOutcome.NothingToRevert, outcome)
        assertTrue("no write must ever be dispatched for a null-backup row", tagWorker.writtenBlobs.isEmpty())
    }

    // =========================================================================
    // P0-A (Veritas G6·A fold, Logis + Juris convergent): the "currently
    // applied" discriminator is appliedFieldsJson, NOT appliedAtMs (which is
    // re-stamped on every successful write INCLUDING this very revert). A
    // reverted row must be idempotent -- a SECOND revertTrack on the same
    // song reports NothingToRevert, never silently re-running the restore.
    // =========================================================================

    @Test
    fun `P0-A a reverted row is idempotent -- a second revertTrack reports NothingToRevert, never re-runs the restore`() = runBlocking {
        seedSong(songId = 1L)
        seedEnrichmentRow(songId = 1L)
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)

        val first = revertOrchestrator.revertTrack(1L, parentUri)
        assertTrue(first is RevertOutcome.Reverted)
        assertEquals(1, tagWorker.writtenBlobs.size) // the ONE restore-write

        val second = revertOrchestrator.revertTrack(1L, parentUri)

        assertEquals(RevertOutcome.NothingToRevert, second)
        assertEquals("a second revert must NEVER dispatch another write", 1, tagWorker.writtenBlobs.size)
    }

    @Test
    fun `P0-A a reverted row is excluded from allApplied and countApplied even though appliedAtMs is fresh`() = runBlocking {
        seedSong(songId = 1L)
        seedEnrichmentRow(songId = 1L)
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)

        revertOrchestrator.revertTrack(1L, parentUri)

        val row = db.enrichmentDao().findBySongId(1L)!!
        assertNull(row.appliedFieldsJson)
        assertEquals(77_000L, row.appliedAtMs) // fresh -- proves the predicate must NOT be appliedAtMs
        assertTrue("appliedAtMs alone would wrongly include this row", db.enrichmentDao().allApplied().isEmpty())
        assertEquals(0, db.enrichmentDao().countApplied())
        assertTrue(db.enrichmentDao().appliedHistory().first().isEmpty())
    }

    @Test
    fun `revertTrack with nothing currently applied is a no-op, never dispatches a write`() = runBlocking {
        seedSong(songId = 1L)
        seedEnrichmentRow(songId = 1L, appliedAtMs = null) // backup only, never applied

        val outcome = revertOrchestrator.revertTrack(1L, parentUri)

        assertEquals(RevertOutcome.NothingToRevert, outcome)
        assertTrue(tagWorker.capturedPfds.isEmpty())
    }

    @Test
    fun `revertTrack with no enrichment row at all is a no-op`() = runBlocking {
        seedSong(songId = 1L)
        val outcome = revertOrchestrator.revertTrack(1L, parentUri)
        assertEquals(RevertOutcome.NothingToRevert, outcome)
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
    fun `revertTrack reports NothingToRevert and writes nothing when the backup read finds nothing`() = runBlocking {
        seedSong(songId = 1L)
        seedEnrichmentRow(songId = 1L)
        val before = db.rawEnrichment(1L)
        val dao = object : EnrichmentDao by db.enrichmentDao() {
            override suspend fun readBackupTagBlob(songId: Long): ByteArray? = null
        }
        val orchestrator = RevertOrchestrator(dao, db.songDao(), writeBackOrchestrator, clock = { 99_000L })

        assertEquals(RevertOutcome.NothingToRevert, orchestrator.revertTrack(1L, parentUri))
        assertTrue(tagWorker.writtenBlobs.isEmpty())
        assertEquals(before, db.rawEnrichment(1L))
    }

    @Test
    fun `revertTrack fails closed when the song is missing from the library`() = runBlocking {
        // No seedSong -- the enrichment row survives but the song is gone.
        seedEnrichmentRow(songId = 1L)
        val outcome = revertOrchestrator.revertTrack(1L, parentUri)
        assertEquals(RevertOutcome.SongMissing, outcome)
        assertTrue(tagWorker.capturedPfds.isEmpty())
    }

    // =========================================================================
    // INV-13 inherited: the re-read/re-key path fires exactly as it does for
    // a forward apply -- a revert that skipped it would be "does nothing".
    // =========================================================================

    @Test
    fun `re-read re-key is inherited -- a revert that re-keys the song is reflected in the outcome and the row's new id`() = runBlocking {
        seedSong(songId = 1L)
        seedEnrichmentRow(songId = 1L)
        reRead.result = LibraryReReadPort.ReReadResult.Found(500L) // observed a DIFFERENT id post-restore

        val outcome = revertOrchestrator.revertTrack(1L, parentUri)

        assertTrue(outcome is RevertOutcome.Reverted)
        assertEquals(500L, (outcome as RevertOutcome.Reverted).outcome.songId)
        // The row itself moved with it -- stampReverted targeted the OBSERVED id.
        assertNull(db.enrichmentDao().findBySongId(1L))
        assertEquals(99_000L, db.enrichmentDao().findBySongId(500L)!!.lastRevertedAtMs)
    }

    // =========================================================================
    // revertBatch -- reverts ONLY rows sharing the batchId, never siblings.
    // =========================================================================

    @Test
    fun `revertBatch reverts only rows sharing that batchId, siblings under a different batch are untouched`() = runBlocking {
        seedSong(songId = 1L)
        seedSong(songId = 2L)
        seedSong(songId = 3L)
        seedEnrichmentRow(songId = 1L, batchId = "batch-A")
        seedEnrichmentRow(songId = 2L, batchId = "batch-A")
        seedEnrichmentRow(songId = 3L, batchId = "batch-B")
        reRead.perSongResult = { songId -> LibraryReReadPort.ReReadResult.Found(songId) }

        val result = revertOrchestrator.revertBatch("batch-A") { parentUri }

        assertEquals(setOf(1L, 2L), result.reverted.keys)
        assertTrue(result.skipped.isEmpty())
        assertTrue(result.failed.isEmpty())

        // Sibling under batch-B was never touched.
        val untouched = db.enrichmentDao().findBySongId(3L)!!
        assertNull(untouched.lastRevertedAtMs)
        assertEquals("""{"title":"enriched"}""", untouched.appliedFieldsJson)
    }

    // =========================================================================
    // revertAlbum -- resolves membership via SongDao.songIdsByAlbum.
    // =========================================================================

    @Test
    fun `revertAlbum reverts every applied row in the album, leaves other albums untouched`() = runBlocking {
        seedSong(songId = 1L, albumId = 10L)
        seedSong(songId = 2L, albumId = 10L)
        seedSong(songId = 3L, albumId = 20L)
        seedEnrichmentRow(songId = 1L)
        seedEnrichmentRow(songId = 2L)
        seedEnrichmentRow(songId = 3L)
        reRead.perSongResult = { songId -> LibraryReReadPort.ReReadResult.Found(songId) }

        val result = revertOrchestrator.revertAlbum(10L) { parentUri }

        assertEquals(setOf(1L, 2L), result.reverted.keys)
        val otherAlbum = db.enrichmentDao().findBySongId(3L)!!
        assertNull(otherAlbum.lastRevertedAtMs)
    }

    // =========================================================================
    // revertAll -- every currently-applied row, library-wide.
    // =========================================================================

    @Test
    fun `revertAll reverts every currently-applied row and skips backup-only rows`() = runBlocking {
        seedSong(songId = 1L)
        seedSong(songId = 2L)
        seedEnrichmentRow(songId = 1L, appliedAtMs = 100L)
        seedEnrichmentRow(songId = 2L, appliedAtMs = null) // backup only -- allApplied() excludes it
        reRead.perSongResult = { songId -> LibraryReReadPort.ReReadResult.Found(songId) }

        val result = revertOrchestrator.revertAll { parentUri }

        assertEquals(setOf(1L), result.reverted.keys)
        assertTrue(result.skipped.isEmpty()) // allApplied() never enumerated song 2 at all
    }
}

// =============================================================================
// Fakes -- duplicated from TagWriteBackOrchestratorTest's own (file-private,
// not shared) shapes; this project carries no mocking framework.
// =============================================================================

private class FakeTagWorkerPort(
    var captureResult: TagWorkerClient.CaptureOutcome = TagWorkerClient.CaptureOutcome.Success("backup-blob".toByteArray()),
    var writeResult: TagWorkerClient.WriteOutcome = TagWorkerClient.WriteOutcome.Success,
) : TagWorkerPort {
    val capturedPfds = mutableListOf<ParcelFileDescriptor>()
    val writtenBlobs = mutableListOf<ByteArray>()

    override suspend fun captureCompleteTag(pfd: ParcelFileDescriptor): TagWorkerClient.CaptureOutcome {
        capturedPfds += pfd
        runCatching { pfd.close() }
        return captureResult
    }

    override suspend fun writeTag(pfd: ParcelFileDescriptor, blob: ByteArray): TagWorkerClient.WriteOutcome {
        writtenBlobs += blob
        runCatching { pfd.close() }
        return writeResult
    }

    // Gate 6 Phase B — RevertOrchestrator (G6·A, whole-blob revert) never
    // calls this; FieldRevertOrchestratorTest exercises the real thing.
    override suspend fun mergeTagBlobs(
        currentBlob: ByteArray,
        backupBlob: ByteArray,
        fieldCodes: IntArray,
    ): TagWorkerClient.MergeOutcome = TagWorkerClient.MergeOutcome.Failed
}

private class FakeDocumentWritePort(private val tempDir: File) : DocumentWritePort {
    private val files = mutableMapOf<String, File>()
    val reapedUris = mutableListOf<Uri>()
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

    override fun reap(tempUri: Uri): Boolean {
        reapedUris += tempUri
        return files.remove(tempUri.toString()) != null
    }

    // Gate 2 "Kept Hand" (Shape B) — durability fsync; this suite doesn't
    // exercise the abort branch, so always-succeed.
    override fun fsync(uri: Uri): Boolean = true

    override fun swap(originalUri: Uri, tempUri: Uri, finalDisplayName: String): DocumentWritePort.SwapOutcome {
        val tempFile = files[tempUri.toString()] ?: return DocumentWritePort.SwapOutcome.OriginalUntouched
        files.remove(originalUri.toString())
        files.remove(tempUri.toString())
        // Swap keeps serving the ORIGINAL uri's identity (this fake's SAF
        // provider never rekeys the docId) -- the orchestrator's own step 7
        // re-read is what may still observe a NEW songId regardless.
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

private class FakeAudioPayloadWitness(
    var verdict: AudioPayloadWitness.Verdict = AudioPayloadWitness.Verdict.Equal,
) : AudioPayloadWitness {
    override suspend fun checksumOf(documentUri: Uri): String? =
        if (verdict == AudioPayloadWitness.Verdict.Unavailable) null else "checksum"

    override suspend fun verify(originalUri: Uri, tempUri: Uri): AudioPayloadWitness.Verdict = verdict
}

private class FakeLibraryReReadPort(
    var result: LibraryReReadPort.ReReadResult?,
) : LibraryReReadPort {
    /** Per-song override -- [RevertOrchestratorTest]'s multi-row scopes need
     *  each reverted song to re-key to ITSELF (or another controlled id),
     *  not one single shared [result]. When set, takes precedence; falls
     *  back to [result] otherwise. The swapped uri's fake identity ALWAYS
     *  carries the original songId's own document path in this fake (see
     *  [FakeDocumentWritePort.swap]), so the test can still address it by
     *  the pre-write songId here. */
    var perSongResult: ((Long) -> LibraryReReadPort.ReReadResult)? = null

    override suspend fun reReadAfterSwap(swappedDocumentUri: Uri): LibraryReReadPort.ReReadResult {
        perSongResult?.let { resolver ->
            val songId = swappedDocumentUri.toString().substringAfterLast("/").toLongOrNull()
            if (songId != null) return resolver(songId)
        }
        return result ?: LibraryReReadPort.ReReadResult.NotFound
    }
}
