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

import com.voxmachinaaudio.player.data.enrichment.writeback.SharedApplyDispatch
import android.net.Uri
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchStage
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository
import com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder
import com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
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
 * [DiscogsReviewViewModel]: Accept on a folder that has only a read grant.
 *
 * TA1 (mechanical): when the injected write check refuses the song's folder,
 *   Accept ends in [WriteVisibleState.GrantReadOnly] with the read-only
 *   wording and no call reaches the document or tag-worker ports; when the
 *   check admits, Accept proceeds to the file layer and does not end in that
 *   state. The check is asked about the folder resolved for the song.
 * TA2 (user-observable): a listener whose folder allows reading only is told,
 *   before anything is tried, to allow the folder again; their file is never
 *   touched; a listener whose folder allows writing saves as before.
 * TA3 (semantics preserved): same pre-dispatch refusal as the AcoustID review
 *   screen (nothing attempted, nothing to roll back); the ports here only ever
 *   fail, so only a reached port can prove a write was attempted.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsReviewViewModelGrantGateTest {

    private lateinit var db: AppDatabase
    private lateinit var calls: TripwireCalls
    private lateinit var vm: DiscogsReviewViewModel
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
        val orchestrator = TagWriteBackOrchestrator(
            tagWorkerPort = TripwireTagWorkerPort(calls),
            enrichmentDao = db.enrichmentDao(),
            loudnessMeasurementDao = db.loudnessMeasurementDao(),
            documentWritePort = TripwireDocumentWritePort(calls),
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
                        title = "Geogaddi",
                        artist = "Boards Of Canada",
                        album = "",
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
            db.pendingDiscogsEnrichmentDao().upsert(
                PendingDiscogsEnrichmentEntity(
                    songId = 1L,
                    stage = DiscogsFetchStage.DONE,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                ),
            )
            db.discogsCandidateDao().insertAll(
                listOf(
                    DiscogsCandidateEntity(
                        songId = 1L,
                        discogsReleaseId = 100L,
                        title = "Boards Of Canada - Geogaddi",
                        year = "2002",
                        genres = "Electronic",
                        styles = "",
                        labels = "Warp Records",
                        catalogNumber = "WARPCD177",
                        country = null,
                        relevance = 0.9,
                        isExactMatch = false,
                        rank = 0,
                    ),
                ),
            )
        }
        vm = DiscogsReviewViewModel(
            repository = DiscogsReviewRepository(db.pendingDiscogsEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            discogsCandidateDao = db.discogsCandidateDao(),
            writeBackOrchestrator = orchestrator,
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            parentDocumentUriFor = { parentUri },
            hasWritableTreeGrant = { uri -> askedAbout += uri; admit },
            clock = { 42_000L },
        )
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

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

        vm.accept(1L)?.join()

        assertEquals(WriteVisibleState.GrantReadOnly(readOnlyMessage), terminalState())
        assertEquals("no call reached the file or tag layers", emptyList<String>(), calls.all())
        assertEquals("the check was asked about the folder resolved for the song", listOf(parentUri), askedAbout)
    }

    /**
     * TA1: after a refused Accept, the same row accepted again on the same
     *   view model re-reads the live check; once it admits, the write path is
     *   reached and the row is no longer read-only.
     * TA2: a listener who allowed the folder again taps Accept in the queue
     *   once more and the save goes ahead.
     * TA3: the refusal never latches; it attempted nothing, so the second
     *   dispatch starts from a clean row.
     */
    @Test
    fun `Accept again on the same row after the folder is allowed again reaches the file layer`() = runBlocking {
        admit = false
        vm.accept(1L)?.join()
        assertEquals(WriteVisibleState.GrantReadOnly(readOnlyMessage), terminalState())
        assertEquals("the refused attempt touched nothing", emptyList<String>(), calls.all())

        admit = true
        vm.accept(1L)?.join()

        assertTrue("the second Accept reached a port", calls.all().isNotEmpty())
        val state = withTimeout(5_000) {
            var s = vm.rowStates.value[1L]
            while (s == null || s == WriteVisibleState.InFlight || s is WriteVisibleState.GrantReadOnly) {
                kotlinx.coroutines.delay(20)
                s = vm.rowStates.value[1L]
            }
            s
        }
        assertFalse(state is WriteVisibleState.GrantReadOnly)
        assertEquals("the check was asked once per Accept", listOf(parentUri, parentUri), askedAbout)
    }

    @Test
    fun `Accept on a writable folder proceeds to the file layer`() = runBlocking {
        admit = true

        vm.accept(1L)?.join()

        val state = terminalState()
        assertFalse("a writable folder is never reported as read-only", state is WriteVisibleState.GrantReadOnly)
        assertTrue("the write was attempted (a port was reached)", calls.all().isNotEmpty())
    }

    /**
     * TA1: fails if a refused Accept raised "Tags saved." although nothing was written.
     * TA2: a listener whose folder allows reading only is not told that tags saved.
     */
    @Test
    fun `Accept on a read-only folder raises no notice`() = runBlocking {
        admit = false
        val items = java.util.Collections.synchronizedList(mutableListOf<String>())
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob())
            .launch { vm.notices.collect { items += it } }

        vm.accept(1L)?.join()
        assertEquals(WriteVisibleState.GrantReadOnly(readOnlyMessage), terminalState())
        kotlinx.coroutines.delay(300)
        job.cancel()

        assertEquals(emptyList<String>(), items.toList())
    }
}
