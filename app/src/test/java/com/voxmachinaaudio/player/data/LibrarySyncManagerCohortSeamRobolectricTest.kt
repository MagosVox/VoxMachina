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

package com.voxmachinaaudio.player.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * END-TO-END cohort-seam proof — Rite of the Reunified Annal (Scrutator P1 gate-close).
 *
 * **The untested seam (why this file exists).** Two prior tests each cover ONE half of the
 * P1 fold and never touch:
 *   - [com.voxmachinaaudio.player.data.db.IdentityRecomputeCandidatesRobolectricTest]
 *     drives the REAL SQL `identityRecomputeCandidates` admission query against a real Room
 *     DB — but stops at the candidate set (no Kotlin regroup).
 *   - [LibrarySyncManagerIdentityRecomputeOrchestratorTest] drives the REAL Kotlin regroup
 *     inside `recomputeAlbumIdentities` — but feeds it a hand-built candidate list through a
 *     FAKE DAO, so the SQL admission gate never runs.
 *
 * Nothing exercised BOTH against the SAME data — the exact seam P1 changed (SQL
 * `TRIM(LOWER(...))` admission ⇒ Kotlin `trim().lowercase(Locale.ROOT)` regroup). This test
 * seeds a real Room DB, invokes the REAL [LibrarySyncManager.syncFilesystem] (which calls
 * `recomputeAlbumIdentities`, which calls the real `identityRecomputeCandidates` `@Query`),
 * and asserts the end-to-end album-identity outcome. The manager is built with `ctx = null`
 * (the sibling-test precedent — [LibrarySyncManagerIdentityRecomputeOrchestratorTest]): the
 * SAF/MediaStore legs early-return on a null context, so only the two pure-Room passes
 * (0L-backfill + identity-recompute) run against the seeded rows.
 *
 * **Seed discipline.** Rows are seeded with a NON-ZERO current `albumId` (the pre-rite
 * collapsed 2-field hash) so the one-time 0L-backfill pass skips them and the
 * identity-recompute sweep is the sole re-key actor under test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerCohortSeamRobolectricTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: SongDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        dao = db.songDao()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun song(
        id: Long,
        album: String,
        artist: String,
        albumArtist: String? = null,
        lastEnrichedDateModified: Long? = null,
        albumId: Long,
        albumMbid: String? = null,
    ) = SongEntity(
        id = id,
        title = "Track $id",
        artist = artist,
        album = album,
        albumId = albumId,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/music",
        fileName = "track$id.flac",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        dateModified = 1000L,
        sourceType = SongEntity.SOURCE_FILESYSTEM,
        albumArtist = albumArtist,
        lastEnrichedDateModified = lastEnrichedDateModified,
        albumMedia = null,
        albumMbid = albumMbid,
    )

    private fun skipSentinelStore(): LibraryUpgradeStateStore {
        val f = File.createTempFile("cohort_seam_test_upgrade", ".preferences_pb")
        f.deleteOnExit()
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    private fun buildManager(): LibrarySyncManager = LibrarySyncManager(
        ctx = null,
        songDao = dao,
        upgradeStateStore = skipSentinelStore(),
    )

    /**
     * The load-bearing ASCII case-variant case (the field-evidenced Cased Cohort shape).
     * SQL admission `TRIM(LOWER(...))` folds ASCII case → both rows admitted together; the
     * Kotlin `trim().lowercase(Locale.ROOT)` regroup collapses them to ONE cohort → both
     * resolve to the SAME single case-blind `albumId` end-to-end. No split.
     *
     * Both halves of the seam run for real: real SQL feeds real Kotlin against one DB.
     */
    @Test
    fun `asciiCaseVariant_resolves_to_one_albumId_end_to_end`() = runBlocking {
        // Both rows are fully enriched (so the SQL completeness gate admits the cohort) and
        // sit on a DELIBERATELY-WRONG current albumId so the recompute must actually write —
        // letting us observe the converged result on read-back.
        val staleId = -777_000L
        dao.upsert(
            listOf(
                song(1L, album = "Greatest Hits", artist = "Queen", lastEnrichedDateModified = 1000L, albumId = staleId),
                song(2L, album = "GREATEST HITS", artist = "Queen", lastEnrichedDateModified = 1000L, albumId = staleId),
            )
        )

        buildManager().syncFilesystem()

        val a1 = dao.findSongById(1L)?.albumId
        val a2 = dao.findSongById(2L)?.albumId
        assertEquals(
            "Case-variant cohort must converge on ONE albumId through the FULL seam " +
                "(real SQL admission → real Kotlin regroup) — got a1=$a1 a2=$a2",
            a1,
            a2,
        )
        assertEquals(
            "The converged id must be the canonical case-blind synthetic album id",
            FilesystemScanPolicy.syntheticAlbumId("Greatest Hits", "Queen"),
            a1,
        )
        assertNotEquals("The rows must have actually moved off the stale id", staleId, a1)
    }

    /**
     * Rite of the Unaccented Tongue (2026-07-11) — the diacritic axis, end-to-end.
     *
     * Same album, `"Tiësto"` vs `"Tiesto"` — the Regent's Case B. SQLite `LOWER` keeps `ë`, so
     * these are two SEPARATE SQL admission groups; both fully enriched → both admitted. The
     * Kotlin regroup keys on `foldForIdentity()` (which NFD-strips `ë`), collapsing both into
     * ONE cohort → both rows re-key to the SAME diacritic-blind `albumId`. Album merges. This
     * pins the load-bearing convergence claim that downgraded the pre-execution Gate-2 P0,
     * against a REAL Room DB (not the pure-function level).
     */
    @Test
    fun `diacriticVariant_resolves_to_one_albumId_end_to_end`() = runBlocking {
        val staleId = -780_000L
        dao.upsert(
            listOf(
                song(1L, album = "Club Life", artist = "Tiësto", lastEnrichedDateModified = 1000L, albumId = staleId),
                song(2L, album = "Club Life", artist = "Tiesto", lastEnrichedDateModified = 1000L, albumId = staleId),
            )
        )

        buildManager().syncFilesystem()

        val a1 = dao.findSongById(1L)?.albumId
        val a2 = dao.findSongById(2L)?.albumId
        assertEquals(
            "Diacritic-variant cohort must converge on ONE albumId through the FULL seam " +
                "(real SQL admission → real Kotlin foldForIdentity regroup) — got a1=$a1 a2=$a2",
            a1,
            a2,
        )
        assertEquals(
            "The converged id must be the canonical diacritic-blind synthetic album id",
            FilesystemScanPolicy.syntheticAlbumId("Club Life", "Tiesto"),
            a1,
        )
        assertNotEquals("The rows must have actually moved off the stale id", staleId, a1)
    }

    /**
     * Rite of the Silent Colophon (2026-07-12), end-to-end — the DIACRITIC-SPANNING axis.
     * Pins the campaign's headline census case ("A Town Called Paradise" — Tiësto): the
     * tagged row and its bare sibling arrive under DIFFERENT SQL admission groups (`"Tiësto"`
     * vs `"Tiesto"` — SQLite `LOWER` does not fold `ë`), so both are admitted separately, but
     * the Kotlin `foldForIdentity()` regroup (NFD-strip) reunites them into ONE cohort BEFORE
     * subsumption computes its distinct-discriminator set — so the bare plain-E row sees the
     * fancy-E row's MBID and subsumes onto it. Proves the diacritic fold and the absence-
     * subsumption rule compose correctly across the full seam, not just in isolation.
     */
    @Test
    fun `diacriticVariant_taggedAndBareSibling_converge_to_the_3-arg_hash_end_to_end`() = runBlocking {
        val staleId = -782_000L
        dao.upsert(
            listOf(
                song(
                    1L,
                    album = "A Town Called Paradise",
                    artist = "Tiësto",
                    lastEnrichedDateModified = 1000L,
                    albumId = staleId,
                    albumMbid = "X",
                ),
                song(
                    2L,
                    album = "A Town Called Paradise",
                    artist = "Tiesto",
                    lastEnrichedDateModified = 1000L,
                    albumId = staleId,
                    albumMbid = null,
                ),
            )
        )

        buildManager().syncFilesystem()

        val a1 = dao.findSongById(1L)?.albumId
        val a2 = dao.findSongById(2L)?.albumId
        assertEquals(
            "Diacritic-variant tagged and bare rows must converge on ONE albumId — the " +
                "Kotlin fold reunites the two SQL admission groups BEFORE subsumption " +
                "computes distinctness, so the bare row sees the fancy-E row's MBID — " +
                "got a1=$a1 a2=$a2",
            a1,
            a2,
        )
        assertEquals(
            "The converged id must be the canonical 3-arg hash of the tagged row's " +
                "discriminator, keyed on the fancy-E spelling",
            FilesystemScanPolicy.syntheticAlbumId("A Town Called Paradise", "Tiësto", "X"),
            a1,
        )
        assertNotEquals("The rows must have actually moved off the stale id", staleId, a1)
    }

    /**
     * PINS the documented non-ASCII residual (Regent honest-doc ruling; see
     * [com.voxmachinaaudio.player.data.db.SongDao.identityRecomputeCandidates] KDoc).
     *
     * SQLite `LOWER` folds ASCII only, so `"Sigur RÓS"` and `"Sigur Rós"` are SEPARATE SQL
     * groups. With ONE sub-group enriched and the other NOT, the completeness gate
     * (a cohort is admitted iff every one of its rows read is enriched) admits the enriched sub-cohort ALONE — it
     * re-keys early while the lagging (un-enriched) row is deferred and holds its stale id.
     * Result: a TEMPORARY split. This is the ACCEPTED, documented residual — this test pins
     * the CURRENT behavior so it cannot silently worsen, and the follow-up test proves it
     * SELF-HEALS once the lagging row enriches.
     */
    @Test
    fun `nonAsciiCaseVariant_with_split_enrichment_temporarily_splits_documented_residual`() = runBlocking {
        val staleId = -778_000L
        dao.upsert(
            listOf(
                // Enriched sub-group → admitted by the completeness gate, re-keys now.
                song(1L, album = "Sigur RÓS", artist = "Sigur Rós", lastEnrichedDateModified = 1000L, albumId = staleId),
                // Un-enriched (NON-ASCII-case sibling) → its own SQL group is incomplete →
                // deferred → holds the stale id this sync.
                song(2L, album = "Sigur Rós", artist = "Sigur Rós", lastEnrichedDateModified = null, albumId = staleId),
            )
        )

        buildManager().syncFilesystem()

        val a1 = dao.findSongById(1L)?.albumId
        val a2 = dao.findSongById(2L)?.albumId
        assertNotEquals(
            "The enriched non-ASCII-case row must re-key to the canonical case-blind id",
            staleId,
            a1,
        )
        assertEquals(
            "The enriched row's new id is the full-Unicode-folded synthetic album id",
            FilesystemScanPolicy.syntheticAlbumId("Sigur RÓS", "Sigur Rós"),
            a1,
        )
        assertEquals(
            "The LAGGING (un-enriched) non-ASCII-case row is deferred — it still holds the " +
                "stale id this sync (the documented temporary split)",
            staleId,
            a2,
        )
        assertNotEquals(
            "The two rows are temporarily split — this is the pinned, documented residual",
            a1,
            a2,
        )
    }

    /**
     * Proves the non-ASCII residual SELF-HEALS: once the lagging row enriches, its SQL
     * sub-group passes the completeness gate on the next sync, both sub-groups are admitted,
     * and the full-Unicode Kotlin fold reunifies them under ONE albumId.
     */
    @Test
    fun `nonAsciiCaseVariant_self_heals_once_lagging_row_enriches`() = runBlocking {
        val staleId = -779_000L
        dao.upsert(
            listOf(
                song(1L, album = "Sigur RÓS", artist = "Sigur Rós", lastEnrichedDateModified = 1000L, albumId = staleId),
                song(2L, album = "Sigur Rós", artist = "Sigur Rós", lastEnrichedDateModified = null, albumId = staleId),
            )
        )

        // Sync 1 — temporary split (row 2 deferred).
        buildManager().syncFilesystem()
        val splitA1 = dao.findSongById(1L)?.albumId
        val splitA2 = dao.findSongById(2L)?.albumId
        assertNotEquals("Precondition: sync-1 leaves a temporary split", splitA1, splitA2)

        // The lagging row now enriches (next enrichment pass would set this).
        val row2 = dao.findSongById(2L)!!
        dao.upsert(listOf(row2.copy(lastEnrichedDateModified = 1000L)))

        // Sync 2 — both sub-groups now complete → admitted → Kotlin fold reunifies.
        buildManager().syncFilesystem()

        val a1 = dao.findSongById(1L)?.albumId
        val a2 = dao.findSongById(2L)?.albumId
        assertEquals(
            "Once the lagging row enriches, the next sync reunifies both non-ASCII-case rows " +
                "under ONE albumId (self-heal) — got a1=$a1 a2=$a2",
            a1,
            a2,
        )
        assertEquals(
            "The healed id is the canonical full-Unicode-folded synthetic album id",
            FilesystemScanPolicy.syntheticAlbumId("Sigur RÓS", "Sigur Rós"),
            a1,
        )
    }

    /**
     * Rite of the Silent Colophon (2026-07-12), end-to-end. A tagged row and a fully-bare
     * sibling — same album/artist, both enriched, both seeded on a stale `albumId` — must
     * converge onto the SAME `albumId` through the FULL seam (real SQL admission → real
     * Kotlin cohort loop → real subsumption) once `syncFilesystem()` runs. Mirrors the
     * ASCII-case-variant test's shape but exercises the discriminator-absence axis instead
     * of the case-fold axis.
     */
    @Test
    fun `taggedAndBareSibling_converge_to_the_3-arg_hash_end_to_end`() = runBlocking {
        val staleId = -781_000L
        dao.upsert(
            listOf(
                song(
                    1L,
                    album = "Comfort in Chaos",
                    artist = "John Summit",
                    lastEnrichedDateModified = 1000L,
                    albumId = staleId,
                    albumMbid = "X",
                ),
                song(
                    2L,
                    album = "Comfort in Chaos",
                    artist = "John Summit",
                    lastEnrichedDateModified = 1000L,
                    albumId = staleId,
                    albumMbid = null,
                ),
            )
        )

        buildManager().syncFilesystem()

        val a1 = dao.findSongById(1L)?.albumId
        val a2 = dao.findSongById(2L)?.albumId
        assertEquals(
            "Tagged and bare sibling rows must converge on ONE albumId through the FULL " +
                "seam (real SQL admission → real Kotlin cohort loop → real subsumption) — " +
                "got a1=$a1 a2=$a2",
            a1,
            a2,
        )
        assertEquals(
            "The converged id must be the canonical 3-arg hash of the tagged row's " +
                "discriminator",
            FilesystemScanPolicy.syntheticAlbumId("Comfort in Chaos", "John Summit", "X"),
            a1,
        )
        assertNotEquals("The rows must have actually moved off the stale id", staleId, a1)
    }
}
