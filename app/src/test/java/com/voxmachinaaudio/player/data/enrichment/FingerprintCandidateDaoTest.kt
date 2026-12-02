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
import com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestratorClosedFenceTest
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import kotlinx.coroutines.runBlocking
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
 * [FingerprintCandidateDao.fingerprintCandidates] — the G2 FIXUP work-list
 * query for `ScanWorkClass.ENRICHMENT_FINGERPRINT` (Antecessor verdict
 * conformance). `memory/proposed/campaign_rite_of_the_attested_identity.md`
 * §6 G2, §7 INV-14. `memory/proposed/vision_rite_of_the_attested_identity.md`
 * §9 caveat 2.
 *
 * Room-instrumented (real in-memory database) — mirrors this codebase's own
 * DAO-query-test idiom (e.g.
 * [com.voxmachinaaudio.player.data.db.SongDao.backfillCandidates]'s own
 * composition coverage via
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerCompositionTest]).
 * Proves the two independent axes this query composes:
 * 1. **Enrichment-coverage keying, NOT loudness keying** — a song with an
 *    existing `loudness_measurements` row is STILL a candidate (the exact
 *    divergence this fixup closes); only a `pending_enrichment` row excludes
 *    it.
 * 2. **Fingerprint fence (INV-7, Rite of the Whole Fence)** — only a MIME the
 *    tagger maps and that is not a fidelity-policy format is admitted (so
 *    WAV/AIFF/DSD, every unmapped MIME and a null MIME never appear), and
 *    WavPack-DSD (DSD compressionType 4CC) and WavPack with a null
 *    compressionType never appear, mirroring
 *    [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]'s
 *    own `isFingerprintableFormat`/`isFencedCompressionType`/
 *    `isWavpackCompressionTypeUnknown` predicates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FingerprintCandidateDaoTest {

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

    private fun song(
        id: Long,
        mimeType: String? = "audio/flac",
        compressionType: String? = null,
        canonicalLocation: String = "/storage/x/$id",
    ): SongEntity = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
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
        mimeType = mimeType,
        fileSize = 40_000_000L,
        compressionType = compressionType,
    )

    @Test
    fun `a song with no pending_enrichment row is a candidate`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)
        assertEquals(listOf(1L), candidates.map { it.id })
    }

    @Test
    fun `a song with an existing pending_enrichment row is excluded, regardless of stage`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.FINGERPRINT, createdAtMs = 0L, updatedAtMs = 0L),
        )

        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)

        assertEquals(listOf(2L), candidates.map { it.id })
    }

    @Test
    fun `an already-loudness-measured song is STILL a candidate — the divergence this fixup closes`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 1L,
                fingerprint = "f",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1_000L,
                integratedLufs = -18.0,
                truePeakDbtp = -1.0,
                measuredAtMs = 0L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )

        // No pending_enrichment row exists for songId=1 — a cache-first-on-loudness
        // query (SongDao.backfillCandidates' own axis) would wrongly exclude it;
        // this query must NOT.
        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)

        assertEquals(
            "loudness coverage must never gate this query — INV-7/vision §9 caveat 2's " +
                "own 'do NOT hard-couple to the loudness pass'",
            listOf(1L),
            candidates.map { it.id },
        )
    }

    @Test
    fun `WAV and AIFF MIME types are excluded (INV-7 fence)`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, mimeType = "audio/wav"),
                song(2L, mimeType = "audio/x-wav"),
                song(3L, mimeType = "audio/aiff"),
                song(4L, mimeType = "audio/flac"),
            ),
        )

        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)

        assertEquals(listOf(4L), candidates.map { it.id })
    }

    @Test
    fun `DSD by MIME (dsf, dff) is excluded (INV-7 fence)`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, mimeType = "audio/dsf"),
                song(2L, mimeType = "audio/x-dff"),
                song(3L, mimeType = "audio/flac"),
            ),
        )

        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)

        assertEquals(listOf(3L), candidates.map { it.id })
    }

    @Test
    fun `WavPack-DSD by compressionType is excluded even under the generic WavPack MIME (INV-7 fence)`() = runBlocking {
        // NOTE: "PCM" here is a SYNTHETIC known-non-null compressionType value,
        // chosen only to prove this clause keys on the DSD/DST 4CC set, NOT on
        // "any non-null value." In production, genuine WavPack-PCM rows carry
        // compressionType = null (WavpackExtractor never writes "PCM" — see the
        // class KDoc above); this fixture does not reproduce a real-world row
        // shape and must not be read as one.
        db.songDao().upsert(
            listOf(
                song(1L, mimeType = "audio/x-wavpack", compressionType = "WVDSD"),
                song(2L, mimeType = "audio/x-wavpack", compressionType = "PCM"),
            ),
        )

        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)

        assertEquals(
            "a KNOWN, non-DSD compressionType is fingerprintable; WavPack-DSD is not " +
                "(compressionType=\"PCM\" is a SYNTHETIC known-non-null value here, not a " +
                "real production WavPack-PCM row shape — see test-level comment)",
            listOf(2L),
            candidates.map { it.id },
        )
    }

    /**
     * **Rite of the Fuller Witness, G1 remediation (Juris [P1] + Scrutator: a
     * livelock) — the third fenced-format guard.** Prior to this fix, a
     * WavPack-family-MIME row with a `null` `compressionType` (a genuine
     * WavPack-DSD file whose row was never rescanned) was NEITHER a DSD MIME
     * nor a DSD-4CC compressionType, so it was still SELECTED here, decoded
     * at real I/O cost, then refused at the Path B choke point
     * ([EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap]) —
     * but a refused tap never reaches `EnrichmentFingerprintRecorder.recordOutcome`,
     * so `pe.songId IS NULL` re-selected the SAME row on every future pass: an
     * unbounded whole-file-decode livelock. This proves the fix: mirrors
     * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.isWavpackCompressionTypeUnknown]
     * exactly.
     */
    @Test
    fun `WavPack-family MIME with NULL compressionType is excluded — the G1 livelock fix (third fenced-format guard)`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, mimeType = "audio/x-wavpack", compressionType = null),
                song(2L, mimeType = "audio/wavpack", compressionType = null),
            ),
        )

        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)

        assertTrue(
            "a WavPack-family MIME with an unresolved (null) compressionType must fail closed, per " +
                "isWavpackCompressionTypeUnknown — never re-selected forever as a livelock candidate",
            candidates.isEmpty(),
        )
    }

    @Test
    fun `WavPack MIME with a KNOWN non-null compressionType IS a candidate — regression guard proving the third guard is null-specific, not any-value`() = runBlocking {
        // NOTE: "PCM" is again a SYNTHETIC known-non-null compressionType value
        // (never actually written by WavpackExtractor — genuine WavPack-PCM rows
        // are null, per the class KDoc above). It is deliberately chosen here to
        // prove the third fenced-format guard is `compressionType IS NULL`-
        // specific: a POSITIVELY-known non-null value (of any kind) must NOT be
        // swept up by it, distinguishing this guard from a broader "any WavPack
        // row without a positively-confirmed-safe value" reading.
        db.songDao().upsert(
            listOf(
                song(1L, mimeType = "audio/x-wavpack", compressionType = "PCM"),
                song(2L, mimeType = "audio/flac"),
            ),
        )

        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)

        assertEquals(
            "a POSITIVELY-known, non-null compressionType must not be swept up by the " +
                "null-only third guard (the guard is IS NULL-specific, not any-value)",
            setOf(1L, 2L),
            candidates.map { it.id }.toSet(),
        )
    }

    @Test
    fun `a null mimeType song is excluded by both queries — no accept or revert can use a null MIME (Whole Fence)`() = runBlocking {
        // Inverted by the Rite of the Whole Fence (§2): the IS NULL admission is dropped.
        db.songDao().upsert(listOf(song(1L, mimeType = null), song(2L, mimeType = "audio/flac")))
        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)
        assertEquals(listOf(2L), candidates.map { it.id })
        assertEquals(1, db.fingerprintCandidateDao().countFingerprintCandidates())
    }

    @Test
    fun `limit bounds the result set`() = runBlocking {
        db.songDao().upsert((1L..10L).map { song(it) })
        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 3)
        assertEquals(3, candidates.size)
    }

    @Test
    fun `an empty library returns an empty list, never throws`() = runBlocking {
        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)
        assertTrue(candidates.isEmpty())
    }

    @Test
    fun `mixed-case MIME is still fenced — LOWER() guard mirrors SongEntity's own case-fold idiom`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, mimeType = "Audio/WAV")))
        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)
        assertFalse(candidates.map { it.id }.contains(1L))
    }

    // ---- Fingerprint-scope exclusion (Rite of the Elected Ground — Gate 1) ----

    @Test
    fun `a song under an excluded folder is omitted, a song outside it is included`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, canonicalLocation = "/storage/emulated/0/Music/Podcasts/ep1"),
                song(2L, canonicalLocation = "/storage/emulated/0/Music/Albums/x"),
            ),
        )
        db.excludedFingerprintFolderDao().exclude(
            ExcludedFingerprintFolderEntity(folderPath = "/storage/emulated/0/Music/Podcasts"),
        )

        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)

        assertEquals(listOf(2L), candidates.map { it.id })
    }

    @Test
    fun `excluding a folder excludes its whole subtree — EG-INV-3`() = runBlocking {
        db.songDao().upsert(
            listOf(
                // exact match on the excluded path itself
                song(1L, canonicalLocation = "/storage/x/Downloads"),
                // nested deeper under the excluded prefix
                song(2L, canonicalLocation = "/storage/x/Downloads/sub/deep"),
                // a sibling folder that merely SHARES the excluded folder's name as a
                // prefix STRING (not a path segment) must NOT be caught — proves the
                // matcher is slash-bounded, not a naive string-prefix
                song(3L, canonicalLocation = "/storage/x/DownloadsArchive"),
            ),
        )
        db.excludedFingerprintFolderDao().exclude(
            ExcludedFingerprintFolderEntity(folderPath = "/storage/x/Downloads"),
        )

        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)

        assertEquals(
            "only the sibling folder whose name merely shares a string prefix survives",
            listOf(3L),
            candidates.map { it.id },
        )
    }

    @Test
    fun `an empty exclusion set admits every folder — EG-INV-1 default is everything`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, canonicalLocation = "/storage/x/Any/Folder"),
                song(2L, canonicalLocation = "/storage/x/Another/Folder"),
            ),
        )

        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)

        assertEquals(setOf(1L, 2L), candidates.map { it.id }.toSet())
    }

    @Test
    fun `an excluded folder's row that later vanishes from the grant is simply inert — matches nothing`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, canonicalLocation = "/storage/x/StillHere")))
        db.excludedFingerprintFolderDao().exclude(
            ExcludedFingerprintFolderEntity(folderPath = "/storage/x/LongGoneRoot"),
        )

        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)

        assertEquals(listOf(1L), candidates.map { it.id })
    }

    /**
     * **Logis-required livelock guard.** The exclusion MUST be an SQL `WHERE`
     * clause, never a Kotlin post-filter — this class's own KDoc documents why:
     * the query is `LIMIT`-bounded/unordered, so a post-filter that trims an
     * already-fetched page would return an empty (or truncated) result FOREVER
     * whenever a `LIMIT`-sized page happens to be entirely (or mostly) filled by
     * excluded rows, because nothing ever marks an excluded row "seen" the way an
     * admitted candidate's `pending_enrichment` row does. This test proves the
     * fix at exactly that failure shape: seed MORE excluded rows than `limit`,
     * fewer in-scope rows than `limit`, and assert every in-scope row is STILL
     * returned — a single-track test (one excluded row) would pass even under
     * the broken post-filter design and silently mask this regression.
     */
    @Test
    fun `excluded rows never consume the LIMIT budget — the livelock the WHERE-clause design avoids`() = runBlocking {
        db.excludedFingerprintFolderDao().exclude(
            ExcludedFingerprintFolderEntity(folderPath = "/storage/x/Excluded"),
        )
        // Five excluded-folder rows -- inserted (and thus SQLite rowid-ordered)
        // BEFORE the two in-scope rows, so an unordered LIMIT-bounded scan is
        // very likely to encounter them first, exactly the shape a post-filter
        // would starve on.
        db.songDao().upsert(
            (1L..5L).map { id -> song(id, canonicalLocation = "/storage/x/Excluded/track$id") },
        )
        db.songDao().upsert(
            listOf(
                song(10L, canonicalLocation = "/storage/x/InScope/a"),
                song(11L, canonicalLocation = "/storage/x/InScope/b"),
            ),
        )

        // limit is smaller than the excluded-row count, exactly the pathological
        // "whole page is excluded" shape the KDoc warns about.
        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 3)

        assertEquals(
            "the two in-scope rows must surface despite five excluded rows sorting " +
                "ahead of them and a LIMIT smaller than the excluded count",
            setOf(10L, 11L),
            candidates.map { it.id }.toSet(),
        )
    }

    // =========================================================================
    // Rite of the Closed Fence G1, reshaped by the Rite of the Whole Fence (§5,
    // I1/I2/I3): both queries admit a row of each tagger-map key and exclude a
    // row of each fenced example, a null-MIME row included.
    // =========================================================================

    @Test
    fun `Whole Fence - candidate and count queries admit each map key and exclude each fenced example`() = runBlocking {
        val keys = TaglibTagKind.KIND_BY_MIME_TYPE.keys.toList()
        val wavpackKeys = setOf("audio/x-wavpack", "audio/wavpack")
        val fenced: List<String?> = TagWriteBackOrchestratorClosedFenceTest.UNMAPPED_EXAMPLES +
            TagWriteBackOrchestratorClosedFenceTest.POLICY_MIMES + listOf<String?>(null)
        // Admitted: every non-WavPack key with compressionType null, as the scanner stores them.
        val admittedRows = (keys - wavpackKeys).mapIndexed { i, mime -> song(200L + i, mimeType = mime) }
        // WavPack: the scanner writes only null (PCM) or "WVDSD" (WavpackExtractor.kt:219); both are
        // excluded, as at base (I2: the third guard and the compressionType guard, unchanged).
        val wavpackRows = wavpackKeys.flatMapIndexed { i, mime ->
            listOf(song(250L + 2 * i, mimeType = mime), song(251L + 2 * i, mimeType = mime, compressionType = "WVDSD"))
        }
        val fencedRows = fenced.mapIndexed { i, mime -> song(100L + i, mimeType = mime) }
        db.songDao().upsert(admittedRows + wavpackRows + fencedRows)

        val candidates = db.fingerprintCandidateDao().fingerprintCandidates(limit = 100).map { it.id }.toSet()
        val count = db.fingerprintCandidateDao().countFingerprintCandidates()

        assertEquals("exactly the non-WavPack map keys are candidates", admittedRows.map { it.id }.toSet(), candidates)
        assertEquals("the count query must agree with the candidate query", candidates.size, count)
    }

    @Test
    fun `Whole Fence - a WavPack row with a known non-DSD compressionType is still admitted by the IN list`() = runBlocking {
        // "PCM" is SYNTHETIC (never written by WavpackExtractor); it proves the admission list
        // carries both WavPack keys, behind guards that are unchanged.
        db.songDao().upsert(
            listOf(
                song(1L, mimeType = "audio/x-wavpack", compressionType = "PCM"),
                song(2L, mimeType = "audio/WavPack", compressionType = "PCM"),
            ),
        )
        assertEquals(setOf(1L, 2L), db.fingerprintCandidateDao().fingerprintCandidates(limit = 10).map { it.id }.toSet())
        assertEquals(2, db.fingerprintCandidateDao().countFingerprintCandidates())
    }

    @Test
    fun `Whole Fence - each fenced example alone yields no candidate and a zero count, mixed case included`() = runBlocking {
        val fenced = TagWriteBackOrchestratorClosedFenceTest.UNMAPPED_EXAMPLES +
            TagWriteBackOrchestratorClosedFenceTest.POLICY_MIMES
        for ((i, mime) in fenced.withIndex()) {
            for ((j, spelling) in listOf(mime, mime.uppercase()).withIndex()) {
                val id = 300L + i * 2 + j
                db.songDao().upsert(listOf(song(id, mimeType = spelling)))
                assertTrue("$spelling: no candidate", db.fingerprintCandidateDao().fingerprintCandidates(limit = 10).isEmpty())
                assertEquals("$spelling: count 0", 0, db.fingerprintCandidateDao().countFingerprintCandidates())
            }
        }
    }

    @Test
    fun `Whole Fence - each map key is admitted in any case`() = runBlocking {
        val keys = TaglibTagKind.KIND_BY_MIME_TYPE.keys.filterNot { it == "audio/x-wavpack" || it == "audio/wavpack" }
        val rows = keys.flatMapIndexed { i, mime ->
            listOf(song(500L + 2 * i, mimeType = mime.uppercase()), song(501L + 2 * i, mimeType = mime.replaceFirstChar { it.uppercase() }))
        }
        db.songDao().upsert(rows)
        assertEquals(rows.map { it.id }.toSet(), db.fingerprintCandidateDao().fingerprintCandidates(limit = 100).map { it.id }.toSet())
        assertEquals(rows.size, db.fingerprintCandidateDao().countFingerprintCandidates())
    }
}
