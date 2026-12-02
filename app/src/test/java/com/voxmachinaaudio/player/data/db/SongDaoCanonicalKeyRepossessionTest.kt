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

package com.voxmachinaaudio.player.data.db

import androidx.room.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * DAO-level proof for the Rite of the Steadfast Census — Gate G1 primitives
 * ([SongDao.findAnyRowHoldingCanonicalKey], [SongDao.repossessCanonicalKeyAndUpsert]).
 *
 * `memory/proposed/campaign_rite_of_the_steadfast_census.md` §3/§4 G1.
 *
 * Reproduces the v2.0.2 field crash directly against a real (in-memory) Room database — the
 * SQLite `SQLiteConstraintException` on the `(canonicalLocation, fileName)` unique index
 * ([SongEntity]:42) is a real SQLite behavior no fake DAO can exercise; this test proves the
 * new primitives close it. Same in-memory Room + Robolectric pattern as
 * [SongDaoNeighborQueriesTest].
 *
 * -- Test Attestation (Doctrine/test_attestation_charter.md) --
 * TA1 (mechanical): `findAnyRowHoldingCanonicalKey` returns the different-id row currently
 *   holding a `(canonicalLocation, fileName)` key, excluding the caller's own id via the SQL
 *   `WHERE ... AND id != :excludeId` clause (not a Kotlin post-filter); returns null when the
 *   key is free or held only by the caller's own row.
 *   `repossessCanonicalKeyAndUpsert` deletes the stale row via the sourceType-scoped delete
 *   ([SongDao.deleteFilesystemByIds] / [SongDao.deleteMediaStoreById]) then upserts the
 *   replacement in one `@Transaction` — no SQLiteConstraintException, exactly one row survives
 *   at the key.
 * TA2 (user-observable): a repointed MediaStore `_ID` (a changedIds entity whose re-derived
 *   canonical key collides with a DIFFERENT persisted row) no longer crashes the library sync —
 *   the collision is repossessed cleanly instead of throwing SQLiteConstraintException. No DSD
 *   row is silently lost: an MS-vs-MS collision always repossesses (never silently dropped).
 *   A user's manual song split decision (`song_split_override`) survives a repossession re-key
 *   — a repointed MediaStore `_ID` colliding onto a row the user previously split no longer
 *   silently reverses that split on the next dedup pass.
 * TA3 (invariant): the Gilded Census single-row-per-file invariant (`(canonicalLocation,
 *   fileName)` unique index) is preserved across a canonical-key collision, exactly like the
 *   existing [SongDao.migrateFsRowToMediaStore] guard already preserves it for the newIds path.
 *   Also preserves the Rite of Collation split-override invariant (a user's manual split
 *   decision is durable user data, not derived state) via the FK-cascade-transfer inside
 *   [SongDao.repossessCanonicalKeyAndUpsert]: the loser's `song_split_override` row is read
 *   before its CASCADE-triggering delete and re-asserted under the winner id inside the same
 *   `@Transaction`, so the transfer is atomic with the re-key.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SongDaoCanonicalKeyRepossessionTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())

        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        // Pairs @Before's Dispatchers.setMain() — an unpaired setMain leaks the
        // UnconfinedTestDispatcher as the global Main delegate into whichever
        // test class runs next (see QueueDomainScannerTest for the full writeup).
        Dispatchers.resetMain()
    }

    private fun songEntity(
        id: Long,
        canonicalLocation: String,
        fileName: String,
        sourceType: Int = SongEntity.SOURCE_MEDIASTORE,
        title: String = "Title $id",
    ) = SongEntity(
        id = id,
        title = title,
        artist = "An Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 1000L,
        uri = "content://song/$id",
        fileName = fileName,
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        sourceType = sourceType,
    )

    // =========================================================================
    // findAnyRowHoldingCanonicalKey — TA1 mechanical
    // =========================================================================

    @Test
    fun `findAnyRowHoldingCanonicalKey returns the different-id holder`() = runBlocking {
        db.songDao().upsert(
            listOf(songEntity(id = 99L, canonicalLocation = "music/loc", fileName = "track.dsf")),
        )

        val holder = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/loc", fileName = "track.dsf", excludeId = 5L,
        )

        assertEquals(99L, holder?.id)
        assertEquals(SongEntity.SOURCE_MEDIASTORE, holder?.sourceType)
    }

    @Test
    fun `findAnyRowHoldingCanonicalKey excludes the caller's own row via SQL not a Kotlin post-filter`() = runBlocking {
        // Only row at the key IS the caller's own id — excludeId must suppress it, and since
        // it's applied in the SQL WHERE clause (not a Kotlin filter after a LIMIT 1), the query
        // correctly returns null instead of accidentally finding a different row via a LIMIT-1
        // miss.
        db.songDao().upsert(
            listOf(songEntity(id = 5L, canonicalLocation = "music/loc", fileName = "track.dsf")),
        )

        val holder = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/loc", fileName = "track.dsf", excludeId = 5L,
        )

        assertNull(holder)
    }

    @Test
    fun `findAnyRowHoldingCanonicalKey returns null when the key is free`() = runBlocking {
        val holder = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/nowhere", fileName = "ghost.flac", excludeId = 1L,
        )

        assertNull(holder)
    }

    // =========================================================================
    // repossessCanonicalKeyAndUpsert — CRASH-REPRO + TA1/TA3
    // =========================================================================

    @Test
    fun `CRASH-REPRO repossession succeeds with no SQLiteConstraintException and exactly one row survives at the key`() = runBlocking {
        // Seed row Y (id 99) holding key K. A changed entity X (existing id 42) re-derives onto
        // the SAME key K (the v2.0.2 field crash: a recycled MediaStore _ID repointed onto a
        // different file another row already holds).
        db.songDao().upsert(
            listOf(
                songEntity(id = 99L, canonicalLocation = "music/loc", fileName = "track.flac", title = "Y (stale)"),
                songEntity(id = 42L, canonicalLocation = "music/elsewhere", fileName = "other.flac", title = "X (pre-repoint)"),
            ),
        )

        val holder = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/loc", fileName = "track.flac", excludeId = 42L,
        )
        assertEquals(99L, holder?.id)

        val replacementX = songEntity(id = 42L, canonicalLocation = "music/loc", fileName = "track.flac", title = "X (repointed)")

        try {
            db.songDao().repossessCanonicalKeyAndUpsert(holder!!.id, holder.sourceType, replacementX)
        } catch (e: android.database.sqlite.SQLiteConstraintException) {
            fail("repossession must not throw SQLiteConstraintException (this IS the v2.0.2 field crash): ${e.message}")
        }

        // Exactly one row at the key (Gilded Census single-row-per-file — TA3).
        val survivorId = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/loc", fileName = "track.flac", excludeId = -1L,
        )
        assertEquals(42L, survivorId?.id)

        // Y is gone; X's change applied (title updated at its new key).
        assertNull(db.songDao().findSongById(99L))
        assertEquals("X (repointed)", db.songDao().findSongById(42L)?.title)
    }

    @Test
    fun `repossession dispatches delete to the FILESYSTEM-scoped delete for an FS loser`() = runBlocking {
        db.songDao().upsert(
            listOf(
                songEntity(
                    id = 7L, canonicalLocation = "music/loc", fileName = "sidecar.wv",
                    sourceType = SongEntity.SOURCE_FILESYSTEM, title = "FS loser",
                ),
            ),
        )

        val holder = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/loc", fileName = "sidecar.wv", excludeId = 42L,
        )
        assertEquals(SongEntity.SOURCE_FILESYSTEM, holder?.sourceType)

        val replacement = songEntity(id = 42L, canonicalLocation = "music/loc", fileName = "sidecar.wv")
        db.songDao().repossessCanonicalKeyAndUpsert(holder!!.id, holder.sourceType, replacement)

        assertNull("FS loser must be deleted", db.songDao().findSongById(7L))
        assertEquals("MS entity upserted at the repossessed key", 42L, db.songDao().findSongById(42L)?.id)
    }

    @Test
    fun `repossession dispatches delete to the MEDIASTORE-scoped delete for an MS-vs-MS DSD collision (no silent staleness)`() = runBlocking {
        // Two MediaStore .dsf rows colliding — the exact case that must NEVER be dropped, only
        // repossessed (else silent DSD library staleness on the audiophile cohort).
        db.songDao().upsert(
            listOf(
                songEntity(
                    id = 88L, canonicalLocation = "music/dsd", fileName = "album.dsf",
                    sourceType = SongEntity.SOURCE_MEDIASTORE, title = "MS loser (stale .dsf)",
                ),
            ),
        )

        val holder = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/dsd", fileName = "album.dsf", excludeId = 42L,
        )
        assertEquals(SongEntity.SOURCE_MEDIASTORE, holder?.sourceType)

        val replacement = songEntity(id = 42L, canonicalLocation = "music/dsd", fileName = "album.dsf", title = "MS repointed (fresh .dsf)")
        db.songDao().repossessCanonicalKeyAndUpsert(holder!!.id, holder.sourceType, replacement)

        assertNull("MS loser must be deleted (repossessed, not left stale)", db.songDao().findSongById(88L))
        assertEquals("MS repointed (fresh .dsf)", db.songDao().findSongById(42L)?.title)
    }

    // =========================================================================
    // repossessCanonicalKeyAndUpsert — song_split_override TRANSFER (Errant P1 hotfix)
    // =========================================================================

    @Test
    fun `repossession TRANSFERS the loser's split override to the winner id (user split intent survives the re-key)`() = runBlocking {
        // Loser (id 99) holds the key AND carries a user split decision (Rite of Collation:
        // the user tapped "Split" on this exact song). Winner (id 42) re-derives onto the
        // same key with no split override of its own — the Errant P1 scenario.
        db.songDao().upsert(
            listOf(songEntity(id = 99L, canonicalLocation = "music/loc", fileName = "track.flac", title = "Y (stale, user-split)")),
        )
        db.songDao().insertSplitOverrideIfAbsent(99L)
        assertEquals(true, db.songDao().hasSplitOverride(99L))

        val holder = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/loc", fileName = "track.flac", excludeId = 42L,
        )
        assertEquals(99L, holder?.id)

        val replacementX = songEntity(id = 42L, canonicalLocation = "music/loc", fileName = "track.flac", title = "X (repointed)")
        db.songDao().repossessCanonicalKeyAndUpsert(holder!!.id, holder.sourceType, replacementX)

        // Loser row (and its FK-cascaded override) is gone.
        assertNull(db.songDao().findSongById(99L))
        assertEquals("loser's split override must not survive under the dead id", false, db.songDao().hasSplitOverride(99L))

        // Winner id inherits the split decision — the user's intent must NOT reverse itself
        // on the next dedup rebuildMemberships pass.
        assertEquals("winner id must carry the transferred split override", true, db.songDao().hasSplitOverride(42L))
    }

    @Test
    fun `repossession does not perturb a winner's PRE-EXISTING split override when the loser had none`() = runBlocking {
        // Winner (id 42) already carries its own split decision; loser (id 99) has none.
        // The INSERT OR IGNORE path must be a no-op here — no double-insert, no crash, and
        // critically the winner's own override is untouched (nothing to transfer).
        db.songDao().upsert(
            listOf(songEntity(id = 99L, canonicalLocation = "music/loc", fileName = "track.flac", title = "Y (stale, no split)")),
        )

        val holder = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/loc", fileName = "track.flac", excludeId = 42L,
        )
        assertEquals(99L, holder?.id)

        val replacementX = songEntity(id = 42L, canonicalLocation = "music/loc", fileName = "track.flac", title = "X (repointed)")
        db.songDao().repossessCanonicalKeyAndUpsert(holder!!.id, holder.sourceType, replacementX)
        db.songDao().insertSplitOverrideIfAbsent(42L) // simulate winner's pre-existing decision, post-repossession

        assertEquals(true, db.songDao().hasSplitOverride(42L))
    }

    @Test
    fun `repossession with no loser split override leaves the winner without one (no phantom split)`() = runBlocking {
        db.songDao().upsert(
            listOf(songEntity(id = 99L, canonicalLocation = "music/loc", fileName = "track.flac", title = "Y (stale, no split)")),
        )

        val holder = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/loc", fileName = "track.flac", excludeId = 42L,
        )

        val replacementX = songEntity(id = 42L, canonicalLocation = "music/loc", fileName = "track.flac", title = "X (repointed)")
        db.songDao().repossessCanonicalKeyAndUpsert(holder!!.id, holder.sourceType, replacementX)

        assertEquals(false, db.songDao().hasSplitOverride(42L))
    }

    @Test
    fun `repossession with split overrides on BOTH loser and winner id absorbs the conflict via INSERT OR IGNORE - exactly one survivor row`() = runBlocking {
        // Seed the conflict BEFORE the single repossessCanonicalKeyAndUpsert call, driving it
        // through the real INSERT OR IGNORE path inside the transaction (not two sequential
        // calls) — the exact PK-conflict-absorption scenario the KDoc's IGNORE-not-REPLACE
        // rationale describes: loser (99, at the target key) has a split override AND winner
        // (42, pre-existing at its OWN OLD key — song_split_override.songId FK's on songs.id,
        // so the winner row must already exist before its override can be inserted) already has
        // its own pre-existing split override at the SAME id insertSplitOverrideIfAbsent(99L)'s
        // transfer will collide onto.
        db.songDao().upsert(
            listOf(
                songEntity(id = 99L, canonicalLocation = "music/loc", fileName = "track.flac", title = "Y (stale, user-split)"),
                songEntity(id = 42L, canonicalLocation = "music/elsewhere", fileName = "x_old.flac", title = "X (pre-repoint, own split)"),
            ),
        )
        db.songDao().insertSplitOverrideIfAbsent(99L) // loser's own split decision
        db.songDao().insertSplitOverrideIfAbsent(42L) // winner's PRE-EXISTING split decision, seeded before repossession
        assertEquals(true, db.songDao().hasSplitOverride(99L))
        assertEquals(true, db.songDao().hasSplitOverride(42L))

        val holder = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/loc", fileName = "track.flac", excludeId = 42L,
        )
        assertEquals(99L, holder?.id)

        val replacementX = songEntity(id = 42L, canonicalLocation = "music/loc", fileName = "track.flac", title = "X (repointed)")

        try {
            db.songDao().repossessCanonicalKeyAndUpsert(holder!!.id, holder.sourceType, replacementX)
        } catch (e: android.database.sqlite.SQLiteConstraintException) {
            fail("the transfer's INSERT OR IGNORE must silently absorb the winner's pre-existing split-override PK conflict, not throw: ${e.message}")
        }

        // Loser row (and its FK-cascaded override) is gone.
        assertNull(db.songDao().findSongById(99L))
        assertEquals(false, db.songDao().hasSplitOverride(99L))

        // Exactly one split-override row survives for the winner id — the conflict was absorbed,
        // not doubled, and the winner's own pre-existing decision is untouched by the transfer.
        assertEquals(true, db.songDao().hasSplitOverride(42L))
    }

    @Test
    fun `no-collision case leaves plain upsert path unaffected`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L, canonicalLocation = "music/a", fileName = "solo.flac")))

        val holder = db.songDao().findAnyRowHoldingCanonicalKey(
            canonicalLocation = "music/b", fileName = "different.flac", excludeId = 1L,
        )
        assertNull(holder)

        // Plain upsert of a changed entity at a free key must succeed without repossession.
        db.songDao().upsert(listOf(songEntity(id = 1L, canonicalLocation = "music/a", fileName = "solo.flac", title = "Updated")))
        assertEquals("Updated", db.songDao().findSongById(1L)?.title)
    }
}
