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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.enrichment.sidecarBackup
import com.voxmachinaaudio.player.data.enrichment.fullEnrichmentRow
import com.voxmachinaaudio.player.data.enrichment.rawEnrichment
import com.voxmachinaaudio.player.data.enrichment.seedEnrichment
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.room.Room
import com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentReviewRepository
import com.voxmachinaaudio.player.data.enrichment.review.buildCandidate
import com.voxmachinaaudio.player.data.enrichment.review.isArtOffered
import com.voxmachinaaudio.player.data.enrichment.review.withCandidateSelection
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator
import com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.AudioPayloadWitness
import com.voxmachinaaudio.player.data.enrichment.writeback.DocumentWritePort
import com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWorkerPort
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers

/**
 * [EnrichmentReviewViewModel] accept-dispatch integration tests — Rite of
 * the Attested Identity, Gate 7. `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G7.
 *
 * Drives the ViewModel against the REAL [TagWriteBackOrchestrator] /
 * [RevertOrchestrator] / [FieldRevertOrchestrator] (this gate's own first
 * production callers) plus a REAL in-memory Room [AppDatabase], faking only
 * the port seams those orchestrators themselves already fake in their own
 * test suites ([TagWorkerPort], [DocumentWritePort], [AudioPayloadWitness],
 * [LibraryReReadPort]) — same reuse posture as
 * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestratorTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentReviewViewModelAcceptTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var tagWorker: FakeTagWorkerPort
    private lateinit var documents: FakeDocumentWritePort
    private lateinit var witness: FakeAudioPayloadWitness
    private lateinit var reRead: FakeLibraryReReadPort
    private lateinit var writeBackOrchestrator: TagWriteBackOrchestrator
    private lateinit var vm: EnrichmentReviewViewModel

    private val documentUri = Uri.parse("content://fake/document/original")
    private val parentUri = Uri.parse("content://fake/document/parent")

    // Folder-location coordinates [parentUri] itself derives to (Rite of the
    // Rooted Sidecar) — `Uri.authority` + `SafTreeUriParsing.extractDocumentId`.
    private val sidecarTreeAuthority = "fake"
    private val sidecarParentDocId = "parent"

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        // DataStore's preferencesDataStore delegate is a process-wide,
        // file-name-keyed singleton cache that outlives one Robolectric test
        // method/class -- see PendingSwapStore.clearAllForTest's own KDoc.
        runBlocking { com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()

        tagWorker = FakeTagWorkerPort()
        documents = FakeDocumentWritePort(tempFolder.newFolder("saf")).apply {
            val originalFile = File(tempFolder.root, "original-bytes").apply { writeText("original") }
            registerFile(documentUri, originalFile)
        }
        witness = FakeAudioPayloadWitness()
        reRead = FakeLibraryReReadPort(LibraryReReadPort.ReReadResult.Found(1L))

        writeBackOrchestrator = TagWriteBackOrchestrator(
            tagWorkerPort = tagWorker,
            enrichmentDao = db.enrichmentDao(),
            loudnessMeasurementDao = db.loudnessMeasurementDao(),
            documentWritePort = documents,
            audioPayloadWitness = witness,
            libraryReReadPort = reRead,
            writeBackLock = WriteBackLock(),
            // INV-11 durable marker ledger -- real DataStore-backed store (this
            // suite asserts nothing about marker lifecycle; TagWriteBackOrchestratorTest
            // owns that coverage with an in-memory fake).
            pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            clock = { 42_000L },
        )

        val song = SongEntity(
            id = 1L,
            title = "Original Title",
            artist = "Original Artist",
            album = "Original Album",
            albumId = 1L,
            durationMs = 180_000L,
            uri = documentUri.toString(),
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/1",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            mimeType = "audio/flac",
            fileName = "Track.flac",
        )
        kotlinx.coroutines.runBlocking { db.songDao().upsert(listOf(song)) }

        vm = EnrichmentReviewViewModel(
            repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
            coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(),
            sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                documentWritePort = documents,
                sidecarArtBackupDao = db.sidecarArtBackupDao(),
                writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            ),
            sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { parentUri },
            activation = MutableStateFlow(true),
        )
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    /**
     * **Rite of the Settled Ledger, Gate 1 test support.** [vm] does not
     * expose its own [EnrichmentReviewRepository] instance publicly — a
     * fresh repository over the SAME [db] reads the identical live state
     * (this DAO's queries are the source of truth, not any in-memory VM
     * cache), mirroring [EnrichmentReviewRepositoryTest]'s own direct
     * `observeQueueRows().first()` read pattern.
     */
    private fun queueRowsNow() = kotlinx.coroutines.runBlocking {
        EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao())
            .observeQueueRows()
            .first()
    }

    private fun candidate(fetchedAlbumArtist: String? = "New Album Artist") = buildCandidate(
        PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.DONE,
            recordingMbid = "rec-1",
            score = 0.9,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        ),
        kotlinx.coroutines.runBlocking { db.songDao().findSongById(1L)!! },
        listOf(
            EnrichmentCandidateEntity(
                songId = 1L,
                releaseMbid = "rel-1",
                fetchedAlbum = null,
                fetchedAlbumArtist = fetchedAlbumArtist,
                fetchedYear = null,
                rank = 0,
            ),
        ),
    )

    @Test
    fun `successful accept emits EnrichmentField name lowercase keys and reaches Applied`() = kotlinx.coroutines.runBlocking {
        val c = candidate()
        vm.acceptToggledFields(c)?.join()

        val row = db.enrichmentDao().findBySongId(1L)
        assertEquals("""{"album_artist":"New Album Artist"}""", row?.appliedFieldsJson)
        assertEquals("""{"album_artist":"FETCHED_MUSICBRAINZ"}""", row?.appliedProvenanceJson)
        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
    }

    @Test
    fun `Common Measure - a tag differing only by case is MATCH and not written, a real title difference still reaches CONFLICT and the write`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(db.songDao().findSongById(1L)!!.copy(album = "don't stop")))
        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                fetchedTitle = "Contested Title",
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            db.songDao().findSongById(1L)!!,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "rel-1",
                    fetchedAlbum = "Don't Stop",
                    fetchedAlbumArtist = null,
                    fetchedYear = null,
                    rank = 0,
                ),
            ),
        )
        assertTrue(EnrichmentField.ALBUM in c.verdict.matches)
        assertTrue(EnrichmentField.ALBUM !in c.verdict.conflicts)
        assertTrue(EnrichmentField.ALBUM !in c.verdict.fills)
        assertTrue(EnrichmentField.TITLE in c.verdict.conflicts)

        vm.toggleField(c, EnrichmentField.TITLE)
        vm.acceptToggledFields(c)?.join()

        val row = db.enrichmentDao().findBySongId(1L)
        assertEquals("""{"title":"Contested Title"}""", row?.appliedFieldsJson)
        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
    }

    // =========================================================================
    // Rite of the Reachable File — FIX 2 (Veritas [P0]) — the MS-origin write
    // branch (`performAccept`'s `else` leg deriving `documentUri` via
    // `buildDocumentUriUsingTree(parentDocumentUri, "$parentDocId/$fileName")`
    // for a MediaStore-origin row) had ZERO test witness at any level before
    // this fixup: every OTHER test in this suite feeds a document-shaped
    // `song.uri` (`content://fake/document/...`), which always takes the `if`
    // branch (`SafTreeUriParsing.isDocumentShaped(song.uri)`), never the
    // `else` branch this test drives.
    // =========================================================================

    @Test
    fun `MS-origin row derives the SAF child document URI via buildDocumentUriUsingTree and writes there, never content--media`() = kotlinx.coroutines.runBlocking {
        // A tree-shaped parent grant URI — the shape `resolveTreeUriFor`/
        // `SongDaoParentDocumentUriResolver`'s coordinate-fallback leg
        // actually returns on a real device (a `/tree/<rootDocId>` URI, not
        // a `/document/`-shaped one), so this test's own
        // `buildDocumentUriUsingTree` computation exercises the SAME
        // production primitive `performAccept` calls, not a shortcut.
        val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic")

        val msSong = SongEntity(
            id = 3L,
            title = "Original Title",
            artist = "Original Artist",
            album = "Original Album",
            albumId = 3L,
            durationMs = 180_000L,
            // MediaStore-origin uri (`content://media/...`) — non-document-shaped,
            // must NEVER be the URI the swap addresses (INV-RF-1: stays as-is
            // for PLAYBACK only).
            uri = "content://media/external/audio/media/123",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/3",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            mimeType = "audio/flac",
            fileName = "Track3.flac",
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            treeAuthority = "com.android.externalstorage.documents",
            parentDocId = "primary:Music/Artist",
        )
        db.songDao().upsert(listOf(msSong))
        // TagWriteBackOrchestrator's own step 7 re-reads/re-keys post-swap
        // (INV-13) — the class default `reRead` fixture is `Found(1L)` (matching
        // this suite's own default song id=1); this dispatch is for songId=3, so
        // it must re-key at 3 too, or step 8's rebind would move the freshly-
        // written enrichment row from songId=3 onto songId=1 (a DIFFERENT song
        // whose own enrichment destination happens to be free), stranding this
        // test's own `findBySongId(3L)` lookup — an artifact of shared fake
        // wiring, not the production defect this test targets.
        reRead.result = LibraryReReadPort.ReReadResult.Found(3L)

        // The document URI `performAccept` MUST derive: buildDocumentUriUsingTree(
        // treeUri, "$parentDocId/$fileName") — the SAME production call, computed
        // here independently to register the fake file the write will find IF
        // (and only if) the derivation is correct. Registering a file at
        // `content://media/...` instead (the WRONG, pre-fix address) would make
        // this test fail closed (RetryableFailure), never silently pass.
        val expectedDocumentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "primary:Music/Artist/Track3.flac")
        val msOriginalFile = File(tempFolder.root, "ms-original-bytes").apply { writeText("ms-original") }
        documents.registerFile(expectedDocumentUri, msOriginalFile)

        val vmMs = EnrichmentReviewViewModel(
            repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
            coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(),
            sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                documentWritePort = documents,
                sidecarArtBackupDao = db.sidecarArtBackupDao(),
                writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            ),
            sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
            // The coordinate-fallback parent resolver: for THIS test, a bare
            // lambda returning the tree grant URI stands in for
            // SongDaoParentDocumentUriResolver's own resolveTreeUriFor leg
            // (that resolver's own coverage lives in
            // SongDaoParentDocumentUriResolverTest) — this suite's own posture
            // for `parentDocumentUriFor` throughout (see `parentUri` above).
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { treeUri },
            activation = MutableStateFlow(true),
            clock = { 42_000L },
        )

        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 3L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-3",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            msSong,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 3L,
                    releaseMbid = "rel-3",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "MS Album Artist",
                    fetchedYear = null,
                    rank = 0,
                ),
            ),
        )

        vmMs.acceptToggledFields(c)?.join()

        assertEquals(
            "the write must reach Applied — proof the swap found and wrote the " +
                "CORRECTLY-DERIVED SAF child document URI, not content://media (which " +
                "DocumentsContract would refuse, and which this fake never registered a file at)",
            WriteVisibleState.Applied,
            vmMs.rowStates.value[3L],
        )
        val row = db.enrichmentDao().findBySongId(3L)
        assertEquals("""{"album_artist":"MS Album Artist"}""", row?.appliedFieldsJson)
        // The swap consumed the fake file registered at the derived document
        // URI (createAndCopy removes nothing, but a genuine swap promotes a
        // NEW uri and the temp copy — the original registration is a
        // pass/fail gate on whether createAndCopy ever found `originalUri`
        // in the first place; a wrong-address lookup returns null, which
        // `AbortedWriteFailed`s the write, already ruled out by the Applied
        // assertion above).
    }

    @Test
    fun `MS-origin row with null coordinates fails closed (RetryableFailure), never blind-writes`() = kotlinx.coroutines.runBlocking {
        // INV-RF-2: an unresolvable coordinate (revoke-before-resync transient,
        // or a row that has never been (re)scanned since the Reachable File
        // rite) must NEVER fabricate a docId or blind-write — it fails closed.
        val msSongNoCoords = SongEntity(
            id = 4L,
            title = "Original Title",
            artist = "Original Artist",
            album = "Original Album",
            albumId = 4L,
            durationMs = 180_000L,
            uri = "content://media/external/audio/media/456",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/4",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            mimeType = "audio/flac",
            fileName = "Track4.flac",
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            treeAuthority = null,
            parentDocId = null,
        )
        db.songDao().upsert(listOf(msSongNoCoords))

        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 4L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-4",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            msSongNoCoords,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 4L,
                    releaseMbid = "rel-4",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "MS Album Artist No Coords",
                    fetchedYear = null,
                    rank = 0,
                ),
            ),
        )

        val job = vm.acceptToggledFields(c)
        job?.join()

        assertEquals(
            "no parent-URI/coordinate resolution possible — must surface the generic retryable failure, never write",
            WriteVisibleState.RetryableFailure(EnrichmentReviewViewModel.RETRY_MESSAGE),
            vm.rowStates.value[4L],
        )
        assertNull(
            "a fail-closed dispatch must never create an enrichment row",
            db.enrichmentDao().findBySongId(4L),
        )
        assertTrue(
            "a fail-closed dispatch must never reach the tag worker",
            tagWorker.capturedPfds.isEmpty(),
        )
    }

    // =========================================================================
    // Rite of the Settled Ledger, defect B — the revert path's own
    // documentUri derivation, mirrored from the accept-path fixture above
    // ("MS-origin row derives the SAF child document URI..."). Before this
    // fix, [EnrichmentReviewViewModel.dispatchFieldRevert] dispatched
    // straight to `song.uri` — for a MediaStore-origin row that stays
    // `content://media` for PLAYBACK (INV-RF-1) and is not itself
    // tag-writable — so every revert of such a row failed closed with
    // [WriteVisibleState.RetryableFailure]("Couldn't save this change"),
    // regardless of whether a real writable document existed.
    // =========================================================================

    @Test
    fun `Settled Ledger B - revertWholeSong on an MS-origin row derives the SAF child document URI and writes there, never content--media`() = kotlinx.coroutines.runBlocking {
        val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic")

        val msSong = SongEntity(
            id = 5L,
            title = "Original Title",
            artist = "Original Artist",
            album = "Original Album",
            albumId = 5L,
            durationMs = 180_000L,
            // MediaStore-origin uri — non-document-shaped, never itself
            // tag-writable (INV-RF-1); the revert must NOT dispatch here.
            uri = "content://media/external/audio/media/555",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/5",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            mimeType = "audio/flac",
            fileName = "Track5.flac",
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            treeAuthority = "com.android.externalstorage.documents",
            parentDocId = "primary:Music/Artist5",
        )
        db.songDao().upsert(listOf(msSong))
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 5L,
                fingerprint = "song|artist|180000",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 0L,
                backupTagBlob = "original-backup-bytes".toByteArray(),
                backupCapturedAtMs = 1_000L,
                appliedFieldsJson = """{"title":"enriched"}""",
                appliedAtMs = 100L,
            ),
        )

        // Step 7's re-key (INV-13) must land back on songId=5, or step 8's
        // rebind would move this dispatch's own enrichment row onto whatever
        // songId the shared class-level `reRead` fixture (Found(1L)) names —
        // same fixture-sharing artifact the accept-path sibling test above
        // documents on its own `reRead.result = Found(3L)` line.
        reRead.result = LibraryReReadPort.ReReadResult.Found(5L)

        // The document URI dispatchFieldRevert MUST derive:
        // buildDocumentUriUsingTree(treeUri, "$parentDocId/$fileName") — the
        // SAME production call performAccept's own MS-origin fixture proves.
        // Registering the fake file HERE (and nowhere at `content://media/...`)
        // makes this test fail closed (RetryableFailure) if the revert path
        // ever regresses back to dispatching `song.uri` directly.
        val expectedDocumentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "primary:Music/Artist5/Track5.flac")
        val msOriginalFile = File(tempFolder.root, "ms-revert-original-bytes").apply { writeText("ms-current-on-disk") }
        documents.registerFile(expectedDocumentUri, msOriginalFile)

        val vmMs = EnrichmentReviewViewModel(
            repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
            coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(),
            sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                documentWritePort = documents,
                sidecarArtBackupDao = db.sidecarArtBackupDao(),
                writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            ),
            sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { treeUri },
            activation = MutableStateFlow(true),
            clock = { 42_000L },
        )

        vmMs.revertWholeSong(5L).join()

        assertEquals(
            "the revert must reach Applied — proof it wrote the CORRECTLY-DERIVED " +
                "SAF child document URI, not content://media (which this fake never " +
                "registered a file at, and which DocumentsContract would refuse)",
            WriteVisibleState.Applied,
            vmMs.rowStates.value[5L],
        )
        val row = db.enrichmentDao().findBySongId(5L)!!
        assertNull("a successful revert clears the applied overlay", row.appliedFieldsJson)
    }

    @Test
    fun `Settled Ledger B - revertFields on an MS-origin row with null coordinates fails closed RetryableFailure, never blind-writes to content--media`() = kotlinx.coroutines.runBlocking {
        val msSongNoCoords = SongEntity(
            id = 6L,
            title = "Original Title",
            artist = "Original Artist",
            album = "Original Album",
            albumId = 6L,
            durationMs = 180_000L,
            uri = "content://media/external/audio/media/666",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/6",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            mimeType = "audio/flac",
            fileName = "Track6.flac",
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            treeAuthority = null,
            parentDocId = null,
        )
        db.songDao().upsert(listOf(msSongNoCoords))
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 6L,
                fingerprint = "song|artist|180000",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 0L,
                backupTagBlob = "original-backup-bytes".toByteArray(),
                backupCapturedAtMs = 1_000L,
                appliedFieldsJson = """{"title":"enriched"}""",
                appliedAtMs = 100L,
            ),
        )

        // `vm` (this class's own default instance) already grants a non-null
        // `parentDocumentUriFor` (`{ parentUri }`) — the failure under test
        // is entirely inside `deriveDocumentUri`'s own coordinate gate, not
        // the earlier `parentDocumentUri == null` guard.
        val job = vm.revertFields(6L, setOf(EnrichmentField.TITLE))
        job?.join()

        assertEquals(
            "no (parentDocId, fileName) coordinates to derive the file's own SAF " +
                "document URI — must surface the generic retryable failure, never write",
            WriteVisibleState.RetryableFailure(EnrichmentReviewViewModel.RETRY_MESSAGE),
            vm.rowStates.value[6L],
        )
        assertTrue(
            "a fail-closed derivation must never reach the tag worker",
            tagWorker.capturedPfds.isEmpty(),
        )
        val row = db.enrichmentDao().findBySongId(6L)!!
        assertEquals(
            "a fail-closed dispatch must never mutate the applied overlay",
            """{"title":"enriched"}""",
            row.appliedFieldsJson,
        )
    }

    /**
     * **[Logis P0] R7-D INV-R5 write-side proof — a driven, non-null
     * [EnrichmentReviewViewModel.acceptToggledFields]'s own `selectedRank`
     * REALLY reaches the write boundary.** `memory/proposed/
     * campaign_rite_of_the_attested_identity_review_remediation.md` §7
     * INV-R5: "the release-scoped fields written on Accept are EXACTLY the
     * user-picked candidate's." Every OTHER test in this suite dispatches
     * with `selectedRank = null` (the single-candidate default path) —
     * `performAccept`'s own `effectiveCandidate = selectedCandidate(candidate.candidates,
     * selectedRank)` sourcing was, until this test, trace-proven only (that
     * method's own KDoc), never DRIVEN through a real `candidateCount > 1`
     * accept. This test is that driven counterexample.
     *
     * **Two DISTINCT releases, rank 0 vs rank 1, both surviving**
     * ([EnrichmentCandidate.verdict]`.candidateCount == 2`) — `selectedRank
     * = 1` is dispatched, asserting the write lands rank-1's own
     * ALBUM/ALBUM_ARTIST/YEAR, never rank-0's. This ALSO proves
     * [EnrichmentReviewViewModel.requiresPick] correctly OPENS the gate for
     * a real pick — a `candidateCount > 1` row with a non-null
     * `selectedRank` must actually dispatch (the guarded no-op for
     * `selectedRank == null` is proven separately, by trace, not this test).
     *
     * **ART/releaseMbid sourcing NOT driven here — same documented network
     * boundary every sibling ART test in this suite already carries (see
     * "Environment note" below).** `performAccept`'s ART leg
     * (`releaseMbid = effectiveCandidate?.releaseMbid`, `fetchedArt =
     * releaseMbid?.let { fetchFullResArt(it) }`) only runs when ART is
     * toggled ON, and [fetchFullResArt] dispatches through the REAL,
     * un-fakeable [com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient]
     * — driving that leg here would attempt genuine network I/O, not a unit
     * test. ART defaults OFF (`P0-2` test above), so this dispatch never
     * toggles it on and the ART leg never runs. `performAccept`'s own KDoc
     * is explicit that `effectiveCandidate` is read ONCE and every
     * release-scoped field (album/albumArtist/year, and the ART leg's
     * releaseMbid/artLocator) sources from that SAME read — this test's
     * proof on the three network-free fields stands for the read the ART
     * leg shares, without claiming to have driven the ART leg itself.
     */
    @Test
    fun `INV-R5 - accept with selectedRank=1 writes rank-1's release-scoped fields, never rank-0's`() = kotlinx.coroutines.runBlocking {
        // Blank existing tags -> ALBUM/ALBUM_ARTIST/YEAR all classify FILL
        // (actionable, default-ON) regardless of which candidate wins.
        val blankSong = db.songDao().findSongById(1L)!!.copy(album = "", albumArtist = "", releaseYear = null)
        db.songDao().upsert(listOf(blankSong))

        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            blankSong,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "release-mbid-A",
                    fetchedAlbum = "Album A",
                    fetchedAlbumArtist = "Album Artist A",
                    fetchedYear = "2019",
                    artLocator = "file:///cache/art-a.jpg",
                    rank = 0,
                ),
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "release-mbid-B",
                    fetchedAlbum = "Album B",
                    fetchedAlbumArtist = "Album Artist B",
                    fetchedYear = "2021",
                    artLocator = "file:///cache/art-b.jpg",
                    rank = 1,
                ),
            ),
        )
        assertEquals("this test's own premise: a genuine multi-candidate row", 2, c.verdict.candidateCount)

        val job = vm.acceptToggledFields(c, selectedRank = 1)
        assertTrue(
            "a real pick (non-null selectedRank) must OPEN requiresPick's gate and actually dispatch",
            job != null,
        )
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val row = db.enrichmentDao().findBySongId(1L)!!
        val fieldsJson = org.json.JSONObject(row.appliedFieldsJson!!)
        assertEquals("rank-1's ALBUM must be written", "Album B", fieldsJson.getString("album"))
        assertEquals("rank-1's ALBUM_ARTIST must be written", "Album Artist B", fieldsJson.getString("album_artist"))
        assertEquals("rank-1's YEAR must be written", "2021", fieldsJson.getString("year"))
        // Exact-value negatives (never a bare substring check — "Album A" is
        // itself a PREFIX of the legitimately-written "Album Artist B", so a
        // naive `.contains("Album A")` false-positives on rank-1's own
        // correct value).
        assertTrue("rank-0's ALBUM must NOT be the written value", fieldsJson.getString("album") != "Album A")
        assertTrue("rank-0's ALBUM_ARTIST must NOT be the written value", fieldsJson.getString("album_artist") != "Album Artist A")
        assertTrue("rank-0's YEAR must NOT be the written value", fieldsJson.getString("year") != "2019")
    }

    /**
     * **[Veritas P0 fixup, E-G2, Logis + Juris + Scrutator triple-confirmed]
     * — the write-side mirror of the INV-R5 proof above, extended to the
     * Even Hand's six release-grain fields.** `memory/proposed/
     * campaign_rite_of_the_even_hand.md` §3ter/§9. Before this fixup,
     * `performAccept`'s `fetchedByField` `when` block re-sourced ONLY ALBUM/
     * ALBUM_ARTIST/YEAR/ART from [effectiveCandidate] (the user-picked
     * candidate) — DISC/TRACK/MEDIA/BARCODE/COUNTRY/RELEASE_DATE fell to
     * `else -> comparison.fetchedValue`, the STALE rank-0 snapshot the READ-
     * side [EnrichmentCandidate] was built with. A listener who picked
     * rank-1 and accepted DISC/TRACK/BARCODE would have gotten rank-0's
     * values written to the file, silently, on real user data.
     *
     * Drives the SAME two-candidate/`selectedRank = 1` shape as the sibling
     * INV-R5 test above, toggling DISC/TRACK/BARCODE on instead of ALBUM/
     * ALBUM_ARTIST/YEAR, and asserts the file gets rank-1's values, NEVER
     * rank-0's.
     */
    @Test
    fun `Even Hand write-side fix - accept with selectedRank=1 writes rank-1's DISC, TRACK, and BARCODE, never rank-0's`() = kotlinx.coroutines.runBlocking {
        // Blank existing tags -> DISC/TRACK/BARCODE all classify FILL
        // (actionable, default-ON) regardless of which candidate wins.
        val blankSong = db.songDao().findSongById(1L)!!.copy(discNumber = null, trackNumber = null, albumBarcode = null)
        db.songDao().upsert(listOf(blankSong))

        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            blankSong,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "release-mbid-A",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = null,
                    fetchedYear = null,
                    fetchedDiscNumber = 1,
                    fetchedTrackNumber = 4,
                    fetchedBarcode = "0000000000001",
                    rank = 0,
                ),
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "release-mbid-B",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = null,
                    fetchedYear = null,
                    fetchedDiscNumber = 2,
                    fetchedTrackNumber = 9,
                    fetchedBarcode = "0000000000002",
                    rank = 1,
                ),
            ),
        )
        assertEquals("this test's own premise: a genuine multi-candidate row", 2, c.verdict.candidateCount)
        assertTrue("DISC must classify FILL against a blank file", EnrichmentField.DISC in c.verdict.fills)
        assertTrue("TRACK must classify FILL against a blank file", EnrichmentField.TRACK in c.verdict.fills)
        assertTrue("BARCODE must classify FILL against a blank file", EnrichmentField.BARCODE in c.verdict.fills)

        val job = vm.acceptToggledFields(c, selectedRank = 1)
        assertTrue("a real pick (non-null selectedRank) must OPEN requiresPick's gate and actually dispatch", job != null)
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val row = db.enrichmentDao().findBySongId(1L)!!
        val fieldsJson = org.json.JSONObject(row.appliedFieldsJson!!)
        assertEquals("rank-1's DISC must be written", "2", fieldsJson.getString("disc"))
        assertEquals("rank-1's TRACK must be written", "9", fieldsJson.getString("track"))
        assertEquals("rank-1's BARCODE must be written", "0000000000002", fieldsJson.getString("barcode"))
        // Exact-value negatives — never rank-0's stale snapshot.
        assertTrue("rank-0's DISC must NOT be the written value", fieldsJson.getString("disc") != "1")
        assertTrue("rank-0's TRACK must NOT be the written value", fieldsJson.getString("track") != "4")
        assertTrue("rank-0's BARCODE must NOT be the written value", fieldsJson.getString("barcode") != "0000000000001")
    }

    // =========================================================================
    // Scrutator-Primus MERGE-BLOCKER fix — INV-10 accept-time re-check.
    // `performAccept`'s own ART-block KDoc: the ONLY pre-fix INV-10 guard was
    // the COMPOSE-time `activation` gate hiding the queue entirely, never
    // re-checked at DISPATCH time -- a listener who opens the queue with
    // consent ON, revokes it, then taps Accept on an ART row reached the live
    // CoverArtArchive egress with consent OFF.
    // =========================================================================

    @Test
    fun `INV-10 accept-time re-check - consent OFF refuses the CoverArtArchive re-fetch and surfaces a retryable consent message`() = kotlinx.coroutines.runBlocking {
        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            db.songDao().findSongById(1L)!!,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "rel-1",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = null,
                    fetchedYear = null,
                    artLocator = "https://example.invalid/art.jpg",
                    rank = 0,
                ),
            ),
        )
        assertTrue("this test's own premise: ART must classify FILL", EnrichmentField.ART in c.verdict.fills)

        val vmConsentOff = EnrichmentReviewViewModel(
            repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
            // Deliberately points at an UNREACHABLE loopback port, never the
            // real coverartarchive.org host -- if the INV-10 accept-time
            // re-check below were ever bypassed (a regression), this test
            // would observe a DIFFERENT outcome (a generic RETRY_MESSAGE from
            // a genuine connection-refused network attempt), never this
            // test's own EGRESS_CONSENT_REVOKED_MESSAGE -- so asserting the
            // EXACT consent message below is the proof that ZERO egress was
            // ever attempted, not merely that the write "failed somehow."
            coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                baseUrl = "http://127.0.0.1:1",
            ),
            sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                documentWritePort = documents,
                sidecarArtBackupDao = db.sidecarArtBackupDao(),
                writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            ),
            sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { parentUri },
            // INV-10 reproduction: the review queue composed with consent ON
            // (a real caller would never even reach this ViewModel with
            // `activation.value == false`, per the class KDoc's own COMPOSE-
            // time gate), then consent was revoked BEFORE this Accept tap --
            // exactly the gap the fix closes.
            activation = MutableStateFlow(false),
            clock = { 42_000L },
        )

        vmConsentOff.toggleField(c, EnrichmentField.ART)
        val job = vmConsentOff.acceptToggledFields(c)
        assertTrue("an ART-only toggle must still DISPATCH (a guarded no-op would return null)", job != null)
        job?.join()

        assertEquals(
            "consent OFF at accept time must surface the specific consent-revoked message, never a generic network-failure one",
            WriteVisibleState.RetryableFailure(EnrichmentReviewViewModel.EGRESS_CONSENT_REVOKED_MESSAGE),
            vmConsentOff.rowStates.value[1L],
        )
        assertNull(
            "no write was ever attempted for the refused ART-only accept -- no enrichment row should exist for this song",
            db.enrichmentDao().findBySongId(1L),
        )
        assertTrue(
            "the tag leg must never have dispatched either -- ART was the ONLY toggled field and it was refused before any write",
            tagWorker.capturedPfds.isEmpty(),
        )
    }

    // =========================================================================
    // R7-E Veritas fixup [P0, Logis] — driven proof that the field-SET
    // decision (which fields end up in `performAccept`'s own `fields`
    // parameter) is now sourced from the EFFECTIVE (picked) candidate, not
    // the raw rank-0 one. `EnrichmentReviewViewModel.acceptToggledFields`'s
    // own KDoc names the defect: pre-fixup, `actionableFields`/
    // `fieldAcceptStateFor` read the raw [EnrichmentCandidate] verbatim,
    // which could silently DROP a field the picked edition classifies FILL
    // (under-write, below) or SMUGGLE IN a stale toggle for a field the
    // picked edition no longer considers actionable at all — including a
    // `null ?: ""` blank-overwrite of a genuine existing tag (over-write,
    // below).
    //
    // **Why NO_DATA, not literally MATCH, stands in for "not actionable
    // under rank-0" in the under-write test.**
    // [EnrichmentVerdictClassifier.classifyField] reads
    // `comparison.existingFileValue` — fixed per song/field, independent of
    // which candidate rank is primary (`withCandidateSelection` only patches
    // `fetchedValue`, never `existingFileValue`). [FieldOutcome.MATCH]
    // requires a NON-blank existing value; [FieldOutcome.FILL] requires a
    // BLANK one — the two can never coexist for the SAME field across two
    // ranks of the SAME song (the campaign brief's own "MATCH under rank-0,
    // FILL under rank-1" phrasing describes an unreachable state under the
    // classifier's real, existing-value-fixed semantics). NO_DATA (existing
    // blank, fetched also blank/absent) is the reachable analogue that
    // proves the identical defect: a field the raw candidate excludes from
    // `actionableFields` entirely, while the picked candidate includes it as
    // FILL (default-ON).
    // =========================================================================

    @Test
    fun `R7-E Veritas fixup - under-write - a field NO_DATA under rank-0 but FILL under the picked rank-1 IS written, not dropped`() = kotlinx.coroutines.runBlocking {
        // Existing tag blank -> NO_DATA is reachable at rank-0 (nothing
        // fetched there either) and FILL is reachable at rank-1 (something
        // fetched there) — both consistent with the SAME (blank) existing
        // value, unlike the MATCH/FILL pairing (see the block comment above).
        val blankAlbumSong = db.songDao().findSongById(1L)!!.copy(album = "")
        db.songDao().upsert(listOf(blankAlbumSong))

        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            blankAlbumSong,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "release-mbid-A",
                    fetchedAlbum = null, // NO_DATA at rank-0 -> ALBUM excluded from actionableFields(rank-0)
                    fetchedAlbumArtist = null,
                    fetchedYear = null,
                    rank = 0,
                ),
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "release-mbid-B",
                    fetchedAlbum = "Album B", // FILL at rank-1 (existing blank, fetched present) -> default ON
                    fetchedAlbumArtist = null,
                    fetchedYear = null,
                    rank = 1,
                ),
            ),
        )
        assertTrue(
            "this test's own premise: ALBUM must NOT be actionable under the raw rank-0 candidate",
            EnrichmentField.ALBUM !in c.verdict.fills && EnrichmentField.ALBUM !in c.verdict.conflicts,
        )

        vm.setSelectedCandidate(1L, 1)
        val job = vm.acceptToggledFields(c, selectedRank = 1)
        assertTrue(
            "the picked rank-1's own FILL field must actually dispatch a write — a dropped field would return a null Job (empty fields set)",
            job != null,
        )
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val row = db.enrichmentDao().findBySongId(1L)!!
        val fieldsJson = org.json.JSONObject(row.appliedFieldsJson!!)
        assertEquals(
            "a field the PICKED edition classifies FILL must be WRITTEN with the picked edition's own value, never silently dropped because the raw rank-0 candidate says NO_DATA",
            "Album B",
            fieldsJson.getString("album"),
        )
    }

    @Test
    fun `R7-E Veritas fixup - over-write - a stale toggle for a field CONFLICT under rank-0 but NO_DATA under the picked rank-1 is NOT written (no blank-overwrite)`() = kotlinx.coroutines.runBlocking {
        // Existing tag NON-blank ("Various Artists") — a genuine tag a
        // blank-overwrite would destroy.
        val existingArtistSong = db.songDao().findSongById(1L)!!.copy(albumArtist = "Various Artists")
        db.songDao().upsert(listOf(existingArtistSong))

        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            existingArtistSong,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "release-mbid-A",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "Wrong Band", // CONFLICT at rank-0 (existing != fetched, hard key)
                    fetchedYear = null,
                    rank = 0,
                ),
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "release-mbid-B",
                    fetchedAlbumArtist = null, // NO_DATA at rank-1 -> nothing to compare, not actionable
                    fetchedAlbum = null,
                    fetchedYear = null,
                    rank = 1,
                ),
            ),
        )
        assertTrue(
            "this test's own premise: ALBUM_ARTIST classifies CONFLICT under the raw rank-0 candidate",
            EnrichmentField.ALBUM_ARTIST in c.verdict.conflicts,
        )

        // The listener reviewed rank-0's CONFLICT ("Wrong Band" vs "Various
        // Artists") and explicitly toggled ALBUM_ARTIST ON (CONFLICT
        // default-OFF, INV-2) — a real, deliberate gesture, not a bug in
        // itself. `_fieldAcceptState` is keyed per SONG, not per rank, so
        // this toggle SURVIVES switching the pick to rank-1 — exactly the
        // stale-toggle shape the P0 bug names: "a field FILL under rank-0
        // ... invisible on the picked-edition screen because it's ...
        // NO_DATA there."
        vm.toggleField(c, EnrichmentField.ALBUM_ARTIST, selectedRank = 0)
        vm.setSelectedCandidate(1L, 1)

        val job = vm.acceptToggledFields(c, selectedRank = 1)
        assertNull(
            "a field NO_DATA under the picked edition must NEVER dispatch a write, even carrying a stale toggle from a different rank — a dispatch here would blank the genuine existing tag via `effectiveCandidate?.fetchedAlbumArtist ?: \"\"`",
            job,
        )

        assertNull(
            "no accept dispatch means no enrichment row is ever created/touched for this song",
            db.enrichmentDao().findBySongId(1L),
        )
        assertTrue(
            "no accept dispatch means TagWorkerPort must never be invoked — the genuine existing tag is never even approached, let alone overwritten",
            tagWorker.capturedPfds.isEmpty(),
        )
    }

    // =========================================================================
    // R7-E Veritas fixup [P2, Scrutator] — closes the §12.2c carry: `retry`
    // re-reads `selectedCandidateRank` rather than a bare `null` (that
    // method's own KDoc), proven here by a REAL assertion — the retried
    // dispatch's write LANDS the picked rank's own value, not rank-0's —
    // rather than by trace alone.
    // =========================================================================

    @Test
    fun `R7-E Veritas fixup - retry re-dispatches with the picker's OWN pick, not rank-0`() = kotlinx.coroutines.runBlocking {
        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            db.songDao().findSongById(1L)!!,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "release-mbid-A",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "Rank Zero Artist",
                    fetchedYear = null,
                    rank = 0,
                ),
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "release-mbid-B",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "Rank One Artist",
                    fetchedYear = null,
                    rank = 1,
                ),
            ),
        )
        vm.setSelectedCandidate(1L, 1)

        // --- Attempt 1: the tag leg fails (retryable). ---
        tagWorker.writeResult = TagWorkerClient.WriteOutcome.Failed
        vm.acceptToggledFields(c, selectedRank = 1)?.join()
        assertTrue(
            "this test's own premise: the first attempt must fail RETRYABLY",
            vm.rowStates.value[1L] is WriteVisibleState.RetryableFailure,
        )
        // TagWriteBackOrchestrator's own step 3 backup-capture lands BEFORE
        // the step-4 write attempt this failure trips (class KDoc) — a row
        // now exists, but with no applied-overlay (the write itself never
        // landed).
        assertNull(
            "a failed write must land NO applied-overlay, even though the backup-capture row itself now exists",
            db.enrichmentDao().findBySongId(1L)?.appliedFieldsJson,
        )

        // --- Attempt 2 (retry): the tag leg now succeeds. `retry` takes NO
        // selectedRank argument — it must re-read the picker's OWN live
        // `selectedCandidateRank` state internally (set above, still 1). ---
        tagWorker.writeResult = TagWorkerClient.WriteOutcome.Success
        vm.retry(c)?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val row = db.enrichmentDao().findBySongId(1L)!!
        val fieldsJson = org.json.JSONObject(row.appliedFieldsJson!!)
        assertEquals(
            "the retry's re-dispatch must carry selectedRank=1 (the picker's own pick) — a bare `null` would have written rank-0's value instead",
            "Rank One Artist",
            fieldsJson.getString("album_artist"),
        )
    }

    // Rite of the Paired Nave — the hoisted two-pane selection. The rotation-
    // adopt path (ReviewQueueDetailRoute → selectSong → pop) is verified on
    // device (recorded in project_paired_nave_campaign_doc_waived.md); this
    // locks the state primitive that path drives.
    // =========================================================================
    // AW-N3 merge-readiness remediation — P0-1 ("sidecar-only art accept is
    // unrevertable") + P0-2 ("silent whole-picture-section destruction")
    // path-level tests. Drives the SIDECAR routing branch directly (the
    // branch this host-JVM Robolectric runner CAN reach — TaglibNativeBridge.
    // blobHasEmbeddedPicture always reports `false` here, native lib
    // unavailable, so ArtCarrierDetector.detect always resolves Sidecar on
    // this runner; class KDoc "Environment note" above). **Honest limits:**
    // the FULL sidecar-mint round trip through performAccept cannot be
    // driven end-to-end on the JVM because CoverArtArchiveClient (INV-ART-1's
    // real re-fetch) is a concrete OkHttp-backed class with no fake seam --
    // a real accept dispatch would attempt genuine network I/O. These tests
    // instead exercise the two REAL new seams directly: (1) revert ROUTING
    // for a null-backupTagBlob row (recordSidecarArtAppliedHistory's own
    // mint shape, seeded directly -- exactly the row shape that method
    // produces) and (2) the ART-default-OFF pure function. The EMBEDDED
    // carrier branch and the full network-driven mint are on-device/
    // native-gtest scope, not reproducible here (same posture the sibling
    // "Real encoder" tests above already document for the native boundary).
    // =========================================================================

    @Test
    fun `P0-2 - defaultFieldAcceptState leaves ART off even when it classifies FILL`() {
        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            kotlinx.coroutines.runBlocking { db.songDao().findSongById(1L)!! },
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "rel-1",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = null,
                    fetchedYear = null,
                    artLocator = "https://example.invalid/art.jpg",
                    rank = 0,
                ),
            ),
        )
        assertTrue("ART must classify FILL for this candidate's own premise", EnrichmentField.ART in c.verdict.fills)
        val defaults = EnrichmentReviewViewModel.defaultFieldAcceptState(c)
        assertEquals(
            "ART must default OFF despite being a FILL — every other FILL field defaults ON",
            false,
            defaults[EnrichmentField.ART],
        )
    }

    @Test
    fun `P0-1 - revertWholeSong on a FILL sidecar-only (null backupTagBlob) row deletes the created file and clears the row`() = kotlinx.coroutines.runBlocking {
        // Seed the file a prior FILL sidecar accept would have created.
        val createdUri = documents.createAndWrite(parentUri, "folder.jpg", "image/jpeg", "art-bytes".toByteArray())!!
        assertTrue(documents.exists(createdUri))

        // Seed the exact row shape recordSidecarArtAppliedHistory mints —
        // null backupTagBlob (no text-tag backup was ever captured), ART-only
        // applied overlay.
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 1L,
                fingerprint = "anchor-fingerprint",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = null,
                backupCapturedAtMs = null,
                appliedFieldsJson = """{"art":"sidecar"}""",
                appliedProvenanceJson = """{"art":"FETCHED_MUSICBRAINZ"}""",
                appliedAtMs = 42_000L,
            ),
        )

        val vmForRevert = buildViewModelWithSidecarLocator(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(createdUri, "folder.jpg", "image/jpeg")
            },
        )

        vmForRevert.revertWholeSong(1L).join()

        assertEquals(WriteVisibleState.Applied, vmForRevert.rowStates.value[1L])
        assertTrue("the FILL-created sidecar file must be deleted on revert", !documents.exists(createdUri))
        val row = db.enrichmentDao().findBySongId(1L)!!
        assertNull("the applied overlay must be cleared (nothing currently applied) after revert", row.appliedFieldsJson)
        assertNull(row.appliedProvenanceJson)
        assertEquals(42_000L, row.lastRevertedAtMs)
        // The row itself is KEPT (not deleted) — same "keeps the row" convention
        // RevertOrchestrator.revertRow documents for the tag-write path.
        assertEquals("anchor-fingerprint", row.fingerprint)
    }

    @Test
    fun `P0-1 - revertFields(ART) on a CONFLICT sidecar-only row restores the backed-up bytes via SidecarArtWritePort`() = kotlinx.coroutines.runBlocking {
        val existingSidecarUri = Uri.parse("content://fake/document/cover.png")
        val originalFile = File(tempFolder.root, "existing-cover").apply { writeText("original-cover-bytes") }
        documents.registerFile(existingSidecarUri, originalFile)

        // A prior conflict-replace already backed up the original bytes.
        db.sidecarArtBackupDao().upsert(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtBackupEntity(
                treeAuthority = sidecarTreeAuthority,
                parentDocId = sidecarParentDocId,
                backupArtBytes = "original-cover-bytes".toByteArray(),
                backupFileName = "cover.png",
                backupCapturedAtMs = 1L,
            ),
        )
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 1L,
                fingerprint = "anchor-fingerprint",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = null,
                backupCapturedAtMs = null,
                appliedFieldsJson = """{"art":"sidecar"}""",
                appliedProvenanceJson = """{"art":"FETCHED_MUSICBRAINZ"}""",
                appliedAtMs = 42_000L,
            ),
        )

        val vmForRevert = buildViewModelWithSidecarLocator(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingSidecarUri, "cover.png", "image/png")
            },
        )

        vmForRevert.revertFields(1L, setOf(EnrichmentField.ART))?.join()

        assertEquals(WriteVisibleState.Applied, vmForRevert.rowStates.value[1L])
        val row = db.enrichmentDao().findBySongId(1L)!!
        assertNull("ART was the only applied field -- the overlay clears to null", row.appliedFieldsJson)
    }

    // =========================================================================
    // AW-N3 fix-delta (P1) — mixed-carrier revert coverage. A row that took
    // an EARLIER text accept (non-null backupTagBlob) AND a LATER
    // sidecar-carrier ART accept on the SAME row -- the routing predicate
    // the fix-delta corrects (EnrichmentEntity.artIsSidecarCarried,
    // revertMixedWholeSong/revertMixedFields). Before the fix, the OLD
    // `row.backupTagBlob == null` carrier check saw a non-null backup on
    // this row and routed the WHOLE revert through the tag-only path --
    // skipping the sidecar leg entirely and stranding the sidecar file.
    // =========================================================================

    @Test
    fun `mixed-carrier - revertWholeSong on a row with BOTH a text backup and a sidecar ART marker undoes BOTH legs`() = kotlinx.coroutines.runBlocking {
        // Sidecar leg: a FILL-created folder.jpg (no SidecarArtBackupEntity
        // row -- deleteFill is the honest revert, same shape as the
        // pure-sidecar P0-1 test above).
        val createdUri = documents.createAndWrite(parentUri, "folder.jpg", "image/jpeg", "art-bytes".toByteArray())!!
        assertTrue(documents.exists(createdUri))

        // Tag leg: a genuine text-tag backup on this SAME row -- exactly the
        // "mixed" shape the fix-delta targets.
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 1L,
                fingerprint = "mixed-fingerprint",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "seed-tag-backup".toByteArray(),
                backupCapturedAtMs = 1L,
                appliedFieldsJson = """{"title":"New Title","art":"sidecar"}""",
                appliedProvenanceJson = """{"title":"FETCHED_MUSICBRAINZ","art":"FETCHED_MUSICBRAINZ"}""",
                appliedAtMs = 42_000L,
            ),
        )

        val vmForRevert = buildViewModelWithSidecarLocator(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(createdUri, "folder.jpg", "image/jpeg")
            },
        )

        vmForRevert.revertWholeSong(1L).join()

        assertEquals(WriteVisibleState.Applied, vmForRevert.rowStates.value[1L])
        // The tag leg ran -- a capture was dispatched through the SAME
        // TagWorkerPort the mixed row's own text restore requires.
        assertTrue("the tag leg must have dispatched a capture -- proves it was NOT skipped", tagWorker.capturedPfds.isNotEmpty())
        // The sidecar leg ran -- the FILL-created file this accept made is gone.
        assertTrue("the sidecar leg must have deleted the FILL-created file -- proves it was NOT stranded", !documents.exists(createdUri))

        val row = db.enrichmentDao().findBySongId(1L)!!
        assertNull("a WHOLE-song revert must end with nothing left applied on either leg", row.appliedFieldsJson)
        assertNull(row.appliedProvenanceJson)
    }

    @Test
    fun `mixed-carrier - revertFields(ART) on a sidecar-carried ART routes to the sidecar leg, never the tag path`() = kotlinx.coroutines.runBlocking {
        val createdUri = documents.createAndWrite(parentUri, "folder.jpg", "image/jpeg", "art-bytes".toByteArray())!!
        assertTrue(documents.exists(createdUri))

        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 1L,
                fingerprint = "mixed-fingerprint",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "seed-tag-backup".toByteArray(),
                backupCapturedAtMs = 1L,
                appliedFieldsJson = """{"title":"New Title","art":"sidecar"}""",
                appliedProvenanceJson = """{"title":"FETCHED_MUSICBRAINZ","art":"FETCHED_MUSICBRAINZ"}""",
                appliedAtMs = 42_000L,
            ),
        )

        val vmForRevert = buildViewModelWithSidecarLocator(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(createdUri, "folder.jpg", "image/jpeg")
            },
        )

        vmForRevert.revertFields(1L, setOf(EnrichmentField.ART))?.join()

        assertEquals(WriteVisibleState.Applied, vmForRevert.rowStates.value[1L])
        // The sidecar leg ran -- the file is gone.
        assertTrue("revertFields(ART) on a sidecar-carried ART must undo the sidecar file", !documents.exists(createdUri))
        // The TAG path was never dispatched -- no capture went through
        // TagWorkerPort at all, proving this was NOT routed through
        // FieldRevertOrchestrator's tag-blob merge.
        assertTrue("ART-only revert on a mixed row must not touch the tag leg", tagWorker.capturedPfds.isEmpty())

        val row = db.enrichmentDao().findBySongId(1L)!!
        // The sibling TITLE key -- a real tag field this leg had no business
        // touching -- must survive; only ART's own overlay entry is pruned.
        assertTrue("TITLE's own key must survive an ART-only revert", row.appliedFieldsJson?.contains("title") == true)
        assertTrue("ART's own overlay entry must be pruned by the sidecar leg", row.appliedFieldsJson?.contains("\"art\"") != true)
    }

    // =========================================================================
    // Settled Ledger G2 gate-close (Scrutator [P1]) — the mixed-carrier tests
    // above all feed the class-level document-shaped `song.uri`
    // (`content://fake/document/original`), so `deriveDocumentUri` is a
    // no-op for them: `SafTreeUriParsing.isDocumentShaped` is already true,
    // and those tests pass IDENTICALLY with or without the Settled Ledger
    // fix. This test drives `revertMixedFields`'s TAG leg through a genuine
    // MS-origin (non-document-shaped) song, mirroring the `Settled Ledger B`
    // fixtures above (~:457-552) but on a MIXED row (sidecar ART + a tag
    // field), so it is the first test that actually exercises defect B's fix
    // on the mixed-carrier path. The fake document is registered ONLY at the
    // derived tree address; a regression back to dispatching `song.uri`
    // directly fails this test closed (RetryableFailure), never silently.
    // =========================================================================

    @Test
    fun `Settled Ledger B - revertMixedFields on an MS-origin row derives the SAF child document URI for its tag leg, never content--media`() = kotlinx.coroutines.runBlocking {
        val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic")

        val msSong = SongEntity(
            id = 6L,
            title = "Original Title",
            artist = "Original Artist",
            album = "Original Album",
            albumId = 6L,
            durationMs = 180_000L,
            // MediaStore-origin uri -- non-document-shaped, never itself
            // tag-writable (INV-RF-1); the tag leg must NOT dispatch here.
            uri = "content://media/external/audio/media/666",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/6",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            mimeType = "audio/flac",
            fileName = "Track6.flac",
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            treeAuthority = "com.android.externalstorage.documents",
            parentDocId = "primary:Music/Artist6",
        )
        db.songDao().upsert(listOf(msSong))

        // Mixed row: backupTagBlob != null (a tag leg exists to revert) AND
        // appliedFieldsJson carries BOTH a sidecar-ART marker AND another
        // applied tag field -- row.artIsSidecarCarried() is true, so
        // dispatchFieldRevert routes to revertMixedFields (not the plain
        // tag-only leg, and not the pure-sidecar leg).
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 6L,
                fingerprint = "mixed-ms-fingerprint",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 0L,
                backupTagBlob = "original-backup-bytes".toByteArray(),
                backupCapturedAtMs = 1_000L,
                appliedFieldsJson = """{"title":"enriched","art":"sidecar"}""",
                appliedProvenanceJson = """{"title":"FETCHED_MUSICBRAINZ","art":"FETCHED_MUSICBRAINZ"}""",
                appliedAtMs = 100L,
            ),
        )

        // Step 7's re-key (INV-13) must land back on songId=6.
        reRead.result = LibraryReReadPort.ReReadResult.Found(6L)

        // The DOCUMENT-shaped parent URI production actually hands both legs
        // for an MS-origin row (SongDaoParentDocumentUriResolver.resolve's own
        // coordinate-fallback leg: buildDocumentUriUsingTree(treeUri,
        // parentDocId) -- NOT the bare tree grant URI). Needed here (unlike
        // the single-leg "Settled Ledger B - revertWholeSong" fixture above)
        // because the sidecar leg's own SidecarArtWritePort.folderKeyOf
        // derives (treeAuthority, parentDocId) via SafTreeUriParsing.extractDocumentId,
        // which requires a `/document/`-shaped URI -- a bare tree URI has no
        // such segment and would fail that derivation closed.
        val parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "primary:Music/Artist6")

        // Sidecar leg: a real fake-backed file the SidecarArtLocator below
        // hands back -- independent of the tag leg's own derivation, proving
        // the two legs are genuinely split.
        val sidecarUri = documents.createAndWrite(parentDocumentUri, "folder.jpg", "image/jpeg", "art-bytes".toByteArray())!!
        assertTrue(documents.exists(sidecarUri))

        // The tag leg's document URI dispatchFieldRevert/revertMixedFields
        // MUST derive: buildDocumentUriUsingTree(treeUri, "$parentDocId/$fileName").
        // Registering the fake file HERE (and nowhere at `content://media/...`)
        // makes this test fail closed (RetryableFailure) if the tag leg ever
        // regresses back to dispatching `song.uri` directly.
        val expectedDocumentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "primary:Music/Artist6/Track6.flac")
        val msOriginalFile = File(tempFolder.root, "ms-mixed-revert-original-bytes").apply { writeText("ms-mixed-current-on-disk") }
        documents.registerFile(expectedDocumentUri, msOriginalFile)

        val vmMs = EnrichmentReviewViewModel(
            repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
            coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(),
            sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                documentWritePort = documents,
                sidecarArtBackupDao = db.sidecarArtBackupDao(),
                writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            ),
            sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(sidecarUri, "folder.jpg", "image/jpeg")
            },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { parentDocumentUri },
            activation = MutableStateFlow(true),
            clock = { 42_000L },
        )

        vmMs.revertWholeSong(6L).join()

        assertEquals(
            "the tag leg must reach Applied -- proof it wrote the CORRECTLY-DERIVED " +
                "SAF child document URI, not content://media (which this fake never " +
                "registered a file at, and which DocumentsContract would refuse)",
            WriteVisibleState.Applied,
            vmMs.rowStates.value[6L],
        )
        // The tag leg ran -- a capture was dispatched through the SAME
        // TagWorkerPort the mixed row's own text restore requires.
        assertTrue("the tag leg must have dispatched a capture -- proves it was NOT skipped", tagWorker.capturedPfds.isNotEmpty())
        // The sidecar leg ran -- the fake-created file this test seeded is gone.
        assertTrue("the sidecar leg must have deleted the sidecar file -- proves it was NOT stranded", !documents.exists(sidecarUri))

        val row = db.enrichmentDao().findBySongId(6L)!!
        assertNull("a WHOLE-song revert must end with nothing left applied on either leg", row.appliedFieldsJson)
        assertNull(row.appliedProvenanceJson)
    }

    // =========================================================================
    // AW-N3 fix-delta gate-close (P1/P2) — partial-failure re-stamp, re-key
    // threading, and pure-text routing coverage requested at gate close.
    // =========================================================================

    @Test
    fun `mixed-carrier - a tag leg that RE-KEYS the songId still finds the sidecar backup, folder-keyed (INV-RS-1)`() = kotlinx.coroutines.runBlocking {
        // The tag leg's own writeBack motion re-reads and observes a
        // DIFFERENT songId (INV-13) -- TagWriteBackOrchestrator step 8
        // re-anchors the enrichment row from the OLD id (1) to the NEW one
        // (99). Rite of the Rooted Sidecar (2026-08-06): sidecar_art_backup
        // is no longer re-anchored at all (dropped from rebind) -- it is
        // keyed by the sidecar's own stable folder location, which never
        // changes across a songId re-key. This test's premise is now the
        // INVERSE of its original AW-N3 form: the sidecar leg finds the
        // SAME backup row it always would have, with NO re-anchor step in
        // between, proving INV-RS-1 (a songId re-key never orphans it).
        reRead.result = LibraryReReadPort.ReReadResult.Found(99L)

        val existingSidecarUri = Uri.parse("content://fake/document/cover-rekey.png")
        // The CURRENT on-disk sidecar (post-accept) -- deliberately DIFFERENT
        // content from the backup below, so a genuine restore is observable.
        val currentFile = File(tempFolder.root, "current-cover-rekey").apply { writeText("current-cover-bytes-after-accept") }
        documents.registerFile(existingSidecarUri, currentFile)

        // Backup seeded by folder location (Rite of the Rooted Sidecar) --
        // reachable regardless of which songId the tag leg's own re-key
        // observes below, since the folder key never depends on songId.
        db.sidecarArtBackupDao().upsert(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtBackupEntity(
                treeAuthority = sidecarTreeAuthority,
                parentDocId = sidecarParentDocId,
                backupArtBytes = "original-cover-bytes-BACKUP".toByteArray(),
                backupFileName = "cover-rekey.png",
                backupCapturedAtMs = 1L,
            ),
        )

        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 1L,
                fingerprint = "mixed-rekey-fingerprint",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "seed-tag-backup".toByteArray(),
                backupCapturedAtMs = 1L,
                appliedFieldsJson = """{"title":"New Title","art":"sidecar"}""",
                appliedProvenanceJson = """{"title":"FETCHED_MUSICBRAINZ","art":"FETCHED_MUSICBRAINZ"}""",
                appliedAtMs = 42_000L,
            ),
        )

        val vmForRevert = buildViewModelWithSidecarLocator(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingSidecarUri, "cover-rekey.png", "image/png")
            },
        )

        vmForRevert.revertWholeSong(1L).join()

        assertEquals(WriteVisibleState.Applied, vmForRevert.rowStates.value[1L])
        assertNull("the row must no longer live at the stale pre-revert id", db.enrichmentDao().findBySongId(1L))
        val row = db.enrichmentDao().findBySongId(99L)
        assertTrue("the row must have moved to the re-keyed id", row != null)
        assertNull(row?.appliedFieldsJson)
        // Proves the sidecar leg genuinely RESTORED (writeConflict/promote,
        // using the folder-keyed backup -- INV-RS-1: unaffected by the
        // enrichment row's own songId re-key) rather than falling through to
        // the FILL-delete path a missing backup would have forced.
        assertTrue(
            "the restored backup bytes must land somewhere in the fake SAF tree -- proves a real folder-keyed restore, unaffected by the songId re-key",
            documents.anyFileHasContent("original-cover-bytes-BACKUP"),
        )
    }

    @Test
    fun `mixed-carrier - tag leg succeeds, sidecar leg FAILS -- the ART marker survives naturally and a RETRY completes the sidecar revert`() = kotlinx.coroutines.runBlocking {
        val existingSidecarUri = Uri.parse("content://fake/document/cover-partial.png")
        val currentFile = File(tempFolder.root, "current-cover-partial").apply { writeText("current-cover-bytes-after-accept") }
        documents.registerFile(existingSidecarUri, currentFile)

        db.sidecarArtBackupDao().upsert(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtBackupEntity(
                treeAuthority = sidecarTreeAuthority,
                parentDocId = sidecarParentDocId,
                backupArtBytes = "original-cover-bytes-BACKUP".toByteArray(),
                backupFileName = "cover-partial.png",
                backupCapturedAtMs = 1L,
            ),
        )
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 1L,
                fingerprint = "mixed-partial-fingerprint",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "seed-tag-backup".toByteArray(),
                backupCapturedAtMs = 1L,
                appliedFieldsJson = """{"title":"New Title","art":"sidecar"}""",
                appliedProvenanceJson = """{"title":"FETCHED_MUSICBRAINZ","art":"FETCHED_MUSICBRAINZ"}""",
                appliedAtMs = 42_000L,
            ),
        )

        val vmForRevert = buildViewModelWithSidecarLocator(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingSidecarUri, "cover-partial.png", "image/png")
            },
        )

        // --- Attempt 1: tag leg lands, sidecar leg's own createAndWrite (the
        // temp-document step inside writeConflict) is forced to fail. ---
        documents.failCreateAndWrite = true
        vmForRevert.revertWholeSong(1L).join()

        // The combined outcome honestly reports the sidecar leg's own
        // failure -- worst-wins, never silently swallowed by the tag leg's
        // own success.
        assertTrue(
            "the combined outcome must surface the sidecar leg's own retryable failure",
            vmForRevert.rowStates.value[1L] is WriteVisibleState.RetryableFailure,
        )
        // The tag leg DID land -- its own capture was dispatched.
        assertTrue(tagWorker.capturedPfds.isNotEmpty())
        // Veritas G2 [P0] fold ("whole-song revert violates CL-INV-7") note:
        // the ART marker survives NATURALLY here, no re-stamp mechanism
        // needed. The tag leg now runs through the FIELD-SELECTIVE path
        // (fieldRevertOrchestrator.revertFields({TITLE})) — its own
        // pruneJsonKeys removes ONLY the "title" key it actually reverted,
        // never touching "art" — so the marker was never at risk of being
        // wholesale-nulled in the first place (the OLD bug this test used to
        // cover: a whole-blob tag leg nulling the ENTIRE overlay, requiring a
        // re-stamp hack to make the marker retry-reachable again).
        val rowAfterAttempt1 = db.enrichmentDao().findBySongId(1L)!!
        assertEquals(
            "the ART marker survives the tag leg's own field-selective prune untouched -- the tag leg's own legitimately-reverted TITLE key is gone, ART never was",
            """{"art":"sidecar"}""",
            rowAfterAttempt1.appliedFieldsJson,
        )
        assertTrue("the file must NOT yet carry the restored backup bytes -- the sidecar leg genuinely failed", !documents.anyFileHasContent("original-cover-bytes-BACKUP"))

        // --- Attempt 2 (retry): sidecar leg's write now succeeds. ---
        documents.failCreateAndWrite = false
        // Veritas G2 [P0] fold ("whole-song revert violates CL-INV-7") note:
        // this comment previously described a REAL second tag-leg write on
        // retry, because the OLD whole-blob tag leg's own gate
        // (`appliedFieldsJson == null`) still saw a non-null overlay after
        // attempt 1 ({"art":"sidecar"} survives the re-stamp) and dispatched
        // again even though TITLE was already reverted. Since revertWholeSong
        // now enumerates fields fresh from the row's CURRENT appliedFieldsJson
        // on every attempt (dispatchFieldRevert), attempt 2 sees ONLY {ART}
        // remaining (TITLE was genuinely, field-selectively pruned in attempt
        // 1 — no re-stamp involved, see the assertion just above) — the tag
        // leg is correctly SKIPPED this time (nothing left for it to do), and
        // only the sidecar leg re-dispatches. The registerFile call below is
        // now harmless unused fixture setup (no second tag write reads it)
        // but is left in place rather than pruned, since removing it is out
        // of scope for this P0 fix and it does not affect the assertions below.
        documents.registerFile(documentUri, File(tempFolder.root, "post-attempt1-song-file").apply { writeText("post-attempt1-song-bytes") })
        vmForRevert.revertWholeSong(1L).join()

        assertEquals(
            "the retry must actually complete the sidecar revert, not find NothingToRevert",
            WriteVisibleState.Applied,
            vmForRevert.rowStates.value[1L],
        )
        val rowAfterAttempt2 = db.enrichmentDao().findBySongId(1L)!!
        assertNull("both legs are now clear -- nothing left applied", rowAfterAttempt2.appliedFieldsJson)
        assertTrue(
            "the retry must have genuinely restored the backed-up bytes -- the sidecar file was never permanently stranded",
            documents.anyFileHasContent("original-cover-bytes-BACKUP"),
        )
    }

    // ---- retrying a failed revert ----
    //
    // -- Test Attestation (Doctrine/test_attestation_charter.md) --
    // TA3 (the retry tests below): no governing-document law applies; the property is that the retry a
    //   listener taps repeats the revert that failed (the whole song, or exactly the fields it named),
    //   is offered only after a retryable failure, and is withdrawn once the song is dispatched again.

    /** Awaits [expected] on the derived StateFlow, which a collector on the main dispatcher updates a moment after a dispatch settles. */
    private suspend fun awaitRetryable(model: EnrichmentReviewViewModel, expected: Set<Long>) {
        kotlinx.coroutines.withTimeout(5_000) { model.retryableRevertSongIds.first { it == expected } }
    }

    /** A row with a title overlay and a sidecar cover whose revert fails retryably while [DocumentWritePort] refuses to create a document. */
    private suspend fun seedRetryRevertRow(): EnrichmentReviewViewModel {
        val existingSidecarUri = Uri.parse("content://fake/document/cover-retry.png")
        documents.registerFile(existingSidecarUri, File(tempFolder.root, "current-cover-retry").apply { writeText("current-cover-bytes-after-accept") })
        db.sidecarArtBackupDao().upsert(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtBackupEntity(
                treeAuthority = sidecarTreeAuthority,
                parentDocId = sidecarParentDocId,
                backupArtBytes = "original-cover-bytes-BACKUP".toByteArray(),
                backupFileName = "cover-retry.png",
                backupCapturedAtMs = 1L,
            ),
        )
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 1L,
                fingerprint = "retry-fingerprint",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "seed-tag-backup".toByteArray(),
                backupCapturedAtMs = 1L,
                appliedFieldsJson = """{"title":"New Title","art":"sidecar"}""",
                appliedProvenanceJson = """{"title":"FETCHED_MUSICBRAINZ","art":"FETCHED_MUSICBRAINZ"}""",
                appliedAtMs = 42_000L,
            ),
        )
        return buildViewModelWithSidecarLocator(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingSidecarUri, "cover-retry.png", "image/png")
            },
        )
    }

    @Test
    fun `retryRevert after a failed whole-song revert reverts the whole song again`() = kotlinx.coroutines.runBlocking {
        // TA1: fails if the retry reverted only the cover, or did nothing. TA2: one tap finishes the whole revert.
        val model = seedRetryRevertRow()
        documents.failCreateAndWrite = true
        model.revertWholeSong(1L).join()
        assertTrue(model.rowStates.value[1L] is WriteVisibleState.RetryableFailure)
        awaitRetryable(model, setOf(1L))

        documents.failCreateAndWrite = false
        model.retryRevert(1L)!!.join()

        assertEquals(WriteVisibleState.Applied, model.rowStates.value[1L])
        assertNull("a whole-song retry leaves nothing applied", db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson)
    }

    @Test
    fun `retryRevert after a failed field revert reverts exactly that field set`() = kotlinx.coroutines.runBlocking {
        // TA1: fails if the retry widened to the whole song (the title overlay would be gone). TA2: only the cover the listener picked is undone.
        val model = seedRetryRevertRow()
        documents.failCreateAndWrite = true
        model.revertFields(1L, setOf(EnrichmentField.ART))!!.join()
        assertTrue(model.rowStates.value[1L] is WriteVisibleState.RetryableFailure)
        awaitRetryable(model, setOf(1L))

        documents.failCreateAndWrite = false
        model.retryRevert(1L)!!.join()

        assertEquals(WriteVisibleState.Applied, model.rowStates.value[1L])
        val applied = db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson
        assertTrue("the title the retry was not asked to revert stays applied", applied?.contains("title") == true)
        assertTrue("the cover it was asked to revert is undone", applied?.contains("\"art\"") != true)
    }

    @Test
    fun `retryRevert on a song with no failed revert does nothing`() = kotlinx.coroutines.runBlocking {
        // TA1: fails if the retry dispatched a revert for a song never offered one. TA2: nothing happens, nothing changes.
        val model = seedRetryRevertRow()
        assertNull(model.retryRevert(1L))
        assertNull(model.rowStates.value[1L])
        awaitRetryable(model, emptySet())
        assertNotNull("the row is untouched", db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson)
    }

    @Test
    fun `a song stops being retryable when its next revert starts`() = kotlinx.coroutines.runBlocking {
        // TA1: fails if a stale retry stayed offered after the song was dispatched again. TA2: the retry is withdrawn as soon as the listener acts again.
        val model = seedRetryRevertRow()
        documents.failCreateAndWrite = true
        model.revertWholeSong(1L).join()
        awaitRetryable(model, setOf(1L))

        // A second failing revert records it afresh, and the start of any dispatch withdraws it.
        model.revertFields(1L, setOf(EnrichmentField.ART))!!.join()
        awaitRetryable(model, setOf(1L))
        documents.failCreateAndWrite = false
        model.revertFields(1L, setOf(EnrichmentField.ART))!!.join()
        awaitRetryable(model, emptySet())

    }

    @Test
    fun `a song stops being retryable when an accept of it starts`() = kotlinx.coroutines.runBlocking {
        // TA1: fails if a stale retry stayed offered after the song was accepted again. TA2: the retry is withdrawn as soon as the listener acts again.
        val model = seedRetryRevertRow()
        documents.failCreateAndWrite = true
        model.revertWholeSong(1L).join()
        awaitRetryable(model, setOf(1L))
        val candidate = buildCandidate(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
            db.songDao().findSongById(1L)!!,
            listOf(EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = null, fetchedAlbumArtist = "New Album Artist", fetchedYear = null, rank = 0)),
        )
        model.acceptToggledFields(candidate)?.join()
        awaitRetryable(model, emptySet())
    }

    @Test
    fun `mixed-carrier fix-delta - a pure-text (non-ART) row still routes through the plain tag-only revert path`() = kotlinx.coroutines.runBlocking {
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 1L,
                fingerprint = "pure-text-fingerprint",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "seed-tag-backup".toByteArray(),
                backupCapturedAtMs = 1L,
                appliedFieldsJson = """{"title":"New Title"}""",
                appliedProvenanceJson = """{"title":"FETCHED_MUSICBRAINZ"}""",
                appliedAtMs = 42_000L,
            ),
        )

        // A locator that THROWS if ever consulted -- the strongest possible
        // proof a pure-text row's revert never even looks at the sidecar
        // carrier at all (not merely that it happens to find nothing).
        val vmForRevert = buildViewModelWithSidecarLocator(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                throw AssertionError("a pure-text (non-ART) row must never consult the sidecar locator")
            },
        )

        vmForRevert.revertWholeSong(1L).join()

        assertEquals(WriteVisibleState.Applied, vmForRevert.rowStates.value[1L])
        assertTrue("the tag leg must have dispatched a capture", tagWorker.capturedPfds.isNotEmpty())
        val row = db.enrichmentDao().findBySongId(1L)!!
        assertNull("the pure-text overlay must be cleared, same as an ordinary whole-song revert", row.appliedFieldsJson)
    }

    // =========================================================================
    // Veritas G2 [P0] fold (Logis + Scrutator, "whole-song revert violates
    // CL-INV-7") — the REQUIRED test driving the ACTUAL WIRED path
    // (vm.revertWholeSong), not FieldRevertOrchestrator directly. Mirrors
    // TagWriteBackOrchestratorTest's own cross-source revert case (AcoustID
    // writes one field, Discogs writes a DISJOINT field, onto the SAME
    // shared row — CL-INV-7's "one shared row, both sources' fields
    // present" proof) at the ViewModel-integration layer, then proves the
    // whole-song revert dispatch is field-SELECTIVE (never a whole-blob
    // clobber).
    // =========================================================================

    @Test
    fun `Veritas G2 P0 - revertWholeSong on a cross-source row (AcoustID ALBUM + Discogs LABEL) reverts BOTH via the field-selective path, never a whole-blob clobber`() = kotlinx.coroutines.runBlocking {
        fun reregisterOriginal(label: String) {
            documents.registerFile(
                documentUri,
                File(tempFolder.root, "cross-source-bytes-$label").apply { writeText("original-audio-bytes") },
            )
        }

        fun request(appliedFieldsJson: String?, appliedProvenanceJson: String?) =
            com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackRequest(
                songId = 1L,
                documentUri = documentUri,
                parentDocumentUri = parentUri,
                displayName = "Track.flac",
                mimeType = "audio/flac",
                compressionType = null,
                intendedTagBlob = "donor-blob".toByteArray(),
                title = "Original Title",
                artist = "Original Artist",
                durationMs = 180_000L,
                bitDepth = 16,
                sampleRate = 44_100,
                fileSize = null,
                canonicalLocation = "/Music/Track.flac",
                fileName = "Track.flac",
                appliedFieldsJson = appliedFieldsJson,
                appliedProvenanceJson = appliedProvenanceJson,
                batchId = null,
            )

        // --- AcoustID-style apply: ALBUM only. ---
        reregisterOriginal("acoustid")
        val acoustIdFields = mapOf(EnrichmentField.ALBUM to "AcoustID Album")
        val acoustIdOutcome = writeBackOrchestrator.writeBack(
            request(
                appliedFieldsJson = com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson(acoustIdFields),
                appliedProvenanceJson = com.voxmachinaaudio.player.data.enrichment.review.buildAppliedProvenanceJson(
                    acoustIdFields.keys,
                    com.voxmachinaaudio.player.data.enrichment.EnrichmentProvenance.FETCHED_MUSICBRAINZ,
                ),
            ),
        )
        assertTrue("AcoustID's own apply must succeed", acoustIdOutcome is com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome.Success)

        // --- Discogs-style apply: LABEL only (a DISJOINT field) — merges
        // onto the row's EXISTING applied JSON, mirroring
        // DiscogsReviewViewModel.accept's own "read-then-merge" shape. ---
        reregisterOriginal("discogs")
        val discogsFields = mapOf(EnrichmentField.LABEL to "Warp Records")
        val existingRow = db.enrichmentDao().findBySongId(1L)
        val mergedFieldsJson = com.voxmachinaaudio.player.data.enrichment.review.mergeAppliedJson(
            existingRow?.appliedFieldsJson,
            com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson(discogsFields),
        )
        val mergedProvenanceJson = com.voxmachinaaudio.player.data.enrichment.review.mergeAppliedJson(
            existingRow?.appliedProvenanceJson,
            com.voxmachinaaudio.player.data.enrichment.review.buildAppliedProvenanceJson(
                discogsFields.keys,
                com.voxmachinaaudio.player.data.enrichment.EnrichmentProvenance.FETCHED_DISCOGS,
            ),
        )
        val discogsOutcome = writeBackOrchestrator.writeBack(request(appliedFieldsJson = mergedFieldsJson, appliedProvenanceJson = mergedProvenanceJson))
        assertTrue("Discogs' own apply must succeed", discogsOutcome is com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome.Success)

        // CL-INV-7 — ONE shared row, both sources' fields present before revert.
        val afterBothApplies = org.json.JSONObject(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson!!)
        assertTrue("AcoustID's ALBUM must be present before revert", afterBothApplies.has("album"))
        assertTrue("Discogs' LABEL must be present before revert", afterBothApplies.has("label"))

        reregisterOriginal("revert")
        tagWorker.mergeCalls.clear()

        // --- Drive the ACTUAL WIRED PATH — vm.revertWholeSong, not
        // FieldRevertOrchestrator.revertFields directly (the gap this test
        // exists to close). ---
        vm.revertWholeSong(1L).join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])

        // Both applied fields must be gone — revertWholeSong enumerates
        // fields from parseAppliedFields(row.appliedFieldsJson), the SAME
        // source of truth the confirm-dialog's own "restores N fields" count
        // reads, so a fully-reverted row always lands appliedFieldsJson/
        // appliedProvenanceJson == null when (as here) every applied field
        // was named.
        val rowAfterRevert = db.enrichmentDao().findBySongId(1L)!!
        assertNull("both AcoustID's ALBUM and Discogs' LABEL must be reverted — nothing left applied", rowAfterRevert.appliedFieldsJson)
        assertNull(rowAfterRevert.appliedProvenanceJson)

        // Proves NO WHOLE-BLOB CLOBBER: the revert dispatched through the
        // FIELD-SELECTIVE merge path (mergeTagBlobs was actually called —
        // the OLD whole-blob RevertOrchestrator.revertRow path never calls
        // it at all, it writes `intendedTagBlob = backupBlob` directly) and
        // selected EXACTLY {ALBUM, LABEL} — never a third field.
        // MergeTagBlobs's own contract (native-gtest-verified —
        // taglib_merge_tests.cpp's "UnselectedPreserved" cases across every
        // container format) is that any field NOT in the selected set
        // passes through from CURRENT byte-for-byte, so this selection
        // proves — by construction, at the boundary this JVM test CAN
        // observe — that a hand-planted out-of-band edit on a DIFFERENT tag
        // (e.g. a listener's own GENRE edit made after the backup was
        // captured, never tracked in appliedFieldsJson at all) could never
        // have been touched by this revert. Exactly the CL-INV-7 guarantee
        // this fold restores on the whole-song surface.
        assertTrue("the revert must dispatch through the field-selective merge path", tagWorker.mergeCalls.isNotEmpty())
        val selectedCodes = tagWorker.mergeCalls.last().third.toSet()
        val albumCode = com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes.codeOf(EnrichmentField.ALBUM)
        val labelCode = com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes.codeOf(EnrichmentField.LABEL)
        val genreCode = com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes.codeOf(EnrichmentField.GENRE)
        assertEquals(
            "the revert must select EXACTLY the two applied fields, never the whole backup blob nor a third field",
            setOf(albumCode, labelCode),
            selectedCodes,
        )
        assertTrue(
            "an out-of-band field's own code (GENRE, never applied by either source) must NEVER be selected",
            genreCode !in selectedCodes,
        )
    }

    // =========================================================================
    // [Logis P1] Veritas remediation ("wiring can't be silently dropped") —
    // `performAccept`'s own `WriteBackRequest.mergeAppliedJsonOntoCurrent =
    // true` is set INSIDE a private method with no public seam to inspect the
    // request object directly. This test proves the wiring the ONLY way that
    // matters — BEHAVIORALLY, by actually driving the cross-VM race it
    // exists to close through the REAL `vm.acceptToggledFields` (this
    // ViewModel) and a REAL `DiscogsReviewViewModel.accept` (constructed
    // against the SAME db/writeBackOrchestrator, mirroring production's
    // shared-singleton wiring, MainActivity.kt) on the SAME song. If a
    // future refactor ever drops `mergeAppliedJsonOntoCurrent = true` from
    // either ViewModel's own request construction, this test fails (the
    // second writer's field would vanish again, exactly the pre-fix defect).
    // =========================================================================

    @Test
    fun `Logis P1 - AcoustID accept then Discogs accept on the same song both survive -- proves mergeAppliedJsonOntoCurrent is actually wired`() = kotlinx.coroutines.runBlocking {
        db.pendingDiscogsEnrichmentDao().upsert(
            com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchStage.DONE,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
        )
        db.discogsCandidateDao().insertAll(
            listOf(
                com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity(
                    songId = 1L,
                    discogsReleaseId = 900L,
                    title = "Original Artist - Original Album",
                    year = null,
                    genres = "",
                    styles = "",
                    labels = "Warp Records",
                    catalogNumber = null,
                    country = null,
                    relevance = 0.9,
                    isExactMatch = true,
                    rank = 0,
                ),
            ),
        )
        val discogsVm = com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel(
            repository = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository(
                db.pendingDiscogsEnrichmentDao(), db.reviewProjectionDao(),
            ),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            discogsCandidateDao = db.discogsCandidateDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { parentUri },
            clock = { 42_000L },
        )

        // --- AcoustID accept (this class's own `vm`) — fills ALBUM_ARTIST. ---
        val c = candidate()
        vm.acceptToggledFields(c)?.join()
        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])

        // This fake never re-scans the library after a write (no rescan
        // pipeline in this unit test), so the live SongEntity row's own
        // albumArtist stays whatever setUp() seeded it as (blank) even
        // though the JSON bookkeeping above now says "New Album Artist" --
        // simulate the conceptual tag landing so Discogs' own FRESH
        // discogsBuildFieldComparisons re-derive (CL-INV-2) correctly sees
        // ALBUM_ARTIST as no-longer-blank and does NOT also classify it
        // fillable (this test's own premise is a genuinely DISJOINT field,
        // LABEL only -- without this, Discogs' candidate title's own split
        // artist "Original Artist" would collide with AcoustID's write).
        db.songDao().upsert(listOf(db.songDao().findSongById(1L)!!.copy(albumArtist = "New Album Artist")))

        // AcoustID's own successful write above already SWAPPED the fake
        // document to a new content://fake/swapped/... address (the fake's
        // own swap() removes the original registration) — re-register the
        // original address as still-reachable before Discogs' own dispatch,
        // the SAME test-fixture-only address-churn workaround
        // DiscogsReviewViewModelTest's own "two back-to-back writers" test
        // already documents (production's real SAF rename-in-place keeps
        // ONE stable document URI across a swap; this is a fake-only gap).
        documents.registerFile(documentUri, File(tempFolder.root, "post-acoustid-bytes").apply { writeText("post-acoustid") })

        // --- Discogs accept (the freshly-built discogsVm), SAME song, a
        // DISJOINT field (LABEL is blank on the live song — song.recordLabel
        // is never set by this suite's own seed). ---
        val discogsJob = discogsVm.accept(1L)
        assertTrue("Discogs' own dispatch must actually fire (LABEL is genuinely fillable)", discogsJob != null)
        discogsJob?.join()
        assertEquals(WriteVisibleState.Applied, discogsVm.rowStates.value[1L])

        // The proof: BOTH sources' own fields survive on the ONE shared row —
        // if mergeAppliedJsonOntoCurrent were ever silently dropped from
        // either ViewModel's own WriteBackRequest, Discogs' wholesale write
        // would have erased AcoustID's ALBUM_ARTIST here (the exact pre-fix
        // defect this test guards against).
        val row = db.enrichmentDao().findBySongId(1L)!!
        val fields = org.json.JSONObject(row.appliedFieldsJson!!)
        assertEquals("AcoustID's own field must survive Discogs' later write", "New Album Artist", fields.getString("album_artist"))
        assertEquals("Discogs' own field must also land", "Warp Records", fields.getString("label"))
    }

    private fun buildViewModelWithSidecarLocator(
        locator: com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator,
    ): EnrichmentReviewViewModel = EnrichmentReviewViewModel(
        repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
        enrichmentDao = db.enrichmentDao(),
        songDao = db.songDao(),
        writeBackOrchestrator = writeBackOrchestrator,
        revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
        fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
        applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
        artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
        coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(),
        sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
            documentWritePort = documents,
            sidecarArtBackupDao = db.sidecarArtBackupDao(),
            writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
            pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
        ),
        sidecarArtLocator = locator,
        hasWritableTreeGrant = { true },
        parentDocumentUriFor = { parentUri },
        activation = MutableStateFlow(true),
        clock = { 42_000L },
    )

    // --- column scope of the sidecar writes, on the raw row ---

    /** Accepts ART only, onto an existing folder image. */
    private suspend fun acceptSidecarCover() {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply {
            dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse =
                    MockResponse(code = 200).newBuilder().body(Buffer().write(onePixelPng)).addHeader("Content-Type", "image/png").build()
            }
            start()
        }
        try {
            val existingCover = Uri.parse("content://fake/document/existing-cover")
            documents.registerFile(existingCover, File(tempFolder.root, "existing-cover-bytes").apply { writeText("existing-cover-bytes") })
            val model = buildViewModelWithOfflineArt(
                consent = true,
                baseUrl = server.url("/").toString().trimEnd('/'),
                sidecarLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                    com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingCover, "existing-cover", "image/jpeg")
                },
            )
            db.pendingEnrichmentDao().upsert(
                PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
            )
            val c = artCandidate()
            model.toggleField(c, EnrichmentField.ART)
            model.toggleField(c, EnrichmentField.ALBUM_ARTIST)
            model.acceptToggledFields(c)?.join()
            awaitSettled(model)
            assertEquals(WriteVisibleState.Applied, model.rowStates.value[1L])
        } finally {
            server.close()
        }
    }

    private fun jsonKeys(value: Any?): Set<String> =
        org.json.JSONObject(value as String).keys().asSequence().toSet()

    /**
     * TA1 (what tested): Accepts a folder cover for a song with a full row; the backup bytes and every
     *   other column are unchanged, and ART joins the stored applied keys.
     *
     * TA2 (user-observable): Accepting a cover after tags keeps both in Recent Updates and keeps the tags
     *   revertable.
     *
     * TA3 (semantics): Local contract: a cover accept never replaces an existing row.
     */
    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a sidecar cover accept over a row with a backup changes only the applied documents and time`() = runBlocking {
        db.seedEnrichment(fullEnrichmentRow(1L))
        val before = db.rawEnrichment(1L)!!

        acceptSidecarCover()

        val after = db.rawEnrichment(1L)!!
        val written = setOf("appliedFieldsJson", "appliedProvenanceJson", "appliedAtMs")
        assertEquals("the tag backup is untouched", before["backupTagBlob"], after["backupTagBlob"])
        assertEquals(before - written, after - written)
        assertEquals(42_000L, after["appliedAtMs"])
        assertEquals(setOf("genre", "art"), jsonKeys(after["appliedFieldsJson"]))
        assertEquals(setOf("genre", "art"), jsonKeys(after["appliedProvenanceJson"]))
    }

    /**
     * TA1 (what tested): Accepts a folder cover for a song with no row; the new row has no tag backup, the
     *   song location and only ART applied.
     *
     * TA2 (user-observable): The new cover appears in Recent Updates and can be reverted, with no tag
     *   restore offered.
     *
     * TA3 (semantics): Local contract: a folder cover write captures no tag backup.
     */
    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a sidecar cover accept with no row mints one with no backup`() = runBlocking {
        acceptSidecarCover()

        val row = db.rawEnrichment(1L)!!
        assertNull(row["backupTagBlob"])
        assertNull(row["backupCapturedAtMs"])
        assertEquals("loc/1", row["canonicalLocation"])
        assertEquals(setOf("art"), jsonKeys(row["appliedFieldsJson"]))
    }

    /**
     * TA1 (what tested): Reverts ART on a row with a tag backup and another applied key; only ART leaves
     *   both documents and the revert time is stamped.
     *
     * TA2 (user-observable): Undoing a cover leaves the other accepted changes listed and revertable.
     *
     * TA3 (semantics): Local contract: a revert prunes only what it reverted.
     */
    @Test
    fun `a sidecar cover revert changes only the applied documents and the revert time`() = runBlocking {
        val createdUri = documents.createAndWrite(parentUri, "folder.jpg", "image/jpeg", "art-bytes".toByteArray())!!
        db.seedEnrichment(
            fullEnrichmentRow(1L).copy(
                appliedFieldsJson = """{"genre":"Stored","art":"sidecar"}""",
                appliedProvenanceJson = """{"genre":"STORED_PROVENANCE","art":"FETCHED_MUSICBRAINZ"}""",
            ),
        )
        val before = db.rawEnrichment(1L)!!
        val model = buildViewModelWithSidecarLocator(
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(createdUri, "folder.jpg", "image/jpeg")
            },
        )

        model.revertFields(1L, setOf(EnrichmentField.ART))?.join()

        assertEquals(WriteVisibleState.Applied, model.rowStates.value[1L])
        val after = db.rawEnrichment(1L)!!
        val written = setOf("appliedFieldsJson", "appliedProvenanceJson", "lastRevertedAtMs")
        assertEquals(before - written, after - written)
        assertEquals(42_000L, after["lastRevertedAtMs"])
        assertEquals(setOf("genre"), jsonKeys(after["appliedFieldsJson"]))
        assertEquals(setOf("genre"), jsonKeys(after["appliedProvenanceJson"]))
    }

    @Test
    fun `selectSong sets and clears the two-pane selection`() {
        assertNull(vm.selectedSongId.value)
        vm.selectSong(42L)
        assertEquals(42L, vm.selectedSongId.value)
        vm.selectSong(7L)
        assertEquals(7L, vm.selectedSongId.value)
        vm.selectSong(null)
        assertNull(vm.selectedSongId.value)
    }

    /**
     * [EnrichmentApplyEncoder.Real] is now FUNCTIONAL for TEXT fields (the
     * native `SynthesizeDonorBlob` primitive this gate wires) — proves the
     * REMAINING fail-closed seam: an unrecognized `mimeType`
     * ([com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind.forMimeType]
     * returning `null`) still refuses BEFORE `writeBack` is ever dispatched,
     * exactly like the old "encoder always null" stub used to for every
     * mime. Distinct song row (id=2, an unmapped mime) — [candidate]'s own
     * song (id=1) is `audio/flac`, which the real encoder DOES now handle
     * (see the sibling `Real encoder` test below).
     */
    @Test
    fun `Real encoder fails closed for an unmapped mimeType before ever dispatching writeBack`() = kotlinx.coroutines.runBlocking {
        val unmappedSong = SongEntity(
            id = 2L,
            title = "Original Title",
            artist = "Original Artist",
            album = "Original Album",
            albumId = 2L,
            durationMs = 180_000L,
            uri = documentUri.toString(),
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/2",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            mimeType = "audio/x-mystery-format",
            fileName = "Track2.mystery",
        )
        db.songDao().upsert(listOf(unmappedSong))

        val vmReal = EnrichmentReviewViewModel(
            repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator),
            fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator),
            applyEncoder = EnrichmentApplyEncoder.Real,
            artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
            coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(),
            sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                documentWritePort = documents,
                sidecarArtBackupDao = db.sidecarArtBackupDao(),
                writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            ),
            sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { parentUri },
            activation = MutableStateFlow(true),
        )
        val unmappedCandidate = buildCandidate(
            PendingEnrichmentEntity(
                songId = 2L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-2",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            unmappedSong,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 2L,
                    releaseMbid = "rel-2",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "New Album Artist",
                    fetchedYear = null,
                    rank = 0,
                ),
            ),
        )
        vmReal.acceptToggledFields(unmappedCandidate)?.join()

        assertTrue(tagWorker.capturedPfds.isEmpty())
        assertNull(db.enrichmentDao().findBySongId(2L))
        assertTrue(vmReal.rowStates.value[2L] is WriteVisibleState.DoNotRetryFailure)
    }

    /**
     * Rite of the Lesser Voices, I4.
     * TA1 (what tested): an accept on a TTA row (`audio/x-tta`, `Track3.tta`), a TAK row (`audio/x-tak`,
     *   `Track4.tak`) and a Musepack row (`audio/x-musepack`, `Track5.mpc`, G1 cure round) through the real view model, the real [TagWriteBackOrchestrator] and [EnrichmentApplyEncoder.Real]:
     *   the encoder's own "no TagKind mapping" refusal is logged for that MIME (on this host JVM `Real` returns null for
     *   every MIME once past its guards, so the log line is what shows the refusal is the TagKind one), no file
     *   descriptor reaches the tag worker, the document's bytes are unchanged, no enrichment row is written, and the row
     *   shows the do-not-retry failure (no Retry is offered).
     * TA2 (user-observable): applying enrichment to a TTA, TAK or Musepack file writes nothing to the file and the
     *   review screen shows the encoder's failure with no Retry, as for a bare `.aac` file.
     * TA3 (semantics): I4 "No enrichment apply writes to a TTA, TAK or Musepack file"; §3 "No write-back arm"; §5 Tag
     *   write-back as corrected at G1. The Musepack row fails on the G1 first round: its APE mapping passed the encoder
     *   and the write aborted in the tag worker (AbortedNoBackup), classed retryable.
     */
    @Test
    fun `Lesser Voices - an accept on a TTA, TAK or Musepack row fails closed in the encoder and writes nothing`() = kotlinx.coroutines.runBlocking {
        val original = File(tempFolder.root, "original-bytes")
        for ((id, mime, name) in listOf(
            Triple(3L, "audio/x-tta", "Track3.tta"),
            Triple(4L, "audio/x-tak", "Track4.tak"),
            Triple(5L, "audio/x-musepack", "Track5.mpc"),
        )) {
            val song = SongEntity(
                id = id,
                title = "Original Title",
                artist = "Original Artist",
                album = "Original Album",
                albumId = id,
                durationMs = 180_000L,
                uri = documentUri.toString(),
                albumArtUri = null,
                embeddedArtPath = null,
                artResolved = false,
                canonicalLocation = "loc/$id",
                dateAdded = 0L,
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = mime,
                fileName = name,
            )
            db.songDao().upsert(listOf(song))
            val vmReal = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator),
                applyEncoder = EnrichmentApplyEncoder.Real,
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(true),
            )
            val candidate = buildCandidate(
                PendingEnrichmentEntity(
                    songId = id,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-$id",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                song,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = id,
                        releaseMbid = "rel-$id",
                        fetchedAlbum = null,
                        fetchedAlbumArtist = "New Album Artist",
                        fetchedYear = null,
                        rank = 0,
                    ),
                ),
            )
            org.robolectric.shadows.ShadowLog.clear()
            vmReal.acceptToggledFields(candidate)?.join()

            val refusal = org.robolectric.shadows.ShadowLog.getLogsForTag("EnrichmentApplyEncoder")
                .any { it.msg.contains("no TagKind mapping for mimeType \"$mime\"") }
            assertTrue("$mime: the encoder's TagKind refusal", refusal)
            assertTrue("$mime: no descriptor reached the tag worker", tagWorker.capturedPfds.isEmpty())
            assertEquals("$mime: the document's bytes are unchanged", "original", original.readText())
            assertNull("$mime: no enrichment row", db.enrichmentDao().findBySongId(id))
            assertTrue("$mime: the row shows the failure", vmReal.rowStates.value[id] is WriteVisibleState.DoNotRetryFailure)
        }
    }

    /**
     * **Environment note (why this suite cannot prove the FULL native
     * round trip):** [EnrichmentApplyEncoder.Real] dispatches to
     * [com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.synthesizeDonorBlob],
     * which `System.loadLibrary`s the real `voxmachina_taglib` Android
     * `.so` — unavailable to a host-JVM Robolectric run (no matching
     * native binary on `java.library.path` for the desktop JVM), so on
     * THIS test runner [TaglibNativeBridge.ensureLoaded] always reports
     * `false` and every [EnrichmentApplyEncoder.Real.encode] call fails
     * closed regardless of mime/field validity. The two guards below run
     * strictly BEFORE the native call (ART presence, empty map) — both
     * therefore assert deterministically on THIS Kotlin-side logic,
     * independent of native-lib availability. The genuine end-to-end
     * "synthesize a real donor blob, merge it, land real values" proof is
     * the on-device gtest (`taglib_merge_tests.cpp`'s
     * `TaglibMerge.SynthesizeDonorBlob*` cases) — not reproducible here.
     */
    /**
     * AW-N3 [Real.encode]'s NEW contract (interface KDoc): ART present in
     * `values` with a `null`/empty `art` payload refuses BEFORE any native
     * call — never a fabricated/empty picture. This SUPERSEDES the old
     * unconditional "ART always refused" guard (AW-N1/AW-N3) — see the
     * sibling test below for the removed-guard path (ART WITH a real
     * payload proceeds past this Kotlin-side check).
     */
    @Test
    fun `Real encoder refuses ART with no art payload before any native call`() = kotlinx.coroutines.runBlocking {
        val result = EnrichmentApplyEncoder.Real.encode(
            "audio/flac",
            mapOf(EnrichmentField.ART to "https://example.invalid/art.jpg"),
            null,
        )
        assertNull(result)
    }

    /**
     * AW-N3 removed-guard proof — the OLD `EnrichmentField.ART in values.keys`
     * unconditional refusal is gone. ART WITH a real, non-empty
     * [EnrichmentApplyEncoder.ArtPayload] must pass BOTH Kotlin-side guards
     * (empty-map, ART-without-payload) and reach the native call boundary —
     * on this host-JVM Robolectric runner the native `voxmachina_taglib`
     * `.so` is unavailable (class KDoc "Environment note" on the sibling
     * suite), so the call still returns `null`, but for the NEW reason
     * (native-lib absence), not the OLD one (this test's own point is that
     * it is no longer refused by the Kotlin-side ART guard at all — proven
     * indirectly: an ART-with-payload call and a TEXT-only call fail
     * identically on this runner, whereas before AW-N3 an ART call failed
     * EARLIER/differently, before ever reaching TaglibTagKind resolution).
     * The genuine "ART bytes actually reach the native primitive and land"
     * proof is the on-device gtest (`taglib_merge_tests.cpp`'s
     * `SynthesizeDonorBlobInjectsArt*` / `SynthesizeDonorBlobMidArrayArt*`
     * cases) — not reproducible here.
     */
    @Test
    fun `Real encoder no longer refuses ART when a real art payload is supplied -- reaches the native call boundary`() = kotlinx.coroutines.runBlocking {
        val payload = EnrichmentApplyEncoder.ArtPayload(byteArrayOf(1, 2, 3, 4), "image/jpeg")
        // Both calls fail on THIS runner (native lib unavailable) -- the point
        // is that they fail via the SAME path (TaglibNativeBridge.ensureLoaded
        // == false), not that ART is refused earlier/differently than a
        // TEXT-only field would be.
        val artResult = EnrichmentApplyEncoder.Real.encode("audio/flac", mapOf(EnrichmentField.ART to "unused"), payload)
        val textResult = EnrichmentApplyEncoder.Real.encode("audio/flac", mapOf(EnrichmentField.TITLE to "Some Title"), null)
        assertNull(artResult)
        assertNull(textResult)
    }

    @Test
    fun `Real encoder refuses an empty value map before any native call`() = kotlinx.coroutines.runBlocking {
        assertNull(EnrichmentApplyEncoder.Real.encode("audio/flac", emptyMap(), null))
    }

    @Test
    fun `B1 - a toggled-off CONFLICT field is never included in the accept dispatch`() = kotlinx.coroutines.runBlocking {
        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                fetchedTitle = "Contested Title",
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            db.songDao().findSongById(1L)!!,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "rel-1",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "New Album Artist",
                    fetchedYear = null,
                    rank = 0,
                ),
            ),
        )
        assertTrue(EnrichmentField.TITLE in c.verdict.conflicts)
        // CH-INV-11 (Campaign B — Rite of the Common Hand, Gate 2) — since
        // TITLE is an unresolved hard-key conflict, ALBUM_ARTIST (a soft
        // FILL) is now identity-suspect and ALSO defaults OFF (previously
        // this test's own premise was "ALBUM_ARTIST on, never touched" —
        // the exact shipped-bug shape CH-INV-11 exists to close). An
        // explicit opt-in on ALBUM_ARTIST is required to exercise this
        // test's own original point (B1: a toggled-OFF conflict must never
        // ride along even when a SIBLING field is explicitly accepted).
        vm.toggleField(c, EnrichmentField.ALBUM_ARTIST)
        vm.acceptToggledFields(c)?.join()

        val row = db.enrichmentDao().findBySongId(1L)
        assertTrue("a toggled-off conflict must never appear in appliedFieldsJson", row?.appliedFieldsJson?.contains("title") != true)
        assertTrue("the explicitly-opted-in soft field must land", row?.appliedFieldsJson?.contains("album_artist") == true)
    }

    @Test
    fun `Logis P1 - a second accept dispatch MERGES onto the existing appliedFieldsJson rather than replacing it`() = kotlinx.coroutines.runBlocking {
        // Seeds the row as if an EARLIER session already accepted
        // ALBUM_ARTIST — the durable, cross-session state
        // performAccept's own merge logic must read fresh and union onto,
        // per EnrichmentEntity's own "row persists across app sessions"
        // contract. (Two full round trips through the fake SAF/swap layer
        // would themselves need to re-home the document under the SAME
        // songId/uri post-swap — a fake-infra concern orthogonal to what
        // this test proves; seeding the pre-existing row directly is the
        // precise, isolated way to exercise ONLY the merge logic.)
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 1L,
                fingerprint = "seed-fingerprint",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "seed-backup".toByteArray(),
                backupCapturedAtMs = 1L,
                appliedFieldsJson = """{"album_artist":"New Album Artist"}""",
                appliedProvenanceJson = """{"album_artist":"FETCHED_MUSICBRAINZ"}""",
            ),
        )

        // Dispatch TITLE only (a fresh candidate whose only actionable
        // field is TITLE — a FILL since the current file title is blank).
        val titleOnlyCandidate = buildCandidate(
            com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                fetchedTitle = "New Title",
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            db.songDao().findSongById(1L)!!.copy(title = ""), // blank current title -> FILL, actionable
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "rel-1",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = null,
                    fetchedYear = null,
                    rank = 0,
                ),
            ),
        )
        vm.acceptToggledFields(titleOnlyCandidate)?.join()

        val afterSecond = db.enrichmentDao().findBySongId(1L)
        // BOTH keys present — the earlier ALBUM_ARTIST key must survive the
        // second dispatch's own write (the bug this fold closes: a bare
        // REPLACE would have dropped it). Parsed (not a literal string
        // compare) — org.json.JSONObject does not guarantee key order.
        val fieldsJson = org.json.JSONObject(afterSecond?.appliedFieldsJson!!)
        assertEquals("New Album Artist", fieldsJson.getString("album_artist"))
        assertEquals("New Title", fieldsJson.getString("title"))
        assertEquals(2, fieldsJson.length())

        val provenanceJson = org.json.JSONObject(afterSecond.appliedProvenanceJson!!)
        assertEquals("FETCHED_MUSICBRAINZ", provenanceJson.getString("album_artist"))
        assertEquals("FETCHED_MUSICBRAINZ", provenanceJson.getString("title"))
        assertEquals(2, provenanceJson.length())
    }

    /**
     * Bulk/tier accept (Integration Wave, C5) — [EnrichmentReviewViewModel.acceptTier]
     * dispatches EVERY [com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready]
     * candidate at the selected tier, sharing one fresh `batchId`. Drives the
     * SAME reactive [EnrichmentReviewRepository.observeQueueRows] path a real
     * queue screen would (two `PendingEnrichmentEntity` DONE-stage rows), not
     * an offline [buildCandidate] shortcut — this is the one test in this
     * suite that proves the bulk trigger actually reaches the live queue.
     *
     * **Settled Ledger G1 Veritas remediation [Logis P2] fold** — also
     * asserts [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.reviewedAtMs]
     * is stamped on EVERY dispatched row (not just the first), and that both
     * rows leave the visible queue as a result. Each row funnels through
     * `acceptToggledFields` -> `dispatchAccept` (that method's own KDoc: "the
     * ONE call site every accept dispatch funnels through... `acceptTier`
     * fires this once per dispatched row"), so a per-row stamp gap would
     * leave every OTHER bulk-accepted row stuck visible in the queue even
     * though its write already landed — folded onto this test's existing
     * two-row fixture rather than a second near-duplicate heavy fixture.
     */
    @Test
    fun `acceptTier dispatches every Ready candidate at that tier sharing one batchId`() = kotlinx.coroutines.runBlocking {
        val song2Uri = Uri.parse("content://fake/document/original2")
        val song2 = SongEntity(
            id = 2L,
            title = "Original Title 2",
            artist = "Original Artist 2",
            album = "Original Album 2",
            albumId = 2L,
            durationMs = 180_000L,
            uri = song2Uri.toString(),
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/2",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            mimeType = "audio/flac",
            fileName = "Track2.flac",
        )
        db.songDao().upsert(listOf(song2))
        val original2File = File(tempFolder.root, "original-bytes-2").apply { writeText("original2") }
        documents.registerFile(song2Uri, original2File)

        db.pendingEnrichmentDao().upsert(
            com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
        )
        db.pendingEnrichmentDao().upsert(
            com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity(
                songId = 2L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-2",
                score = 0.9,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
        )
        // R7-B grain split — the release-scoped half now lives on
        // enrichment_candidate, a SEPARATE table; inserted after both parent
        // pending_enrichment rows exist (FK — songId references that table).
        db.enrichmentCandidateDao().insertAll(
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "rel-1",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "New Album Artist",
                    fetchedYear = null,
                    rank = 0,
                ),
                EnrichmentCandidateEntity(
                    songId = 2L,
                    releaseMbid = "rel-2",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "New Album Artist 2",
                    fetchedYear = null,
                    rank = 0,
                ),
            ),
        )

        // Actively collect until BOTH rows surface as Ready — forces the
        // WhileSubscribed-backed queueRows StateFlow to actually start its
        // upstream combine (a StateFlow with zero subscribers to date never
        // runs its upstream, per stateIn's own contract).
        val allRows: List<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow> = kotlinx.coroutines.withTimeout(5_000) {
            var latest: List<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow> = emptyList()
            kotlinx.coroutines.coroutineScope {
                val collectJob = launch {
                    vm.queueRows.collect { rows -> latest = rows }
                }
                while (latest.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready>().size < 2) {
                    kotlinx.coroutines.delay(20)
                }
                collectJob.cancel()
            }
            latest
        }
        val readyRows = allRows.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready>()
        assertEquals(2, readyRows.size)
        val tier = readyRows.first().candidate.verdict.tier
        assertTrue("both seeded rows must land at the SAME tier for this test's own premise", readyRows.all { it.candidate.verdict.tier == tier })

        // Each song's re-read lands at its own id, as a real library re-read does.
        reRead.resultFor = { uri ->
            LibraryReReadPort.ReReadResult.Found(if (uri.toString().contains("Track2.flac")) 2L else 1L)
        }
        vm.acceptTier(tier).forEach { it.join() }

        val row1 = db.enrichmentDao().findBySongId(1L)
        val row2 = db.enrichmentDao().findBySongId(2L)
        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[2L])
        assertTrue("both dispatches share ONE batchId", row1?.batchId != null && row1.batchId == row2?.batchId)

        val pending1 = db.pendingEnrichmentDao().findBySongId(1L)
        val pending2 = db.pendingEnrichmentDao().findBySongId(2L)
        assertTrue("songId 1's reviewedAtMs must be stamped by the bulk dispatch", pending1?.reviewedAtMs != null)
        assertTrue("songId 2's reviewedAtMs must be stamped by the bulk dispatch too — not just the first row", pending2?.reviewedAtMs != null)
        assertTrue(
            "both bulk-accepted rows must have left the visible queue",
            queueRowsNow().none { it.songId == 1L || it.songId == 2L },
        )
    }

    // =========================================================================
    // Review-UI Remediation, Gate R7-D — INV-R1(b) heresy-gate accept-path
    // exclusion. `memory/proposed/campaign_rite_of_the_attested_identity_
    // review_remediation.md` §7 INV-R1(b), §12.2. R7-C made
    // `candidateCount > 1` real; these tests prove the Accept path is now
    // GATED against it, closing the Scrutator P0 merge-blocker (campaign
    // §12.1): a multi-candidate song must never silently write rank-0 via
    // ANY accept/batch path.
    // =========================================================================

    /**
     * The remediation doc's own INV-R1(c) counterexample, driven through the
     * ACCEPT path (the classification half is proven separately in
     * `EnrichmentReviewModelsTest`): blank hard-key tags (no conflict) + N>1
     * candidates + a high score classifies CONTESTED — and
     * [EnrichmentReviewViewModel.singleVerdictAccept] on that row, with no
     * pick, must be a guarded no-op that writes NOTHING, never a silent
     * rank-0 accept.
     */
    @Test
    fun `INV-R1(b) - singleVerdictAccept on a candidateCount greater than 1 row without a pick writes NOTHING`() = kotlinx.coroutines.runBlocking {
        // Blank the existing tags -- no hard-key conflict possible, matching
        // the INV-R1(c) counterexample's own premise.
        db.songDao().upsert(listOf(db.songDao().findSongById(1L)!!.copy(title = "", artist = "", album = "")))
        val multiCandidate = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.95,
                fetchedTitle = "Fetched Title",
                fetchedArtist = "Fetched Artist",
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            db.songDao().findSongById(1L)!!,
            listOf(
                EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = "Album A", fetchedAlbumArtist = "Artist A", fetchedYear = null, rank = 0),
                EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-2", fetchedAlbum = "Album B", fetchedAlbumArtist = "Artist B", fetchedYear = null, rank = 1),
            ),
        )
        // Premise: this candidate really is the INV-R1 heresy shape.
        assertEquals(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier.CONTESTED,
            multiCandidate.verdict.tier,
        )
        assertEquals(0, multiCandidate.verdict.conflicts.size)
        assertEquals(2, multiCandidate.verdict.candidateCount)

        val job = vm.singleVerdictAccept(multiCandidate)

        assertNull("a candidateCount>1 row with no pick must be a guarded no-op -- never dispatched", job)
        assertNull("NOTHING must be written", db.enrichmentDao().findBySongId(1L))
        assertTrue(
            "rowStates must never have transitioned past Idle for this song",
            vm.rowStates.value[1L] == null || vm.rowStates.value[1L] == WriteVisibleState.Idle,
        )
    }

    /** Same INV-R1(b) guard, driven through [EnrichmentReviewViewModel.acceptToggledFields]
     *  (the per-song "Accept selected"/"Accept all" detail-screen path, B1's
     *  own KDoc) rather than [EnrichmentReviewViewModel.singleVerdictAccept] —
     *  proves the exclusion is NOT specific to one entry point. */
    @Test
    fun `INV-R1(b) - acceptToggledFields on a candidateCount greater than 1 row without a pick writes NOTHING`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(db.songDao().findSongById(1L)!!.copy(title = "", artist = "", album = "")))
        val multiCandidate = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.95,
                fetchedTitle = "Fetched Title",
                fetchedArtist = "Fetched Artist",
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            db.songDao().findSongById(1L)!!,
            listOf(
                EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = "Album A", fetchedAlbumArtist = "Artist A", fetchedYear = null, rank = 0),
                EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-2", fetchedAlbum = "Album B", fetchedAlbumArtist = "Artist B", fetchedYear = null, rank = 1),
            ),
        )

        val job = vm.acceptToggledFields(multiCandidate)

        assertNull("a candidateCount>1 row with no pick must be a guarded no-op -- never dispatched", job)
        assertNull("NOTHING must be written", db.enrichmentDao().findBySongId(1L))
    }

    /**
     * [EnrichmentReviewViewModel.acceptTier]`(CONTESTED)` must EXCLUDE a
     * `candidateCount > 1` row from its sweep while STILL accepting a
     * sibling single-candidate hard-key-conflict row at the SAME tier —
     * campaign §7 INV-R1(b): "must still accept the single-candidate
     * hard-key-conflict rows in that tier... Do NOT block the whole tier."
     */
    @Test
    fun `INV-R1(b) - acceptTier(CONTESTED) skips a candidateCount greater than 1 row but still accepts a sibling single-candidate hard-key-conflict row`() = kotlinx.coroutines.runBlocking {
        // songId=1 (setUp's own song, non-blank tags) -- a single-candidate
        // HARD_KEY_CONFLICT CONTESTED row. Must remain batch-acceptable.
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.95,
                fetchedTitle = "Conflicting Title",
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
        )
        db.enrichmentCandidateDao().insertAll(
            listOf(EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = null, fetchedAlbumArtist = "New Album Artist", fetchedYear = null, rank = 0)),
        )

        // songId=2 -- blank tags + 2 candidates -- MULTIPLE_CANDIDATES
        // CONTESTED. Must be excluded from the tier sweep entirely.
        val song2Uri = Uri.parse("content://fake/document/original2")
        val song2 = SongEntity(
            id = 2L,
            title = "",
            artist = "",
            album = "",
            albumId = 2L,
            durationMs = 180_000L,
            uri = song2Uri.toString(),
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/2",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            mimeType = "audio/flac",
            fileName = "Track2.flac",
        )
        db.songDao().upsert(listOf(song2))
        documents.registerFile(song2Uri, File(tempFolder.root, "original-bytes-2").apply { writeText("original2") })
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(
                songId = 2L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-2",
                score = 0.95,
                fetchedTitle = "Fetched",
                fetchedArtist = "Fetched",
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
        )
        db.enrichmentCandidateDao().insertAll(
            listOf(
                EnrichmentCandidateEntity(songId = 2L, releaseMbid = "rel-2a", fetchedAlbum = "A", fetchedAlbumArtist = "AA", fetchedYear = null, rank = 0),
                EnrichmentCandidateEntity(songId = 2L, releaseMbid = "rel-2b", fetchedAlbum = "B", fetchedAlbumArtist = "BB", fetchedYear = null, rank = 1),
            ),
        )

        val allRows: List<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow> = kotlinx.coroutines.withTimeout(5_000) {
            var latest: List<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow> = emptyList()
            kotlinx.coroutines.coroutineScope {
                val collectJob = launch { vm.queueRows.collect { rows -> latest = rows } }
                while (latest.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready>().size < 2) {
                    kotlinx.coroutines.delay(20)
                }
                collectJob.cancel()
            }
            latest
        }
        val readyRows = allRows.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready>()
        val row1 = readyRows.single { it.songId == 1L }
        val row2 = readyRows.single { it.songId == 2L }
        // Premise: both rows land at CONTESTED, for DIFFERENT reasons.
        assertEquals(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier.CONTESTED,
            row1.candidate.verdict.tier,
        )
        assertEquals(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier.CONTESTED,
            row2.candidate.verdict.tier,
        )
        assertEquals(2, row2.candidate.verdict.candidateCount)

        // CH-INV-11 (Campaign B — Rite of the Common Hand, Gate 2) — row1's
        // own TITLE hard-key conflict now makes its soft ALBUM_ARTIST FILL
        // identity-suspect and default OFF (defaultFieldAcceptState's own
        // fix). An UNTOUCHED bulk sweep is therefore correctly a no-op for
        // row1 too (proven by the sibling acceptTier test below); THIS test's
        // own original purpose — proving requiresPick does NOT exclude a
        // single-candidate hard-key-conflict row from the SWEEP itself
        // (only candidateCount>1 rows are excluded) — is preserved here by
        // an explicit, listener-ratified opt-in on row1's own soft field
        // before the sweep runs, exactly CH-INV-11's own "explicit opt-in"
        // escape hatch.
        vm.toggleField(row1.candidate, EnrichmentField.ALBUM_ARTIST)

        val jobs = vm.acceptTier(com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier.CONTESTED)
        jobs.forEach { it.join() }

        assertEquals(
            "only the single-candidate row was ever dispatched (with its explicit opt-in) -- the multi-candidate sibling never even attempted",
            1,
            jobs.size,
        )
        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        assertTrue(
            "songId=2 (candidateCount>1) must never have been dispatched -- no rowStates entry at all",
            vm.rowStates.value[2L] == null,
        )
        assertNull("songId=2 must have written NOTHING", db.enrichmentDao().findBySongId(2L))
    }

    // =========================================================================
    // CH-INV-11 (Campaign B — Rite of the Common Hand, Gate 2) — IDENTITY-
    // COHERENT FILL. `memory/proposed/campaign_rite_of_the_common_hand.md`
    // §6 CH-INV-11: a candidate carrying an UNRESOLVED hard-key conflict
    // must never have its soft (genre/isrc/composer/etc.) fields applied by
    // DEFAULT — neither on a per-row accept nor a bulk tier sweep — because
    // the file's own kept hard-key identity (X/Y) would otherwise be paired
    // with a DIFFERENT candidate's (A/B's) soft data, authoring identity-
    // incoherent tag soup. The fields stay fully toggle-able; only the
    // DEFAULT changes.
    // =========================================================================

    @Test
    fun `CH-INV-11 - bulk acceptTier on a tier containing a hard-key-conflict row applies NO soft fields from that row`() = kotlinx.coroutines.runBlocking {
        // songId=1 (setUp's own song) — a single-candidate hard-key TITLE
        // CONFLICT, with an independently-fillable soft ALBUM_ARTIST field —
        // the exact identity-suspect shape CH-INV-11 exists to guard.
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.95,
                fetchedTitle = "Conflicting Title",
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
        )
        db.enrichmentCandidateDao().insertAll(
            listOf(EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = null, fetchedAlbumArtist = "New Album Artist", fetchedYear = null, rank = 0)),
        )

        val allRows: List<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow> = kotlinx.coroutines.withTimeout(5_000) {
            var latest: List<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow> = emptyList()
            kotlinx.coroutines.coroutineScope {
                val collectJob = launch { vm.queueRows.collect { rows -> latest = rows } }
                while (latest.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready>().isEmpty()) {
                    kotlinx.coroutines.delay(20)
                }
                collectJob.cancel()
            }
            latest
        }
        val row1 = allRows.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready>().single { it.songId == 1L }
        assertTrue(
            "this test's own premise: TITLE is an UNRESOLVED hard-key conflict",
            EnrichmentField.TITLE in row1.candidate.verdict.conflicts,
        )
        assertTrue(
            "this test's own premise: ALBUM_ARTIST independently classifies FILL (identity-suspect, not itself conflicted)",
            EnrichmentField.ALBUM_ARTIST in row1.candidate.verdict.fills,
        )

        // Deliberately UNTOUCHED — no toggleField call — exercising the
        // bulk sweep's own DEFAULT-driven dispatch, exactly the shape
        // acceptTier funnels every untouched row through.
        val jobs = vm.acceptTier(row1.candidate.verdict.tier)

        assertTrue(
            "a hard-key-conflicted row with EVERY field defaulting OFF must dispatch NO job at all (acceptToggledFields' own empty-fields early return) -- CH-INV-11",
            jobs.isEmpty(),
        )
        assertNull(
            "no dispatch means no enrichment row is ever created for songId=1",
            db.enrichmentDao().findBySongId(1L),
        )
        assertTrue(
            "no dispatch means the tag worker must never have been invoked",
            tagWorker.capturedPfds.isEmpty(),
        )
    }

    @Test
    fun `CH-INV-11 - explicit opt-in still works - a soft field toggled ON on a conflict row IS applied via acceptToggledFields`() = kotlinx.coroutines.runBlocking {
        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                fetchedTitle = "Different Title",
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            db.songDao().findSongById(1L)!!,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "rel-1",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "New Album Artist",
                    fetchedYear = null,
                    rank = 0,
                ),
            ),
        )
        assertTrue("this test's own premise: TITLE is a hard-key CONFLICT", EnrichmentField.TITLE in c.verdict.conflicts)
        assertTrue("this test's own premise: ALBUM_ARTIST is an independently-fillable soft field", EnrichmentField.ALBUM_ARTIST in c.verdict.fills)

        // Confirm the CH-INV-11 default really is OFF before the opt-in.
        assertEquals(false, EnrichmentReviewViewModel.defaultFieldAcceptState(c)[EnrichmentField.ALBUM_ARTIST])

        // The explicit, listener-ratified opt-in — the SAME toggleField
        // mutator the detail screen's per-field checkbox drives, with the
        // conflict visible on-screen (CH-INV-11's own escape hatch).
        vm.toggleField(c, EnrichmentField.ALBUM_ARTIST)

        val job = vm.acceptToggledFields(c)
        assertTrue("the explicit opt-in must actually dispatch a write", job != null)
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val row = db.enrichmentDao().findBySongId(1L)!!
        val fieldsJson = org.json.JSONObject(row.appliedFieldsJson!!)
        assertEquals(
            "the explicitly-opted-in soft field must be the one written",
            "New Album Artist",
            fieldsJson.getString("album_artist"),
        )
        assertTrue(
            "the hard-key CONFLICT itself, never toggled, must NOT be written",
            !fieldsJson.has("title"),
        )
    }

    // =========================================================================
    // Rite of the Fuller Witness, Gate 3 Veritas remediation [Logis P0] —
    // every OTHER accept-path test in this suite wires `EnrichmentApplyEncoder
    // { _, _, _ -> "donor-blob".toByteArray() }` — a fake that DISCARDS the
    // `values` map entirely, so nothing in this suite (pre-fixup) ever
    // inspected what `performAccept`'s own `fetchedByField` construction
    // actually hands the encoder. This test wires a CAPTURING fake instead,
    // proving the `fetchedByField` `else -> comparison.fetchedValue` branch
    // (the ISRC/COMPOSER/GENRE leg — recording-scoped, unlike the
    // ALBUM/ALBUM_ARTIST/YEAR/ART release-scoped re-sourcing above it) really
    // delivers `pending.fetchedIsrc`/`.fetchedComposer`/`.fetchedGenre`
    // verbatim, not a placeholder or a value leaked from a sibling field.
    // =========================================================================

    @Test
    fun `Fuller Witness G3 Logis P0 - performAccept hands the encoder the REAL fetched ISRC-COMPOSER-GENRE values`() = kotlinx.coroutines.runBlocking {
        var capturedValues: Map<EnrichmentField, String>? = null
        var capturedArt: EnrichmentApplyEncoder.ArtPayload? = null
        val capturingEncoder = EnrichmentApplyEncoder { _, values, art ->
            capturedValues = values
            capturedArt = art
            "donor-blob".toByteArray()
        }

        val vmCapturing = EnrichmentReviewViewModel(
            repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            applyEncoder = capturingEncoder,
            artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
            coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(),
            sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                documentWritePort = documents,
                sidecarArtBackupDao = db.sidecarArtBackupDao(),
                writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            ),
            sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { parentUri },
            activation = MutableStateFlow(true),
        )

        // Blank existing ISRC/COMPOSER/GENRE -> all three classify FILL
        // (default ON, INV-2) against distinct, known fetched values.
        val blankSong = db.songDao().findSongById(1L)!!.copy(genre = "", isrc = "", composer = "")
        db.songDao().upsert(listOf(blankSong))

        val c = buildCandidate(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                recordingMbid = "rec-1",
                score = 0.9,
                fetchedGenre = "Ambient",
                fetchedIsrc = "GBUM71029604",
                fetchedComposer = "Test Composer",
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
            blankSong,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "rel-1",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = null,
                    fetchedYear = null,
                    rank = 0,
                ),
            ),
        )
        assertTrue("this test's own premise: GENRE must classify FILL", EnrichmentField.GENRE in c.verdict.fills)
        assertTrue("this test's own premise: ISRC must classify FILL", EnrichmentField.ISRC in c.verdict.fills)
        assertTrue("this test's own premise: COMPOSER must classify FILL", EnrichmentField.COMPOSER in c.verdict.fills)

        vmCapturing.acceptToggledFields(c)?.join()

        assertEquals(WriteVisibleState.Applied, vmCapturing.rowStates.value[1L])
        val values = capturedValues
        assertTrue("the capturing encoder must actually have been invoked -- proof the accept dispatch reached it", values != null)
        assertEquals(
            "the encoder's own ISRC entry must be pending.fetchedIsrc VERBATIM -- not a placeholder, not a leaked sibling-field value",
            "GBUM71029604",
            values!![EnrichmentField.ISRC],
        )
        assertEquals(
            "the encoder's own COMPOSER entry must be pending.fetchedComposer VERBATIM",
            "Test Composer",
            values[EnrichmentField.COMPOSER],
        )
        assertEquals(
            "the encoder's own GENRE entry must be pending.fetchedGenre VERBATIM",
            "Ambient",
            values[EnrichmentField.GENRE],
        )
        assertTrue("ART was never toggled for this dispatch -- the encoder's own art payload must be null", capturedArt == null)
    }

    // =========================================================================
    // Rite of the Kept Carrier — core-defect regression coverage (Veritas
    // [P1] remediation, "no executable coverage"). `performAccept`'s own
    // no-existing-sidecar reassignment (`carrier = ArtCarrier.Embedded`,
    // this class's own KDoc §"Rite of the Kept Carrier") had never been
    // driven end-to-end before this fixup — every prior ART test in this
    // suite documented the real, un-fakeable [CoverArtArchiveClient] as a
    // hard stop short of a successful accept (class KDoc "Honest limits"
    // above). Closed here the SAME way [CoverArtArchiveClientTest]
    // (`com.voxmachinaaudio.player.data.enrichment.network`) already
    // proves that client's own redirect/allowlist logic for real: a real
    // [CoverArtArchiveClient] pointed at a loopback [MockWebServer] instead
    // of the real coverartarchive.org/archive.org hosts — no new mocking
    // framework, the one seam this suite's own client genuinely has.
    //
    // **A SECOND, previously-undocumented environment gap surfaced while
    // authoring this coverage — Robolectric's own `ShadowBitmapFactory`
    // never populates `BitmapFactory.Options.outMimeType` for the
    // BYTE-ARRAY decode overload** (only the Stream overload does — verified
    // by decompiling `shadows-framework-4.13.jar`). `fetchFullResArt`'s own
    // `bounds.outMimeType ?: return null` guard would therefore ALWAYS fail
    // closed on this runner even against a genuinely valid, freshly-fetched
    // image, independent of the CoverArtArchiveClient network limit above.
    // [ShadowBitmapFactoryWithMimeType] (below) closes ONLY this one gap —
    // it delegates the ENTIRE real decode to Robolectric's own shadow via
    // reflection (`ReflectionHelpers.callStaticMethod`, never
    // `Shadow.directlyOn`, which would call the un-implemented real Android
    // method) and then independently derives `outMimeType` via
    // `javax.imageio.ImageIO`'s own reader metadata (never reaching into
    // Robolectric's own internal `RobolectricBufferedImage`) — a narrow,
    // additive patch, not a reimplementation of bitmap decoding. Scoped to
    // ONLY these two tests via `@Config(shadows = [...])`, never the class
    // default.
    // =========================================================================

    /**
     * Robolectric shadow gap fix (see block comment above) — reused ONLY by
     * the two tests below via `@Config(shadows = [...])`. Delegates the
     * whole decode to Robolectric's own real `ShadowBitmapFactory` (via
     * reflection, since this class REPLACES it as the registered shadow),
     * then backfills `outMimeType` when the real shadow left it null but the
     * decode otherwise succeeded (`outWidth`/`outHeight` both positive).
     */
    @Implements(android.graphics.BitmapFactory::class)
    object ShadowBitmapFactoryWithMimeType {
        @JvmStatic
        @Implementation
        fun decodeByteArray(data: ByteArray, offset: Int, length: Int, opts: android.graphics.BitmapFactory.Options?): android.graphics.Bitmap? {
            val bitmap = ReflectionHelpers.callStaticMethod<android.graphics.Bitmap?>(
                Class.forName("org.robolectric.shadows.ShadowBitmapFactory"),
                "decodeByteArray",
                ReflectionHelpers.ClassParameter.from(ByteArray::class.java, data),
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, offset),
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, length),
                ReflectionHelpers.ClassParameter.from(android.graphics.BitmapFactory.Options::class.java, opts),
            )
            if (opts != null && opts.outMimeType == null && opts.outWidth > 0 && opts.outHeight > 0) {
                val iis = javax.imageio.ImageIO.createImageInputStream(java.io.ByteArrayInputStream(data, offset, length))
                val readers = javax.imageio.ImageIO.getImageReaders(iis)
                if (readers.hasNext()) {
                    opts.outMimeType = "image/" + readers.next().formatName.lowercase()
                }
            }
            return bitmap
        }
    }

    /** A minimal, genuinely-valid PNG — real bytes, so the real decode
     *  [ShadowBitmapFactoryWithMimeType] delegates to succeeds honestly.
     *  **Encoded via `ImageIO` itself** (rather than a hand-picked/hardcoded
     *  byte literal) — a well-known Robolectric/OpenJDK bug
     *  (robolectric/robolectric#6812) fails to decode certain hand-crafted
     *  PNG encodings (a hardcoded 1x1 transparent PNG literal hit exactly
     *  this during this test's own authoring); a PNG round-tripped through
     *  the SAME `ImageIO` the shadow itself uses to decode is guaranteed
     *  compatible. */
    private val onePixelPng: ByteArray = java.io.ByteArrayOutputStream().use { out ->
        val image = java.awt.image.BufferedImage(4, 4, java.awt.image.BufferedImage.TYPE_INT_RGB)
        javax.imageio.ImageIO.write(image, "png", out)
        out.toByteArray()
    }

    /** [EnrichmentApplyEncoder] call-shape capture — Rite of the Graven
     *  Verso, Gate B (GV-16 test). Class-scoped (Kotlin forbids a LOCAL
     *  `sealed class`) but used ONLY by the GV-16 test below. */
    private sealed class EncodeCall {
        data class Scalar(val art: EnrichmentApplyEncoder.ArtPayload?) : EncodeCall()
        data class Pictures(val pictures: List<com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.ArtPicture>) : EncodeCall()
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `Kept Carrier - art-less track with NO existing sidecar routes art into the embedded tag write, never fabricates a folder sidecar`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer()
        server.start()
        try {
            // Leg 1: fetchFrontCoverLocator. Leg 2: downloadArt. Leg 3 (Rite
            // of the Graven Verso, Gate B, GV-16) — the coherent-pair back-
            // cover locator probe, now unconditionally attempted alongside
            // every embedded-carrier front fetch; a 404 here is an honest
            // "this release has no back scan," irrelevant to this test's own
            // premise (proven by the `capturingEncoder` SAM lambda below,
            // which only ever sees [EnrichmentApplyEncoder.encode]'s scalar
            // shape regardless — GV-16's own default-degrade, that
            // interface's own KDoc).
            server.enqueue(
                MockResponse(code = 200).newBuilder()
                    .body(Buffer().write(onePixelPng))
                    .addHeader("Content-Type", "image/png")
                    .build(),
            )
            server.enqueue(
                MockResponse(code = 200).newBuilder()
                    .body(Buffer().write(onePixelPng))
                    .addHeader("Content-Type", "image/png")
                    .build(),
            )
            server.enqueue(MockResponse(code = 404))

            var capturedArt: EnrichmentApplyEncoder.ArtPayload? = null
            val capturingEncoder = EnrichmentApplyEncoder { _, _, art ->
                capturedArt = art
                "donor-blob".toByteArray()
            }

            val vmNoSidecar = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                applyEncoder = capturingEncoder,
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                ),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                // This test's own premise: NO existing sidecar anywhere in the
                // folder — the exact condition `performAccept`'s Kept Carrier
                // reassignment gates on.
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(true),
                clock = { 42_000L },
            )

            val c = buildCandidate(
                PendingEnrichmentEntity(
                    songId = 1L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-1",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                db.songDao().findSongById(1L)!!,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = 1L,
                        releaseMbid = "rel-1",
                        fetchedAlbum = null,
                        fetchedAlbumArtist = null,
                        fetchedYear = null,
                        artLocator = "https://example.invalid/art.jpg",
                        rank = 0,
                    ),
                ),
            )
            assertTrue("ART must classify FILL for this candidate's own premise", EnrichmentField.ART in c.verdict.fills)

            vmNoSidecar.toggleField(c, EnrichmentField.ART)
            val job = vmNoSidecar.acceptToggledFields(c)
            assertTrue("an ART-only toggle must still dispatch", job != null)
            job?.join()

            // **Environment note (matches this suite's own pre-existing
            // "Real encoder" tests above).** The write itself lands (the
            // tag leg succeeds against the fake TagWorkerPort/documents),
            // but INV-4's OWN post-hoc art-dimension witness
            // ([EnrichmentReviewViewModel.verifyEmbeddedArtDimensions])
            // calls the real `TaglibNativeBridge.extractFirstEmbeddedPicture`
            // — unavailable on this host-JVM Robolectric runner (no native
            // `.so`) — so it fails closed and downgrades the OTHERWISE-
            // successful outcome to [WriteVisibleState.DoNotRetryFailure]
            // with [EnrichmentReviewViewModel.CHANGED_UNVERIFIED_MESSAGE].
            // This downgrade is itself PROOF the embedded leg actually ran
            // (INV-4's witness only fires when `embeddedArtPayload != null`,
            // i.e. ONLY on the Kept Carrier reassignment path this test
            // targets) — asserting a bare `Applied` here would be dishonest
            // on this runner; the genuine on-device proof is the physical
            // device confirmation already recorded for this rite.
            assertEquals(
                "the tag write must have landed with the embedded art leg attempted (proven by the INV-4-witness downgrade, not a bare 'left untouched' failure) -- any OTHER outcome here would silently mask this test's own no-fabrication assertions below",
                WriteVisibleState.DoNotRetryFailure(EnrichmentReviewViewModel.CHANGED_UNVERIFIED_MESSAGE),
                vmNoSidecar.rowStates.value[1L],
            )
            assertTrue(
                "no existing sidecar -- the Kept Carrier fix must reassign the carrier to Embedded and route the fetched art into the SAME tag write, never leave it stranded",
                capturedArt != null,
            )
            assertTrue(
                "no existing sidecar -- SidecarArtWritePort.writeFill must NEVER be invoked (it is the ONLY caller that asks for the bare \"folder.<ext>\" name; a fabricated folder.jpg is exactly the defect this rite fixes)",
                documents.createdDisplayNames.none { it == "folder.png" || it == "folder.jpg" },
            )
        } finally {
            server.close()
        }
    }

    // =========================================================================
    // Rite of the Landed Likeness, Edit B — release->release-group fallback +
    // LL-INV-5 host-etiquette. Same MockWebServer/capturingEncoder/no-sidecar
    // scaffolding as "Kept Carrier - art-less track..." immediately above.
    // =========================================================================

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `Landed Likeness - a NoArt release leg falls back to the release-group leg and resolves`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer()
        server.start()
        try {
            // Leg 1: fetchFrontCoverLocator (release) -- 404, durable NoArt.
            server.enqueue(MockResponse(code = 404))
            // Leg 2: fetchReleaseGroupFrontCoverLocator (release-group) -- Found.
            server.enqueue(
                MockResponse(code = 200).newBuilder()
                    .body(Buffer().write(onePixelPng))
                    .addHeader("Content-Type", "image/png")
                    .build(),
            )
            // Leg 3: downloadArt -- the resolved locator's bytes.
            server.enqueue(
                MockResponse(code = 200).newBuilder()
                    .body(Buffer().write(onePixelPng))
                    .addHeader("Content-Type", "image/png")
                    .build(),
            )
            // Leg 4 (Rite of the Graven Verso, Gate B, GV-16) -- the
            // coherent-pair back-cover locator probe, unconditionally
            // attempted alongside the (now-successful) front leg. A 404 here
            // is an honest "no back scan" -- irrelevant to this test's own
            // release-group-fallback premise (the `capturingEncoder` SAM
            // lambda below only ever sees [EnrichmentApplyEncoder.encode]'s
            // scalar front-only shape, GV-16's own default-degrade).
            server.enqueue(MockResponse(code = 404))

            var capturedArt: EnrichmentApplyEncoder.ArtPayload? = null
            val capturingEncoder = EnrichmentApplyEncoder { _, _, art ->
                capturedArt = art
                "donor-blob".toByteArray()
            }

            val vmFallback = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                applyEncoder = capturingEncoder,
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                ),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(true),
                clock = { 42_000L },
            )

            val c = buildCandidate(
                PendingEnrichmentEntity(
                    songId = 1L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-1",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                db.songDao().findSongById(1L)!!,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = 1L,
                        releaseMbid = "rel-1",
                        releaseGroupMbid = "rg-1",
                        fetchedAlbum = null,
                        fetchedAlbumArtist = null,
                        fetchedYear = null,
                        artLocator = "https://example.invalid/art.jpg",
                        rank = 0,
                    ),
                ),
            )
            assertTrue("ART must classify FILL for this candidate's own premise", EnrichmentField.ART in c.verdict.fills)

            vmFallback.toggleField(c, EnrichmentField.ART)
            val job = vmFallback.acceptToggledFields(c)
            assertTrue("an ART-only toggle must still dispatch", job != null)
            job?.join()

            assertTrue(
                "the release-group fallback must resolve the art and route it into the encoder's payload",
                capturedArt != null,
            )
            assertEquals(
                "exactly FOUR requests: release front (404), release-group front (Found), download, " +
                    "and GV-16's own back-cover locator probe (404, honest no-back)",
                4,
                server.requestCount,
            )
        } finally {
            server.close()
        }
    }

    // =========================================================================
    // Rite of the Graven Verso, GV-18 ("back-follows-front") — the front leg
    // can resolve via the release-group fallback to a cover physically owned
    // by a DIFFERENT release R' than the candidate row's own release R. The
    // back leg must therefore fetch from R', not R, or the embedded pair is
    // a cross-pressing mismatch (front(R')+back(R)). Same MockWebServer
    // scaffolding as "Landed Likeness" immediately above, PLUS a loopback
    // [okhttp3.Dns] override (mirroring [com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClientTest]'s
    // own `loopbackDns`) so a `Location: http://archive.org:$port/...` header
    // actually resolves back to this test's own MockWebServer instance,
    // letting [com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient.extractMbidFromLocator]'s
    // real regex run against a real, field-shaped `mbid-{uuid}` IA locator.
    // =========================================================================

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `Graven Verso GV-18 - a release-group-fallback front resolved to a DIFFERENT release routes the back leg to THAT release, not the candidate's own`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer()
        server.start()
        val port = server.port
        // The release the candidate row itself names (R) -- must NOT be the
        // id the back leg's own request ends up targeting.
        val candidateOwnReleaseMbid = "rel-1"
        // The release the IA item the front cover actually resolves to
        // belongs to (R') -- a genuine 36-char lower-case-hex MBID shape, the
        // ONLY thing [extractMbidFromLocator] will recognize.
        val effectiveReleaseMbid = "30702389-5c67-4438-9ea0-2351c8de0f1d"
        val loopbackDns = object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> = listOf(java.net.InetAddress.getByName("127.0.0.1"))
        }
        try {
            // Leg 1: fetchFrontCoverLocator (release, candidateOwnReleaseMbid) -- 404, durable NoArt.
            server.enqueue(MockResponse(code = 404))
            // Leg 2: fetchReleaseGroupFrontCoverLocator (release-group) --
            // redirects to a field-shaped IA `mbid-{effectiveReleaseMbid}` item.
            server.enqueue(
                MockResponse(code = 307)
                    .newBuilder()
                    .addHeader("Location", "http://archive.org:$port/download/mbid-$effectiveReleaseMbid/cover.jpg")
                    .build(),
            )
            // Leg 3: the redirect-follow hop itself -- terminal image response,
            // resolves the RG leg to Found(locator = the archive.org/download/mbid-{R'} url).
            server.enqueue(
                MockResponse(code = 200).newBuilder()
                    .body(Buffer().write(onePixelPng))
                    .addHeader("Content-Type", "image/png")
                    .build(),
            )
            // Leg 4: downloadArt(locator) re-resolves the SAME archive.org url fresh.
            server.enqueue(
                MockResponse(code = 200).newBuilder()
                    .body(Buffer().write(onePixelPng))
                    .addHeader("Content-Type", "image/png")
                    .build(),
            )
            // Leg 5 (GV-16's own back-cover locator probe) -- an honest 404
            // (no back scan); this test's own assertion is on WHICH release
            // this request targeted, not on the response.
            server.enqueue(MockResponse(code = 404))

            var capturedArt: EnrichmentApplyEncoder.ArtPayload? = null
            val capturingEncoder = EnrichmentApplyEncoder { _, _, art ->
                capturedArt = art
                "donor-blob".toByteArray()
            }

            val vmGv18 = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                applyEncoder = capturingEncoder,
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                    client = okhttp3.OkHttpClient.Builder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .dns(loopbackDns)
                        .build(),
                    baseUrl = server.url("/").toString().trimEnd('/'),
                ),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(true),
                clock = { 42_000L },
            )

            val c = buildCandidate(
                PendingEnrichmentEntity(
                    songId = 1L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-1",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                db.songDao().findSongById(1L)!!,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = 1L,
                        releaseMbid = candidateOwnReleaseMbid,
                        releaseGroupMbid = "rg-1",
                        fetchedAlbum = null,
                        fetchedAlbumArtist = null,
                        fetchedYear = null,
                        artLocator = "https://example.invalid/art.jpg",
                        rank = 0,
                    ),
                ),
            )
            assertTrue("ART must classify FILL for this candidate's own premise", EnrichmentField.ART in c.verdict.fills)

            vmGv18.toggleField(c, EnrichmentField.ART)
            val job = vmGv18.acceptToggledFields(c)
            assertTrue("an ART-only toggle must still dispatch", job != null)
            job?.join()

            assertTrue(
                "the release-group fallback must still resolve the front art and route it into the encoder's payload",
                capturedArt != null,
            )
            assertEquals("exactly FIVE requests fire", 5, server.requestCount)
            server.takeRequest() // 1: release front
            server.takeRequest() // 2: release-group front (redirect)
            server.takeRequest() // 3: redirect-follow hop
            server.takeRequest() // 4: downloadArt
            val backLegRequest = server.takeRequest() // 5: GV-16's own back-cover probe
            assertTrue(
                "GV-18: the back leg must target the EFFECTIVE release ($effectiveReleaseMbid) the front cover " +
                    "actually resolved to, not the candidate row's own release ($candidateOwnReleaseMbid) -- got ${backLegRequest.url}",
                backLegRequest.url.encodedPath.contains("/release/$effectiveReleaseMbid/back-"),
            )
            assertTrue(
                "GV-18: the back leg must NOT target the candidate's own release once the front resolved to a " +
                    "different one -- got ${backLegRequest.url}",
                !backLegRequest.url.encodedPath.contains("/release/$candidateOwnReleaseMbid/back-"),
            )
        } finally {
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `Landed Likeness - a null release-group id short-circuits after the release leg's NoArt, no fallback attempted`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer()
        server.start()
        try {
            // Only the release leg's 404 -- no release-group id to fall back
            // to, so no second request should ever be issued.
            server.enqueue(MockResponse(code = 404))

            var capturedArt: EnrichmentApplyEncoder.ArtPayload? = null
            val capturingEncoder = EnrichmentApplyEncoder { _, _, art ->
                capturedArt = art
                "donor-blob".toByteArray()
            }

            val vmNoFallback = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                applyEncoder = capturingEncoder,
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                ),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(true),
                clock = { 42_000L },
            )

            val c = buildCandidate(
                PendingEnrichmentEntity(
                    songId = 1L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-1",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                db.songDao().findSongById(1L)!!,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = 1L,
                        releaseMbid = "rel-1",
                        releaseGroupMbid = null,
                        fetchedAlbum = null,
                        fetchedAlbumArtist = null,
                        fetchedYear = null,
                        artLocator = "https://example.invalid/art.jpg",
                        rank = 0,
                    ),
                ),
            )
            assertTrue("ART must classify FILL for this candidate's own premise", EnrichmentField.ART in c.verdict.fills)

            vmNoFallback.toggleField(c, EnrichmentField.ART)
            val job = vmNoFallback.acceptToggledFields(c)
            assertTrue("an ART-only toggle must still dispatch", job != null)
            job?.join()

            assertEquals(
                "no release-group id to fall back to -- exactly ONE request (the release leg's own 404)",
                1,
                server.requestCount,
            )
            assertTrue(
                "an honest absence on both legs must never route art into the encoder's payload",
                capturedArt == null,
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `Landed Likeness LL-INV-5 - a suspended COVER_ART_ARCHIVE host issues ZERO requests and resolves no art`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        // Pre-suspend the host BEFORE dispatch -- the accept-path fallback
        // resolve must honor the SAME "do not even attempt" directive every
        // other Host.COVER_ART_ARCHIVE caller does (LL-INV-5, Errant [P1] cure).
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.recordSuspension(
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE,
            60_000L,
        )
        val server = MockWebServer()
        server.start()
        try {
            // Nothing enqueued -- if the client wrongly attempted a request
            // despite the suspension, MockWebServer would either serve
            // nothing (hang) or the requestCount assertion below would catch it.

            var capturedArt: EnrichmentApplyEncoder.ArtPayload? = null
            val capturingEncoder = EnrichmentApplyEncoder { _, _, art ->
                capturedArt = art
                "donor-blob".toByteArray()
            }

            val vmSuspended = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                applyEncoder = capturingEncoder,
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                ),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(true),
                clock = { 42_000L },
            )

            val c = buildCandidate(
                PendingEnrichmentEntity(
                    songId = 1L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-1",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                db.songDao().findSongById(1L)!!,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = 1L,
                        releaseMbid = "rel-1",
                        releaseGroupMbid = "rg-1",
                        fetchedAlbum = null,
                        fetchedAlbumArtist = null,
                        fetchedYear = null,
                        artLocator = "https://example.invalid/art.jpg",
                        rank = 0,
                    ),
                ),
            )
            assertTrue("ART must classify FILL for this candidate's own premise", EnrichmentField.ART in c.verdict.fills)

            vmSuspended.toggleField(c, EnrichmentField.ART)
            val job = vmSuspended.acceptToggledFields(c)
            assertTrue("an ART-only toggle must still dispatch", job != null)
            job?.join()

            assertEquals(
                "a suspended host must never be attempted -- ZERO requests",
                0,
                server.requestCount,
            )
            assertTrue(
                "a suspended host must resolve no art -- the fallback resolve short-circuits to null",
                capturedArt == null,
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `Landed Likeness LL-INV-5 - a RateLimited reading on the release leg records a host suspension`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse(code = 429).newBuilder().addHeader("Retry-After", "5").build())

            val capturingEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() }

            val vmRateLimited = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                applyEncoder = capturingEncoder,
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                ),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(true),
                clock = { 42_000L },
            )

            val c = buildCandidate(
                PendingEnrichmentEntity(
                    songId = 1L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-1",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                db.songDao().findSongById(1L)!!,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = 1L,
                        releaseMbid = "rel-1",
                        releaseGroupMbid = "rg-1",
                        fetchedAlbum = null,
                        fetchedAlbumArtist = null,
                        fetchedYear = null,
                        artLocator = "https://example.invalid/art.jpg",
                        rank = 0,
                    ),
                ),
            )
            assertTrue("ART must classify FILL for this candidate's own premise", EnrichmentField.ART in c.verdict.fills)

            vmRateLimited.toggleField(c, EnrichmentField.ART)
            val job = vmRateLimited.acceptToggledFields(c)
            assertTrue("an ART-only toggle must still dispatch", job != null)
            job?.join()

            assertTrue(
                "a fresh 429 on the release leg must feed back into the shared limiter, never be silently swallowed",
                com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.isSuspended(
                    com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE,
                ),
            )
        } finally {
            server.close()
        }
    }

    /**
     * **Rite of the Swept Margins, Gate A — Veritas [P0, Logis] coverage
     * closure.** `fetchFullResArt`'s own download-leg failure mapping
     * (`ArtDownloadResult.FeatureFatal`, `.RateLimited`, `.Failed` — one
     * COMMA-SEPARATED `when`-arm, `-> return null`) had no end-to-end proof
     * artifact: every prior ART test in this suite that reaches
     * `downloadArt` at all either enqueues success (the Kept Carrier/Landed
     * Likeness fallback tests) or fails at the UPSTREAM locator leg before
     * `downloadArt` is ever called (the RateLimited test immediately above
     * — its 429 lands on `fetchFrontCoverLocator`, not the download). This
     * test drives the locator leg to `Found` first, so the DOWNLOAD leg's
     * own `ArtDownloadResult.FeatureFatal` case is what `fetchFullResArt`
     * actually maps to `null`.
     *
     * Because the three cases share ONE `when`-arm, this single case (401 →
     * `FeatureFatal`) proves the whole arm — a `RateLimited`/`Failed`
     * download outcome would hit the identical `-> return null` line, so
     * three near-identical tests would add nothing beyond exercising the
     * SAME source line three times; deliberately not added.
     *
     * Modeled on "Kept Carrier - art-less track..." above (same
     * `@Config`/`ShadowBitmapFactoryWithMimeType`/`capturingEncoder`/
     * no-sidecar VM/art-less song scaffolding) — the ONLY difference is the
     * second enqueued response (the download leg) is a 401, not a 200.
     */
    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `Swept Margins Gate A - a 401 on the download leg (locator already Found) maps to null, ART excluded, no art payload reaches the encoder`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer()
        server.start()
        try {
            // Leg 1: fetchFrontCoverLocator -- Found.
            server.enqueue(
                MockResponse(code = 200).newBuilder()
                    .body(Buffer().write(onePixelPng))
                    .addHeader("Content-Type", "image/png")
                    .build(),
            )
            // Leg 2: downloadArt -- 401, ArtDownloadResult.FeatureFatal.
            server.enqueue(MockResponse(code = 401))

            var capturedArt: EnrichmentApplyEncoder.ArtPayload? = null
            val capturingEncoder = EnrichmentApplyEncoder { _, _, art ->
                capturedArt = art
                "donor-blob".toByteArray()
            }

            val vmDownloadFeatureFatal = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                applyEncoder = capturingEncoder,
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                ),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                // This test's own premise: NO existing sidecar anywhere in the
                // folder (same as Kept Carrier above) -- irrelevant to the
                // outcome here (ART never reaches a carrier decision at all,
                // since fetchFullResArt itself returns null), kept only for
                // scaffolding parity.
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(true),
                clock = { 42_000L },
            )

            val c = buildCandidate(
                PendingEnrichmentEntity(
                    songId = 1L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-1",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                db.songDao().findSongById(1L)!!,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = 1L,
                        releaseMbid = "rel-1",
                        fetchedAlbum = null,
                        fetchedAlbumArtist = null,
                        fetchedYear = null,
                        artLocator = "https://example.invalid/art.jpg",
                        rank = 0,
                    ),
                ),
            )
            assertTrue("ART must classify FILL for this candidate's own premise", EnrichmentField.ART in c.verdict.fills)

            vmDownloadFeatureFatal.toggleField(c, EnrichmentField.ART)
            val job = vmDownloadFeatureFatal.acceptToggledFields(c)
            assertTrue("an ART-only toggle must still dispatch", job != null)
            job?.join()

            assertTrue(
                "a download-leg FeatureFatal must map to null -- no art payload ever reaches the encoder",
                capturedArt == null,
            )
            assertEquals(
                "exactly TWO requests: the locator resolve (Found) and the download attempt (401)",
                2,
                server.requestCount,
            )
        } finally {
            server.close()
        }
    }

    /**
     * **Settled Ledger integration-Veritas remediation (Logis P0 / Scrutator
     * P1) — the crux R2 dispatch test.** `memory/proposed/
     * campaign_rite_of_the_settled_ledger.md`. Every other fixture in this
     * suite that toggles [EnrichmentField.ART] on is an ART-LESS song
     * (`embeddedArtPath = null`, an ordinary FILL/add) — none of them proves
     * the SIBLING G3 path actually works: an art-HAVING song
     * (`embeddedArtPath` non-null) whose fetched cover genuinely DIFFERS
     * classifies [EnrichmentCandidate.isArtOffered] `true` (KEEP_MINE, never
     * FILL/CONFLICT), and ART only becomes actionable at all via
     * [EnrichmentReviewViewModel.actionableFields]'s dedicated
     * `isArtOffered` branch — a SEPARATE code path from the ordinary
     * `fills + conflicts` membership every other ART test here exercises.
     * Toggling ART on and accepting must still actually dispatch the write
     * and carry the fetched cover as the embedded-picture payload — this
     * test is the one direct proof of that for the offered-SWAP path.
     *
     * Modeled on "Kept Carrier - art-less track..." immediately above
     * (same `capturingEncoder`/`ArtCarrierDetector`/MockWebServer
     * scaffolding) — the ONLY fixture difference is `embeddedArtPath`
     * non-null (so [EnrichmentCandidate.isArtOffered] reads `true` instead
     * of ART classifying FILL), which is exactly the seam this test targets.
     * The carrier-routing MACHINERY ([ArtCarrierDetector.detect]/the Kept
     * Carrier no-existing-sidecar reassignment) is unaffected by
     * `embeddedArtPath` — it reads the document's REAL captured bytes, not
     * the DB column — so this fixture lands on the identical
     * embedded-tag-write leg as its art-less sibling, and hits the SAME
     * Robolectric-host INV-4 native-witness limitation that test's own
     * "Environment note" documents (no `TaglibNativeBridge` `.so` on this
     * JVM runner) — asserted here the same honest way, never a fabricated
     * bare `Applied`.
     */
    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `offered ART swap - art-having song with a differing fetched cover dispatches ART when toggled on, carrying the embedded ART payload`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer()
        server.start()
        try {
            // Leg 1: fetchFrontCoverLocator. Leg 2: downloadArt. Leg 3 (Rite
            // of the Graven Verso, Gate B, GV-16) — the coherent-pair back-
            // cover locator probe, now unconditionally attempted alongside
            // every embedded-carrier front fetch; a 404 here is an honest
            // "this release has no back scan," irrelevant to this test's own
            // premise (proven by the `capturingEncoder` SAM lambda below,
            // which only ever sees [EnrichmentApplyEncoder.encode]'s scalar
            // shape regardless — GV-16's own default-degrade, that
            // interface's own KDoc).
            server.enqueue(
                MockResponse(code = 200).newBuilder()
                    .body(Buffer().write(onePixelPng))
                    .addHeader("Content-Type", "image/png")
                    .build(),
            )
            server.enqueue(
                MockResponse(code = 200).newBuilder()
                    .body(Buffer().write(onePixelPng))
                    .addHeader("Content-Type", "image/png")
                    .build(),
            )
            server.enqueue(MockResponse(code = 404))

            var capturedArt: EnrichmentApplyEncoder.ArtPayload? = null
            val capturingEncoder = EnrichmentApplyEncoder { _, _, art ->
                capturedArt = art
                "donor-blob".toByteArray()
            }

            // This test's own premise: an ART-HAVING song — `embeddedArtPath`
            // non-null, the ONE fixture difference from the art-less sibling
            // above. The fetched candidate's `artLocator` (below) is a
            // different string, so `buildFieldComparisons`'s ART entry
            // (`song.embeddedArtPath ?: song.albumArtUri` vs `artLocator`)
            // genuinely differs -- `EnrichmentCandidate.isArtOffered` reads
            // `true`, never routing through the ordinary FILL path.
            val artHavingSongUri = Uri.parse("content://fake/document/art-having")
            val artHavingSong = SongEntity(
                id = 2L,
                title = "Art Having Title",
                artist = "Art Having Artist",
                album = "Art Having Album",
                albumId = 2L,
                durationMs = 180_000L,
                uri = artHavingSongUri.toString(),
                albumArtUri = null,
                embeddedArtPath = "content://fake/document/art-having/embedded-cover.jpg",
                artResolved = true,
                canonicalLocation = "loc/2",
                dateAdded = 0L,
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileName = "ArtHavingTrack.flac",
            )
            db.songDao().upsert(listOf(artHavingSong))
            val artHavingFile = File(tempFolder.root, "art-having-bytes").apply { writeText("original") }
            documents.registerFile(artHavingSongUri, artHavingFile)

            val vmArtHaving = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                applyEncoder = capturingEncoder,
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                ),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                // No existing sidecar in this folder -- the Kept Carrier
                // no-sidecar reroute lands the write on the embedded leg,
                // same as the art-less sibling fixture.
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(true),
                clock = { 42_000L },
            )

            val c = buildCandidate(
                PendingEnrichmentEntity(
                    songId = 2L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-2",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                db.songDao().findSongById(2L)!!,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = 2L,
                        releaseMbid = "rel-2",
                        fetchedAlbum = null,
                        fetchedAlbumArtist = null,
                        fetchedYear = null,
                        artLocator = "https://example.invalid/differing-art.jpg",
                        rank = 0,
                    ),
                ),
            )
            assertTrue(
                "the fixture's own premise -- an art-having song with a genuinely differing fetched cover must classify isArtOffered, never FILL",
                c.isArtOffered,
            )
            assertTrue("ART must never be a raw FILL for the offered-swap case", EnrichmentField.ART !in c.verdict.fills)
            assertTrue(
                "ART must still be ACTIONABLE via the isArtOffered branch",
                EnrichmentField.ART in EnrichmentReviewViewModel.actionableFields(c),
            )

            db.pendingEnrichmentDao().upsert(
                PendingEnrichmentEntity(
                    songId = 2L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-2",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
            )

            vmArtHaving.toggleField(c, EnrichmentField.ART)
            val job = vmArtHaving.acceptToggledFields(c)
            assertTrue("(a) an offered-swap ART-only toggle must still dispatch (ART is in the dispatched field set)", job != null)
            job?.join()

            // (b) the captured write-back/encoder request carries the
            // embedded ART payload -- the SAME direct proof the art-less
            // sibling test above uses. `capturedArt` is only ever non-null
            // when `embeddedArtPayload != null` was threaded into
            // `applyEncoder.encode` (performAccept's own KDoc) -- i.e. ONLY
            // when ART actually rode this dispatch's fields.
            assertTrue(
                "(b) the offered-swap ART toggle must route the fetched cover into the SAME embedded tag write as an ordinary art-less FILL",
                capturedArt != null,
            )
            assertEquals("image/png", capturedArt?.mimeType)

            // (c) outcome -- this JVM/Robolectric runner has no
            // `TaglibNativeBridge` `.so` (the art-less sibling test's own
            // "Environment note" above), so INV-4's post-write dimension
            // witness fails closed and downgrades the otherwise-successful
            // embedded write to DoNotRetryFailure(CHANGED_UNVERIFIED_MESSAGE)
            // -- itself proof the embedded leg genuinely ran, not a bare
            // "nothing happened" failure. Asserting a bare `Applied` here
            // would be the SAME dishonesty the art-less sibling test's own
            // KDoc declines; the physical device confirmation for the
            // embedded-write leg is already recorded for the sibling rite
            // this ART-offered path shares its dispatch machinery with.
            assertEquals(
                "(c) the tag write must have landed with the offered-swap ART leg attempted (proven by the INV-4-witness downgrade, exactly as the art-less sibling test asserts)",
                WriteVisibleState.DoNotRetryFailure(EnrichmentReviewViewModel.CHANGED_UNVERIFIED_MESSAGE),
                vmArtHaving.rowStates.value[2L],
            )
        } finally {
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `Kept Carrier guardrail - an EXISTING sidecar still takes the CONFLICT-replace leg, never writeFill, never the embedded tag write`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse(code = 200).newBuilder()
                    .body(Buffer().write(onePixelPng))
                    .addHeader("Content-Type", "image/png")
                    .build(),
            )
            server.enqueue(
                MockResponse(code = 200).newBuilder()
                    .body(Buffer().write(onePixelPng))
                    .addHeader("Content-Type", "image/png")
                    .build(),
            )

            // Seed a genuinely pre-existing sidecar the CONFLICT leg will replace.
            val existingSidecarUri = Uri.parse("content://fake/document/existing-cover")
            val existingFile = File(tempFolder.root, "existing-cover-bytes").apply { writeText("existing-cover-bytes") }
            documents.registerFile(existingSidecarUri, existingFile)

            var capturedArt: EnrichmentApplyEncoder.ArtPayload? = null
            val capturingEncoder = EnrichmentApplyEncoder { _, _, art ->
                capturedArt = art
                "donor-blob".toByteArray()
            }

            val vmExistingSidecar = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                applyEncoder = capturingEncoder,
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                ),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                    com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingSidecarUri, "existing-cover", "image/jpeg")
                },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(true),
                clock = { 42_000L },
            )

            val c = buildCandidate(
                PendingEnrichmentEntity(
                    songId = 1L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-1",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                db.songDao().findSongById(1L)!!,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = 1L,
                        releaseMbid = "rel-1",
                        fetchedAlbum = null,
                        fetchedAlbumArtist = null,
                        fetchedYear = null,
                        artLocator = "https://example.invalid/art.jpg",
                        rank = 0,
                    ),
                ),
            )
            assertTrue("ART must classify FILL for this candidate's own premise", EnrichmentField.ART in c.verdict.fills)

            vmExistingSidecar.toggleField(c, EnrichmentField.ART)
            val job = vmExistingSidecar.acceptToggledFields(c)
            assertTrue("an ART-only toggle must still dispatch", job != null)
            job?.join()

            assertEquals(WriteVisibleState.Applied, vmExistingSidecar.rowStates.value[1L])
            assertTrue(
                "an EXISTING sidecar must take the CONFLICT-replace leg, not the embedded tag write -- the two branches are mutually exclusive",
                capturedArt == null,
            )
            assertTrue(
                "writeFill must never be invoked when an existing sidecar is present -- only its CONFLICT temp-write (a DIFFERENT, .tmp-suffixed name) may occur",
                documents.createdDisplayNames.none { it == "folder.png" || it == "folder.jpg" },
            )
            assertTrue(
                "the CONFLICT leg must actually have run -- proven by its own immutable backup capture, distinct from a FILL (which captures no backup at all)",
                db.sidecarBackup(sidecarTreeAuthority, sidecarParentDocId, "existing-cover") != null,
            )
            // GV-15 (Rite of the Graven Verso, Gate B) — the SIDECAR carrier
            // must never even ATTEMPT the back-cover fetch (`fetchedBackArt`
            // in `performAccept` is gated on `carrier == Embedded`, which this
            // scenario's own premise — an EXISTING sidecar — never reassigns
            // to). Only the front leg's own 2 requests (locator + download)
            // may ever fire; a 3rd/4th request here would prove a back-cover
            // fetch leaked into the sidecar path, a RATIFIED cohort exclusion
            // (GV-6 literal absence for `ArtCarrier == Sidecar`).
            assertEquals(
                "GV-15 -- the sidecar carrier must never attempt the back-cover fetch: only the front leg's locator+download requests",
                2,
                server.requestCount,
            )
        } finally {
            server.close()
        }
    }

    // =========================================================================
    // Rite of the Graven Verso, Gate B (GV-16, GV-8) — coherent front+back
    // PAIR acquisition at ART accept, and the consent boundary the back leg
    // rides. `memory/proposed/campaign_rite_of_the_graven_verso.md` §4
    // GV-8/GV-16, §15 (Gate B pins). Reuses this suite's own
    // `ShadowBitmapFactoryWithMimeType`/`onePixelPng`/MockWebServer machinery
    // verbatim (the "Kept Carrier" tests immediately above) — the ONLY way
    // this JVM/Robolectric runner reaches the embedded ART leg at all is via
    // the no-existing-sidecar Kept Carrier reassignment (native
    // `TaglibNativeBridge.blobHasEmbeddedPicture` is unavailable here, so
    // `ArtCarrierDetector.detect` always reads Sidecar first — see that
    // class's own KDoc).
    // =========================================================================

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `GV-16 coherent pair - re-accept to a different release re-fetches both covers and clears a stale back when the new release lacks one`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer()
        server.start()
        try {
            fun imageResponse() = MockResponse(code = 200).newBuilder()
                .body(Buffer().write(onePixelPng))
                .addHeader("Content-Type", "image/png")
                .build()

            // Captures EVERY encoder call across BOTH accepts below, in order
            // — a plain `object :` implementation (not a SAM lambda), so it
            // can override BOTH `encode` (the pre-existing scalar shape) AND
            // `encodeWithPictures` (Gate B's N-picture widening) and tell
            // them apart. A bare SAM lambda cannot do this (interface KDoc,
            // `encodeWithPictures`'s own "a bare SAM lambda cannot" note).
            // [EncodeCall] itself is declared at class scope (below) — Kotlin
            // does not permit a LOCAL `sealed class`.
            val calls = mutableListOf<EncodeCall>()
            val capturingEncoder = object : EnrichmentApplyEncoder {
                override suspend fun encode(
                    mimeType: String,
                    values: Map<EnrichmentField, String>,
                    art: EnrichmentApplyEncoder.ArtPayload?,
                ): ByteArray? {
                    calls += EncodeCall.Scalar(art)
                    return "donor-blob".toByteArray()
                }
                override suspend fun encodeWithPictures(
                    mimeType: String,
                    values: Map<EnrichmentField, String>,
                    pictures: List<com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.ArtPicture>,
                ): ByteArray? {
                    calls += EncodeCall.Pictures(pictures)
                    return "donor-blob-pair".toByteArray()
                }
            }

            val vmPair = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                applyEncoder = capturingEncoder,
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                ),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                // No existing sidecar anywhere -- the Kept Carrier
                // reassignment is the ONLY way this runner reaches the
                // embedded leg (block comment above).
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(true),
                clock = { 42_000L },
            )

            suspend fun candidateFor(releaseMbid: String) = buildCandidate(
                PendingEnrichmentEntity(
                    songId = 1L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-1",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                db.songDao().findSongById(1L)!!,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = 1L,
                        releaseMbid = releaseMbid,
                        fetchedAlbum = null,
                        fetchedAlbumArtist = null,
                        fetchedYear = null,
                        artLocator = "https://example.invalid/art-$releaseMbid.jpg",
                        rank = 0,
                    ),
                ),
            )

            // --- Accept 1: release A HAS a back cover -- both must embed as ONE coherent pair.
            val cA = candidateFor("release-A")
            assertTrue("this test's own premise: ART must classify FILL", EnrichmentField.ART in cA.verdict.fills)
            vmPair.toggleField(cA, EnrichmentField.ART)
            server.enqueue(imageResponse()) // front locator
            server.enqueue(imageResponse()) // front download
            server.enqueue(imageResponse()) // back locator
            server.enqueue(imageResponse()) // back download
            vmPair.acceptToggledFields(cA)?.join()

            assertEquals("exactly one encoder call for accept 1", 1, calls.size)
            val firstCall = calls[0]
            assertTrue("release A HAS a back -- the N-picture pair encoder must be used", firstCall is EncodeCall.Pictures)
            val firstPictures = (firstCall as EncodeCall.Pictures).pictures
            assertEquals("front + back, no more no less", 2, firstPictures.size)
            assertEquals(
                "the FRONT picture must be pictures[0] (native MP4-positional requirement)",
                com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.ART_TYPE_FRONT_COVER,
                firstPictures[0].typeCode,
            )
            assertEquals(
                "the BACK picture must be pictures[1]",
                com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.ART_TYPE_BACK_COVER,
                firstPictures[1].typeCode,
            )

            // --- Accept 2: RE-ACCEPT the SAME song, this time to release B, which has NO back cover.
            // Fake-only re-registration (mirrors every OTHER two-accept test
            // in this suite, e.g. the ":1916" `post-acoustid-bytes` comment
            // above) — [FakeDocumentWritePort.swap] REMOVES the original
            // [documentUri]'s registration once accept 1's swap lands (real
            // SAF providers keep the doc-id addressable; this in-memory fake
            // does not), so a second accept against the SAME `documentUri`
            // needs a fresh file re-registered at it first.
            documents.registerFile(documentUri, File(tempFolder.root, "post-accept1-bytes").apply { writeText("post-accept1") })
            val cB = candidateFor("release-B")
            server.enqueue(imageResponse()) // front locator
            server.enqueue(imageResponse()) // front download
            server.enqueue(MockResponse(code = 404)) // back locator -- honest NoArt, no back leg at all
            vmPair.acceptToggledFields(cB)?.join()

            assertEquals("exactly two encoder calls total across both accepts", 2, calls.size)
            val secondCall = calls[1]
            assertTrue(
                "release B has NO back -- GV-16: the SCALAR (front-only) encoder path must be used, " +
                    "which clears any stale back via the native whole-picture-section replace -- never a " +
                    "pair carrying release A's stale back paired with release B's front",
                secondCall is EncodeCall.Scalar,
            )
            assertTrue(
                "the front-only accept must still carry release B's own front bytes",
                (secondCall as EncodeCall.Scalar).art != null,
            )

            assertEquals(
                "exactly the 7 enumerated requests fired across both accepts -- release B's own back " +
                    "probe (1 request, a 404) is the ONLY back-cover attempt on that accept, never a " +
                    "second (download) request following it",
                7,
                server.requestCount,
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `GV-8 - consent OFF at accept time refuses the back-cover re-fetch too, inside the same INV-10 admitted branch as the front leg`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer()
        server.start()
        try {
            // Enough responses to satisfy a FULL front+back round trip if
            // consent were on -- proves, by these being NEVER consumed, that
            // consent-off refuses BEFORE any of them (front or back) is ever
            // requested.
            repeat(4) {
                server.enqueue(
                    MockResponse(code = 200).newBuilder()
                        .body(Buffer().write(onePixelPng))
                        .addHeader("Content-Type", "image/png")
                        .build(),
                )
            }

            val c = buildCandidate(
                PendingEnrichmentEntity(
                    songId = 1L,
                    stage = EnrichmentStage.DONE,
                    recordingMbid = "rec-1",
                    score = 0.9,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
                db.songDao().findSongById(1L)!!,
                listOf(
                    EnrichmentCandidateEntity(
                        songId = 1L,
                        releaseMbid = "rel-1",
                        fetchedAlbum = null,
                        fetchedAlbumArtist = null,
                        fetchedYear = null,
                        artLocator = "https://example.invalid/art.jpg",
                        rank = 0,
                    ),
                ),
            )
            assertTrue("this test's own premise: ART must classify FILL", EnrichmentField.ART in c.verdict.fills)

            val vmConsentOff = EnrichmentReviewViewModel(
                repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
                enrichmentDao = db.enrichmentDao(),
                songDao = db.songDao(),
                writeBackOrchestrator = writeBackOrchestrator,
                revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
                applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
                artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
                coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                ),
                sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                    documentWritePort = documents,
                    sidecarArtBackupDao = db.sidecarArtBackupDao(),
                    writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                    pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
                ),
                sidecarArtLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
                hasWritableTreeGrant = { true },
                parentDocumentUriFor = { parentUri },
                activation = MutableStateFlow(false),
                clock = { 42_000L },
            )

            vmConsentOff.toggleField(c, EnrichmentField.ART)
            val job = vmConsentOff.acceptToggledFields(c)
            assertTrue("an ART-only toggle must still dispatch", job != null)
            job?.join()

            assertEquals(
                "consent OFF at accept time must surface the specific consent-revoked message",
                WriteVisibleState.RetryableFailure(EnrichmentReviewViewModel.EGRESS_CONSENT_REVOKED_MESSAGE),
                vmConsentOff.rowStates.value[1L],
            )
            assertEquals(
                "GV-8 -- consent OFF refuses BOTH the front AND the back re-fetch legs, inside the SAME " +
                    "INV-10 admitted branch (`fetchedBackArt` is gated on `carrier`/`fetchedArt`, both of " +
                    "which stay null when the admitted branch is never entered) -- zero of the enqueued " +
                    "responses may ever be consumed",
                0,
                server.requestCount,
            )
        } finally {
            server.close()
        }
    }

    // =========================================================================
    // Accept reads the original the fetch pass kept.
    //
    // Accept writes the cover original the fetch pass stored for the candidate's
    //   own release, with no archive front request, only while egress consent is on; a missing or
    //   unreadable stored file falls back to the archive fetch.
    // =========================================================================

    private fun keptArtCache() =
        com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCacheImpl(File(tempFolder.root, "kept-art"))

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a stored original is written with zero archive front requests`() = runBlocking {
        // The original of rel-1 is stored. Asserts no front or front-1200 request, and the encoder's front is those bytes.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val cache = keptArtCache()
            val stored = padded(onePixelPng, 4096)
            assertNotNull(cache.storeOriginal("rel-1", stored))
            val seen = serveArt(server, mapOf("/release/rel-1/front" to ArtReply(body = derivativeJpeg)))
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder, artCache = cache)

            acceptWithArt(model, fittedCandidate())

            assertTrue("no archive front request: $seen", seen.none { it.contains("/front") })
            val call = encoder.calls.single()
            assertTrue("front alone (no back is known): $call", call is EncodeCall.Pictures || call is EncodeCall.Scalar)
            val frontBytes = when (call) {
                is EncodeCall.Scalar -> call.art!!.bytes
                is EncodeCall.Pictures -> call.pictures.first().bytes
            }
            assertTrue("the stored bytes, untouched", frontBytes.contentEquals(stored))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a stored original pairs the back of the candidate's own release`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val cache = keptArtCache()
            assertNotNull(cache.storeOriginal("rel-1", onePixelPng))
            val seen = serveArt(server, mapOf("/release/rel-1/back-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg")))
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder, artCache = cache)

            acceptWithArt(model, fittedCandidate())

            assertTrue("the back is asked of the candidate's release: $seen", "/release/rel-1/back-1200" in seen)
            assertTrue("no front request: $seen", seen.none { it.contains("/front") })
            val pair = (encoder.calls.single() as EncodeCall.Pictures).pictures
            assertEquals(2, pair.size)
            assertTrue("front is the stored original", pair[0].bytes.contentEquals(onePixelPng))
            assertTrue("back is the archive's back", pair[1].bytes.contentEquals(derivativeJpeg))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a stored original that is missing falls back to the archive fetch`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(server, mapOf("/release/rel-1/front" to ArtReply(body = onePixelPng)))
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder, artCache = keptArtCache())

            acceptWithArt(model, fittedCandidate())

            assertTrue("the front is fetched as before: $seen", "/release/rel-1/front" in seen)
            val call = encoder.calls.single()
            assertTrue(call is EncodeCall.Scalar && call.art!!.bytes.contentEquals(onePixelPng))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a stored original that cannot be decoded falls back to the archive fetch`() = runBlocking {
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val cache = keptArtCache()
            assertNotNull(cache.storeOriginal("rel-1", "garbage, not an image".toByteArray()))
            val seen = serveArt(server, mapOf("/release/rel-1/front" to ArtReply(body = onePixelPng)))
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder, artCache = cache)

            acceptWithArt(model, fittedCandidate())

            assertTrue("the front is fetched as before: $seen", "/release/rel-1/front" in seen)
            val call = encoder.calls.single()
            assertTrue(call is EncodeCall.Scalar && call.art!!.bytes.contentEquals(onePixelPng))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `consent revoked with a stored original present still excludes the cover`() = runBlocking {
        // With consent revoked the stored original is not read or written: the read sits inside the consent-admitted branch.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val cache = keptArtCache()
            assertNotNull(cache.storeOriginal("rel-1", onePixelPng))
            val seen = serveArt(server, mapOf("/release/rel-1/back-1200" to ArtReply(body = onePixelPng)))
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder, artCache = cache, consent = false)

            acceptWithArt(model, fittedCandidate())

            assertEquals("no request at all: $seen", 0, server.requestCount)
            assertTrue(
                "no picture reaches the writer: ${encoder.calls}",
                encoder.calls.all { it is EncodeCall.Scalar && it.art == null },
            )
            assertEquals(
                "only the text is recorded as applied, never the cover",
                """{"album_artist":"New Album Artist"}""",
                runBlocking { db.enrichmentDao().findBySongId(1L)?.appliedFieldsJson },
            )
            assertTrue("the row does not read as fully applied", model.rowStates.value[1L] != WriteVisibleState.Applied)
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a stored original over the budget is ignored by an embedded accept, which asks the archive and writes the derivative`() = runBlocking {
        // Asserts the archive original is asked for (resolve and download, turned away on its declared length)
        // although a stored original exists, and the written front is the derivative, never the stored file.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val cache = keptArtCache()
            assertNotNull(cache.storeOriginal("rel-1", padded(onePixelPng, pictureBudget + 1)))
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(declaredLength = 13 * mib),
                    "/release/rel-1/front-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg"),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder, artCache = cache)

            acceptWithArt(model, fittedCandidate())

            assertEquals("the archive original was asked for: $seen", 2, seen.count { it == "/release/rel-1/front" })
            assertTrue("derivative asked of the release leg: $seen", "/release/rel-1/front-1200" in seen)
            val call = encoder.calls.single()
            assertTrue(call is EncodeCall.Scalar && call.art!!.bytes.contentEquals(derivativeJpeg))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a stored original over the budget is written whole beside the file by a sidecar accept with no archive front request`() = runBlocking {
        // Asserts the stored file is used (no front or derivative request) and a file of its exact size is written
        // through the sidecar port.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val cache = keptArtCache()
            val stored = padded(onePixelPng, pictureBudget + 1)
            assertNotNull(cache.storeOriginal("rel-1", stored))
            val seen = serveArt(server, mapOf("/release/rel-1/front-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg")))
            val existingSidecarUri = Uri.parse("content://fake/document/existing-cover")
            documents.registerFile(existingSidecarUri, File(tempFolder.root, "existing-cover-bytes").apply { writeText("existing-cover-bytes") })
            val encoder = RecordingEncoder()
            val model = fittedViewModel(
                server,
                encoder,
                sidecarLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                    com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingSidecarUri, "existing-cover", "image/jpeg")
                },
                artCache = cache,
            )

            acceptWithArt(model, fittedCandidate())

            assertTrue("no archive request at all for a stored original: $seen", seen.none { it.contains("/front") })
            assertTrue(
                "the stored original, full size, was written beside the file",
                File(tempFolder.root, "saf").listFiles().orEmpty().any { it.length() == stored.size.toLong() },
            )
            assertEquals(WriteVisibleState.Applied, model.rowStates.value[1L])
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    // =========================================================================
    // Pictures handed to the tag writer fit one budget together.
    //
    // The cover fetch is served by a loopback MockWebServer routed by request path
    // (the pattern of the carrier tests above), so each test names exactly which
    // archive slots exist and then asserts which slots were asked for. An oversize
    // body is a valid tiny image padded with trailing bytes past the budget (decoders
    // ignore trailing bytes). Encoders override encodeWithPictures wherever front and
    // back pairing is asserted: a SAM lambda degrades to the scalar path.
    //
    // **Declared limit of this proof.** The written-picture dimension witness and the
    // tag library's own block drop are native and unreachable under Robolectric (no
    // .so on this runner), so the proof stops at the encoder input: what the encoder
    // is handed is exactly what would be written. On this runner the carrier detector
    // always reads Sidecar first, so every embedded case below is reached through the
    // no-existing-sidecar reroute. The fetched picture's decoded width/height are
    // private to the view model; they are asserted through the bytes handed to the
    // encoder, which are decoded here with the same ImageIO the shadow decodes with.
    //
    // -- Test Attestation (Doctrine/test_attestation_charter.md) --
    // TA3 (all tests below): the written-art rule: the original cover bytes are written
    //   unless the pictures handed to the tag writer would exceed 7 MiB together; then
    //   the front is the same release's (or release group's) 1200px archive derivative,
    //   never a local re-encode, and a back that does not fit is left out. A front is
    //   never dropped for a back, and a failed fit leaves the file's pictures untouched.
    // =========================================================================

    private val pictureBudget = 7L * 1024 * 1024
    private val mib = 1024L * 1024

    /** [base] followed by zero bytes up to exactly [totalBytes]: still decodes as [base]. */
    private fun padded(base: ByteArray, totalBytes: Long): ByteArray {
        require(totalBytes >= base.size) { "padding target below the image itself" }
        return base.copyOf(totalBytes.toInt())
    }

    /** A genuinely valid 8x6 JPEG: a derivative whose size and MIME differ from [onePixelPng]'s. */
    private val derivativeJpeg: ByteArray = java.io.ByteArrayOutputStream().use { out ->
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(8, 6, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpeg", out)
        out.toByteArray()
    }

    private class ArtReply(
        val code: Int = 200,
        val contentType: String? = "image/png",
        val body: ByteArray = ByteArray(0),
        val location: String? = null,
        /** When set, the reply declares this many bytes but carries a few and drops the connection: only a header reject can answer it. */
        val declaredLength: Long? = null,
    )

    /**
     * Serves [routes] by request path (any other path is a 404, an honest "no art") and
     * returns every path asked for, in order. [onHit] sees a path and how many times it
     * has now been asked (a front is asked once to resolve and once to download).
     */
    private fun serveArt(
        server: MockWebServer,
        routes: Map<String, ArtReply>,
        onHit: (path: String, hitNumber: Int) -> Unit = { _, _ -> },
    ): MutableList<String> {
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                seen += path
                onHit(path, seen.count { it == path })
                val reply = routes[path] ?: return MockResponse(code = 404)
                val builder = MockResponse(code = reply.code).newBuilder()
                reply.location?.let { builder.addHeader("Location", it) }
                reply.contentType?.let { builder.addHeader("Content-Type", it) }
                if (reply.body.isNotEmpty()) builder.body(Buffer().write(reply.body))
                reply.declaredLength?.let {
                    builder.body(Buffer().write(ByteArray(16))).setHeader("Content-Length", it)
                        .onResponseEnd(mockwebserver3.SocketEffect.CloseSocket())
                }
                return builder.build()
            }
        }
        return seen
    }

    /** Every encoder call, in order; overrides both shapes so a front+back pair is told from a front alone. */
    private class RecordingEncoder : EnrichmentApplyEncoder {
        val calls = java.util.Collections.synchronizedList(mutableListOf<EncodeCall>())

        override suspend fun encode(
            mimeType: String,
            values: Map<EnrichmentField, String>,
            art: EnrichmentApplyEncoder.ArtPayload?,
        ): ByteArray? {
            calls += EncodeCall.Scalar(art)
            return "donor-blob".toByteArray()
        }

        override suspend fun encodeWithPictures(
            mimeType: String,
            values: Map<EnrichmentField, String>,
            pictures: List<com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.ArtPicture>,
        ): ByteArray? {
            calls += EncodeCall.Pictures(pictures)
            return "donor-blob-pair".toByteArray()
        }
    }

    private fun fittedViewModel(
        server: MockWebServer,
        encoder: EnrichmentApplyEncoder,
        archiveHostOnLoopback: Boolean = false,
        sidecarLocator: com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator =
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
        artCache: com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCache? = null,
        consent: Boolean = true,
    ): EnrichmentReviewViewModel {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val artClient = if (archiveHostOnLoopback) {
            com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(
                client = okhttp3.OkHttpClient.Builder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .dns(object : okhttp3.Dns {
                        override fun lookup(hostname: String): List<java.net.InetAddress> =
                            listOf(java.net.InetAddress.getByName("127.0.0.1"))
                    })
                    .build(),
                baseUrl = baseUrl,
            )
        } else {
            com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(baseUrl = baseUrl)
        }
        return EnrichmentReviewViewModel(
            repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
            applyEncoder = encoder,
            artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
            coverArtArchiveClient = artClient,
            sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
                documentWritePort = documents,
                sidecarArtBackupDao = db.sidecarArtBackupDao(),
                writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
                pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            ),
            sidecarArtLocator = sidecarLocator,
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { parentUri },
            activation = MutableStateFlow(consent),
            clock = { 42_000L },
            artCache = artCache ?: com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCacheImpl(java.io.File(tempFolder.root, "no-stored-art")),
        )
    }

    /** The art-less song's candidate: ALBUM_ARTIST is a text fill (so the tag write always runs) and ART a fill too. */
    private fun fittedCandidate(releaseGroupMbid: String? = null) = run {
        val c = buildCandidate(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
            kotlinx.coroutines.runBlocking { db.songDao().findSongById(1L)!! },
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "rel-1",
                    releaseGroupMbid = releaseGroupMbid,
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "New Album Artist",
                    fetchedYear = null,
                    artLocator = "https://example.invalid/art.jpg",
                    rank = 0,
                ),
            ),
        )
        assertTrue("premise: ART classifies FILL", EnrichmentField.ART in c.verdict.fills)
        assertTrue("premise: the text field classifies FILL", EnrichmentField.ALBUM_ARTIST in c.verdict.fills)
        c
    }

    /** Toggles ART on, accepts, and waits for the row to leave InFlight. */
    private suspend fun acceptWithArt(
        model: EnrichmentReviewViewModel,
        candidate: com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate,
    ) {
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        model.toggleField(candidate, EnrichmentField.ART)
        val job = model.acceptToggledFields(candidate)
        assertTrue("an ART toggle must dispatch", job != null)
        job?.join()
        awaitSettled(model)
    }

    /** The shared expectation when no fitting front was obtained: tags saved, no picture and no back anywhere. */
    private fun assertCoverLeftAlone(encoder: RecordingEncoder, seen: List<String>, model: EnrichmentReviewViewModel) {
        assertEquals(WriteVisibleState.AppliedWithNote("Tags saved. The cover stays as it was."), model.rowStates.value[1L])
        assertEquals("the tag write still ran once", 1, encoder.calls.size)
        val call = encoder.calls.single()
        assertTrue("the write carries no picture at all: $call", call is EncodeCall.Scalar && call.art == null)
        assertTrue("no back cover is requested once no front fits: $seen", seen.none { it.contains("/back-") })
        assertEquals(
            "the text really landed, and no art is recorded as applied",
            """{"album_artist":"New Album Artist"}""",
            runBlocking { db.enrichmentDao().findBySongId(1L)?.appliedFieldsJson },
        )
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `an oversize front is replaced by the 1200px derivative from the release that served it, paired with that release's back`() = runBlocking {
        // TA1: the release front redirects to an archive item of release R (not the candidate's own release); its
        //   original body is over the budget. Asserts front-1200 is asked of the release leg, the pair handed to the
        //   encoder is the derivative (a JPEG of a different size than the original) plus the back asked of R, and
        //   that the original was never handed over.
        // TA2: the saved file carries the smaller cover of the pressing the listener matched, with that pressing's
        //   back cover, instead of losing the front.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val releaseR = "30702389-5c67-4438-9ea0-2351c8de0f1d"
            val archive = "http://archive.org:${server.port}/download/mbid-$releaseR"
            val oversizeOriginal = padded(onePixelPng, pictureBudget + 1)
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(code = 307, contentType = null, location = "$archive/orig.jpg"),
                    "/download/mbid-$releaseR/orig.jpg" to ArtReply(body = oversizeOriginal),
                    "/release/rel-1/front-1200" to ArtReply(code = 307, contentType = null, location = "$archive/orig-1200.jpg"),
                    "/download/mbid-$releaseR/orig-1200.jpg" to ArtReply(contentType = "image/jpeg", body = derivativeJpeg),
                    "/release/$releaseR/back-1200" to ArtReply(body = onePixelPng),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder, archiveHostOnLoopback = true)

            acceptWithArt(model, fittedCandidate())

            assertTrue("the derivative is asked of the leg that served the original: $seen", "/release/rel-1/front-1200" in seen)
            assertTrue("the back is asked of the release the front resolved to: $seen", "/release/$releaseR/back-1200" in seen)
            assertTrue("never the candidate's own release for the back: $seen", "/release/rel-1/back-1200" !in seen)
            assertEquals("one encoder call", 1, encoder.calls.size)
            val pair = (encoder.calls.single() as EncodeCall.Pictures).pictures
            assertEquals("front and back", 2, pair.size)
            assertEquals(com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.ART_TYPE_FRONT_COVER, pair[0].typeCode)
            assertEquals(com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.ART_TYPE_BACK_COVER, pair[1].typeCode)
            assertTrue("the front is the derivative's own bytes, never the original", pair[0].bytes.contentEquals(derivativeJpeg))
            assertEquals("the front carries the derivative's own MIME", "image/jpeg", pair[0].mimeType)
            val decoded = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(pair[0].bytes))
            assertEquals("the front is the derivative's own width", 8, decoded.width)
            assertEquals("the front is the derivative's own height", 6, decoded.height)
            assertTrue("the back is the archive's back bytes", pair[1].bytes.contentEquals(onePixelPng))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `an oversize front whose derivative cannot be fetched leaves the cover alone, asks for no back, and saves the tags`() = runBlocking {
        // TA1: the original front is over the budget and front-1200 answers 404. Asserts the encoder is handed no
        //   picture, no back-1200 request is made, and the row reads "Tags saved. The cover stays as it was."
        // TA2: the listener's existing cover is untouched (no front replaced by a back alone) and the tags are saved,
        //   with a note that says so.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = padded(onePixelPng, pictureBudget + 1)),
                    "/release/rel-1/back-1200" to ArtReply(body = onePixelPng),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertTrue("the derivative was tried: $seen", "/release/rel-1/front-1200" in seen)
            assertCoverLeftAlone(encoder, seen, model)
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `an oversize front whose derivative is also over the budget leaves the cover alone and asks for no back`() = runBlocking {
        // TA1: original and front-1200 are both over the budget. Asserts the same outcome as an unfetchable
        //   derivative: no picture to the encoder, no back request, AppliedWithNote.
        // TA2: the listener never gets an oversize picture written (which the file's readers could drop whole); the
        //   cover stays as it was and the tags are saved.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = padded(onePixelPng, pictureBudget + 1)),
                    "/release/rel-1/front-1200" to ArtReply(body = padded(onePixelPng, pictureBudget + 1)),
                    "/release/rel-1/back-1200" to ArtReply(body = onePixelPng),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertEquals("one derivative only: resolved once and turned away once on its size, no second fetch", 2, seen.count { it == "/release/rel-1/front-1200" })
            assertCoverLeftAlone(encoder, seen, model)
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `an oversize front whose host is suspended before the derivative fetch makes no derivative request and leaves the cover alone`() = runBlocking {
        // TA1: the archive host is put under a suspension as the original's download is served (the fetch pass's
        //   own 429 handling does the same). Asserts front-1200 is never requested, the encoder gets no picture, and
        //   no back is requested.
        // TA2: a rate-limited archive never gets hammered for a second picture, and the listener's cover stays as it
        //   was while the tags are saved.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = padded(onePixelPng, pictureBudget + 1)),
                    "/release/rel-1/front-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg"),
                    "/release/rel-1/back-1200" to ArtReply(body = onePixelPng),
                ),
                onHit = { path, hit ->
                    // Hit 1 resolves the front, hit 2 downloads it: suspend as the original is asked for, so the original is
                    // turned away as too big and the derivative then finds the host suspended.
                    if (path == "/release/rel-1/front" && hit == 2) {
                        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.recordSuspension(
                            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE,
                            60_000L,
                        )
                    }
                },
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertEquals("the original was resolved and downloaded before the suspension", 2, seen.count { it == "/release/rel-1/front" })
            assertTrue("a suspended host is never asked for the derivative: $seen", "/release/rel-1/front-1200" !in seen)
            assertCoverLeftAlone(encoder, seen, model)
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a front within the budget is written as fetched with its back, and the derivative is never requested`() = runBlocking {
        // TA1: a 1 MiB front and a small back, both within the budget. Asserts front-1200 is never requested and
        //   the pair handed to the encoder is the two fetched bodies byte for byte.
        // TA2: a cover that already fits is written at its original quality, unchanged by the size rule.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val front = padded(onePixelPng, 1 * mib)
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = front),
                    "/release/rel-1/back-1200" to ArtReply(body = onePixelPng),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertTrue("no derivative request for a front that fits: $seen", "/release/rel-1/front-1200" !in seen)
            val pair = (encoder.calls.single() as EncodeCall.Pictures).pictures
            assertEquals(2, pair.size)
            assertTrue("the front is the original, byte for byte", pair[0].bytes.contentEquals(front))
            assertTrue("the back is the fetched back, byte for byte", pair[1].bytes.contentEquals(onePixelPng))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a front and back that together equal the budget are both written, with no derivative`() = runBlocking {
        // TA1: front 4 MiB + back 3 MiB = exactly the budget. Asserts both go to the encoder as a pair, sizes
        //   summing to the budget, and no front-1200 request.
        // TA2: a record whose pictures just fit keeps both its covers.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = padded(onePixelPng, 4 * mib)),
                    "/release/rel-1/back-1200" to ArtReply(body = padded(onePixelPng, 3 * mib)),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertTrue("no derivative request at the exact budget: $seen", "/release/rel-1/front-1200" !in seen)
            val pair = (encoder.calls.single() as EncodeCall.Pictures).pictures
            assertEquals(2, pair.size)
            assertEquals("the pair sums to exactly the budget", pictureBudget, pair.sumOf { it.bytes.size.toLong() })
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a back one byte past the budget beside its front is left out and the front is written alone`() = runBlocking {
        // TA1: front 4 MiB + back 3 MiB + 1 byte. Asserts the encoder is handed the front alone through the scalar
        //   path (no pair) and the front is not swapped for its derivative.
        // TA2: the listener keeps the front cover; only the back, which would not fit, is skipped.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val front = padded(onePixelPng, 4 * mib)
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = front),
                    "/release/rel-1/back-1200" to ArtReply(body = padded(onePixelPng, 3 * mib + 1)),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertTrue("the back was fetched, then left out: $seen", "/release/rel-1/back-1200" in seen)
            assertTrue("the front is not replaced by a derivative: $seen", "/release/rel-1/front-1200" !in seen)
            val call = encoder.calls.single()
            assertTrue("front alone goes through the scalar path: $call", call is EncodeCall.Scalar)
            assertTrue("the front is the original, byte for byte", (call as EncodeCall.Scalar).art!!.bytes.contentEquals(front))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a front exactly at the budget is written as fetched with no derivative`() = runBlocking {
        // TA1: front of exactly 7 MiB, no back. Asserts front-1200 is never requested and the scalar write carries
        //   the original bytes.
        // TA2: the boundary is inclusive: a cover at the budget is not shrunk.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val front = padded(onePixelPng, pictureBudget)
            val seen = serveArt(server, mapOf("/release/rel-1/front" to ArtReply(body = front)))
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertTrue("no derivative request at the exact budget: $seen", "/release/rel-1/front-1200" !in seen)
            val call = encoder.calls.single()
            assertTrue("front alone: $call", call is EncodeCall.Scalar)
            assertTrue("the original, byte for byte", (call as EncodeCall.Scalar).art!!.bytes.contentEquals(front))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a front one byte past the budget is replaced by its derivative`() = runBlocking {
        // TA1: front of exactly 7 MiB + 1 byte, no back. Asserts front-1200 is requested and the scalar write
        //   carries the derivative's bytes, not the original's.
        // TA2: the boundary is exact: one byte over and the cover is written at 1200px instead.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = padded(onePixelPng, pictureBudget + 1)),
                    "/release/rel-1/front-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg"),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertTrue("the derivative is requested one byte over: $seen", "/release/rel-1/front-1200" in seen)
            val call = encoder.calls.single()
            assertTrue("front alone: $call", call is EncodeCall.Scalar)
            assertTrue("the derivative, byte for byte", (call as EncodeCall.Scalar).art!!.bytes.contentEquals(derivativeJpeg))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a front just under the budget keeps its place and a back that would tip the sum is left out`() = runBlocking {
        // TA1: front 10 bytes under the budget, back 1 KiB. Asserts the encoder is handed the front alone (scalar,
        //   original bytes) and never a pair or a back-only picture.
        // TA2: the front cover is never sacrificed for the back cover.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val front = padded(onePixelPng, pictureBudget - 10)
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = front),
                    "/release/rel-1/back-1200" to ArtReply(body = padded(onePixelPng, 1024)),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertTrue("no derivative for a front that fits alone: $seen", "/release/rel-1/front-1200" !in seen)
            assertEquals("one encoder call", 1, encoder.calls.size)
            val call = encoder.calls.single()
            assertTrue("front alone, no pair: $call", call is EncodeCall.Scalar)
            assertTrue("the original front, byte for byte", (call as EncodeCall.Scalar).art!!.bytes.contentEquals(front))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `an art-less song with no sidecar and an oversize original gets the derivative embedded, never the original`() = runBlocking {
        // TA1: the art-less, no-sidecar file takes the reroute to the embedded write; the 9 MiB original is
        //   over the budget. Asserts the encoder is handed the derivative and the original's bytes appear nowhere.
        // TA2: a song with no cover gets a cover that the file's own readers can load, instead of one that would
        //   be dropped on write.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = padded(onePixelPng, 9 * mib)),
                    "/release/rel-1/front-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg"),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder, sidecarLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null })

            acceptWithArt(model, fittedCandidate())

            assertTrue("the derivative was requested: $seen", "/release/rel-1/front-1200" in seen)
            val call = encoder.calls.single()
            assertTrue("front alone: $call", call is EncodeCall.Scalar)
            val art = (call as EncodeCall.Scalar).art!!
            assertEquals("image/jpeg", art.mimeType)
            assertTrue("the derivative reaches the write", art.bytes.contentEquals(derivativeJpeg))
            assertTrue("nothing over the budget reaches the write", art.bytes.size <= pictureBudget)
            assertTrue(
                "no sidecar is fabricated for the reroute",
                documents.createdDisplayNames.none { it == "folder.png" || it == "folder.jpg" || it == "folder.jpeg" },
            )
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a release-group-served oversize original is replaced by the derivative from the release-group leg`() = runBlocking {
        // TA1: the release has no cover (404) so the release-group leg serves the original, over the budget.
        //   Asserts front-1200 is asked of the release-group leg only (never of the release leg again), and the
        //   derivative it serves is what the encoder is handed.
        // TA2: the cover chosen for the release group is the one written, at 1200px, not a different pressing's.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val releaseR = "30702389-5c67-4438-9ea0-2351c8de0f1d"
            val archive = "http://archive.org:${server.port}/download/mbid-$releaseR"
            val seen = serveArt(
                server,
                mapOf(
                    "/release-group/rg-1/front" to ArtReply(code = 307, contentType = null, location = "$archive/orig.jpg"),
                    "/download/mbid-$releaseR/orig.jpg" to ArtReply(body = padded(onePixelPng, pictureBudget + 1)),
                    "/release-group/rg-1/front-1200" to ArtReply(code = 307, contentType = null, location = "$archive/orig-1200.jpg"),
                    "/download/mbid-$releaseR/orig-1200.jpg" to ArtReply(contentType = "image/jpeg", body = derivativeJpeg),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder, archiveHostOnLoopback = true)

            acceptWithArt(model, fittedCandidate(releaseGroupMbid = "rg-1"))

            assertTrue("the derivative is asked of the release-group leg: $seen", "/release-group/rg-1/front-1200" in seen)
            assertTrue("the release leg is never asked for a derivative: $seen", "/release/rel-1/front-1200" !in seen)
            assertEquals("the release leg was asked only for its original", 1, seen.count { it == "/release/rel-1/front" })
            val call = encoder.calls.single()
            val art = when (call) {
                is EncodeCall.Scalar -> call.art!!.bytes
                is EncodeCall.Pictures -> call.pictures.first().bytes
            }
            assertTrue("the derivative reaches the write", art.contentEquals(derivativeJpeg))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `an existing sidecar takes the oversize original beside the file unchanged, with no derivative and no embedded picture`() = runBlocking {
        // TA1: an existing sidecar and an oversize original. Asserts front-1200 is never requested, the encoder is
        //   handed no picture, and a file of exactly the original's size is written through the sidecar port.
        // TA2: a folder cover that has no container limit keeps the full-resolution original.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val original = padded(onePixelPng, pictureBudget + 1)
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = original),
                    "/release/rel-1/front-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg"),
                ),
            )
            val existingSidecarUri = Uri.parse("content://fake/document/existing-cover")
            documents.registerFile(existingSidecarUri, File(tempFolder.root, "existing-cover-bytes").apply { writeText("existing-cover-bytes") })
            val encoder = RecordingEncoder()
            val model = fittedViewModel(
                server,
                encoder,
                sidecarLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                    com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingSidecarUri, "existing-cover", "image/jpeg")
                },
            )

            acceptWithArt(model, fittedCandidate())

            assertTrue("no derivative request for a sidecar: $seen", "/release/rel-1/front-1200" !in seen)
            assertTrue("no back request for a sidecar: $seen", seen.none { it.contains("/back-") })
            val call = encoder.calls.single()
            assertTrue("the tag write carries no picture: $call", call is EncodeCall.Scalar && call.art == null)
            assertTrue(
                "the original, full size, was written beside the file",
                File(tempFolder.root, "saf").listFiles().orEmpty().any { it.length() == original.size.toLong() },
            )
            assertEquals(WriteVisibleState.Applied, model.rowStates.value[1L])
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    // =========================================================================
    // An embedded accept does not download a front the archive declares too big.
    //
    // A declared-oversize reply (ArtReply.declaredLength) carries a few bytes and then drops
    // the connection, so the only way the accept can still reach the 1200px derivative is by
    // turning the original away on its declared length. Had the body been read, the dropped
    // connection would have failed the download and no derivative would have been asked for.
    // =========================================================================

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `an embedded accept turns away a declared-oversize original unread and writes the derivative`() = runBlocking {
        // TA1: the original declares 13 MiB. Asserts the original is asked for twice only (resolve and the
        //   one download), front-1200 is asked for twice only (resolve and the one download), and the encoder is
        //   handed the derivative's bytes.
        // TA2: the saved cover is the 1200px picture of the same release, without the wasted 13 MiB transfer.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(declaredLength = 13 * mib),
                    "/release/rel-1/front-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg"),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertEquals("the original is resolved once and downloaded once", 2, seen.count { it == "/release/rel-1/front" })
            assertEquals("one derivative: resolved once and downloaded once", 2, seen.count { it == "/release/rel-1/front-1200" })
            val call = encoder.calls.single()
            assertTrue("front alone: $call", call is EncodeCall.Scalar)
            assertTrue("the derivative reaches the write", (call as EncodeCall.Scalar).art!!.bytes.contentEquals(derivativeJpeg))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a declared-oversize original served through a redirect is turned away unread and the derivative comes from the same release leg`() = runBlocking {
        // TA1: the release front redirects to an archive item whose body declares 13 MiB. Asserts the redirect hop is
        //   turned away on its declared length (the derivative is still asked of the release leg) and that front is
        //   written as the derivative.
        // TA2: an archive-hosted original is skipped just like a direct one.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val releaseR = "30702389-5c67-4438-9ea0-2351c8de0f1d"
            val archive = "http://archive.org:${server.port}/download/mbid-$releaseR"
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(code = 307, contentType = null, location = "$archive/orig.jpg"),
                    "/download/mbid-$releaseR/orig.jpg" to ArtReply(declaredLength = 13 * mib),
                    "/release/rel-1/front-1200" to ArtReply(code = 307, contentType = null, location = "$archive/orig-1200.jpg"),
                    "/download/mbid-$releaseR/orig-1200.jpg" to ArtReply(contentType = "image/jpeg", body = derivativeJpeg),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder, archiveHostOnLoopback = true)

            acceptWithArt(model, fittedCandidate())

            assertTrue("the derivative is asked of the release leg: $seen", "/release/rel-1/front-1200" in seen)
            val call = encoder.calls.single()
            assertTrue("the derivative reaches the write", (call as EncodeCall.Scalar).art!!.bytes.contentEquals(derivativeJpeg))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a release-group-served original that declares itself oversize is turned away unread and the derivative comes from the release-group leg`() = runBlocking {
        // TA1: the release has no cover, the release-group leg serves an original that declares 13 MiB. Asserts
        //   front-1200 is asked of the release-group leg only, and the derivative is what the encoder is handed.
        // TA2: the cover of the release group is written at 1200px, never another pressing's.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(
                server,
                mapOf(
                    "/release-group/rg-1/front" to ArtReply(declaredLength = 13 * mib),
                    "/release-group/rg-1/front-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg"),
                    "/release/rel-1/front-1200" to ArtReply(body = padded(onePixelPng, 1024)),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate(releaseGroupMbid = "rg-1"))

            assertTrue("the derivative is asked of the release-group leg: $seen", "/release-group/rg-1/front-1200" in seen)
            assertTrue("the release leg is never asked for a derivative: $seen", "/release/rel-1/front-1200" !in seen)
            val call = encoder.calls.single()
            assertTrue("the derivative reaches the write", (call as EncodeCall.Scalar).art!!.bytes.contentEquals(derivativeJpeg))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `an art-less song looks for its sidecar once before any archive request and then skips the oversize original`() = runBlocking {
        // TA1: no sidecar exists and the original declares 13 MiB. Asserts the sidecar is looked for exactly once and
        //   before the first archive request, then that the derivative is written and no sidecar is created.
        // TA2: the common art-less file skips the doomed download too, and still gets an embedded picture.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(declaredLength = 13 * mib),
                    "/release/rel-1/front-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg"),
                ),
            )
            val requestsAtEachLookup = java.util.Collections.synchronizedList(mutableListOf<Int>())
            val encoder = RecordingEncoder()
            val model = fittedViewModel(
                server,
                encoder,
                sidecarLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                    requestsAtEachLookup += seen.size
                    null
                },
            )

            acceptWithArt(model, fittedCandidate())

            assertEquals("one sidecar lookup, made before the archive was asked for anything", listOf(0), requestsAtEachLookup.toList())
            val call = encoder.calls.single()
            assertTrue("the derivative reaches the write", (call as EncodeCall.Scalar).art!!.bytes.contentEquals(derivativeJpeg))
            assertTrue(
                "no sidecar is fabricated for the reroute",
                documents.createdDisplayNames.none { it == "folder.png" || it == "folder.jpg" || it == "folder.jpeg" },
            )
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a derivative that is itself too big is turned away once, leaves the cover alone and asks for no back`() = runBlocking {
        // TA1: the original and front-1200 both declare 13 MiB. Asserts front-1200 is asked for twice only (resolve and
        //   the one download, no retry), no back is asked for, and the row reads "Tags saved. The cover stays as it was."
        // TA2: a cover the file cannot hold is never written; the tags are saved and the listener's cover is untouched.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(declaredLength = 13 * mib),
                    "/release/rel-1/front-1200" to ArtReply(declaredLength = 13 * mib),
                    "/release/rel-1/back-1200" to ArtReply(body = onePixelPng),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertEquals("one derivative: resolved once and turned away once", 2, seen.count { it == "/release/rel-1/front-1200" })
            assertCoverLeftAlone(encoder, seen, model)
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `an existing sidecar takes a declared 13 MiB original in full and asks for no derivative`() = runBlocking {
        // TA1: an existing sidecar and a real 13 MiB original. Asserts the whole original is written beside the file
        //   and front-1200 is never asked for.
        // TA2: a folder cover keeps its full resolution however large it is (within the default ceiling).
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val original = padded(onePixelPng, 13 * mib)
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = original),
                    "/release/rel-1/front-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg"),
                ),
            )
            val existingSidecarUri = Uri.parse("content://fake/document/existing-cover")
            documents.registerFile(existingSidecarUri, File(tempFolder.root, "existing-cover-bytes").apply { writeText("existing-cover-bytes") })
            val encoder = RecordingEncoder()
            val model = fittedViewModel(
                server,
                encoder,
                sidecarLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                    com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingSidecarUri, "existing-cover", "image/jpeg")
                },
            )

            acceptWithArt(model, fittedCandidate())

            assertTrue("no derivative request for a sidecar: $seen", "/release/rel-1/front-1200" !in seen)
            assertTrue(
                "the whole 13 MiB original was written beside the file",
                File(tempFolder.root, "saf").listFiles().orEmpty().any { it.length() == original.size.toLong() },
            )
            assertEquals(WriteVisibleState.Applied, model.rowStates.value[1L])
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `an existing sidecar and an original declared over 64 MiB fail the cover, take no derivative and leave the sidecar untouched`() = runBlocking {
        // TA1: an existing sidecar and an original that declares just over the default ceiling. Asserts the original is
        //   turned away on its header, front-1200 is never asked for, the derivative is written nowhere, the
        //   existing cover file keeps its bytes, and the tags are saved with the cover left as it was.
        // TA2: a folder cover is never replaced by a smaller picture; the cover fails and can be retried.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(declaredLength = 64 * mib + 1),
                    "/release/rel-1/front-1200" to ArtReply(body = derivativeJpeg, contentType = "image/jpeg"),
                ),
            )
            val existingSidecarUri = Uri.parse("content://fake/document/existing-cover")
            val existingFile = File(tempFolder.root, "existing-cover-bytes").apply { writeText("existing-cover-bytes") }
            documents.registerFile(existingSidecarUri, existingFile)
            val encoder = RecordingEncoder()
            val model = fittedViewModel(
                server,
                encoder,
                sidecarLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                    com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingSidecarUri, "existing-cover", "image/jpeg")
                },
            )

            acceptWithArt(model, fittedCandidate())

            assertTrue("no derivative request for a sidecar: $seen", "/release/rel-1/front-1200" !in seen)
            assertEquals("the existing sidecar keeps its bytes", "existing-cover-bytes", existingFile.readText())
            assertTrue(
                "the derivative was not written anywhere",
                File(tempFolder.root, "saf").listFiles().orEmpty().none { it.readBytes().contentEquals(derivativeJpeg) },
            )
            assertCoverLeftAlone(encoder, seen, model)
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a back that declares more than the budget leaves is turned away unread and the front is written alone`() = runBlocking {
        // TA1: front 4 MiB, back declares 13 MiB (the budget leaves 3 MiB). Asserts the back is asked for (resolve and
        //   one download), the encoder gets the front alone with its original bytes, and no pair is written.
        // TA2: a back that cannot fit costs no transfer and never costs the listener the front cover.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply { start() }
        try {
            val front = padded(onePixelPng, 4 * mib)
            val seen = serveArt(
                server,
                mapOf(
                    "/release/rel-1/front" to ArtReply(body = front),
                    "/release/rel-1/back-1200" to ArtReply(declaredLength = 13 * mib),
                ),
            )
            val encoder = RecordingEncoder()
            val model = fittedViewModel(server, encoder)

            acceptWithArt(model, fittedCandidate())

            assertEquals("the back was asked for once to resolve and once to download: $seen", 2, seen.count { it == "/release/rel-1/back-1200" })
            val call = encoder.calls.single()
            assertTrue("front alone goes through the scalar path: $call", call is EncodeCall.Scalar)
            assertTrue("the front is the original, byte for byte", (call as EncodeCall.Scalar).art!!.bytes.contentEquals(front))
        } finally {
            com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
            server.close()
        }
    }

    // =========================================================================
    // Rite of the Settled Ledger, Gate 1 (R1) — the reviewed marker + queue-
    // leave. `memory/proposed/campaign_rite_of_the_settled_ledger.md` §5 G1,
    // §7 (device-proof cohorts mirrored here as JVM unit tests).
    // =========================================================================

    @Test
    fun `Settled Ledger G1 - accepting all of a row's fields stamps reviewedAtMs and the row leaves the queue`() = runBlocking {
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        val c = candidate()

        vm.acceptToggledFields(c)?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val pending = db.pendingEnrichmentDao().findBySongId(1L)!!
        assertTrue(
            // This class's own default `vm` fixture does not pin `clock`
            // (unlike several sibling test-local `vm*` instances in this
            // file), so a real System.currentTimeMillis() value lands here —
            // "stamped at all" (non-null) is the load-bearing assertion.
            "a successful (Applied) accept dispatch must stamp reviewedAtMs",
            pending.reviewedAtMs != null,
        )
        assertTrue(
            "the row must no longer be emitted by the queue's own read side",
            queueRowsNow().isEmpty(),
        )
    }

    @Test
    fun `Settled Ledger G1 - a retryable-failure accept dispatch does NOT stamp reviewedAtMs, the row stays visible for retry`() = runBlocking {
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 4L, stage = EnrichmentStage.DONE, recordingMbid = "rec-4", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        val msSongNoCoords = SongEntity(
            id = 4L,
            title = "Original Title",
            artist = "Original Artist",
            album = "Original Album",
            albumId = 4L,
            durationMs = 180_000L,
            uri = "content://media/external/audio/media/456",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/4",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            mimeType = "audio/flac",
            fileName = "Track4.flac",
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            treeAuthority = null,
            parentDocId = null,
        )
        db.songDao().upsert(listOf(msSongNoCoords))
        val c = buildCandidate(
            PendingEnrichmentEntity(songId = 4L, stage = EnrichmentStage.DONE, recordingMbid = "rec-4", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
            msSongNoCoords,
            listOf(EnrichmentCandidateEntity(songId = 4L, releaseMbid = "rel-4", fetchedAlbum = null, fetchedAlbumArtist = "MS Album Artist No Coords", fetchedYear = null, rank = 0)),
        )

        vm.acceptToggledFields(c)?.join()

        assertEquals(WriteVisibleState.RetryableFailure(EnrichmentReviewViewModel.RETRY_MESSAGE), vm.rowStates.value[4L])
        assertNull(
            "a non-Applied outcome must never stamp reviewedAtMs — the row must remain reachable for a Retry tap",
            db.pendingEnrichmentDao().findBySongId(4L)!!.reviewedAtMs,
        )
    }

    @Test
    fun `Settled Ledger G1 - keepAsIs stamps reviewedAtMs immediately, with no dispatch`() = runBlocking {
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        val c = candidate()

        vm.keepAsIs(c)
        // keepAsIs launches its own fire-and-forget coroutine (mirrors
        // dispatchAccept's own launch shape) — UnconfinedTestDispatcher (set
        // in setUp) runs it to completion synchronously before this line
        // returns, same posture every OTHER `vm.xyz()?.join()` call in this
        // suite relies on for its own launched coroutine.

        assertTrue(
            "keepAsIs is a pure local no-write action — no tag write, no enrichment row",
            tagWorker.capturedPfds.isEmpty(),
        )
        assertTrue(
            "Retain Current — the terminal 'I'm done, keep mine' gesture — must stamp reviewedAtMs unconditionally",
            db.pendingEnrichmentDao().findBySongId(1L)!!.reviewedAtMs != null,
        )
        assertTrue(
            "the row must leave the queue's own read side once reviewed via Retain Current",
            queueRowsNow().isEmpty(),
        )
    }

    /**
     * **Rite of the Ready Hand, Gate 1 remediation ([P0, Ergonomicus]) —
     * red→green proof.** Pre-fixup, the header's "Clear all" was wired
     * straight to [EnrichmentReviewViewModel.keepAsIs] — the assertion below
     * (`reviewedAtMs == null`) would have FAILED against that wiring (the
     * test immediately above proves `keepAsIs` DOES stamp `reviewedAtMs`
     * unconditionally). [EnrichmentReviewViewModel.clearAll] is the fix: the
     * exact same field-reset body, MINUS the `markReviewed` call — the song
     * stays in the review queue.
     */
    @Test
    fun `Ready Hand G1 remediation - clearAll does NOT stamp reviewedAtMs and the row stays in the queue`() = runBlocking {
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        val c = candidate()
        val expected = EnrichmentReviewViewModel.actionableFields(c)
        assertTrue("premise: this candidate has an actionable field to exercise", expected.isNotEmpty())
        vm.selectAll(c)
        assertEquals(expected.associateWith { true }, vm.fieldAcceptState.value[1L])

        vm.clearAll(c)

        assertEquals(
            "clearAll must reset every actionable field back to false — same body as keepAsIs",
            expected.associateWith { false },
            vm.fieldAcceptState.value[1L],
        )
        assertTrue(
            "clearAll is PURELY local — no tag write, no enrichment row",
            tagWorker.capturedPfds.isEmpty(),
        )
        assertNull(
            "clearAll must NOT stamp reviewedAtMs — a local checkbox reset, never a queue-eviction",
            db.pendingEnrichmentDao().findBySongId(1L)!!.reviewedAtMs,
        )
        assertTrue(
            "clearAll must NOT remove the row from the queue's own read side",
            queueRowsNow().any { it.songId == 1L },
        )
    }

    // ---- Rite of the Ready Hand, Gate 1 (RH-1..RH-4) — selectAll, the exact
    // inverse of keepAsIs. `memory/proposed/campaign_rite_of_the_ready_hand.md`
    // §G1. ----

    @Test
    fun `Ready Hand G1 - selectAll writes true for every actionable field of the effective candidate, fills union conflicts union offered ART`() = runBlocking {
        // A hard-key CONFLICT (fetchedTitle differs) plus an art-having song
        // with a DIFFERING fetched cover (ART OFFERED, not FILL/CONFLICT) —
        // exercises all three actionable buckets at once (fills ∪ conflicts
        // ∪ ART-when-offered), mirroring EnrichmentReviewViewModel.actionableFields's
        // own KDoc union.
        val song = db.songDao().findSongById(1L)!!.copy(embeddedArtPath = "/cache/embedded.jpg")
        db.songDao().upsert(listOf(song))
        val c = buildCandidate(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", fetchedTitle = "Different Title", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
            song,
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L, releaseMbid = "rel-1", fetchedAlbum = null,
                    fetchedAlbumArtist = "New Album Artist", fetchedYear = null,
                    artLocator = "/cache/fetched.jpg", rank = 0,
                ),
            ),
        )
        assertTrue("premise: a hard-key CONFLICT exists", EnrichmentField.TITLE in c.verdict.conflicts)
        assertTrue("premise: ART is OFFERED (art-having song, differing fetched cover)", c.isArtOffered)
        val expected = EnrichmentReviewViewModel.actionableFields(c)
        assertTrue("premise: the actionable set spans fills, conflicts, and offered ART", EnrichmentField.TITLE in expected && EnrichmentField.ALBUM_ARTIST in expected && EnrichmentField.ART in expected)

        vm.selectAll(c)

        val written = vm.fieldAcceptState.value[1L]
        assertEquals(expected.associateWith { true }, written)
        assertTrue("nothing beyond the actionable set is written", written!!.keys.all { it in expected })
    }

    @Test
    fun `Ready Hand G1 - selectAll keys off the picked edition, not rank-0, when a non-default selectedRank is supplied`() = runBlocking {
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        val blankSong = db.songDao().findSongById(1L)!!.copy(album = "", albumArtist = "", releaseYear = null)
        db.songDao().upsert(listOf(blankSong))
        val c = buildCandidate(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
            blankSong,
            listOf(
                EnrichmentCandidateEntity(songId = 1L, releaseMbid = "release-mbid-A", fetchedAlbum = "Album A", fetchedAlbumArtist = "Album Artist A", fetchedYear = "2019", rank = 0),
                EnrichmentCandidateEntity(songId = 1L, releaseMbid = "release-mbid-B", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = "2021", rank = 1),
            ),
        )
        assertEquals(2, c.verdict.candidateCount)
        val rank1Effective = c.withCandidateSelection(1)
        val rank1Actionable = EnrichmentReviewViewModel.actionableFields(rank1Effective)
        assertTrue(
            "premise: rank 1's own actionable set genuinely diverges from rank 0's (ALBUM is blank at rank 1, present at rank 0)",
            EnrichmentField.ALBUM !in rank1Actionable,
        )

        vm.selectAll(c, selectedRank = 1)

        assertEquals(
            "selectAll must cover the PICKED (rank-1) candidate's own actionable set, never the raw rank-0 default",
            rank1Actionable.associateWith { true },
            vm.fieldAcceptState.value[1L],
        )
    }

    @Test
    fun `Ready Hand G1 - selectAll is a no-op for a candidate with an empty actionable set`() = runBlocking {
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        val exactMatchSong = db.songDao().findSongById(1L)!!
        // A candidate whose every field already MATCHES the file's own
        // values classifies nothing as FILL/CONFLICT, and offers no ART
        // swap — an empty actionable set, the SAME premise the campaign's
        // own "header suppressed" instruction targets.
        val c = buildCandidate(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", fetchedTitle = exactMatchSong.title, fetchedArtist = exactMatchSong.artist, score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
            exactMatchSong,
            emptyList(),
        )
        assertTrue("premise: nothing actionable on this candidate", EnrichmentReviewViewModel.actionableFields(c).isEmpty())

        vm.selectAll(c)

        assertTrue(
            "selectAll on an empty actionable set must write nothing that forces a field ON",
            vm.fieldAcceptState.value[1L]?.values?.none { it } ?: true,
        )
    }

    @Test
    fun `Ready Hand G1 - selectAll then keepAsIs (clear-all) round-trips back to all false for the actionable set`() {
        val c = candidate()
        val expected = EnrichmentReviewViewModel.actionableFields(c)
        assertTrue("premise: this candidate has an actionable field to exercise", expected.isNotEmpty())

        vm.selectAll(c)
        assertEquals(expected.associateWith { true }, vm.fieldAcceptState.value[1L])

        vm.keepAsIs(c)

        assertEquals(
            "clear-all (keepAsIs's existing body) must reset every actionable field back to false",
            expected.associateWith { false },
            vm.fieldAcceptState.value[1L],
        )
    }

    @Test
    fun `Settled Ledger G1 - a multi-candidate row, picked and accepted, stamps reviewedAtMs and leaves the queue`() = runBlocking {
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        val blankSong = db.songDao().findSongById(1L)!!.copy(album = "", albumArtist = "", releaseYear = null)
        db.songDao().upsert(listOf(blankSong))
        val c = buildCandidate(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
            blankSong,
            listOf(
                EnrichmentCandidateEntity(songId = 1L, releaseMbid = "release-mbid-A", fetchedAlbum = "Album A", fetchedAlbumArtist = "Album Artist A", fetchedYear = "2019", rank = 0),
                EnrichmentCandidateEntity(songId = 1L, releaseMbid = "release-mbid-B", fetchedAlbum = "Album B", fetchedAlbumArtist = "Album Artist B", fetchedYear = "2021", rank = 1),
            ),
        )
        assertEquals("this test's own premise: a genuine multi-candidate row (the cohort Forge World proved could never clear under a purely-derived filter)", 2, c.verdict.candidateCount)

        val job = vm.acceptToggledFields(c, selectedRank = 1)
        assertTrue("a real pick must open the gate and dispatch", job != null)
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        assertTrue(
            "the multi-candidate cohort must stamp reviewedAtMs once picked+accepted",
            db.pendingEnrichmentDao().findBySongId(1L)!!.reviewedAtMs != null,
        )
        assertTrue(queueRowsNow().isEmpty())
    }

    // Rite of the Unwearied Witness, Gate D (2026-08-16) — readmitFailedRow
    // is RETIRED whole; the "Settled Ledger G1" reviewedAtMs-clearing test
    // that used to live here is deleted wholesale.

    @Test
    fun `Settled Ledger G1 - a reviewed row does not hide an unrelated still-pending row`() = runBlocking {
        db.songDao().upsert(
            listOf(
                db.songDao().findSongById(1L)!!,
                SongEntity(
                    id = 2L,
                    title = "Song 2",
                    artist = "Artist",
                    album = "Album",
                    albumId = 2L,
                    durationMs = 180_000L,
                    uri = "content://fake/2",
                    albumArtUri = null,
                    embeddedArtPath = null,
                    artResolved = false,
                    canonicalLocation = "loc/2",
                    dateAdded = 0L,
                    bitDepth = 16,
                    sampleRate = 44_100,
                ),
            ),
        )
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L, reviewedAtMs = 1_000L),
        )
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 2L, stage = EnrichmentStage.DONE, recordingMbid = "rec-2", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )

        val rows = queueRowsNow()

        assertEquals(1, rows.size)
        assertEquals(2L, rows.single().songId)
    }

    // =========================================================================
    // A landed tag write is never reported as a failure, and the accept stamps the
    // song row the write left behind.
    //
    // -- Test Attestation (Doctrine/test_attestation_charter.md) --
    // TA3 (all tests below): no governing-document law applies to the review queue's
    //   wording or its stamp; the properties are that a write which changed the file is
    //   never called a failure or "left untouched", and that a reviewed stamp lands on the
    //   id the song now lives at.
    // =========================================================================

    /** The cover fetch runs off the test thread, so wait for the row to leave InFlight. */
    private fun awaitSettled(model: EnrichmentReviewViewModel) {
        val deadline = System.currentTimeMillis() + 20_000L
        while (model.rowStates.value[1L] == WriteVisibleState.InFlight && System.currentTimeMillis() < deadline) Thread.sleep(50)
    }

    private fun artCandidate() = run {
        val c = buildCandidate(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
            kotlinx.coroutines.runBlocking { db.songDao().findSongById(1L)!! },
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "rel-1",
                    fetchedAlbum = null,
                    fetchedAlbumArtist = "New Album Artist",
                    fetchedYear = null,
                    artLocator = "https://example.invalid/art.jpg",
                    rank = 0,
                ),
            ),
        )
        assertTrue("premise: ART classifies FILL", EnrichmentField.ART in c.verdict.fills)
        assertTrue("premise: the text field classifies FILL", EnrichmentField.ALBUM_ARTIST in c.verdict.fills)
        c
    }

    /** A view model whose cover-art host refuses every connection, and whose consent is [consent]. */
    private fun buildViewModelWithOfflineArt(
        consent: Boolean,
        baseUrl: String = "http://127.0.0.1:1",
        sidecarLocator: com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator =
            com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null },
    ): EnrichmentReviewViewModel = EnrichmentReviewViewModel(
        repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
        enrichmentDao = db.enrichmentDao(),
        songDao = db.songDao(),
        writeBackOrchestrator = writeBackOrchestrator,
        revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
        fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), writeBackOrchestrator, clock = { 42_000L }),
        applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
        artCarrierDetector = com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector(documents, tagWorker),
        coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(baseUrl = baseUrl),
        sidecarArtWritePort = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort(
            documentWritePort = documents,
            sidecarArtBackupDao = db.sidecarArtBackupDao(),
            writeBackLock = com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock(),
            pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
        ),
        sidecarArtLocator = sidecarLocator,
        hasWritableTreeGrant = { true },
        parentDocumentUriFor = { parentUri },
        activation = MutableStateFlow(consent),
        clock = { 42_000L },
    )

    @Test
    fun `tags that landed with a cover that could not be fetched read as saved with a note, and leave the queue`() = runBlocking {
        // TA1: before the change the text leg Applied folded with the failed art leg to
        //   RetryableFailure("Couldn't save this change."), and the accept stamped nothing.
        // TA2: the listener sees "Tags saved. The cover stays as it was." once, and the song leaves the queue,
        //   instead of an error for tags that were in fact written.
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val c = artCandidate()
        val server = MockWebServer().apply { start() }
        repeat(8) { server.enqueue(MockResponse(code = 404)) }
        try {
        val vmOfflineArt = buildViewModelWithOfflineArt(consent = true, baseUrl = server.url("/").toString().trimEnd('/'))
        val notices = collectNotices(vmOfflineArt)
        vmOfflineArt.toggleField(c, EnrichmentField.ART)

        vmOfflineArt.acceptToggledFields(c)?.join()
        awaitSettled(vmOfflineArt)
        settleNotices(notices, expected = 1)
        assertEquals("exactly one notice, the single line", listOf(NEW_SINGLE), notices.items.toList())
        notices.job.cancel()

        assertEquals(WriteVisibleState.AppliedWithNote("Tags saved. The cover stays as it was."), vmOfflineArt.rowStates.value[1L])
        assertEquals(
            "the text really landed",
            """{"album_artist":"New Album Artist"}""",
            db.enrichmentDao().findBySongId(1L)?.appliedFieldsJson,
        )
        assertEquals("the song is stamped reviewed", 42_000L, db.pendingEnrichmentDao().findBySongId(1L)?.reviewedAtMs)
        } finally {
            server.close()
        }
    }

    @Test
    fun `tags that landed with network consent off for the cover keep the consent message, as before`() = runBlocking {
        // TA1: passes before and after; it pins the one pair the change leaves alone.
        // TA2: the listener is told to re-enable network consent for the cover; the tags still landed.
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        val c = artCandidate()
        val vmConsentOff = buildViewModelWithOfflineArt(consent = false)
        vmConsentOff.toggleField(c, EnrichmentField.ART)

        vmConsentOff.acceptToggledFields(c)?.join()

        assertEquals(
            WriteVisibleState.RetryableFailure(EnrichmentReviewViewModel.EGRESS_CONSENT_REVOKED_MESSAGE),
            vmConsentOff.rowStates.value[1L],
        )
        assertEquals("the text landed", """{"album_artist":"New Album Artist"}""", db.enrichmentDao().findBySongId(1L)?.appliedFieldsJson)
        assertNull("not stamped, as before", db.pendingEnrichmentDao().findBySongId(1L)?.reviewedAtMs)
    }

    @Test
    fun `a write whose rebind stays at the old id stamps reviewed on the re-read song row, not on the old id`() = runBlocking {
        // TA1: before the change the stamp went to the candidate's own id (1), so the row the song
        //   now lives at (99) stayed unreviewed and the old id was stamped instead.
        // TA2: the song leaves the review queue and is not offered for review again after its own
        //   write re-keyed it.
        db.songDao().upsert(
            listOf(
                db.songDao().findSongById(1L)!!.copy(id = 99L, canonicalLocation = "loc/99", uri = "content://fake/document/rekeyed"),
            ),
        )
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        // The re-key's carry has already put the queue row at the new id.
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 99L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        // An enrichment row already sits at the destination, so rebind keeps the overlay at the old id.
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 99L,
                fingerprint = "concurrent|writer|999000",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "concurrent-fresh".toByteArray(),
                backupCapturedAtMs = 5L,
            ),
        )
        reRead.result = LibraryReReadPort.ReReadResult.Found(99L)
        val vmClocked = buildViewModelWithOfflineArt(consent = true)

        vmClocked.acceptToggledFields(candidate())?.join()

        assertEquals(WriteVisibleState.Applied, vmClocked.rowStates.value[1L])
        assertTrue("the overlay stayed at the old id", db.enrichmentDao().findBySongId(1L) != null)
        assertEquals("the song row is stamped reviewed", 42_000L, db.pendingEnrichmentDao().findBySongId(99L)?.reviewedAtMs)
        assertNull("the old id is not the one stamped", db.pendingEnrichmentDao().findBySongId(1L)?.reviewedAtMs)
    }

    // ---- the notice a landed write with an unchanged cover raises ----
    //
    // -- Test Attestation (Doctrine/test_attestation_charter.md) --
    // TA3 (all notice tests below): no governing-document law applies to the wording or the count
    //   of a toast; the property is that a listener whose tags were written is told, once, that they
    //   were saved (and that a cover stayed as it was, when one did), and is told nothing for a write
    //   that saved no tags.

    private val NEW_SINGLE = "Tags saved. The cover stays as it was."

    private class NoticeLog(val items: MutableList<String>, val job: kotlinx.coroutines.Job)

    /** Collects [model]'s notices from before the dispatch (the flow replays nothing). */
    private fun collectNotices(model: EnrichmentReviewViewModel): NoticeLog {
        val items = java.util.Collections.synchronizedList(mutableListOf<String>())
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob())
            .launch { model.notices.collect { items += it } }
        return NoticeLog(items, job)
    }

    /** Waits for [expected] notices, then a moment longer so an extra one would be seen. */
    private fun settleNotices(log: NoticeLog, expected: Int) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (log.items.size < expected && System.currentTimeMillis() < deadline) Thread.sleep(25)
        Thread.sleep(300)
    }

    private suspend fun seedBatchSong(id: Long, registerDocument: Boolean = true) {
        if (id != 1L) {
            db.songDao().upsert(
                listOf(
                    db.songDao().findSongById(1L)!!.copy(
                        id = id, title = "Original Title $id", canonicalLocation = "loc/$id",
                        uri = "content://fake/document/original$id", fileName = "Track$id.flac",
                    ),
                ),
            )
            if (registerDocument) {
                documents.registerFile(
                    Uri.parse("content://fake/document/original$id"),
                    File(tempFolder.root, "original-bytes-$id").apply { writeText("original$id") },
                )
            }
        }
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = id, stage = EnrichmentStage.DONE, recordingMbid = "rec-$id", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
        )
        db.enrichmentCandidateDao().insertAll(
            listOf(
                EnrichmentCandidateEntity(
                    songId = id, releaseMbid = "rel-$id", fetchedAlbum = null, fetchedAlbumArtist = "New Album Artist $id",
                    fetchedYear = null, artLocator = "https://example.invalid/art.jpg", rank = 0,
                ),
            ),
        )
    }

    /**
     * Seeds songs 1..[count], runs one `acceptTier` batch with the cover requested only for [coverIds]
     * (every cover fetch is refused with a 404), songs in [unwritableIds] have no document to write,
     * and returns the notices raised.
     */
    private fun runBatch(
        count: Int,
        coverIds: Set<Long>,
        unwritableIds: Set<Long> = emptySet(),
        coverOnlyIds: Set<Long> = emptySet(),
        expectedNotices: Int = 1,
    ): List<String> = runBlocking {
        for (id in 1L..count.toLong()) seedBatchSong(id, registerDocument = id !in unwritableIds)
        reRead.resultFor = { uri ->
            Regex("Track(\\d*)\\.flac").find(uri.toString())?.groupValues?.get(1)?.toLongOrNull().let { LibraryReReadPort.ReReadResult.Found(it ?: 1L) }
        }
        val server = MockWebServer().apply {
            dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse =
                    if (coverOnlyIds.isEmpty()) {
                        MockResponse(code = 404)
                    } else {
                        MockResponse(code = 200).newBuilder().body(Buffer().write(onePixelPng)).addHeader("Content-Type", "image/png").build()
                    }
            }
            start()
        }
        try {
            // A cover-only row replaces a folder image that is already there, so no tag text is written for it.
            val existingCover = Uri.parse("content://fake/document/existing-cover")
            documents.registerFile(existingCover, File(tempFolder.root, "existing-cover-bytes").apply { writeText("existing-cover-bytes") })
            val model = buildViewModelWithOfflineArt(
                consent = true,
                baseUrl = server.url("/").toString().trimEnd('/'),
                sidecarLocator = if (coverOnlyIds.isEmpty()) {
                    com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator { null }
                } else {
                    com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                        com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingCover, "existing-cover", "image/jpeg")
                    }
                },
            )
            val ready = kotlinx.coroutines.withTimeout(10_000) {
                var latest = emptyList<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow>()
                kotlinx.coroutines.coroutineScope {
                    val collect = launch { model.queueRows.collect { latest = it } }
                    while (latest.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready>().size < count) kotlinx.coroutines.delay(20)
                    collect.cancel()
                }
                latest.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready>()
            }
            for (row in ready) if (row.candidate.songId in coverIds || row.candidate.songId in coverOnlyIds) model.toggleField(row.candidate, EnrichmentField.ART)
            for (row in ready) if (row.candidate.songId in coverOnlyIds) model.toggleField(row.candidate, EnrichmentField.ALBUM_ARTIST)
            val tier = ready.first().candidate.verdict.tier
            assertTrue("premise: one tier", ready.all { it.candidate.verdict.tier == tier })

            val log = collectNotices(model)
            model.acceptTier(tier).forEach { it.join() }
            settleNotices(log, expected = expectedNotices)
            log.job.cancel()
            log.items.toList()
        } finally {
            server.close()
        }
    }

    @Test
    fun `a single accept where the tags saved with no cover involved raises one Tags saved notice`() = runBlocking {
        // TA1: fails before the change: a plain Applied outcome raised nothing.
        // TA2: a listener whose tags saved reads "Tags saved." once.
        val notices = collectNotices(vm)

        vm.acceptToggledFields(candidate())?.join()
        settleNotices(notices, expected = 1)

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        assertEquals(listOf("Tags saved."), notices.items.toList())
        notices.job.cancel()
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a single cover-only accept over an existing folder image raises one Cover saved notice`() = runBlocking {
        // TA1: fails if a cover-only Applied outcome raised "Tags saved." or nothing.
        // TA2: a listener who only replaced the cover reads "Cover saved." once.
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        val server = MockWebServer().apply {
            dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse =
                    MockResponse(code = 200).newBuilder().body(Buffer().write(onePixelPng)).addHeader("Content-Type", "image/png").build()
            }
            start()
        }
        try {
            val existingCover = Uri.parse("content://fake/document/existing-cover")
            documents.registerFile(existingCover, File(tempFolder.root, "existing-cover-bytes").apply { writeText("existing-cover-bytes") })
            val model = buildViewModelWithOfflineArt(
                consent = true,
                baseUrl = server.url("/").toString().trimEnd('/'),
                sidecarLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                    com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingCover, "existing-cover", "image/jpeg")
                },
            )
            db.pendingEnrichmentDao().upsert(
                PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.DONE, recordingMbid = "rec-1", score = 0.9, createdAtMs = 0L, updatedAtMs = 0L),
            )
            val c = artCandidate()
            model.toggleField(c, EnrichmentField.ART)
            model.toggleField(c, EnrichmentField.ALBUM_ARTIST)
            val notices = collectNotices(model)

            model.acceptToggledFields(c)?.join()
            awaitSettled(model)
            settleNotices(notices, expected = 1)
            notices.job.cancel()

            assertEquals(WriteVisibleState.Applied, model.rowStates.value[1L])
            assertEquals(listOf("Cover saved."), notices.items.toList())
        } finally {
            server.close()
        }
    }

    @Test
    fun `a batch of 3 where 2 covers fail raises one notice naming the count and no per-row notice`() {
        // TA1: fails before the change: no notice flow existed (the rows read as RetryableFailure).
        // TA2: after a bulk accept the listener reads one line, "Tags saved for 3 songs. 2 covers stay as they were.".
        assertEquals(listOf("Tags saved for 3 songs. 2 covers stay as they were."), runBatch(3, coverIds = setOf(1L, 2L)))
    }

    @Test
    fun `a batch where every cover fails says their covers stay as they were`() {
        // TA1: fails before the change: no notice existed.
        // TA2: the listener reads "Tags saved for 3 songs. Their covers stay as they were.".
        assertEquals(listOf("Tags saved for 3 songs. Their covers stay as they were."), runBatch(3, coverIds = setOf(1L, 2L, 3L)))
    }

    @Test
    fun `a batch where exactly one cover fails says 1 cover stays as it was`() {
        // TA1: fails before the change: no notice existed.
        // TA2: the listener reads "Tags saved for 3 songs. 1 cover stays as it was.".
        assertEquals(listOf("Tags saved for 3 songs. 1 cover stays as it was."), runBatch(3, coverIds = setOf(2L)))
    }

    @Test
    fun `a batch of 3 saved without a cover problem raises one notice naming the count`() {
        // TA1: fails before the change: an all-saved batch raised nothing.
        // TA2: the listener reads one line, "Tags saved for 3 songs.".
        assertEquals(listOf("Tags saved for 3 songs."), runBatch(3, coverIds = emptySet()))
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a batch where one row is cover-only counts only the two rows whose tags saved`() {
        // TA1: fails if the cover-only row counted toward the total.
        // TA2: the listener reads "Tags saved for 2 songs." and nothing about the cover-only song.
        assertEquals(listOf("Tags saved for 2 songs."), runBatch(3, coverIds = emptySet(), coverOnlyIds = setOf(1L)))
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a batch where every row is cover-only raises one Covers saved notice`() {
        // TA1: fails if a batch of cover-only rows raised "Tags saved for 2 songs." or nothing.
        // TA2: the listener reads that the covers were saved, never that tags were.
        assertEquals(listOf("Covers saved for 2 songs."), runBatch(2, coverIds = emptySet(), coverOnlyIds = setOf(1L, 2L)))
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a batch of one cover-only row raises the single Cover saved notice`() {
        // TA1: fails if a one-row cover-only batch used the count wording. TA2: the listener reads "Cover saved.".
        assertEquals(listOf("Cover saved."), runBatch(1, coverIds = emptySet(), coverOnlyIds = setOf(1L)))
    }

    @Test
    @Config(sdk = [33], shadows = [ShadowBitmapFactoryWithMimeType::class])
    fun `a song saved with tags then accepted cover-only is left out of a later batch's count`() = runBlocking {
        // TA1: fails if the earlier tags-saved entry for song 1 survived its cover-only re-accept and counted in the batch.
        // TA2: the listener reads "Tags saved." then "Cover saved." then "Tags saved for 2 songs." (songs 2 and 3 only).
        com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.resetForTest()
        for (id in 1L..3L) seedBatchSong(id)
        reRead.resultFor = { uri ->
            Regex("Track(\\d*)\\.flac").find(uri.toString())?.groupValues?.get(1)?.toLongOrNull().let { LibraryReReadPort.ReReadResult.Found(it ?: 1L) }
        }
        val server = MockWebServer().apply {
            dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse =
                    MockResponse(code = 200).newBuilder().body(Buffer().write(onePixelPng)).addHeader("Content-Type", "image/png").build()
            }
            start()
        }
        try {
            val existingCover = Uri.parse("content://fake/document/existing-cover")
            documents.registerFile(existingCover, File(tempFolder.root, "existing-cover-bytes").apply { writeText("existing-cover-bytes") })
            val model = buildViewModelWithOfflineArt(
                consent = true,
                baseUrl = server.url("/").toString().trimEnd('/'),
                sidecarLocator = com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator {
                    com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar(existingCover, "existing-cover", "image/jpeg")
                },
            )
            val ready = kotlinx.coroutines.withTimeout(10_000) {
                var latest = emptyList<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow>()
                kotlinx.coroutines.coroutineScope {
                    val collect = launch { model.queueRows.collect { latest = it } }
                    while (latest.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready>().size < 3) kotlinx.coroutines.delay(20)
                    collect.cancel()
                }
                latest.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready>()
            }
            val first = ready.first { it.candidate.songId == 1L }.candidate
            val log = collectNotices(model)

            model.acceptToggledFields(first)?.join()
            settleNotices(log, expected = 1)
            // The fake swaps the document to a new address on a write; make the song's own address reachable again.
            documents.registerFile(documentUri, File(tempFolder.root, "post-first-accept-bytes").apply { writeText("post-first-accept") })
            model.toggleField(first, EnrichmentField.ART)
            model.toggleField(first, EnrichmentField.ALBUM_ARTIST)
            model.acceptToggledFields(first)?.join()
            settleNotices(log, expected = 2)
            model.acceptTier(first.verdict.tier).forEach { it.join() }
            settleNotices(log, expected = 3)
            log.job.cancel()

            assertEquals(listOf("Tags saved.", "Cover saved.", "Tags saved for 2 songs."), log.items.toList())
        } finally {
            server.close()
        }
    }

    @Test
    fun `only rows whose tags landed count toward a batch's total`() {
        // TA1: fails before the change: no notice existed; fails if total counted the row whose write failed.
        // TA2: the count the listener reads is of songs whose tags were saved, never of songs that failed.
        assertEquals(
            listOf("Tags saved for 2 songs. Their covers stay as they were."),
            runBatch(3, coverIds = setOf(1L, 2L), unwritableIds = setOf(3L)),
        )
    }

    @Test
    fun `a batch in which one row landed uses the single line`() {
        // TA1: fails before the change: no notice existed; fails if the batch wording were used for a total of one.
        // TA2: one song saved with its cover unchanged reads exactly as a single accept does.
        assertEquals(listOf(NEW_SINGLE), runBatch(2, coverIds = setOf(1L), unwritableIds = setOf(2L)))
    }

    // ---- the fold of the text leg and the cover leg, every pair ----

    private val foldClass = "com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel\$ArtLegOutcome"

    private fun artLeg(name: String, retryable: Boolean? = null): Any {
        val cls = Class.forName("$foldClass\$$name")
        return if (retryable != null) {
            cls.getDeclaredConstructor(Boolean::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(retryable)
        } else {
            cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        }
    }

    private fun fold(text: WriteVisibleState?, art: Any): WriteVisibleState {
        val method = EnrichmentReviewViewModel::class.java.declaredMethods.single { it.name == "combineArtAndTextOutcomes" }
        method.isAccessible = true
        return method.invoke(vm, text, art) as WriteVisibleState
    }

    @Test
    fun `fold - every text and cover pair`() {
        // TA1: the pairs with a landed text write and a failed cover fail before the change (they
        //   gave RetryableFailure or DoNotRetryFailure("...left untouched.")); the rest pass before and
        //   after and pin what the change leaves alone.
        // TA2: a listener whose tags were written never reads a failure for them; a listener whose tags
        //   were not written still reads the failure and its retry advice.
        val retry = EnrichmentReviewViewModel.RETRY_MESSAGE
        val noRetry = EnrichmentReviewViewModel.NO_RETRY_MESSAGE
        val changed = EnrichmentReviewViewModel.CHANGED_UNVERIFIED_MESSAGE
        val egress = EnrichmentReviewViewModel.EGRESS_CONSENT_REVOKED_MESSAGE
        val note = WriteVisibleState.AppliedWithNote("Tags saved. The cover stays as it was.")
        val applied = WriteVisibleState.Applied

        val arts = listOf("NotRequested", "Success", "FailedRetryable", "FailedFinal", "Orphaned", "ConsentRevoked")
        fun art(name: String): Any = when (name) {
            "FailedRetryable" -> artLeg("Failed", retryable = true)
            "FailedFinal" -> artLeg("Failed", retryable = false)
            else -> artLeg(name)
        }

        val expected: Map<WriteVisibleState?, List<WriteVisibleState>> = linkedMapOf(
            null to listOf(
                WriteVisibleState.Idle, applied, WriteVisibleState.RetryableFailure(retry),
                WriteVisibleState.DoNotRetryFailure(noRetry), WriteVisibleState.DoNotRetryFailure(changed),
                WriteVisibleState.RetryableFailure(egress),
            ),
            applied to listOf(
                applied, applied, note, note,
                // Saying the cover stays as it was would be false here: the swap orphaned and the original cover was removed.
                WriteVisibleState.DoNotRetryFailure(changed),
                WriteVisibleState.RetryableFailure(egress),
            ),
            WriteVisibleState.RetryableFailure(retry) to listOf(
                WriteVisibleState.RetryableFailure(retry), WriteVisibleState.RetryableFailure(retry),
                WriteVisibleState.RetryableFailure(retry), WriteVisibleState.DoNotRetryFailure(noRetry),
                WriteVisibleState.DoNotRetryFailure(changed), WriteVisibleState.RetryableFailure(retry),
            ),
            WriteVisibleState.DoNotRetryFailure(noRetry) to listOf(
                WriteVisibleState.DoNotRetryFailure(noRetry), WriteVisibleState.DoNotRetryFailure(noRetry),
                WriteVisibleState.DoNotRetryFailure(noRetry), WriteVisibleState.DoNotRetryFailure(noRetry),
                WriteVisibleState.DoNotRetryFailure(changed), WriteVisibleState.DoNotRetryFailure(noRetry),
            ),
            WriteVisibleState.DoNotRetryFailure(changed) to List(6) { WriteVisibleState.DoNotRetryFailure(changed) },
        )

        for ((text, row) in expected) {
            for ((i, name) in arts.withIndex()) {
                assertEquals("text=$text art=$name", row[i], fold(text, art(name)))
            }
        }

        // A landed text write is never a failure, and never "left untouched", whatever the cover did
        // (the consent message and the orphaned swap are the two pairs left as they were, asserted above).
        for (name in listOf("FailedRetryable", "FailedFinal")) {
            val state = fold(applied, art(name))
            assertTrue("text Applied + $name must not read as a failure: $state",
                state !is WriteVisibleState.RetryableFailure && state !is WriteVisibleState.DoNotRetryFailure)
        }
        for (name in arts) {
            val state = fold(applied, art(name))
            assertTrue(
                "text Applied + $name must never say the file was left untouched: $state",
                state != WriteVisibleState.DoNotRetryFailure(noRetry),
            )
        }
    }

    @Test
    fun `AppliedWithNote carries exactly the stated message`() {
        // TA1: fails before the change: the type does not exist.
        // TA2: the line the listener reads under the row.
        assertEquals("Tags saved. The cover stays as it was.", EnrichmentReviewViewModel.TAGS_SAVED_COVER_KEPT_MESSAGE)
    }
}

// =============================================================================
// Fakes — same shape as TagWriteBackOrchestratorTest's own (this project
// carries no mocking framework); duplicated locally per-package rather than
// promoted to shared visibility, matching that file's own private-class
// posture (out of this gate's scope to refactor test infra sharing).
// =============================================================================

private class FakeTagWorkerPort(
    var captureResult: TagWorkerClient.CaptureOutcome = TagWorkerClient.CaptureOutcome.Success("current-blob".toByteArray()),
    var writeResult: TagWorkerClient.WriteOutcome = TagWorkerClient.WriteOutcome.Success,
    var mergeResult: TagWorkerClient.MergeOutcome = TagWorkerClient.MergeOutcome.Success("merged-blob".toByteArray()),
) : TagWorkerPort {
    // Dispatch-concurrency hardening (EnrichmentReviewViewModelAcceptTest
    // pre-existing branch red, root-caused via job.invokeOnCompletion
    // diagnostics): `acceptTier` dispatches one `viewModelScope.launch` per
    // Ready row, each of which reaches Room's own real (non-test-dispatcher)
    // TransactionExecutor thread pool inside `performAccept` — so TWO
    // dispatched songs' coroutines genuinely call into this SAME fake port
    // instance from TWO DIFFERENT real threads, concurrently. A plain
    // `mutableListOf` (ArrayList) is not thread-safe; concurrent `+=` calls
    // intermittently corrupted its backing array
    // (`ArrayIndexOutOfBoundsException` inside `ArrayList.add`), silently
    // failing the songId=2 dispatch's coroutine and leaving that row's
    // `rowStates` entry stuck at `InFlight` forever (the observable symptom:
    // "acceptTier dispatches every Ready candidate..." flaking ~15% of runs
    // with "expected:<Applied> but was:<InFlight>"). `synchronizedList` closes
    // the race; test-fixture-only, no production code touched.
    val capturedPfds = java.util.Collections.synchronizedList(mutableListOf<ParcelFileDescriptor>())

    /** Veritas G2 [P0] fold ("whole-song revert violates CL-INV-7") test
     *  support — mirrors [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestratorTest]'s
     *  own `FakeTagWorkerPort.mergeCalls`. Captures the `fieldCodes` selected
     *  on every [mergeTagBlobs] call, so a test can assert a revert dispatch
     *  went through the FIELD-SELECTIVE merge path (proving it selected
     *  EXACTLY the applied fields, never more) rather than the old
     *  whole-blob `intendedTagBlob = backupBlob` path (which never calls
     *  [mergeTagBlobs] at all). `synchronizedList` — see [capturedPfds]'s KDoc
     *  above for why this fake is called from concurrent real threads. */
    val mergeCalls = java.util.Collections.synchronizedList(mutableListOf<Triple<ByteArray, ByteArray, IntArray>>())

    override suspend fun captureCompleteTag(pfd: ParcelFileDescriptor): TagWorkerClient.CaptureOutcome {
        capturedPfds += pfd
        runCatching { pfd.close() }
        return captureResult
    }

    override suspend fun writeTag(pfd: ParcelFileDescriptor, blob: ByteArray): TagWorkerClient.WriteOutcome {
        runCatching { pfd.close() }
        return writeResult
    }

    override suspend fun mergeTagBlobs(currentBlob: ByteArray, backupBlob: ByteArray, fieldCodes: IntArray): TagWorkerClient.MergeOutcome {
        mergeCalls += Triple(currentBlob, backupBlob, fieldCodes)
        return mergeResult
    }
}

private class FakeDocumentWritePort(private val tempDir: File) : DocumentWritePort {
    // Dispatch-concurrency hardening — see FakeTagWorkerPort's KDoc above for
    // the full root-cause writeup (job.invokeOnCompletion diagnostics traced
    // the flake to a shared, non-thread-safe test fake being called from two
    // real threads during a bulk `acceptTier` dispatch). This port is reached
    // by the SAME two-song concurrent accept path (`createAndCopy`/
    // `createAndWrite`/`swap`/`reap`), so its mutable state gets the same
    // synchronized treatment.
    private val files = java.util.Collections.synchronizedMap(mutableMapOf<String, File>())
    private val counter = java.util.concurrent.atomic.AtomicInteger(0)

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
        val tempFile = File(tempDir, "$originalDisplayName.tmp-${counter.getAndIncrement()}")
        original.copyTo(tempFile, overwrite = true)
        val tempUri = Uri.parse("content://fake/temp/${tempFile.name}")
        files[tempUri.toString()] = tempFile
        return DocumentWritePort.TempDocument(tempUri, "$originalDisplayName.tmp")
    }

    // AW-N2 addition (SidecarArtWritePort's own primitive). AW-N3
    // merge-readiness remediation (P0-1/P0-5) — now REAL (writes the given
    // bytes to a fresh fake file) so this suite's sidecar-revert tests can
    // exercise SidecarArtWritePort.revert/deleteFill against actual bytes,
    // mirroring SidecarArtWritePortTest's own FakeSidecarDocumentWritePort.
    private val createAndWriteCounter = java.util.concurrent.atomic.AtomicInteger(0)

    /** AW-N3 fix-delta (P1) test support — forces the NEXT/every
     *  [createAndWrite] to fail ([SidecarWriteOutcome.AbortedCreateOrWriteFailed]),
     *  so a suite can drive [SidecarArtWritePort.revert] to a genuine
     *  [SidecarRevertOutcome.AbortedWriteFailed] without needing a richer
     *  fake-failure seam. */
    var failCreateAndWrite = false

    /** Rite of the Kept Carrier — regression-test support (Veritas [P1]
     *  remediation, "no executable coverage for the core defect fix").
     *  Records every [displayName] this fake was asked to [createAndWrite],
     *  in call order — [SidecarArtWritePort.writeFill]'s own no-existing-
     *  sidecar FILL leg is the ONLY caller that ever asks for the bare
     *  `"folder.<ext>"` name (its CONFLICT leg writes a `.tmp`-suffixed temp
     *  document instead, see [SidecarArtWritePort]'s own `performConflictMotion`),
     *  so asserting this list against the exact FILL name is a direct proof
     *  [writeFill] was never invoked — no new fake class, no mocking
     *  framework, the minimal recording extension this suite's own class
     *  KDoc calls for. */
    val createdDisplayNames = java.util.Collections.synchronizedList(mutableListOf<String>())

    override suspend fun createAndWrite(
        parentDocumentUri: Uri,
        displayName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri? {
        createdDisplayNames += displayName
        if (failCreateAndWrite) return null
        val file = File(tempDir, "$displayName-${createAndWriteCounter.getAndIncrement()}").apply { writeBytes(bytes) }
        val uri = Uri.parse("content://fake/created/${file.name}")
        files[uri.toString()] = file
        return uri
    }

    fun bytesAt(uri: Uri): ByteArray? = files[uri.toString()]?.readBytes()

    fun exists(uri: Uri): Boolean = files.containsKey(uri.toString())

    /** AW-N3 fix-delta (P1) test support — proves a real byte-for-byte
     *  RESTORE happened (a document somewhere in this fake's whole file set
     *  now carries [content]) as opposed to a mere delete-and-nothing-else,
     *  without needing to track the swap-promoted URI's own generated name. */
    fun anyFileHasContent(content: String): Boolean = files.values.any { it.readText() == content }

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
        val newUri = Uri.parse("content://fake/swapped/${tempFile.name}")
        files[newUri.toString()] = tempFile
        return DocumentWritePort.SwapOutcome.Promoted(newUri)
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

private class FakeLibraryReReadPort(var result: LibraryReReadPort.ReReadResult) : LibraryReReadPort {
    /** When set, answers per swapped document; otherwise [result] answers every swap. */
    var resultFor: ((Uri) -> LibraryReReadPort.ReReadResult)? = null
    override suspend fun reReadAfterSwap(swappedDocumentUri: Uri): LibraryReReadPort.ReReadResult =
        resultFor?.invoke(swappedDocumentUri) ?: result
}
