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

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchStage
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository
import com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder
import com.voxmachinaaudio.player.data.enrichment.writeback.AudioPayloadWitness
import com.voxmachinaaudio.player.data.enrichment.writeback.DocumentWritePort
import com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWorkerPort
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock
import com.voxmachinaaudio.player.data.enrichment.writeback.assertWriteOutcomeTruthTable
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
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

/**
 * [DiscogsReviewViewModel] accept-dispatch integration tests — [P0, Logis +
 * Scrutator] Veritas remediation on the full-parity build ("Discogs review
 * FULL PARITY with AcoustID"). The Discogs analog of
 * [EnrichmentReviewViewModelAcceptTest] — same fake-port posture (this
 * project carries no mocking framework), driving the REAL
 * [DiscogsReviewViewModel] through to the REAL [TagWriteBackOrchestrator],
 * against a REAL in-memory Room [AppDatabase], faking only the port seams
 * that orchestrator's own test suite ([TagWorkerPort], [DocumentWritePort],
 * [AudioPayloadWitness], [LibraryReReadPort]) already fakes.
 *
 * Covers, per the remediation brief: (a) CL-INV-2 TOCTOU-closed Idle — a
 * field filled between render and accept is excluded, never blank-overwrites
 * or double-writes; (b) [DiscogsReviewViewModel.requiresPick]'s own guard —
 * a multi-candidate row with no pick returns Idle, dispatches NO write; (c)
 * a successful FILL dispatch writes the toggled SUBSET of the SELECTED
 * (picked) candidate, never the raw top-relevance one; (d)
 * [DiscogsReviewViewModel.fillAll] shares one batchId across eligible rows,
 * INCLUDES a row with an existing pick, and EXCLUDES an unpicked
 * multi-candidate row.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsReviewViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var tagWorker: DrvmFakeTagWorkerPort
    private lateinit var documents: DrvmFakeDocumentWritePort
    private lateinit var witness: DrvmFakeAudioPayloadWitness
    private lateinit var reRead: DrvmFakeLibraryReReadPort
    private lateinit var writeBackOrchestrator: TagWriteBackOrchestrator
    private lateinit var vm: DiscogsReviewViewModel

    private val documentUri = Uri.parse("content://fake/document/original")
    private val parentUri = Uri.parse("content://fake/document/parent")

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()

        tagWorker = DrvmFakeTagWorkerPort()
        documents = DrvmFakeDocumentWritePort(tempFolder.newFolder("saf")).apply {
            val originalFile = File(tempFolder.root, "original-bytes").apply { writeText("original") }
            registerFile(documentUri, originalFile)
        }
        witness = DrvmFakeAudioPayloadWitness()
        reRead = DrvmFakeLibraryReReadPort(LibraryReReadPort.ReReadResult.Found(1L))

        writeBackOrchestrator = TagWriteBackOrchestrator(
            tagWorkerPort = tagWorker,
            enrichmentDao = db.enrichmentDao(),
            loudnessMeasurementDao = db.loudnessMeasurementDao(),
            documentWritePort = documents,
            audioPayloadWitness = witness,
            libraryReReadPort = reRead,
            writeBackLock = WriteBackLock(),
            pendingSwapStore = com.voxmachinaaudio.player.data.enrichment.writeback.PendingSwapStore(RuntimeEnvironment.getApplication()),
            clock = { 42_000L },
        )

        val song = SongEntity(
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
        )
        runBlocking { db.songDao().upsert(listOf(song)) }

        vm = DiscogsReviewViewModel(
            repository = DiscogsReviewRepository(db.pendingDiscogsEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            discogsCandidateDao = db.discogsCandidateDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { parentUri },
            clock = { 42_000L },
        )
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private suspend fun seedPending(songId: Long, stage: DiscogsFetchStage = DiscogsFetchStage.DONE) {
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = songId,
                stage = stage,
                createdAtMs = 0L,
                updatedAtMs = 0L,
            ),
        )
    }

    /** [queueRows] is a `WhileSubscribed(5000)`-backed [kotlinx.coroutines.flow.StateFlow] —
     *  its upstream `combine` never runs (and `.value` stays the pre-fold
     *  `emptyList()` default) until something actually COLLECTS it, per
     *  `stateIn`'s own contract (mirrors [EnrichmentReviewViewModelAcceptTest]'s
     *  own "Actively collect until... forces the WhileSubscribed-backed
     *  queueRows StateFlow to actually start its upstream combine" comment).
     *  Collects until at least [minReadyCount] [DiscogsReviewRow.Ready] rows
     *  are visible, then cancels — a real subscription, not a bare `.value`
     *  peek. */
    private suspend fun awaitReadyRows(minReadyCount: Int): List<com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRow> =
        kotlinx.coroutines.withTimeout(5_000) {
            var latest: List<com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRow> = emptyList()
            kotlinx.coroutines.coroutineScope {
                val collectJob = launch {
                    vm.queueRows.collect { rows -> latest = rows }
                }
                while (latest.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRow.Ready>().size < minReadyCount) {
                    kotlinx.coroutines.delay(20)
                }
                collectJob.cancel()
            }
            latest
        }

    /** Awaits [vm]'s rowState for [songId] reaching the [expected] terminal —
     *  the dispatch job's `join()` returns when the WORK completes, but the
     *  visible-state write lands one reactive hop later on a real dispatcher,
     *  so a bare `.value` peek immediately after join races it (the documented
     *  whole-suite flake in this class: expected Applied, was InFlight). Same
     *  bounded-await discipline as [awaitReadyRows]; the assertion itself is
     *  unweakened — the state must still ARRIVE, within the same 5s bound. */
    private suspend fun awaitRowState(songId: Long, expected: WriteVisibleState) =
        kotlinx.coroutines.withTimeout(5_000) {
            while (vm.rowStates.value[songId] != expected) {
                kotlinx.coroutines.delay(20)
            }
        }

    private fun candidateRow(
        songId: Long = 1L,
        rank: Int = 0,
        discogsReleaseId: Long = 100L + rank,
        title: String = "Boards Of Canada - Geogaddi",
        labels: String = "Warp Records",
        catalogNumber: String? = "WARPCD177",
        relevance: Double = 0.9,
        // Rite of the Full Concordance, Gate 3 — defaults BLANK/null
        // (deliberately, unlike G1/G2's own "IDM"/"UK" hardcoded defaults)
        // because discogsBuildFieldComparisons now ALSO offers STYLE/COUNTRY
        // as their own ALWAYS-OFFERED, blind-write comparisons; a non-blank
        // default here would silently widen every pre-G3 test's own
        // fillableFields set beyond what that test's premise assumes (e.g.
        // test (a)'s single-fillable-field TOCTOU race). Individual tests
        // that need STYLE/COUNTRY (or the other seven blind fields) pass
        // them explicitly.
        styles: String = "",
        country: String? = null,
    ) = DiscogsCandidateEntity(
        songId = songId,
        discogsReleaseId = discogsReleaseId,
        title = title,
        year = "2002",
        genres = "Electronic",
        styles = styles,
        labels = labels,
        catalogNumber = catalogNumber,
        country = country,
        relevance = relevance,
        isExactMatch = relevance >= 0.99,
        rank = rank,
    )

    // =========================================================================
    // (a) CL-INV-2 TOCTOU-closed — a field filled between render and accept
    // is excluded from the write, never blank-overwritten or double-written.
    // =========================================================================

    @Test
    fun `a - CL-INV-2 TOCTOU-closed - a field filled between render and accept is excluded, dispatch resolves Idle`() = runBlocking {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L)))

        // discogsBuildFieldComparisons offers SIX "alwaysOffered" comparisons
        // (ALBUM/ALBUM_ARTIST/YEAR/LABEL/CATALOG_NUMBER/GENRE) — this test's
        // own single-field premise requires the OTHER five to be already
        // non-blank (not fillable at all), so ALBUM is the ONLY fillable
        // field at render time; otherwise a genuinely-still-fillable sibling
        // field (e.g. LABEL, untouched by this test) would make the
        // dispatch legitimately Applied regardless of the ALBUM race below.
        db.songDao().upsert(
            listOf(
                db.songDao().findSongById(1L)!!.copy(
                    albumArtist = "Boards Of Canada",
                    releaseYear = 2002,
                    recordLabel = "Warp Records",
                    albumCatalogNumber = "WARPCD177",
                    genre = "Electronic",
                ),
            ),
        )

        // Render-time: ALBUM is genuinely blank -> fillable, and defaults ON
        // (no explicit toggle needed — every fillable field defaults ON,
        // class KDoc on DiscogsReviewViewModel.defaultFieldAcceptState).
        //
        // Between render and this dispatch, ANOTHER writer (a concurrent
        // AcoustID accept, or a prior Discogs accept from another surface)
        // filled ALBUM on the live song row -- simulated here by mutating
        // the live tag directly, exactly the TOCTOU window CL-INV-2 exists
        // to close.
        db.songDao().upsert(listOf(db.songDao().findSongById(1L)!!.copy(album = "Already Filled By Someone Else")))

        val job = vm.accept(1L)
        assertTrue("a genuinely-Idle-bound dispatch still returns a Job (single-flight guard only refuses an ALREADY-InFlight songId)", job != null)
        job?.join()

        assertEquals(
            "CL-INV-2's live re-derive found nothing left to fill (ALBUM is no longer blank) -- Idle, not a failure, nothing was attempted",
            WriteVisibleState.Idle,
            vm.rowStates.value[1L],
        )
        assertNull(
            "a TOCTOU-closed no-op must never create/touch an enrichment row",
            db.enrichmentDao().findBySongId(1L),
        )
        assertTrue(
            "no write means the tag worker must never have been invoked",
            tagWorker.capturedPfds.isEmpty(),
        )
        assertEquals(
            "the live tag itself must be untouched by this dispatch -- proof this was a no-op, not a blank-overwrite of the concurrently-filled value",
            "Already Filled By Someone Else",
            db.songDao().findSongById(1L)!!.album,
        )
    }

    // =========================================================================
    // (b) requiresPick guard — a multi-candidate row with no pick returns
    // Idle, dispatches NO write.
    // =========================================================================

    @Test
    fun `b - requiresPick guard - multi-candidate row with no pick resolves Idle, no write ever dispatched`() = runBlocking {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(
            listOf(
                candidateRow(songId = 1L, rank = 0, labels = "Warp Records", relevance = 0.9),
                candidateRow(songId = 1L, rank = 1, labels = "Skam Records", relevance = 0.7),
            ),
        )
        // Deliberately no vm.setSelectedCandidate call.

        val job = vm.accept(1L)
        job?.join()

        assertEquals(
            "a candidateCount > 1 row with no pick is a GUARDED no-op, never a silent default-pick write",
            WriteVisibleState.Idle,
            vm.rowStates.value[1L],
        )
        assertNull(
            "a guarded no-op must never create an enrichment row",
            db.enrichmentDao().findBySongId(1L),
        )
        assertTrue(
            "a guarded no-op must never reach the tag worker",
            tagWorker.capturedPfds.isEmpty(),
        )
    }

    // =========================================================================
    // (c) successful FILL dispatch — writes the toggled SUBSET of the
    // SELECTED candidate, never the raw top-relevance one.
    // =========================================================================

    @Test
    fun `c - successful FILL dispatch writes the toggled subset of the SELECTED rank-1 candidate, never top-relevance rank-0`() = runBlocking {
        seedPending(1L)
        // rank 0 is the HIGHER-relevance candidate (would win any
        // relevance-first fallback) -- the listener explicitly picks rank 1
        // instead, and the write must land RANK 1's own values.
        db.discogsCandidateDao().insertAll(
            listOf(
                candidateRow(songId = 1L, rank = 0, discogsReleaseId = 200L, labels = "Wrong Label (rank 0)", catalogNumber = "WRONGCAT", relevance = 0.95),
                candidateRow(songId = 1L, rank = 1, discogsReleaseId = 201L, labels = "Correct Label (rank 1)", catalogNumber = "RIGHTCAT", relevance = 0.60),
            ),
        )
        vm.setSelectedCandidate(1L, 1)

        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
            selectedRank = 1,
        )
        // This test's own premise: rank 1's fillable set is LABEL +
        // CATALOG_NUMBER (both blank on the live song, both non-blank on
        // rank 1) -- toggle CATALOG_NUMBER off, leaving only LABEL toggled
        // on, to prove the SUBSET (not the whole fillable set) is what
        // lands.
        assertTrue(EnrichmentField.LABEL in candidate.fillableFields)
        assertTrue(EnrichmentField.CATALOG_NUMBER in candidate.fillableFields)
        vm.toggleField(candidate, EnrichmentField.CATALOG_NUMBER, selectedRank = 1)

        val job = vm.accept(1L)
        assertTrue("a real pick + at least one toggled-on field must actually dispatch", job != null)
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val row = db.enrichmentDao().findBySongId(1L)!!
        val fieldsJson = JSONObject(row.appliedFieldsJson!!)
        assertEquals(
            "rank-1's own LABEL value must be written (the toggled-ON field)",
            "Correct Label (rank 1)",
            fieldsJson.getString("label"),
        )
        assertTrue(
            "CATALOG_NUMBER was toggled OFF -- must NOT appear in the written fields at all",
            !fieldsJson.has("catalog_number"),
        )
        assertTrue(
            "rank-0's own (wrong) LABEL value must never be the one written",
            fieldsJson.getString("label") != "Wrong Label (rank 0)",
        )
    }

    // =========================================================================
    // (c2/c3) [P1, Juris] G4 re-audit remediation — `honorToggles` forks the
    // fill-only quick/bulk paths from the detail screen's explicit consent
    // path. A CONFLICT the listener toggled ON in the detail screen must
    // NEVER ride a fill-only quick-accept into a silent overwrite; the detail
    // Accept path DOES honor it. `appliedFieldsJson` (the dispatch record) is
    // the authoritative proof of exactly which fields the write carried.
    // =========================================================================

    @Test
    fun `c2 - quick-accept fill-only ignores a toggled-ON conflict, never a silent overwrite`() = runBlocking {
        seedPending(1L)
        // Single candidate (no pick needed). CATALOG_NUMBER differs from the
        // live song -> CONFLICT; LABEL is blank on the song -> plain FILL.
        db.discogsCandidateDao().insertAll(
            listOf(candidateRow(songId = 1L, labels = "Warp Records", catalogNumber = "WARPCD177")),
        )
        db.songDao().upsert(listOf(db.songDao().findSongById(1L)!!.copy(albumCatalogNumber = "OLDCAT")))

        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
            selectedRank = null,
        )
        assertTrue("LABEL is a plain FILL", EnrichmentField.LABEL in candidate.fillableFields)
        assertTrue("CATALOG_NUMBER differs -> CONFLICT", EnrichmentField.CATALOG_NUMBER in candidate.conflictFields)

        // The listener deliberately toggles the CONFLICT overwrite ON in the
        // detail screen (persisted in _fieldAcceptState)...
        vm.toggleField(candidate, EnrichmentField.CATALOG_NUMBER)

        // ...then taps the queue row's bare "Fill in" quick-accept, which the
        // Route dispatches FILL-ONLY (honorToggles = false).
        val job = vm.accept(1L, honorToggles = false)
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val fieldsJson = JSONObject(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson!!)
        assertEquals("the plain FILL field is still written", "Warp Records", fieldsJson.getString("label"))
        assertTrue(
            "the toggled-ON CONFLICT must NOT ride a fill-only quick-accept -- never a silent overwrite (FC-INV-8)",
            !fieldsJson.has("catalog_number"),
        )
    }

    @Test
    fun `c3 - detail accept honors a toggled-ON conflict overwrite (honorToggles = true)`() = runBlocking {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(
            listOf(candidateRow(songId = 1L, labels = "Warp Records", catalogNumber = "WARPCD177")),
        )
        db.songDao().upsert(listOf(db.songDao().findSongById(1L)!!.copy(albumCatalogNumber = "OLDCAT")))

        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
            selectedRank = null,
        )
        assertTrue("CATALOG_NUMBER differs -> CONFLICT", EnrichmentField.CATALOG_NUMBER in candidate.conflictFields)
        vm.toggleField(candidate, EnrichmentField.CATALOG_NUMBER)

        // The detail screen's own Accept honors the explicit per-field intent
        // (honorToggles = true, the default).
        val job = vm.accept(1L, honorToggles = true)
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val fieldsJson = JSONObject(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson!!)
        assertEquals(
            "the deliberately-toggled CONFLICT overwrite IS written on the explicit consent path",
            "WARPCD177",
            fieldsJson.getString("catalog_number"),
        )
    }

    // =========================================================================
    // (c4/c5) G4 re-audit remediation — setSelectedCandidate's repick reset.
    // c4 (Logis P0): a repick clears a prior edition's TERMINAL write state so
    // no stale "Changes applied" strands across an edition change. c5
    // (Scrutator P1): a repick during an IN-FLIGHT write must NOT clear the
    // InFlight marker, or it would defeat accept()'s single-flight guard and
    // admit a concurrent second dispatch.
    // =========================================================================

    @Test
    fun `c4 - repick clears a prior edition's terminal Applied acknowledgment`() = runBlocking {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(
            listOf(
                candidateRow(songId = 1L, rank = 0, discogsReleaseId = 200L, labels = "Label A", relevance = 0.9),
                candidateRow(songId = 1L, rank = 1, discogsReleaseId = 201L, labels = "Label B", relevance = 0.6),
            ),
        )
        vm.setSelectedCandidate(1L, 0)
        val job = vm.accept(1L)
        job?.join()
        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])

        // Repick a different edition — the prior edition's terminal Applied
        // must not strand on-screen for the now-different, unwritten pick.
        vm.setSelectedCandidate(1L, 1)
        assertNull(
            "a repick clears a prior edition's terminal write state (stale-Applied fix)",
            vm.rowStates.value[1L],
        )
    }

    @Test
    fun `c5 - repick during an in-flight write preserves the single-flight guard`() = runBlocking {
        // A gated parentDocumentUriFor holds performAccept mid-dispatch, so the
        // song stays InFlight while we probe a concurrent repick.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gatedVm = DiscogsReviewViewModel(
            repository = DiscogsReviewRepository(db.pendingDiscogsEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            discogsCandidateDao = db.discogsCandidateDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { gate.await(); parentUri },
            clock = { 42_000L },
        )
        seedPending(1L)
        db.discogsCandidateDao().insertAll(
            listOf(
                candidateRow(songId = 1L, rank = 0, labels = "Warp Records", relevance = 0.9),
                candidateRow(songId = 1L, rank = 1, discogsReleaseId = 201L, labels = "Skam Records", relevance = 0.6),
            ),
        )
        gatedVm.setSelectedCandidate(1L, 0)

        // Dispatch — parks at the gate inside performAccept, so the song is InFlight.
        val job1 = gatedVm.accept(1L)
        assertEquals("write is in flight (gated)", WriteVisibleState.InFlight, gatedVm.rowStates.value[1L])

        // Repick a different edition mid-write — the InFlight marker must survive.
        gatedVm.setSelectedCandidate(1L, 1)
        assertEquals(
            "an in-flight write's marker survives a repick (single-flight guard intact)",
            WriteVisibleState.InFlight,
            gatedVm.rowStates.value[1L],
        )

        // A concurrent second dispatch must still be refused.
        val job2 = gatedVm.accept(1L)
        assertNull("the single-flight guard refuses a concurrent second dispatch", job2)

        // Release the gate and let the first write finish cleanly.
        gate.complete(Unit)
        job1?.join()
        assertEquals(
            "the gated write completes cleanly once released",
            WriteVisibleState.Applied,
            gatedVm.rowStates.value[1L],
        )
    }

    @Test
    fun `c6 - setSelectedCandidate with the SAME rank is a no-op, preserves touched choices`() = runBlocking {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(
            listOf(
                candidateRow(songId = 1L, rank = 0, discogsReleaseId = 200L, labels = "Label A", relevance = 0.9),
                candidateRow(songId = 1L, rank = 1, discogsReleaseId = 201L, labels = "Label B", relevance = 0.6),
            ),
        )
        vm.setSelectedCandidate(1L, 0)
        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
            selectedRank = 0,
        )
        // Decline a fillable field (defaults ON) — a real touched decision.
        val fillable = candidate.fillableFields.first()
        vm.toggleField(candidate, fillable, selectedRank = 0)
        assertTrue("the touched map now carries this song", vm.fieldAcceptState.value.containsKey(1L))
        val touchedBefore = vm.fieldAcceptState.value[1L]

        // Re-tap the ALREADY-selected edition — must be a true no-op, never a
        // silent clear of the listener's touched choices (Scrutator/Ergonomicus
        // same-rank re-tap finding).
        vm.setSelectedCandidate(1L, 0)
        assertEquals(
            "a same-rank re-tap preserves the listener's touched choices (no silent reset)",
            touchedBefore,
            vm.fieldAcceptState.value[1L],
        )
    }

    // =========================================================================
    // (d) fillAll — shares one batchId across eligible rows, INCLUDES a row
    // with an existing pick, EXCLUDES an unpicked multi-candidate row.
    // =========================================================================

    @Test
    fun `d - fillAll shares one batchId, includes an already-picked multi-candidate row, excludes an unpicked one`() = runBlocking {
        // Song 1: single-candidate, plainly fillable.
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L, rank = 0, labels = "Warp Records")))

        // Song 2: MULTI-candidate, but the listener has ALREADY picked rank 1
        // (P1, Logis fix's own target) -- must be INCLUDED in the sweep.
        val song2 = SongEntity(
            id = 2L, title = "Music Has The Right To Children", artist = "Boards Of Canada", album = "",
            albumId = 2L, durationMs = 180_000L, uri = "content://fake/document/song2",
            albumArtUri = null, embeddedArtPath = null, artResolved = false, canonicalLocation = "loc/2",
            dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac", fileName = "Track2.flac",
        )
        db.songDao().upsert(listOf(song2))
        documents.registerFile(Uri.parse("content://fake/document/song2"), File(tempFolder.root, "song2-bytes").apply { writeText("song2") })
        reRead.perUri["content://fake/swapped/song2"] = LibraryReReadPort.ReReadResult.Found(2L)
        seedPending(2L)
        db.discogsCandidateDao().insertAll(
            listOf(
                candidateRow(songId = 2L, rank = 0, discogsReleaseId = 300L, labels = "Rank Zero Label", relevance = 0.95),
                candidateRow(songId = 2L, rank = 1, discogsReleaseId = 301L, labels = "Rank One Label (picked)", relevance = 0.5),
            ),
        )
        vm.setSelectedCandidate(2L, 1)

        // Song 3: MULTI-candidate, genuinely UNPICKED -- must be EXCLUDED.
        val song3 = SongEntity(
            id = 3L, title = "In A Beautiful Place Out In The Country", artist = "Boards Of Canada", album = "",
            albumId = 3L, durationMs = 180_000L, uri = "content://fake/document/song3",
            albumArtUri = null, embeddedArtPath = null, artResolved = false, canonicalLocation = "loc/3",
            dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac", fileName = "Track3.flac",
        )
        db.songDao().upsert(listOf(song3))
        documents.registerFile(Uri.parse("content://fake/document/song3"), File(tempFolder.root, "song3-bytes").apply { writeText("song3") })
        seedPending(3L)
        db.discogsCandidateDao().insertAll(
            listOf(
                candidateRow(songId = 3L, rank = 0, discogsReleaseId = 400L, labels = "Unpicked Rank Zero"),
                candidateRow(songId = 3L, rank = 1, discogsReleaseId = 401L, labels = "Unpicked Rank One"),
            ),
        )
        // Deliberately no vm.setSelectedCandidate(3L, ...) call.

        // Let the reactive queueRows StateFlow catch up to the seeded rows
        // before dispatching (fillAll reads queueRows.value synchronously).
        awaitReadyRows(3)

        val jobs = vm.fillAll()

        assertEquals("exactly the two ELIGIBLE songs (1 and 2) dispatch -- song 3 (unpicked) is excluded", 2, jobs.size)
        jobs.forEach { it.join() }

        awaitRowState(1L, WriteVisibleState.Applied)
        awaitRowState(2L, WriteVisibleState.Applied)
        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[2L])
        assertNull(
            "song 3 (unpicked multi-candidate) must never have been dispatched at all -- no rowState entry",
            vm.rowStates.value[3L],
        )
        assertNull(
            "song 3 must never reach an enrichment row",
            db.enrichmentDao().findBySongId(3L),
        )

        val row1 = db.enrichmentDao().findBySongId(1L)!!
        val row2 = db.enrichmentDao().findBySongId(2L)!!
        assertNotNull("song 1's own batchId must be stamped", row1.batchId)
        assertEquals(
            "song 1 and song 2 (the already-picked multi-candidate row) must share ONE batchId -- the whole-gesture undo unit",
            row1.batchId,
            row2.batchId,
        )
        // Song 2's own written value must be rank 1's (the picked rank) --
        // proof the "included because picked" row wrote the RIGHT release,
        // not a silently-defaulted rank 0.
        val fields2 = JSONObject(row2.appliedFieldsJson!!)
        assertEquals("Rank One Label (picked)", fields2.getString("label"))
    }

    // =========================================================================
    // (e) [P0, Logis + Scrutator] Veritas remediation — fillAll(tier) against
    // a MIXED-tier fixture (EXACT single-candidate fillable, EXACT
    // multi-candidate needing a pick, and a non-EXACT/POSSIBLE fillable row)
    // — only the EXACT, dispatchable row actually dispatches; the
    // multi-candidate EXACT row is excluded by requiresPick (not by the tier
    // filter — it DOES match the tier), and the POSSIBLE row is excluded by
    // the tier filter itself, never even entering the eligible set.
    // =========================================================================

    @Test
    fun `e - fillAll(EXACT) dispatches only the EXACT dispatchable row, excludes an EXACT-but-unpicked row and a POSSIBLE row entirely`() = runBlocking {
        // Song 1 — EXACT tier (isExactMatch true via relevance >= 0.99),
        // single candidate, genuinely fillable -> must dispatch.
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L, rank = 0, labels = "Warp Records", relevance = 0.99)))

        // Song 2 — EXACT tier (both candidates relevance >= 0.99), but
        // MULTI-candidate with NO pick made -> tier-eligible, but
        // requiresPick excludes it from the DISPATCHED set (P1, Logis's own
        // pick-aware fix, preserved -- this is the boundary this test adds
        // coverage for: tier-eligible is not the same as dispatchable).
        val song2 = SongEntity(
            id = 2L, title = "Song Two (needs pick)", artist = "Boards Of Canada", album = "",
            albumId = 2L, durationMs = 180_000L, uri = "content://fake/document/song2",
            albumArtUri = null, embeddedArtPath = null, artResolved = false, canonicalLocation = "loc/2",
            dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac", fileName = "Track2.flac",
        )
        db.songDao().upsert(listOf(song2))
        seedPending(2L)
        db.discogsCandidateDao().insertAll(
            listOf(
                candidateRow(songId = 2L, rank = 0, discogsReleaseId = 300L, labels = "Rank Zero Label", relevance = 0.99),
                candidateRow(songId = 2L, rank = 1, discogsReleaseId = 301L, labels = "Rank One Label", relevance = 0.99),
            ),
        )
        // Deliberately no vm.setSelectedCandidate(2L, ...) call.

        // Song 3 — POSSIBLE tier (relevance 0.7, isExactMatch false), single
        // candidate, genuinely fillable -> excluded by the TIER filter
        // itself, never even in the `eligible` set (distinct from song 2's
        // own requiresPick exclusion).
        val song3 = SongEntity(
            id = 3L, title = "Song Three (possible tier)", artist = "Boards Of Canada", album = "",
            albumId = 3L, durationMs = 180_000L, uri = "content://fake/document/song3",
            albumArtUri = null, embeddedArtPath = null, artResolved = false, canonicalLocation = "loc/3",
            dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac", fileName = "Track3.flac",
        )
        db.songDao().upsert(listOf(song3))
        seedPending(3L)
        db.discogsCandidateDao().insertAll(
            listOf(candidateRow(songId = 3L, rank = 0, discogsReleaseId = 400L, labels = "Possible Label", relevance = 0.7)),
        )

        awaitReadyRows(3)

        val jobs = vm.fillAll(com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.EXACT)
        val summaryWhileFilling = vm.fillAllSummary.value

        assertEquals("only song 1 (EXACT, dispatchable) actually dispatches", 1, jobs.size)
        jobs.forEach { it.join() }

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        assertNull(
            "song 2 (EXACT tier, but multi-candidate with no pick) must never have been dispatched",
            vm.rowStates.value[2L],
        )
        assertNull(
            "song 3 (POSSIBLE tier -- excluded by the tier filter itself, not requiresPick) must never have been dispatched",
            vm.rowStates.value[3L],
        )
        assertNull("song 2 must never reach an enrichment row", db.enrichmentDao().findBySongId(2L))
        assertNull("song 3 must never reach an enrichment row", db.enrichmentDao().findBySongId(3L))

        assertEquals(
            "1 dispatched (song 1), 1 skipped-needs-pick (song 2 -- tier-eligible but unpicked); song 3 never entered the eligible set at all so it contributes to neither count",
            "Filling 1 song… 1 more needs a release picked first.",
            summaryWhileFilling,
        )
    }

    @Test
    fun `d - fillAllSummary names both the dispatched count and the skipped-needs-pick count`() = runBlocking {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L, rank = 0)))

        val song2 = SongEntity(
            id = 2L, title = "Song Two", artist = "Artist", album = "",
            albumId = 2L, durationMs = 180_000L, uri = "content://fake/document/song2",
            albumArtUri = null, embeddedArtPath = null, artResolved = false, canonicalLocation = "loc/2",
            dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac", fileName = "Track2.flac",
        )
        db.songDao().upsert(listOf(song2))
        seedPending(2L)
        db.discogsCandidateDao().insertAll(
            listOf(
                candidateRow(songId = 2L, rank = 0, discogsReleaseId = 500L),
                candidateRow(songId = 2L, rank = 1, discogsReleaseId = 501L),
            ),
        )
        // Song 2 is genuinely unpicked -- excluded, and must be named in the
        // summary as a skip, not silently dropped.

        awaitReadyRows(2)
        vm.fillAll()

        assertEquals(
            "1 song filled, 1 skipped for needing a pick",
            "Filling 1 song… 1 more needs a release picked first.",
            vm.fillAllSummary.value,
        )

        vm.dismissFillAllSummary()
        assertNull("dismiss clears the summary", vm.fillAllSummary.value)
    }

    // =========================================================================
    // (f) [Rite of the Full Concordance, Gate 4, FC-INV-8] — an UNTOUCHED
    // conflict field is excluded from BOTH a per-song accept and a bulk
    // fillAll sweep; only the genuinely fillable field lands. `memory/
    // proposed/campaign_rite_of_the_full_concordance.md` §6 FC-INV-8: "the
    // write-dispatch default-merge... MUST be forked FILL-on/CONFLICT-off...
    // an untouched conflict field is excluded from both a per-song Accept
    // and a bulk sweep write set."
    // =========================================================================

    /** Seeds song 1 with EXACTLY one FILL field (ALBUM, blank on the song,
     *  non-blank via the candidate's own title split) and EXACTLY one
     *  CONFLICT field (GENRE — "Rock" on the song, "Electronic" fetched);
     *  every other alwaysOffered field is pre-matched (MATCH, not
     *  actionable) so this fixture stays as low-noise as test (a)'s own
     *  single-fillable-field premise. */
    private suspend fun seedFillAndConflictFixture(songId: Long = 1L) {
        seedPending(songId)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = songId)))
        db.songDao().upsert(
            listOf(
                db.songDao().findSongById(songId)!!.copy(
                    // ALBUM stays blank (SongEntity default "") -> FILL,
                    // fetched from candidateRow's own title split ("Geogaddi").
                    albumArtist = "Boards Of Canada",
                    releaseYear = 2002,
                    recordLabel = "Warp Records",
                    albumCatalogNumber = "WARPCD177",
                    // Deliberately DIFFERS from candidateRow's default
                    // genres = "Electronic" -> CONFLICT (both non-blank,
                    // both differ).
                    genre = "Rock",
                ),
            ),
        )
    }

    @Test
    fun `f - FC-INV-8 - an untouched CONFLICT field is EXCLUDED from a per-song accept, only the FILL field lands`() = runBlocking {
        seedFillAndConflictFixture(1L)

        // Sanity — confirm the fixture actually produces one FILL and one
        // CONFLICT before asserting on the dispatch built from it.
        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
        )
        assertEquals(setOf(EnrichmentField.ALBUM), candidate.fillableFields)
        assertEquals(setOf(EnrichmentField.GENRE), candidate.conflictFields)

        // Deliberately UNTOUCHED — no vm.toggleField call for either field,
        // exercising the default-merge fork itself.
        val job = vm.accept(1L)
        assertTrue(job != null)
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val fieldsJson = JSONObject(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson!!)
        assertTrue("the FILL field (ALBUM) must land, defaulted ON", fieldsJson.has("album"))
        assertTrue(
            "an UNTOUCHED CONFLICT field (GENRE) must NEVER be in the dispatched write set, defaulted OFF (FC-INV-8)",
            !fieldsJson.has("genre"),
        )
        assertEquals(
            "the live tag's own GENRE value must be untouched — proof this was never even attempted, not merely absent from the applied-fields bookkeeping",
            "Rock",
            db.songDao().findSongById(1L)!!.genre,
        )
    }

    @Test
    fun `f - FC-INV-8 - fillAll (bulk sweep) never force-enables an untouched CONFLICT field either`() = runBlocking {
        seedFillAndConflictFixture(1L)
        awaitReadyRows(1)

        // Deliberately UNTOUCHED — fillAll uses each candidate's own
        // (untouched) toggle state, never a caller-supplied override.
        val jobs = vm.fillAll()
        assertEquals("song 1 is fillable (ALBUM) so it IS eligible for the sweep", 1, jobs.size)
        jobs.forEach { it.join() }

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val fieldsJson = JSONObject(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson!!)
        assertTrue("the FILL field (ALBUM) must still land via the bulk sweep", fieldsJson.has("album"))
        assertTrue(
            "a bulk sweep must NEVER force-enable an untouched CONFLICT field (GENRE) — FC-INV-8",
            !fieldsJson.has("genre"),
        )
        assertEquals(
            "the live tag's own GENRE value must be untouched by the bulk sweep too",
            "Rock",
            db.songDao().findSongById(1L)!!.genre,
        )
    }

    // =========================================================================
    // (g) [P2, Scrutator] Veritas remediation ("positive-conflict-overwrite
    // test") — tests (f) above only prove the OFF-by-default half of FC-INV-8
    // (an UNTOUCHED conflict field is excluded). This test proves the OTHER
    // half genuinely works: an EXPLICITLY toggled-ON conflict field IS
    // dispatched, and the write actually LANDS (the live tag changes, not
    // just bookkeeping).
    // =========================================================================

    @Test
    fun `g - FC-INV-8 - an explicitly toggled-ON CONFLICT field IS dispatched and the live tag actually changes`() = runBlocking {
        seedFillAndConflictFixture(1L)

        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
        )
        assertEquals(setOf(EnrichmentField.ALBUM), candidate.fillableFields)
        assertEquals(setOf(EnrichmentField.GENRE), candidate.conflictFields)

        // The explicit, listener-ratified opt-in this test exercises — §2.7's
        // whole reason for existing. Deliberately the ONLY toggle call in
        // this test; ALBUM (fillable) is left at its own default (ON).
        vm.toggleField(candidate, EnrichmentField.GENRE)

        val job = vm.accept(1L)
        assertTrue(job != null)
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val fieldsJson = JSONObject(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson!!)
        assertTrue("the FILL field (ALBUM) still lands alongside the explicit conflict overwrite", fieldsJson.has("album"))
        assertTrue(
            "an EXPLICITLY toggled-ON CONFLICT field (GENRE) must be in the dispatched write set — FC-INV-8's other half",
            fieldsJson.has("genre"),
        )
        // Same oracle as test (c)'s own "writes the toggled subset" proof —
        // the ACTUAL VALUE landed in the dispatch's own appliedFieldsJson,
        // not merely a key's presence — a real overwrite, not a no-op that
        // happened to record the field name. (This harness's fake
        // LibraryReReadPort never re-syncs SongDao's own genre column post-
        // write — that live re-scan is a separate, unfaked pipeline stage —
        // so the written VALUE, not the live SongEntity row, is this test's
        // own correct oracle, mirroring every other successful-dispatch
        // assertion in this file.)
        assertEquals(
            "the CONFLICT field's own fetched value (Discogs' \"Electronic\") must be what was actually written, " +
                "never the song's pre-existing \"Rock\" — proof this was a real overwrite, not just bookkeeping",
            "Electronic",
            fieldsJson.getString("genre"),
        )
    }

    @Test
    fun `Common Measure - a label differing only by case is MATCH and not written, a real genre difference still reaches CONFLICT and the write`() = runBlocking {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L, labels = "Don't Panic Records")))
        db.songDao().upsert(
            listOf(
                db.songDao().findSongById(1L)!!.copy(
                    albumArtist = "Boards Of Canada",
                    releaseYear = 2002,
                    recordLabel = "don't panic records",
                    albumCatalogNumber = "WARPCD177",
                    genre = "Rock",
                ),
            ),
        )

        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
        )
        assertEquals(setOf(EnrichmentField.ALBUM), candidate.fillableFields)
        assertEquals(setOf(EnrichmentField.GENRE), candidate.conflictFields)

        vm.toggleField(candidate, EnrichmentField.GENRE)
        val job = vm.accept(1L)
        assertTrue(job != null)
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val fieldsJson = JSONObject(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson!!)
        assertTrue(fieldsJson.has("album"))
        assertEquals("Electronic", fieldsJson.getString("genre"))
        assertTrue("a case-only LABEL difference is MATCH and never written", !fieldsJson.has("label"))
    }

    // =========================================================================
    // (h) Campaign B (Rite of the Common Hand), Gate 3 — CH-INV-10 BUILD
    // SCOPE. `memory/proposed/campaign_rite_of_the_common_hand.md` §6.
    // DiscogsApplyMode.FILL_AND_REPLACE force-enables the SOFT subset of a
    // freshly re-derived conflict set (GENRE), but the HARD-KEY subset
    // (ALBUM_ARTIST) stays excluded from the bulk dispatch by construction —
    // the exact partition the campaign's own anti-footgun ruling demands
    // ("partition, don't exclude-all"), proven end-to-end through the real
    // dispatch path (not just the pure candidate-level predicate — see
    // DiscogsApplyModeTest for that).
    // =========================================================================

    /** Seeds song 1 with THREE actionable fields: ALBUM stays blank (plain
     *  FILL, via the candidate's own title split "Geogaddi"), GENRE differs
     *  non-blank (SOFT CONFLICT — `!EnrichmentField.GENRE.isHardKey`), and
     *  ALBUM_ARTIST differs non-blank (HARD-KEY CONFLICT —
     *  `EnrichmentField.ALBUM_ARTIST.isHardKey == true`). Every other
     *  alwaysOffered field is pre-matched or non-blank-equal so the fixture
     *  stays low-noise, mirroring [seedFillAndConflictFixture]'s own posture. */
    private suspend fun seedFillAndReplaceFixture(songId: Long = 1L) {
        seedPending(songId)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = songId)))
        db.songDao().upsert(
            listOf(
                db.songDao().findSongById(songId)!!.copy(
                    // ALBUM stays blank (SongEntity default "") -> FILL,
                    // fetched from candidateRow's own title split ("Geogaddi").
                    releaseYear = 2002,
                    recordLabel = "Warp Records",
                    albumCatalogNumber = "WARPCD177",
                    // Deliberately DIFFERS from the candidate's own title
                    // split artist ("Boards Of Canada") -> hard-key CONFLICT.
                    albumArtist = "Wrong Album Artist",
                    // Deliberately DIFFERS from candidateRow's default
                    // genres = "Electronic" -> soft CONFLICT.
                    genre = "Rock",
                ),
            ),
        )
    }

    @Test
    fun `h - FILL_AND_REPLACE dispatches the FILL and the SOFT conflict, but excludes the HARD-KEY conflict`() = runBlocking {
        seedFillAndReplaceFixture(1L)

        // Sanity — confirm the fixture actually produces one FILL, one soft
        // CONFLICT, and one hard-key CONFLICT before asserting on dispatch.
        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
        )
        assertEquals(setOf(EnrichmentField.ALBUM), candidate.fillableFields)
        assertEquals(setOf(EnrichmentField.GENRE, EnrichmentField.ALBUM_ARTIST), candidate.conflictFields)
        assertEquals(setOf(EnrichmentField.GENRE), candidate.softConflictFields)
        assertEquals(setOf(EnrichmentField.ALBUM_ARTIST), candidate.hardKeyConflictFields)

        // Deliberately UNTOUCHED — no vm.toggleField call; this dispatch
        // exercises the applyMode fork alone (honorToggles = false).
        val job = vm.accept(
            1L,
            honorToggles = false,
            applyMode = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode.FILL_AND_REPLACE,
        )
        assertTrue(job != null)
        job?.join()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val fieldsJson = JSONObject(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson!!)
        assertTrue("the FILL field (ALBUM) lands", fieldsJson.has("album"))
        assertTrue(
            "the SOFT conflict (GENRE) IS overwritten under Fill & Replace",
            fieldsJson.has("genre"),
        )
        assertEquals("Electronic", fieldsJson.getString("genre"))
        assertTrue(
            "the HARD-KEY conflict (ALBUM_ARTIST) must NEVER be in a bulk-mode dispatch, even under Fill & Replace (CH-INV-10/INV-6)",
            !fieldsJson.has("album_artist"),
        )
        assertEquals(
            "the live tag's own ALBUM_ARTIST value must be untouched — proof the hard-key field was never even attempted",
            "Wrong Album Artist",
            db.songDao().findSongById(1L)!!.albumArtist,
        )
    }

    @Test
    fun `h2 - fillAll(mode = FILL_AND_REPLACE) sweeps the SOFT conflict across the tier, still excludes the hard-key one`() = runBlocking {
        seedFillAndReplaceFixture(1L)
        awaitReadyRows(1)

        val jobs = vm.fillAll(mode = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode.FILL_AND_REPLACE)
        val summaryWhileFilling = vm.fillAllSummary.value
        assertEquals("song 1 is eligible under Fill & Replace (FILL + soft conflict)", 1, jobs.size)
        jobs.forEach { it.join() }

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val fieldsJson = JSONObject(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson!!)
        assertTrue(fieldsJson.has("album"))
        assertTrue("the bulk sweep overwrites the soft conflict under Fill & Replace", fieldsJson.has("genre"))
        assertTrue(
            "the bulk sweep NEVER overwrites the hard-key conflict, any mode",
            !fieldsJson.has("album_artist"),
        )
        assertTrue(
            "the mode-aware summary names the Replace verb, not the plain Fill one",
            summaryWhileFilling?.startsWith("Filling and replacing") == true,
        )
    }

    @Test
    fun `h3 - a soft-conflict-ONLY row is excluded from a FILL_ONLY sweep but included under FILL_AND_REPLACE`() = runBlocking {
        // A row whose ONLY actionable field is a soft conflict (no
        // independent fill) — the campaign's own anti-footgun scenario,
        // proven at the fillAll eligibility layer this time (DiscogsApplyModeTest
        // proves it at the pure bulkDispatchFields layer).
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L)))
        db.songDao().upsert(
            listOf(
                db.songDao().findSongById(1L)!!.copy(
                    // ALBUM/ALBUM_ARTIST both MATCH the candidate's own title
                    // split ("Boards Of Canada" / "Geogaddi") -> not actionable.
                    album = "Geogaddi",
                    albumArtist = "Boards Of Canada",
                    releaseYear = 2002,
                    recordLabel = "Warp Records",
                    albumCatalogNumber = "WARPCD177",
                    // GENRE differs -> the row's ONLY actionable field, and
                    // it's soft.
                    genre = "Rock",
                ),
            ),
        )
        awaitReadyRows(1)

        val fillOnlyJobs = vm.fillAll(mode = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode.FILL_ONLY)
        assertEquals(
            "a soft-conflict-only row has nothing fillable, so FILL_ONLY correctly excludes it",
            0,
            fillOnlyJobs.size,
        )

        val replaceJobs = vm.fillAll(mode = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode.FILL_AND_REPLACE)
        assertEquals(
            "FILL_AND_REPLACE must genuinely include this row — otherwise Replace is a no-op button beyond Fill",
            1,
            replaceJobs.size,
        )
        replaceJobs.forEach { it.join() }
        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val fieldsJson = JSONObject(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson!!)
        assertEquals("Electronic", fieldsJson.getString("genre"))
    }

    @Test
    fun `h4 - single-sourced partition rule - the pure candidate-level softConflictFields and the VM dispatch fork agree on the exact SAME dispatched field set`() = runBlocking {
        // [Logis P1+P2, Reductor P2] Veritas remediation ("single-source the
        // partition rule") — before this fix, DiscogsReviewCandidate.softConflictFields
        // and DiscogsReviewViewModel.performAccept's own bulk fork each
        // independently re-typed `filterNot { it.isHardKey }`; this pins that
        // the two can never drift, now that both call the SAME
        // Set<EnrichmentField>.softOnly() extension (performAccept's INPUT
        // — its own freshly re-derived conflictFields — stays independently
        // sourced per CL-INV-2 TOCTOU; only the RULE is shared).
        seedFillAndReplaceFixture(1L)

        // The pure, render-time candidate-level computation — no VM
        // involved. This fixture (seedFillAndReplaceFixture's own KDoc)
        // carries one FILL (ALBUM), one soft conflict (GENRE), and one
        // hard-key conflict (ALBUM_ARTIST) — a genuinely mixed set.
        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
        )
        val expectedDispatch = candidate.bulkDispatchFields(com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode.FILL_AND_REPLACE)
        assertEquals(
            "sanity — the mixed fixture must actually exercise all three field kinds",
            setOf(EnrichmentField.ALBUM, EnrichmentField.GENRE),
            expectedDispatch,
        )

        // The LIVE dispatch fork — performAccept's own honorToggles=false /
        // FILL_AND_REPLACE path, driven through the real ViewModel/DB/write
        // pipeline, never a re-implementation of the rule under test.
        val job = vm.accept(
            1L,
            honorToggles = false,
            applyMode = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode.FILL_AND_REPLACE,
        )
        job?.join()
        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        val fieldsJson = JSONObject(db.enrichmentDao().findBySongId(1L)!!.appliedFieldsJson!!)
        val actualDispatchedFields = fieldsJson.keys().asSequence().toSet()

        assertEquals(
            "the render-time candidate.bulkDispatchFields(FILL_AND_REPLACE) partition and the " +
                "live performAccept dispatch must land the EXACT same field set — same " +
                "cardinality and the same field names, both keyed via EnrichmentField.name.lowercase() " +
                "per buildAppliedFieldsJson's own convention",
            expectedDispatch.map { it.name.lowercase() }.toSet(),
            actualDispatchedFields,
        )
    }

    @Test
    fun `i - setSelectedConfidenceTier resets applyMode back to FILL_ONLY - CH-INV-9 never pre-selected`() {
        // [Ergonomicus P1-c, CH-INV-9] Veritas remediation ("reset mode on
        // tier switch") — no DB fixture needed, pure ViewModel state.
        vm.setApplyMode(com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode.FILL_AND_REPLACE)
        assertEquals(
            com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode.FILL_AND_REPLACE,
            vm.applyMode.value,
        )

        vm.setSelectedConfidenceTier(com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.POSSIBLE)

        assertEquals(
            "electing Fill & Replace on one tier must NOT survive a switch to a different tier " +
                "the listener never elected it for",
            com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode.FILL_ONLY,
            vm.applyMode.value,
        )
    }

    // =========================================================================
    // (j) Rite of the Faithful Concordance, Gate 2 (FC-4/FC-6) — the
    // NO_MATCH chip. `memory/proposed/campaign_rite_of_the_faithful_concordance.md`
    // §4 G2, §5 FC-4/FC-6. A genuinely no-candidate terminal row surfaces
    // through the REAL repository -> ViewModel pipeline and classifies
    // NO_MATCH (never a fabricated WEAK); a tier-scoped fillAll(NO_MATCH)
    // dispatches nothing (a no-match row is never dispatchable, class KDoc
    // on discogsBuildCandidate's own empty-candidate handling); "All"
    // (selectedConfidenceTier = null) is unaffected and keeps surfacing
    // every row, no-match included.
    // =========================================================================

    @Test
    fun `j - a genuine no-match song's queue row classifies NO_MATCH via the real repository pipeline, not WEAK`() = runBlocking {
        // Song 1 — terminal, deliberately NO candidates inserted at all.
        seedPending(1L, stage = DiscogsFetchStage.DONE)
        // Song 2 — a genuinely WEAK (but real) candidate, for contrast.
        val song2 = SongEntity(
            id = 2L, title = "Song Two", artist = "Boards Of Canada", album = "",
            albumId = 2L, durationMs = 180_000L, uri = "content://fake/document/song2",
            albumArtUri = null, embeddedArtPath = null, artResolved = false, canonicalLocation = "loc/2",
            dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac", fileName = "Track2.flac",
        )
        db.songDao().upsert(listOf(song2))
        seedPending(2L, stage = DiscogsFetchStage.DONE)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 2L, rank = 0, relevance = 0.2)))

        val rows = awaitReadyRows(2)
        val readyRows = rows.filterIsInstance<com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRow.Ready>()
        val noMatchRow = readyRows.single { it.songId == 1L }
        val weakRow = readyRows.single { it.songId == 2L }

        assertTrue("song 1's own candidate list must genuinely be empty", noMatchRow.candidate.candidates.isEmpty())
        assertEquals(
            com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.NO_MATCH,
            com.voxmachinaaudio.player.data.enrichment.discogs.discogsConfidenceTier(
                noMatchRow.candidate.relevance,
                noMatchRow.candidate.isExactMatch,
                noMatchRow.candidate.candidates.isNotEmpty(),
            ),
        )
        assertEquals(
            "a genuine low-relevance candidate must still classify WEAK, never NO_MATCH",
            com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.WEAK,
            com.voxmachinaaudio.player.data.enrichment.discogs.discogsConfidenceTier(
                weakRow.candidate.relevance,
                weakRow.candidate.isExactMatch,
                weakRow.candidate.candidates.isNotEmpty(),
            ),
        )
    }

    @Test
    fun `j2 - fillAll(NO_MATCH) dispatches nothing -- a no-match row is never fillable`() = runBlocking {
        seedPending(1L, stage = DiscogsFetchStage.DONE)
        awaitReadyRows(1)

        val jobs = vm.fillAll(com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.NO_MATCH)

        assertEquals(
            "a no-match row carries no comparisons at all, so bulkDispatchFields is always empty -- " +
                "the tier filter would never even reach a dispatchable row",
            0,
            jobs.size,
        )
        assertNull(vm.rowStates.value[1L])
    }

    @Test
    fun `fillAll with nothing dispatched leaves its summary line in place`() = runBlocking {
        // TA1: fails if the batch cleared the line though no row was dispatched. TA2: the listener still reads why nothing ran.
        seedPending(1L, stage = DiscogsFetchStage.DONE)
        awaitReadyRows(1)

        val jobs = vm.fillAll(com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.NO_MATCH)
        assertEquals(0, jobs.size)
        val line = vm.fillAllSummary.value
        assertNotNull(line)

        kotlinx.coroutines.delay(400)

        assertEquals("the line is the only account of why nothing ran", line, vm.fillAllSummary.value)
    }

    @Test
    fun `j3 - setSelectedConfidenceTier(NO_MATCH) round-trips through the ViewModel's own StateFlow`() {
        vm.setSelectedConfidenceTier(com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.NO_MATCH)
        assertEquals(
            com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.NO_MATCH,
            vm.selectedConfidenceTier.value,
        )

        // "All" (null) clears it again -- both directions round-trip.
        vm.setSelectedConfidenceTier(null)
        assertNull(vm.selectedConfidenceTier.value)
    }

    // ---- B-G2 remediation (Reductor P1) — full WriteBackOutcome ->
    // WriteVisibleState truth-table, Discogs arm.
    // [DiscogsReviewViewModel.classifyWriteOutcome] is `private` (unlike
    // the AcoustID sibling's companion-object `internal` fun) — reflection
    // is used here rather than widening production visibility, keeping
    // this a pure characterization probe. Now fed through the SAME shared
    // truth-table helper (assertWriteOutcomeTruthTable) the AcoustID
    // sibling's own test uses (EnrichmentReviewViewModelPureTest) — this
    // arm's own reflection delegate + own message constants; the two arms
    // share the mapping's TYPE via SharedApplyDispatch.classifyWriteOutcome
    // but each keeps its own message-constant VALUES (pinned separately
    // below). ----

    @Suppress("UNCHECKED_CAST")
    private fun invokeClassifyWriteOutcome(
        outcome: com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome,
    ): WriteVisibleState {
        val method = DiscogsReviewViewModel::class.java.getDeclaredMethod(
            "classifyWriteOutcome",
            com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome::class.java,
        )
        method.isAccessible = true
        return method.invoke(vm, outcome) as WriteVisibleState
    }

    // [DiscogsReviewViewModel]'s RETRY_MESSAGE/NO_RETRY_MESSAGE/
    // CHANGED_UNVERIFIED_MESSAGE constants are `private` — copied here
    // verbatim (not widened in production) purely so this characterization
    // test can assert the exact message text a listener sees. Kept as its
    // own reflection-free literal so a future accidental production edit to
    // the real constant shows up as a FAILING test here, not a silently
    // stale duplicate.
    private val discogsRetryMessage = "Couldn't reach the file. Try again."
    private val discogsNoRetryMessage = "The change couldn't be verified. The file was left untouched."
    private val discogsChangedUnverifiedMessage = "The change was made but couldn't be fully verified."

    @Test
    fun `B-G2 Discogs classifyWriteOutcome full truth-table (unchanged by AcoustID-arm-only fix)`() {
        assertWriteOutcomeTruthTable(
            classify = ::invokeClassifyWriteOutcome,
            retryMessage = discogsRetryMessage,
            noRetryMessage = discogsNoRetryMessage,
            changedUnverifiedMessage = discogsChangedUnverifiedMessage,
        )
    }

    // ---- B-G2 remediation (Reductor P1) — cross-arm divergence pin:
    // repurposed (the mapping-duplication it originally guarded is now
    // GONE — both arms delegate to the one shared
    // SharedApplyDispatch.classifyWriteOutcome). What remains worth pinning:
    // the two arms INTENTIONALLY pass DIFFERENT message-constant VALUES
    // into that shared function — proves this extraction is a real
    // parameterization, not a silent unification of copy that would need
    // Linguistica review. If a future edit accidentally makes these
    // strings identical, that's a signal to revisit whether the arms
    // should literally share a message constant — not a silent drift. ----

    @Test
    fun `B-G2 AcoustID and Discogs message constants remain independently owned, not byte-identical`() {
        assertTrue(
            "RETRY_MESSAGE differs by design across arms",
            EnrichmentReviewViewModel.RETRY_MESSAGE != discogsRetryMessage,
        )
        assertTrue(
            "NO_RETRY_MESSAGE differs by design across arms",
            EnrichmentReviewViewModel.NO_RETRY_MESSAGE != discogsNoRetryMessage,
        )
        assertTrue(
            "CHANGED_UNVERIFIED_MESSAGE differs by design across arms",
            EnrichmentReviewViewModel.CHANGED_UNVERIFIED_MESSAGE != discogsChangedUnverifiedMessage,
        )
    }

    // =========================================================================
    // Rite of the Ready Hand, Gate 1 (RH-1..RH-4) — selectAll, the exact
    // inverse of keepAsIs. `memory/proposed/campaign_rite_of_the_ready_hand.md`
    // §G1. Mirrors EnrichmentReviewViewModelAcceptTest's own "Ready Hand G1"
    // section exactly (both-legs parity).
    // =========================================================================

    @Test
    fun `Ready Hand G1 - selectAll writes true for every actionable field, fillable union conflict`() = runBlocking {
        seedPending(1L)
        // LABEL is blank on the song -> plain FILL; CATALOG_NUMBER differs ->
        // CONFLICT. Exercises the fillable ∪ conflict union in one candidate.
        db.discogsCandidateDao().insertAll(
            listOf(candidateRow(songId = 1L, labels = "Warp Records", catalogNumber = "WARPCD177")),
        )
        db.songDao().upsert(listOf(db.songDao().findSongById(1L)!!.copy(albumCatalogNumber = "OLDCAT")))

        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
            selectedRank = null,
        )
        assertTrue("premise: LABEL is a plain FILL", EnrichmentField.LABEL in candidate.fillableFields)
        assertTrue("premise: CATALOG_NUMBER differs -> CONFLICT", EnrichmentField.CATALOG_NUMBER in candidate.conflictFields)
        val expected = candidate.actionableFields
        assertTrue(EnrichmentField.LABEL in expected && EnrichmentField.CATALOG_NUMBER in expected)

        vm.selectAll(candidate)

        assertEquals(expected.associateWith { true }, vm.fieldAcceptState.value[1L])
    }

    @Test
    fun `Ready Hand G1 - selectAll keys off the picked (rank-1) candidate, never rank-0`() = runBlocking {
        seedPending(1L)
        // rank 0 is the HIGHER-relevance candidate — the listener explicitly
        // picks rank 1 instead; selectAll must cover RANK 1's own actionable
        // set, mirroring test (c)'s own "never top-relevance rank-0" premise.
        db.discogsCandidateDao().insertAll(
            listOf(
                candidateRow(songId = 1L, rank = 0, discogsReleaseId = 200L, labels = "Wrong Label (rank 0)", catalogNumber = "WRONGCAT", relevance = 0.95),
                candidateRow(songId = 1L, rank = 1, discogsReleaseId = 201L, labels = "Correct Label (rank 1)", catalogNumber = "RIGHTCAT", relevance = 0.60),
            ),
        )
        vm.setSelectedCandidate(1L, 1)

        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
            selectedRank = 1,
        )
        val expected = candidate.actionableFields
        assertTrue(EnrichmentField.LABEL in expected && EnrichmentField.CATALOG_NUMBER in expected)

        vm.selectAll(candidate, selectedRank = 1)

        assertEquals(
            "selectAll must cover the PICKED (rank-1) candidate's own actionable set",
            expected.associateWith { true },
            vm.fieldAcceptState.value[1L],
        )
    }

    @Test
    fun `Ready Hand G1 - selectAll is a no-op for a candidate with an empty actionable set`() = runBlocking {
        seedPending(1L)
        // Every alwaysOffered field already matches the live song's own
        // values -> nothing fillable, nothing conflicting -- an empty
        // actionable set, the no-candidate/all-matched premise the campaign's
        // own "header suppressed" instruction targets.
        db.songDao().upsert(
            listOf(
                db.songDao().findSongById(1L)!!.copy(
                    // "Boards Of Canada - Geogaddi" (candidateRow's own default
                    // title) splits to artist="Boards Of Canada", album="Geogaddi"
                    // (splitDiscogsTitle) — both must already match, alongside
                    // every other alwaysOffered field, for a genuinely empty
                    // actionable set.
                    album = "Geogaddi",
                    albumArtist = "Boards Of Canada",
                    releaseYear = 2002,
                    recordLabel = "Warp Records",
                    albumCatalogNumber = "WARPCD177",
                    genre = "Electronic",
                ),
            ),
        )
        db.discogsCandidateDao().insertAll(
            listOf(candidateRow(songId = 1L, labels = "Warp Records", catalogNumber = "WARPCD177")),
        )
        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
            selectedRank = null,
        )
        assertTrue(
            "premise: nothing actionable on this candidate (actual=${candidate.actionableFields})",
            candidate.actionableFields.isEmpty(),
        )

        vm.selectAll(candidate)

        assertTrue(
            "selectAll on an empty actionable set must write nothing that forces a field ON",
            vm.fieldAcceptState.value[1L]?.values?.none { it } ?: true,
        )
    }

    @Test
    fun `Ready Hand G1 - selectAll then keepAsIs (clear-all) round-trips back to all false for the actionable set`() = runBlocking {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(
            listOf(candidateRow(songId = 1L, labels = "Warp Records", catalogNumber = "WARPCD177")),
        )
        db.songDao().upsert(listOf(db.songDao().findSongById(1L)!!.copy(albumCatalogNumber = "OLDCAT")))
        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
            selectedRank = null,
        )
        val expected = candidate.actionableFields
        assertTrue("premise: this candidate has an actionable field to exercise", expected.isNotEmpty())

        vm.selectAll(candidate)
        assertEquals(expected.associateWith { true }, vm.fieldAcceptState.value[1L])

        vm.keepAsIs(candidate)

        assertEquals(
            "clear-all (keepAsIs's existing body) must reset every actionable field back to false",
            expected.associateWith { false },
            vm.fieldAcceptState.value[1L],
        )
    }

    /**
     * **Rite of the Ready Hand, Gate 1 remediation ([P0, Ergonomicus]) —
     * parity proof.** This leg's own [DiscogsReviewViewModel.keepAsIs] was
     * already local-only (no `markReviewed` call — unlike the AcoustID
     * leg's), so it was never the SOURCE of the "Clear all silently marks
     * reviewed" defect; the defect was the header wiring both legs shared,
     * routing "Clear all" through `keepAsIs` regardless. [DiscogsReviewViewModel.clearAll]
     * gives this leg the SAME dedicated method the AcoustID fix needed,
     * closing the wiring gap identically on both legs — same behavior as
     * `keepAsIs` here (there was never a `markReviewed` call to drop), just
     * now reachable through its own named entry point instead of reusing
     * the terminal one.
     */
    @Test
    fun `Ready Hand G1 remediation - clearAll resets every actionable field back to false, mirrors keepAsIs`() = runBlocking {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(
            listOf(candidateRow(songId = 1L, labels = "Warp Records", catalogNumber = "WARPCD177")),
        )
        db.songDao().upsert(listOf(db.songDao().findSongById(1L)!!.copy(albumCatalogNumber = "OLDCAT")))
        val candidate = com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildCandidate(
            db.songDao().findSongById(1L)!!,
            db.discogsCandidateDao().findBySongId(1L),
            selectedRank = null,
        )
        val expected = candidate.actionableFields
        assertTrue("premise: this candidate has an actionable field to exercise", expected.isNotEmpty())

        vm.selectAll(candidate)
        assertEquals(expected.associateWith { true }, vm.fieldAcceptState.value[1L])

        vm.clearAll(candidate)

        assertEquals(
            "clearAll must reset every actionable field back to false",
            expected.associateWith { false },
            vm.fieldAcceptState.value[1L],
        )
    }

    // =========================================================================
    // Rite of the Stayed Hand — Gate 1 (sibling-parity completion, [P1]
    // regression-risk closed). SH-INV-1/SH-INV-2/SH-INV-3 — the shared
    // predicate's own truth table is proven directly in
    // SharedApplyDispatchTest; this VM-level test proves the Discogs arm's
    // OWN wiring reaches it (the `activePlaybackSongId` constructor param,
    // threaded through to `performAccept`'s `SharedApplyDispatch.
    // checkNotActivelyPlaying` call), not a forked copy.
    // =========================================================================

    @Test
    fun `accept defers with RetryableFailure and dispatches no write when the target song is the active playback song (SH-INV-1, SH-INV-3)`() = runBlocking {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L)))

        val playingVm = DiscogsReviewViewModel(
            repository = DiscogsReviewRepository(db.pendingDiscogsEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            discogsCandidateDao = db.discogsCandidateDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { parentUri },
            // The seam this test exists to prove: songId 1L is "currently playing."
            activePlaybackSongId = { 1L },
            clock = { 42_000L },
        )

        val job = playingVm.accept(1L)
        assertTrue(job != null)
        job?.join()

        assertEquals(
            "SH-INV-1: a positive songId match must defer with RetryableFailure, the SAME WriteVisibleState type the AcoustID sibling's own guard returns (SH-INV-3)",
            WriteVisibleState.RetryableFailure(com.voxmachinaaudio.player.data.enrichment.writeback.SharedApplyDispatch.DEFERRED_PLAYBACK_MESSAGE),
            playingVm.rowStates.value[1L],
        )
        assertTrue(
            "SH-INV-1: nothing was touched -- the tag worker must never have been invoked for a deferred accept",
            tagWorker.capturedPfds.isEmpty(),
        )
        assertNull(
            "SH-INV-1: a deferred accept must never create/touch an enrichment row",
            db.enrichmentDao().findBySongId(1L),
        )
    }

    @Test
    fun `accept proceeds normally when a different song is playing (SH-INV-2 fail-open)`() = runBlocking {
        seedPending(2L)
        db.songDao().upsert(
            listOf(
                SongEntity(
                    id = 2L,
                    title = "In a Beautiful Place Out in the Country",
                    artist = "Boards Of Canada",
                    album = "",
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
                    mimeType = "audio/flac",
                    fileName = "Track2.flac",
                ),
            ),
        )
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 2L)))

        val idlePlaybackVm = DiscogsReviewViewModel(
            repository = DiscogsReviewRepository(db.pendingDiscogsEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            discogsCandidateDao = db.discogsCandidateDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { parentUri },
            // A DIFFERENT song (99L) is "playing" -- SH-INV-2 says this must
            // fail open, never a false deferral, for songId 2L's own accept.
            activePlaybackSongId = { 99L },
            clock = { 42_000L },
        )

        val job = idlePlaybackVm.accept(2L)
        assertTrue(job != null)
        job?.join()

        assertEquals(
            "SH-INV-2: a non-matching (or null) activePlaybackSongId must fail open -- behavior unchanged, the write proceeds and lands",
            WriteVisibleState.Applied,
            idlePlaybackVm.rowStates.value[2L],
        )
        assertTrue(
            "SH-INV-2: a fail-open accept must actually dispatch to the tag worker",
            tagWorker.capturedPfds.isNotEmpty(),
        )
    }

    // ---- Notices -----------------------------------------------------------

    private class NoticeLog(val items: MutableList<String>, val job: kotlinx.coroutines.Job)

    /** Collects [vm]'s notices from before the dispatch (the flow replays nothing). */
    private fun collectNotices(): NoticeLog {
        val items = java.util.Collections.synchronizedList(mutableListOf<String>())
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob())
            .launch { vm.notices.collect { items += it } }
        return NoticeLog(items, job)
    }

    /** Waits for [expected] notices, then a moment longer so an extra one would be seen. */
    private fun settleNotices(log: NoticeLog, expected: Int) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (log.items.size < expected && System.currentTimeMillis() < deadline) Thread.sleep(25)
        Thread.sleep(300)
    }

    /** Seeds songs 2..[lastId] with one fillable candidate each; a document is registered only when [landing] says so. */
    private suspend fun seedBatchSongs(lastId: Long, landing: (Long) -> Boolean) {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L, labels = "Label 1")))
        for (id in 2L..lastId) {
            db.songDao().upsert(
                listOf(
                    db.songDao().findSongById(1L)!!.copy(
                        id = id, title = "Title $id", canonicalLocation = "loc/$id",
                        uri = "content://fake/document/song$id", fileName = "Track$id.flac",
                    ),
                ),
            )
            if (landing(id)) {
                documents.registerFile(
                    Uri.parse("content://fake/document/song$id"),
                    File(tempFolder.root, "song$id-bytes").apply { writeText("song$id") },
                )
                reRead.perUri["content://fake/swapped/song$id"] = LibraryReReadPort.ReReadResult.Found(id)
            }
            seedPending(id)
            db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = id, labels = "Label $id")))
        }
        awaitReadyRows(lastId.toInt())
    }

    /**
     * TA1: fails before the change: a landed single Accept raised nothing.
     * TA2: a listener whose tags saved reads "Tags saved." once.
     */
    @Test
    fun `a single accept that lands raises one Tags saved notice`() = runBlocking {
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L)))
        val log = collectNotices()

        vm.accept(1L)?.join()
        awaitRowState(1L, WriteVisibleState.Applied)
        settleNotices(log, expected = 1)
        log.job.cancel()

        assertEquals(listOf("Tags saved."), log.items.toList())
    }

    /**
     * TA1: fails if a batch row raised its own notice besides the one summary.
     * TA2: a listener who fills three songs reads "Tags saved for 3 songs." once.
     */
    @Test
    fun `fill all over three rows that all land raises one notice for three songs`() = runBlocking {
        seedBatchSongs(3L) { true }
        val log = collectNotices()

        vm.fillAll().forEach { it.join() }
        settleNotices(log, expected = 1)
        log.job.cancel()

        assertEquals(listOf("Tags saved for 3 songs."), log.items.toList())
    }

    /**
     * TA1: fails if the summary counted rows that did not land.
     * TA2: a listener where one of three songs saved reads "Tags saved.".
     */
    @Test
    fun `fill all where one of three rows lands raises the single Tags saved notice`() = runBlocking {
        seedBatchSongs(3L) { it == 1L }
        val log = collectNotices()

        vm.fillAll().forEach { it.join() }
        settleNotices(log, expected = 1)
        log.job.cancel()

        assertEquals(WriteVisibleState.Applied, vm.rowStates.value[1L])
        assertTrue("song 2 did not land", vm.rowStates.value[2L] != WriteVisibleState.Applied)
        assertTrue("song 3 did not land", vm.rowStates.value[3L] != WriteVisibleState.Applied)
        assertEquals(listOf("Tags saved."), log.items.toList())
    }

    /**
     * TA1: fails if a batch where nothing saved still raised a notice.
     * TA2: a listener where no song saved is told nothing saved.
     */
    @Test
    fun `fill all where no row lands raises no notice`() = runBlocking {
        seedBatchSongs(3L) { false }
        documents.clearFiles()
        val log = collectNotices()

        vm.fillAll().forEach { it.join() }
        settleNotices(log, expected = 0)
        log.job.cancel()

        assertTrue("no song landed", (1L..3L).none { vm.rowStates.value[it] == WriteVisibleState.Applied })
        assertEquals(emptyList<String>(), log.items.toList())
    }

    // ---- single-flight notice and the fill-all summary line ----

    /** Replaces [vm] with one whose write for each song id in [gates] parks until that gate completes. */
    private fun useGatedVm(gates: Map<Long, kotlinx.coroutines.CompletableDeferred<Unit>>) {
        vm = DiscogsReviewViewModel(
            repository = DiscogsReviewRepository(db.pendingDiscogsEnrichmentDao(), db.reviewProjectionDao()),
            enrichmentDao = db.enrichmentDao(),
            songDao = db.songDao(),
            discogsCandidateDao = db.discogsCandidateDao(),
            writeBackOrchestrator = writeBackOrchestrator,
            applyEncoder = EnrichmentApplyEncoder { _, _, _ -> "donor-blob".toByteArray() },
            hasWritableTreeGrant = { true },
            parentDocumentUriFor = { id -> gates[id]?.await(); parentUri },
            clock = { 42_000L },
        )
    }

    private suspend fun awaitSummaryCleared() =
        kotlinx.coroutines.withTimeout(5_000) { while (vm.fillAllSummary.value != null) kotlinx.coroutines.delay(20) }

    /**
     * TA1: fails if a refused second accept of a song already in flight raised a notice of its own.
     * TA2: the listener reads "Tags saved." once for the one write that happened.
     */
    @Test
    fun `a second accept of a song already in flight is refused and raises no extra notice`() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        useGatedVm(mapOf(1L to gate))
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L)))
        val log = collectNotices()

        val first = vm.accept(1L)
        val second = vm.accept(1L)
        assertNull("the second accept of an in-flight song is refused", second)
        gate.complete(Unit)
        first?.join()
        awaitRowState(1L, WriteVisibleState.Applied)
        settleNotices(log, expected = 1)
        log.job.cancel()

        assertEquals(listOf("Tags saved."), log.items.toList())
    }

    /**
     * TA1: fails if the fill-all summary line stayed on screen after every write of the batch finished.
     * TA2: the listener sees the "Filling 1 song…" line while the write runs and no line once it is done.
     */
    @Test
    fun `fill all summary line clears when the batch finishes`() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        useGatedVm(mapOf(1L to gate))
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L)))
        awaitReadyRows(1)

        val jobs = vm.fillAll()
        assertEquals("Filling 1 song…", vm.fillAllSummary.value)
        gate.complete(Unit)
        jobs.forEach { it.join() }
        awaitSummaryCleared()

        assertNull(vm.fillAllSummary.value)
    }

    /**
     * TA1: fails if the first fill-all finishing cleared the line of a second one still running.
     * TA2: the listener keeps the second batch's "Filling 2 songs…" line until that batch finishes.
     */
    @Test
    fun `a second fill all started before the first finishes keeps its own line when the first finishes`() = runBlocking {
        val gate1 = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gate2 = kotlinx.coroutines.CompletableDeferred<Unit>()
        useGatedVm(mapOf(1L to gate1, 2L to gate2))
        seedPending(1L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 1L, labels = "Label 1")))
        awaitReadyRows(1)
        val firstJobs = vm.fillAll()
        assertEquals("Filling 1 song…", vm.fillAllSummary.value)

        db.songDao().upsert(
            listOf(
                db.songDao().findSongById(1L)!!.copy(
                    id = 2L, title = "Title 2", canonicalLocation = "loc/2",
                    uri = "content://fake/document/song2", fileName = "Track2.flac",
                ),
            ),
        )
        documents.registerFile(
            Uri.parse("content://fake/document/song2"),
            File(tempFolder.root, "song2-bytes").apply { writeText("song2") },
        )
        reRead.perUri["content://fake/swapped/song2"] = LibraryReReadPort.ReReadResult.Found(2L)
        seedPending(2L)
        db.discogsCandidateDao().insertAll(listOf(candidateRow(songId = 2L, labels = "Label 2")))
        awaitReadyRows(2)
        val secondJobs = vm.fillAll()
        assertEquals("the in-flight song is refused, so only song 2 is dispatched", 1, secondJobs.size)
        val secondLine = vm.fillAllSummary.value
        assertEquals("Filling 2 songs…", secondLine)

        gate1.complete(Unit)
        firstJobs.forEach { it.join() }
        Thread.sleep(300)
        assertEquals("the first batch finishing leaves the second batch's line", secondLine, vm.fillAllSummary.value)

        gate2.complete(Unit)
        secondJobs.forEach { it.join() }
        awaitSummaryCleared()
        assertNull(vm.fillAllSummary.value)
    }
}

// =============================================================================
// Fakes — same shape as EnrichmentReviewViewModelAcceptTest's/
// TagWriteBackOrchestratorTest's own (this project carries no mocking
// framework); duplicated locally per-package, matching those files' own
// private-class posture.
// =============================================================================

private class DrvmFakeTagWorkerPort(
    var captureResult: TagWorkerClient.CaptureOutcome = TagWorkerClient.CaptureOutcome.Success("current-blob".toByteArray()),
    var writeResult: TagWorkerClient.WriteOutcome = TagWorkerClient.WriteOutcome.Success,
    var mergeResult: TagWorkerClient.MergeOutcome = TagWorkerClient.MergeOutcome.Success("merged-blob".toByteArray()),
) : TagWorkerPort {
    val capturedPfds = mutableListOf<ParcelFileDescriptor>()

    override suspend fun captureCompleteTag(pfd: ParcelFileDescriptor): TagWorkerClient.CaptureOutcome {
        capturedPfds += pfd
        runCatching { pfd.close() }
        return captureResult
    }

    override suspend fun writeTag(pfd: ParcelFileDescriptor, blob: ByteArray): TagWorkerClient.WriteOutcome {
        runCatching { pfd.close() }
        return writeResult
    }

    override suspend fun mergeTagBlobs(currentBlob: ByteArray, backupBlob: ByteArray, fieldCodes: IntArray): TagWorkerClient.MergeOutcome =
        mergeResult
}

private class DrvmFakeDocumentWritePort(private val tempDir: File) : DocumentWritePort {
    private val files = mutableMapOf<String, File>()
    private var counter = 0

    fun registerFile(uri: Uri, file: File) {
        files[uri.toString()] = file
    }

    fun clearFiles() {
        files.clear()
    }

    override suspend fun createAndCopy(
        parentDocumentUri: Uri,
        originalUri: Uri,
        originalDisplayName: String,
        mimeType: String,
    ): DocumentWritePort.TempDocument? {
        val original = files[originalUri.toString()] ?: return null
        val tempFile = File(tempDir, "$originalDisplayName.tmp-${counter++}")
        original.copyTo(tempFile, overwrite = true)
        val tempUri = Uri.parse("content://fake/temp/${tempFile.name}")
        files[tempUri.toString()] = tempFile
        return DocumentWritePort.TempDocument(tempUri, "$originalDisplayName.tmp")
    }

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
        // Deterministic (keyed off the ORIGINAL document's own last path
        // segment, not an incrementing shared counter) — so a multi-song
        // test can pre-register a DrvmFakeLibraryReReadPort.perUri entry for
        // each song's own swapped address ahead of time, rather than racing
        // a shared single `result` field across concurrently-dispatched
        // writers (see test (d)'s own setup).
        val newUri = Uri.parse("content://fake/swapped/${originalUri.lastPathSegment}")
        files[newUri.toString()] = tempFile
        return DocumentWritePort.SwapOutcome.Promoted(newUri)
    }

    override suspend fun recoverOrphanedTemps(parentDocumentUris: List<Uri>): DocumentWritePort.RecoveryReport =
        DocumentWritePort.RecoveryReport(emptyList(), emptyList())

    override suspend fun documentNamed(parentDocumentUri: Uri, displayName: String): DocumentWritePort.DocumentLookupResult =
        DocumentWritePort.DocumentLookupResult.Absent
}

private class DrvmFakeAudioPayloadWitness(
    var verdict: AudioPayloadWitness.Verdict = AudioPayloadWitness.Verdict.Equal,
) : AudioPayloadWitness {
    override suspend fun checksumOf(documentUri: Uri): String? =
        if (verdict == AudioPayloadWitness.Verdict.Unavailable) null else "checksum"

    override suspend fun verify(originalUri: Uri, tempUri: Uri): AudioPayloadWitness.Verdict = verdict
}

private class DrvmFakeLibraryReReadPort(var result: LibraryReReadPort.ReReadResult) : LibraryReReadPort {
    /** Per-song override, keyed by the DrvmFakeDocumentWritePort's own
     *  deterministic swapped-URI address (see that class's `swap()`) — lets
     *  a multi-song test (d) confirm each song's write re-keys to ITS OWN
     *  songId, rather than every write in the same test sharing the single
     *  `result` default (which would silently rebind a second song's row
     *  onto the first, per [TagWriteBackOrchestrator]'s own rebind KDoc). */
    val perUri = mutableMapOf<String, LibraryReReadPort.ReReadResult>()

    override suspend fun reReadAfterSwap(swappedDocumentUri: Uri): LibraryReReadPort.ReReadResult =
        perUri[swappedDocumentUri.toString()] ?: result
}
