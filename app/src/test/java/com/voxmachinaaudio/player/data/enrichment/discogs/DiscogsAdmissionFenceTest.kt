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

package com.voxmachinaaudio.player.data.enrichment.discogs

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentFetchCache
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestratorClosedFenceTest
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The Discogs queue admits only a song the Engine can write tags to, and withdraws a queued row
 * whose song it could not.
 *
 * Real in-memory Room. The first group drives [DiscogsAdmissionCandidateDao]'s work list and its
 * count over every probed MIME (the tagger's map keys and their uppercase, the write policy
 * formats, unmapped MIMEs, null) and the WavPack-DSD compression types, and compares each with
 * `TagWriteBackOrchestrator.isFingerprintableFormat`. The second group runs
 * [DiscogsFetchPass.run] over queued rows and checks which survive.
 *
 * -- Test Attestation (Doctrine/test_attestation_charter.md) --
 * TA1: before the fence the admission query and its count return every song with an artist and a
 *   title, whatever its format, so each fenced or unmapped song is admitted and the comparison
 *   with the Kotlin predicate fails; the pass never deletes a queued row, so each fenced row
 *   survives the withdrawal tests' assertions.
 * TA2: a listener's WAV, AIFF, DSD, WavPack-DSD or otherwise unwritable file is not looked up on
 *   Discogs only to be shown a match that can never be saved, and rows queued earlier for such
 *   files leave the queue and the counts instead of staying as unsaveable work.
 * TA3: no governing-document law applies to the queue's membership; the property is that the
 *   Discogs queue and the tag write-back fence agree on which files are writable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsAdmissionFenceTest {

    private lateinit var db: AppDatabase
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        server.start()
        EnrichmentHostRateLimiter.resetForTest()
        EnrichmentFetchCache.resetForTest()
    }

    @After
    fun tearDown() {
        db.close()
        server.close()
    }

    private fun song(id: Long, mimeType: String?, compressionType: String? = null): SongEntity = SongEntity(
        id = id,
        title = "Track $id",
        artist = "Boards of Canada",
        album = "Geogaddi",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/x/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = mimeType,
        fileSize = 40_000_000L,
        compressionType = compressionType,
    )

    private suspend fun admitted(): Set<Long> =
        db.discogsAdmissionCandidateDao().discogsAdmissionCandidates(limit = 10_000).map { it.id }.toSet()

    // ---- admission and count ----

    @Test
    fun `admission and its count admit exactly the MIMEs the write fence admits`() = runBlocking {
        // "PCM" is SYNTHETIC: it clears the WavPack unknown-compression guard so the MIME list itself is tested.
        val probes: List<String?> = TagWriteBackOrchestratorClosedFenceTest.PROBE_MIMES + listOf<String?>(null)
        val rows = probes.mapIndexed { i, mime -> song(1_000L + i, mime, compressionType = "PCM") }
        db.songDao().upsert(rows)

        val expected = rows.filter { TagWriteBackOrchestrator.isFingerprintableFormat(it.mimeType) }.map { it.id }.toSet()
        val got = admitted()
        for (row in rows) {
            assertEquals("${row.mimeType}: SQL and Kotlin predicate must agree", row.id in expected, row.id in got)
        }
        assertEquals("the count query must agree", expected.size, db.discogsAdmissionCandidateDao().countDiscogsAdmissionCandidates())
        assertEquals("every map key and its uppercase is admitted", 2 * com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind.KIND_BY_MIME_TYPE.size, expected.size)
    }

    @Test
    fun `WAV, AIFF, DSD and unmapped MIMEs, and a null MIME, are each refused by admission and count`() = runBlocking {
        val refused = listOf("audio/wav", "audio/x-wav", "audio/aiff", "audio/dsf", "audio/x-dsf", "audio/x-ms-wma", "audio/x-matroska", "application/octet-stream", "")
        db.songDao().upsert(refused.mapIndexed { i, mime -> song(1L + i, mime) } + song(100L, null) + song(200L, "audio/flac"))

        assertEquals(setOf(200L), admitted())
        assertEquals(1, db.discogsAdmissionCandidateDao().countDiscogsAdmissionCandidates())
    }

    @Test
    fun `WavPack-DSD compression types and a WavPack file of unknown compression are refused, a WavPack PCM file and a FLAC with no compression type are admitted`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, "audio/x-wavpack", "WVDSD"),
                song(2L, "audio/x-wavpack", "DST"),
                song(3L, "audio/wavpack", "DSD"),
                song(4L, "audio/x-wavpack", null),
                song(5L, "audio/wavpack", null),
                song(6L, "audio/x-wavpack", "PCM"),
                song(7L, "audio/flac", null),
                song(8L, "audio/flac", "DSD"),
            ),
        )

        assertEquals(setOf(6L, 7L), admitted())
        assertEquals(2, db.discogsAdmissionCandidateDao().countDiscogsAdmissionCandidates())
    }

    // ---- withdrawal of queued rows (runs in the armed admission branch of the pass) ----

    private fun discogs() = DiscogsApiClient(
        consumerKey = "key",
        consumerSecret = "secret",
        client = OkHttpClient(),
        baseUrl = server.url("/").toString().trimEnd('/'),
    )

    private suspend fun runPass(admissionScanEnabled: Boolean) = DiscogsFetchPass.run(
        pendingDiscogsEnrichmentDao = db.pendingDiscogsEnrichmentDao(),
        candidateDao = db.discogsCandidateDao(),
        songDao = db.songDao(),
        admissionCandidateDao = db.discogsAdmissionCandidateDao(),
        discogsClient = discogs(),
        discogsEgressConsentEnabled = true,
        clock = { 0L },
        admissionScanEnabled = admissionScanEnabled,
    )

    private fun queueRow(songId: Long, stage: DiscogsFetchStage) =
        PendingDiscogsEnrichmentEntity(songId = songId, stage = stage, createdAtMs = 0L, updatedAtMs = 0L)

    private fun candidate(songId: Long) = DiscogsCandidateEntity(
        songId = songId, discogsReleaseId = 123L, title = "Geogaddi", year = "2002", genres = "[]", styles = "[]",
        labels = "[]", catalogNumber = null, country = null, relevance = 1.0, isExactMatch = true, rank = 0,
    )

    /** Fenced songs queued at each stage, and writable songs queued at DONE (a stage the pass does not walk). */
    private suspend fun seedQueues() {
        db.songDao().upsert(
            listOf(
                song(1L, "audio/wav"),
                song(2L, "audio/dsf"),
                song(3L, "audio/x-wavpack", "WVDSD"),
                song(4L, "audio/x-ms-wma"),
                song(5L, "audio/x-wavpack", null),
                song(10L, "audio/flac"),
                song(11L, "audio/mpeg"),
            ),
        )
        val stages = listOf(DiscogsFetchStage.SEARCH, DiscogsFetchStage.RESOLVE, DiscogsFetchStage.DONE, DiscogsFetchStage.DONE, DiscogsFetchStage.SEARCH)
        for ((i, stage) in stages.withIndex()) {
            val id = 1L + i
            db.pendingDiscogsEnrichmentDao().upsert(queueRow(id, stage))
            db.discogsCandidateDao().insertAll(listOf(candidate(id)))
        }
        for (id in listOf(10L, 11L)) {
            db.pendingDiscogsEnrichmentDao().upsert(queueRow(id, DiscogsFetchStage.DONE))
            db.discogsCandidateDao().insertAll(listOf(candidate(id)))
        }
    }

    @Test
    fun `the armed pass withdraws every queued row whose song the fence refuses, at any stage, with its candidates`() = runBlocking {
        seedQueues()

        runPass(admissionScanEnabled = true)

        for (id in 1L..5L) {
            assertNull("queued row $id must be withdrawn", db.pendingDiscogsEnrichmentDao().findBySongId(id))
            assertEquals("candidates of $id must cascade", emptyList<DiscogsCandidateEntity>(), db.discogsCandidateDao().findBySongId(id))
        }
        for (id in listOf(10L, 11L)) {
            assertNotNull("writable song $id stays queued", db.pendingDiscogsEnrichmentDao().findBySongId(id))
            assertEquals("its candidates stay", 1, db.discogsCandidateDao().findBySongId(id).size)
        }
        assertEquals(2, db.pendingDiscogsEnrichmentDao().count())
    }

    @Test
    fun `a withdrawn song is not queued again by the same pass`() = runBlocking {
        seedQueues()

        runPass(admissionScanEnabled = true)
        runPass(admissionScanEnabled = true)

        assertEquals(setOf(10L, 11L), db.pendingDiscogsEnrichmentDao().findByStage(DiscogsFetchStage.DONE).map { it.songId }.toSet())
        assertEquals(0, db.discogsAdmissionCandidateDao().countDiscogsAdmissionCandidates())
    }

    @Test
    fun `a pass with the admission scan disarmed leaves the queue as it was`() = runBlocking {
        // The withdrawal belongs to the admission step the watermark gates, so a disarmed tick costs nothing.
        // Rows sit at DONE so that no stage walk reaches the network.
        db.songDao().upsert(listOf(song(1L, "audio/wav"), song(2L, "audio/x-wavpack", "WVDSD"), song(10L, "audio/flac")))
        for (id in listOf(1L, 2L, 10L)) db.pendingDiscogsEnrichmentDao().upsert(queueRow(id, DiscogsFetchStage.DONE))

        runPass(admissionScanEnabled = false)

        assertEquals(3, db.pendingDiscogsEnrichmentDao().count())
    }

    @Test
    fun `a queued row whose song row is absent is kept by an armed pass`() = runBlocking {
        // TA1: fails against a withdrawal that also deletes rows with no song row (a full rescan
        //   empties the songs table for a while); passes on the narrowed delete.
        // TA2: a full library rescan does not wipe the Discogs queue or its found matches.
        // TA3: no governing-document law applies to the queue's membership; the property is that
        //   only a present, refused song is withdrawn.
        db.pendingDiscogsEnrichmentDao().upsert(queueRow(777L, DiscogsFetchStage.DONE))

        runPass(admissionScanEnabled = true)

        assertNotNull(db.pendingDiscogsEnrichmentDao().findBySongId(777L))
    }

    @Test
    fun `a queued row for a present song with no MIME type is withdrawn`() = runBlocking {
        // TA1: fails if the withdrawal keeps a present song the write fence refuses because its MIME is null.
        // TA2: a file whose format is unknown is not left as Discogs work that could never be saved.
        // TA3: no governing-document law applies; the queue and the write fence agree on a null MIME.
        db.songDao().upsert(listOf(song(1L, null)))
        db.pendingDiscogsEnrichmentDao().upsert(queueRow(1L, DiscogsFetchStage.DONE))

        runPass(admissionScanEnabled = true)

        assertNull(db.pendingDiscogsEnrichmentDao().findBySongId(1L))
    }

    @Test
    fun `a song edited into a fenced format after it was queued is withdrawn`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, "audio/flac")))
        db.pendingDiscogsEnrichmentDao().upsert(queueRow(1L, DiscogsFetchStage.DONE))
        runPass(admissionScanEnabled = true)
        assertNotNull(db.pendingDiscogsEnrichmentDao().findBySongId(1L))

        db.songDao().upsert(listOf(song(1L, "audio/x-wavpack", "WVDSD")))
        runPass(admissionScanEnabled = true)

        assertNull(db.pendingDiscogsEnrichmentDao().findBySongId(1L))
    }
}
