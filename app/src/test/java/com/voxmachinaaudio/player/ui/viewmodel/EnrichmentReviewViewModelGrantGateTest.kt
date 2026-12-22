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

import com.voxmachinaaudio.player.data.enrichment.seedEnrichment
import com.voxmachinaaudio.player.data.enrichment.writeback.SharedApplyDispatch
import android.net.Uri
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentReviewRepository
import com.voxmachinaaudio.player.data.enrichment.review.buildCandidate
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator
import com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector
import com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore
import com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator
import com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [EnrichmentReviewViewModel]: Accept and Revert on a folder that was allowed
 * for reading only.
 *
 * TA1 (mechanical): when the injected write check refuses the song's folder,
 *   Accept (toggled fields) and Revert (whole song and chosen fields) end in
 *   [WriteVisibleState.GrantReadOnly] with the read-only wording, and no call
 *   reaches the document or tag-worker ports; when the check admits, the same
 *   calls proceed to the file layer and do not end in that state. The check is
 *   asked about the folder resolved for the song.
 * TA2 (user-observable): a listener whose folder allows reading only is told,
 *   before anything is tried, to allow the folder again; their file is never
 *   touched; a listener whose folder allows writing saves as before.
 * TA3 (semantics preserved): the refusal is a pre-dispatch refusal (nothing
 *   attempted, nothing to roll back), the same shape as the playing-track
 *   deferral; the ports here only ever fail, so only a reached port can prove
 *   a write was attempted.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentReviewViewModelGrantGateTest {

    private lateinit var db: AppDatabase
    private lateinit var calls: TripwireCalls
    private lateinit var vm: EnrichmentReviewViewModel
    private val askedAbout = mutableListOf<Uri>()
    private var admit = false

    private val documentUri = Uri.parse("content://fake/document/original")
    private val parentUri = Uri.parse("content://fake/document/parent")
    private val readOnlyMessage = SharedApplyDispatch.READ_ONLY_GRANT_MESSAGE

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        runBlocking { PendingSwapStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        calls = TripwireCalls()
        val documents = TripwireDocumentWritePort(calls)
        val tagWorker = TripwireTagWorkerPort(calls)
        val orchestrator = TagWriteBackOrchestrator(
            tagWorkerPort = tagWorker,
            enrichmentDao = db.enrichmentDao(),
            loudnessMeasurementDao = db.loudnessMeasurementDao(),
            documentWritePort = documents,
            audioPayloadWitness = TripwireAudioPayloadWitness(),
            libraryReReadPort = TripwireLibraryReReadPort(),
            writeBackLock = WriteBackLock(),
            pendingSwapStore = PendingSwapStore(RuntimeEnvironment.getApplication()),
            clock = { 42_000L },
        )
        runBlocking {
            db.songDao().upsert(
                listOf(
                    SongEntity(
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
                    ),
                ),
            )
        }
        vm = EnrichmentReviewViewModel(
            repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            writeBackOrchestrator = orchestrator,
            revertOrchestrator = RevertOrchestrator(db.enrichmentDao(), db.songDao(), orchestrator, clock = { 42_000L }),
            fieldRevertOrchestrator = FieldRevertOrchestrator(db.enrichmentDao(), db.songDao(), orchestrator, clock = { 42_000L }),
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            artCarrierDetector = ArtCarrierDetector(documents, tagWorker),
            coverArtArchiveClient = com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient(),
            sidecarArtWritePort = SidecarArtWritePort(
                documentWritePort = documents,
                sidecarArtBackupDao = db.sidecarArtBackupDao(),
                writeBackLock = WriteBackLock(),
                pendingSwapStore = PendingSwapStore(RuntimeEnvironment.getApplication()),
            ),
            sidecarArtLocator = SidecarArtLocator { null },
            parentDocumentUriFor = { parentUri },
            hasWritableTreeGrant = { uri -> askedAbout += uri; admit },
            activation = MutableStateFlow(true),
            clock = { 42_000L },
        )
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun candidate() = buildCandidate(
        PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.DONE,
            recordingMbid = "rec-1",
            score = 0.9,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        ),
        runBlocking { db.songDao().findSongById(1L)!! },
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

    private fun seedAppliedRow() = runBlocking {
        db.seedEnrichment(
            EnrichmentEntity(
                songId = 1L,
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
    }

    /** The visible state lands one reactive hop after the job; wait for any terminal state. */
    private suspend fun terminalState(): WriteVisibleState = withTimeout(5_000) {
        var s = vm.rowStates.value[1L]
        while (s == null || s == WriteVisibleState.InFlight) {
            kotlinx.coroutines.delay(20)
            s = vm.rowStates.value[1L]
        }
        s
    }

    @Test
    fun `Accept on a read-only folder shows the read-only state and attempts no write`() = runBlocking {
        admit = false

        vm.acceptToggledFields(candidate())?.join()

        assertEquals(WriteVisibleState.GrantReadOnly(readOnlyMessage), terminalState())
        assertEquals("no call reached the file or tag layers", emptyList<String>(), calls.all())
        assertEquals("the check was asked about the folder resolved for the song", listOf(parentUri), askedAbout)
    }

    @Test
    fun `Accept on a writable folder proceeds to the file layer`() = runBlocking {
        admit = true

        vm.acceptToggledFields(candidate())?.join()

        val state = terminalState()
        assertFalse("a writable folder is never reported as read-only", state is WriteVisibleState.GrantReadOnly)
        assertTrue("the write was attempted (a port was reached)", calls.all().isNotEmpty())
    }

    @Test
    fun `Revert of a whole song on a read-only folder shows the read-only state and attempts no write`() = runBlocking {
        seedAppliedRow()
        admit = false

        vm.revertWholeSong(1L).join()

        assertEquals(WriteVisibleState.GrantReadOnly(readOnlyMessage), terminalState())
        assertEquals(emptyList<String>(), calls.all())
        assertEquals(listOf(parentUri), askedAbout)
    }

    @Test
    fun `Revert of chosen fields on a read-only folder shows the read-only state and attempts no write`() = runBlocking {
        seedAppliedRow()
        admit = false

        vm.revertFields(
            1L,
            setOf(com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField.TITLE),
        )?.join()

        assertEquals(WriteVisibleState.GrantReadOnly(readOnlyMessage), terminalState())
        assertEquals(emptyList<String>(), calls.all())
    }

    /** Waits for the row to leave both the in-flight and the read-only states. */
    private suspend fun stateAfterRecovery(): WriteVisibleState = withTimeout(5_000) {
        var s = vm.rowStates.value[1L]
        while (s == null || s == WriteVisibleState.InFlight || s is WriteVisibleState.GrantReadOnly) {
            kotlinx.coroutines.delay(20)
            s = vm.rowStates.value[1L]
        }
        s
    }

    /**
     * TA1: after a refused Accept, the same row accepted again on the same
     *   view model re-reads the live check; once it admits, the write path is
     *   reached and the row is no longer read-only.
     * TA2: a listener who allowed the folder again taps Accept in the queue
     *   once more and the save goes ahead.
     * TA3: the refusal never latches; a refusal attempted nothing, so the
     *   second dispatch starts from a clean row.
     */
    @Test
    fun `Accept again on the same row after the folder is allowed again reaches the file layer`() = runBlocking {
        admit = false
        vm.acceptToggledFields(candidate())?.join()
        assertEquals(WriteVisibleState.GrantReadOnly(readOnlyMessage), terminalState())
        assertEquals("the refused attempt touched nothing", emptyList<String>(), calls.all())

        admit = true
        vm.acceptToggledFields(candidate())?.join()

        assertTrue("the second Accept reached a port", calls.all().isNotEmpty())
        assertFalse(stateAfterRecovery() is WriteVisibleState.GrantReadOnly)
        assertEquals("the check was asked once per Accept", listOf(parentUri, parentUri), askedAbout)
    }

    /**
     * TA1: the same recovery for Revert of a whole song.
     * TA2: allowing the folder again lets Revert go ahead on the same row.
     * TA3: a refused Revert attempted nothing and leaves nothing latched.
     */
    @Test
    fun `Revert again on the same row after the folder is allowed again reaches the file layer`() = runBlocking {
        seedAppliedRow()
        admit = false
        vm.revertWholeSong(1L).join()
        assertEquals(WriteVisibleState.GrantReadOnly(readOnlyMessage), terminalState())
        assertEquals(emptyList<String>(), calls.all())

        admit = true
        vm.revertWholeSong(1L).join()

        assertTrue("the second Revert reached a port", calls.all().isNotEmpty())
        assertFalse(stateAfterRecovery() is WriteVisibleState.GrantReadOnly)
    }

    @Test
    fun `Revert on a writable folder proceeds to the file layer`() = runBlocking {
        seedAppliedRow()
        admit = true

        vm.revertWholeSong(1L).join()

        val state = terminalState()
        assertFalse(state is WriteVisibleState.GrantReadOnly)
        assertTrue("the revert was attempted (a port was reached)", calls.all().isNotEmpty())
    }
}
