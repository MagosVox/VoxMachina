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

import android.database.sqlite.SQLiteException
import androidx.room.Room
import com.voxmachinaaudio.player.network.library.stampNetworkTracks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [NetworkTrackWitnessDao.upsertWitnesses] against a real in-memory Room database: the rows one
 * batched call leaves equal the rows one [NetworkTrackWitnessDao.upsertWitness] call per stamp leaves,
 * for the same inputs, in two separate databases.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NetworkTrackWitnessDaoBatchTest {

    private val serverId = "batch-server"
    private lateinit var batchedDb: AppDatabase
    private lateinit var perRowDb: AppDatabase

    private fun newDb() = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .fallbackToDestructiveMigration()
        .allowMainThreadQueries()
        .build()

    @Before
    fun setUp() {
        batchedDb = newDb()
        perRowDb = newDb()
    }

    @After
    fun tearDown() {
        batchedDb.close()
        perRowDb.close()
    }

    private fun stamp(
        id: String,
        artist: String? = "Artist",
        album: String? = "Album",
        title: String? = "Title $id",
        track: Int? = 1,
        duration: Int? = 200,
        mbid: String? = null,
        path: String? = "Artist/Album/$id.flac",
    ) = NetworkTrackWitnessEvidence(
        nativeId = id, artist = artist, album = album, title = title, trackNumber = track, durationSec = duration,
        mbid = mbid, locatorPath = path, locatorBasename = path?.substringAfterLast('/'),
    )

    private suspend fun NetworkTrackWitnessDao.batched(stamps: List<NetworkTrackWitnessEvidence>, atMs: Long) =
        upsertWitnesses(serverId, ServerLane.SUBSONIC, stamps, atMs)

    private suspend fun NetworkTrackWitnessDao.perRow(stamps: List<NetworkTrackWitnessEvidence>, atMs: Long) =
        stamps.forEach {
            upsertWitness(
                serverId, ServerLane.SUBSONIC, it.nativeId, it.artist, it.album, it.title, it.trackNumber,
                it.durationSec, it.mbid, it.locatorPath, it.locatorBasename, atMs,
            )
        }

    /** Rows without the surrogate key, which each database assigns for itself. */
    private suspend fun NetworkTrackWitnessDao.rows() =
        allForServer(serverId).map { it.copy(rowId = 0) }.sortedBy { it.nativeId }

    private fun assertSameRows() = runBlocking {
        val batched = batchedDb.networkTrackWitnessDao().rows()
        val perRow = perRowDb.networkTrackWitnessDao().rows()
        assertEquals(perRow, batched)
    }

    @Test
    fun `a fresh page lands the same rows as one upsert per stamp`() = runBlocking {
        val stamps = (1..25).map { stamp("s$it", mbid = if (it % 5 == 0) "00000000-0000-0000-0000-0000000000%02d".format(it) else null) }
        batchedDb.networkTrackWitnessDao().batched(stamps, 1_000L)
        perRowDb.networkTrackWitnessDao().perRow(stamps, 1_000L)
        assertEquals(25, batchedDb.networkTrackWitnessDao().rows().size)
        assertSameRows()
    }

    @Test
    fun `a thin second page merges nulls with the held values exactly as per-row does`() = runBlocking {
        val first = listOf(
            stamp("a", mbid = "11111111-2222-3333-4444-555555555555"),
            stamp("b"),
            stamp("c", album = null, mbid = null),
        )
        val thin = listOf(
            stamp("a", album = null, mbid = null, path = null, track = null),
            stamp("b", artist = null, duration = null),
            stamp("c", album = "Found Later"),
            stamp("d"),
        )
        for (db in listOf(batchedDb, perRowDb)) {
            val dao = db.networkTrackWitnessDao()
            if (db === batchedDb) { dao.batched(first, 1_000L); dao.batched(thin, 2_000L) } else { dao.perRow(first, 1_000L); dao.perRow(thin, 2_000L) }
        }
        val a = batchedDb.networkTrackWitnessDao().byServerAndNativeId(serverId, "a")!!
        assertEquals(WitnessTier.MBID_ANCHORED, a.witnessTier)
        assertEquals("Album", a.album)
        assertEquals("Artist/Album/a.flac", a.locatorPath)
        assertEquals("Found Later", batchedDb.networkTrackWitnessDao().byServerAndNativeId(serverId, "c")!!.album)
        assertSameRows()
    }

    @Test
    fun `a byte-identical page is elided and keeps its first stamp time`() = runBlocking {
        val stamps = (1..10).map { stamp("s$it") }
        for (db in listOf(batchedDb, perRowDb)) {
            val dao = db.networkTrackWitnessDao()
            if (db === batchedDb) { dao.batched(stamps, 1_000L); dao.batched(stamps, 9_000L) } else { dao.perRow(stamps, 1_000L); dao.perRow(stamps, 9_000L) }
        }
        batchedDb.networkTrackWitnessDao().rows().forEach { assertEquals(1_000L, it.lastWitnessedAtMs) }
        assertSameRows()
    }

    @Test
    fun `a page with a real change bumps only the changed rows`() = runBlocking {
        val first = (1..4).map { stamp("s$it") }
        val second = listOf(stamp("s1"), stamp("s2", title = "Retitled"), stamp("s3"), stamp("s4", duration = 201))
        for (db in listOf(batchedDb, perRowDb)) {
            val dao = db.networkTrackWitnessDao()
            if (db === batchedDb) { dao.batched(first, 1_000L); dao.batched(second, 5_000L) } else { dao.perRow(first, 1_000L); dao.perRow(second, 5_000L) }
        }
        val dao = batchedDb.networkTrackWitnessDao()
        assertEquals(1_000L, dao.byServerAndNativeId(serverId, "s1")!!.lastWitnessedAtMs)
        assertEquals(5_000L, dao.byServerAndNativeId(serverId, "s2")!!.lastWitnessedAtMs)
        assertEquals(1_000L, dao.byServerAndNativeId(serverId, "s3")!!.lastWitnessedAtMs)
        assertEquals(5_000L, dao.byServerAndNativeId(serverId, "s4")!!.lastWitnessedAtMs)
        assertSameRows()
    }

    @Test
    fun `an orphaned row and a ghost row are cleared by their live re-observation even when the evidence is identical`() = runBlocking {
        val stamps = listOf(stamp("orphan"), stamp("ghost"), stamp("live"))
        for (db in listOf(batchedDb, perRowDb)) {
            val dao = db.networkTrackWitnessDao()
            dao.perRow(stamps, 1_000L)
            val orphan = dao.byServerAndNativeId(serverId, "orphan")!!
            dao.setOrphanedSinceIfUnset(orphan.rowId, 2_000L)
            val ghost = dao.byServerAndNativeId(serverId, "ghost")!!
            dao.setOrphanedSinceIfUnset(ghost.rowId, 2_000L)
            dao.setGhost(ghost.rowId, 2_000L)
            assertNotNull(dao.byServerAndNativeId(serverId, "orphan")!!.orphanedSinceMs)
            assertEquals(true, dao.byServerAndNativeId(serverId, "ghost")!!.ghost)
        }
        batchedDb.networkTrackWitnessDao().batched(stamps, 7_000L)
        perRowDb.networkTrackWitnessDao().perRow(stamps, 7_000L)

        val dao = batchedDb.networkTrackWitnessDao()
        val orphan = dao.byServerAndNativeId(serverId, "orphan")!!
        assertNull(orphan.orphanedSinceMs)
        assertEquals(7_000L, orphan.lastWitnessedAtMs)
        val ghost = dao.byServerAndNativeId(serverId, "ghost")!!
        assertFalse(ghost.ghost)
        assertNull(ghost.orphanedSinceMs)
        assertEquals(7_000L, ghost.lastWitnessedAtMs)
        assertEquals(1_000L, dao.byServerAndNativeId(serverId, "live")!!.lastWitnessedAtMs)
        assertSameRows()
    }

    @Test
    fun `a stamp repeated inside one page lands one row and equals per-row`() = runBlocking {
        val stamps = listOf(stamp("dup", album = null), stamp("dup"), stamp("other"))
        batchedDb.networkTrackWitnessDao().batched(stamps, 1_000L)
        perRowDb.networkTrackWitnessDao().perRow(stamps, 1_000L)
        assertEquals(2, batchedDb.networkTrackWitnessDao().rows().size)
        assertSameRows()
    }

    @Test
    fun `an empty page writes nothing`() = runBlocking {
        batchedDb.networkTrackWitnessDao().batched(emptyList(), 1_000L)
        assertEquals(0, batchedDb.networkTrackWitnessDao().rows().size)
    }

    /** Stamps through the production chunking entry, per-row as the oracle. */
    private suspend fun NetworkTrackWitnessDao.chunked(stamps: List<NetworkTrackWitnessEvidence>, atMs: Long) =
        stampNetworkTracks(serverId, ServerLane.SUBSONIC, stamps, atMs)

    @Test
    fun `a page larger than one chunk lands every row and equals per-row`() = runBlocking {
        val n = WITNESS_STAMP_CHUNK * 2 + 37
        val stamps = (1..n).map { stamp("s$it") }
        batchedDb.networkTrackWitnessDao().chunked(stamps, 1_000L)
        perRowDb.networkTrackWitnessDao().perRow(stamps, 1_000L)
        assertEquals(n, batchedDb.networkTrackWitnessDao().rows().size)
        assertSameRows()
    }

    @Test
    fun `a nativeId repeated across the chunk seam is decided against the row the first chunk left`() = runBlocking {
        val head = (1..WITNESS_STAMP_CHUNK - 1).map { stamp("s$it") }
        // Row 500 and row 501 share an id; the second stamp changes the evidence and drops a field.
        val stamps = head + stamp("seam", title = "First") + stamp("seam", title = "Second", album = null)
        assertEquals("seam", stamps[WITNESS_STAMP_CHUNK - 1].nativeId)
        assertEquals("seam", stamps[WITNESS_STAMP_CHUNK].nativeId)
        batchedDb.networkTrackWitnessDao().chunked(stamps, 1_000L)
        perRowDb.networkTrackWitnessDao().perRow(stamps, 1_000L)
        val seam = batchedDb.networkTrackWitnessDao().byServerAndNativeId(serverId, "seam")!!
        assertEquals("Second", seam.title)
        assertEquals("Album", seam.album)
        assertEquals(WITNESS_STAMP_CHUNK, batchedDb.networkTrackWitnessDao().rows().size)
        assertSameRows()
    }

    @Test
    fun `a repeated nativeId whose second stamp changes evidence ends on the second stamp, new row and held row alike`() = runBlocking {
        val held = listOf(stamp("held"))
        val page = listOf(
            stamp("held", title = "Held Changed"), stamp("held", title = "Held Again", mbid = "11111111-2222-3333-4444-555555555555"),
            stamp("fresh", title = "Fresh One"), stamp("fresh", title = "Fresh Two", duration = 301), stamp("fresh", title = "Fresh Two", duration = 301),
        )
        for (db in listOf(batchedDb, perRowDb)) {
            val dao = db.networkTrackWitnessDao()
            if (db === batchedDb) { dao.batched(held, 1_000L); dao.batched(page, 2_000L) } else { dao.perRow(held, 1_000L); dao.perRow(page, 2_000L) }
        }
        val dao = batchedDb.networkTrackWitnessDao()
        val h = dao.byServerAndNativeId(serverId, "held")!!
        assertEquals("Held Again", h.title)
        assertEquals(WitnessTier.MBID_ANCHORED, h.witnessTier)
        assertEquals(2_000L, h.lastWitnessedAtMs)
        val f = dao.byServerAndNativeId(serverId, "fresh")!!
        assertEquals("Fresh Two", f.title)
        assertEquals(301, f.durationSec)
        assertEquals(2, dao.rows().size)
        assertSameRows()
    }

    @Test
    fun `a page mixing new, unchanged, changed, orphaned and ghosted rows equals per-row`() = runBlocking {
        val seed = (1..6).map { stamp("e$it") }
        for (db in listOf(batchedDb, perRowDb)) {
            val dao = db.networkTrackWitnessDao()
            dao.perRow(seed, 1_000L)
            val orphan = dao.byServerAndNativeId(serverId, "e3")!!
            dao.setOrphanedSinceIfUnset(orphan.rowId, 1_500L)
            val ghost = dao.byServerAndNativeId(serverId, "e4")!!
            dao.setOrphanedSinceIfUnset(ghost.rowId, 1_500L)
            dao.setGhost(ghost.rowId, 1_500L)
        }
        val page = listOf(
            stamp("n1"), stamp("e1"), stamp("e2", title = "Changed"), stamp("e3"), stamp("e4", album = null),
            stamp("n2", mbid = "11111111-2222-3333-4444-555555555555"), stamp("e5", artist = null, path = null), stamp("n1", title = "N1 Later"),
        )
        batchedDb.networkTrackWitnessDao().batched(page, 9_000L)
        perRowDb.networkTrackWitnessDao().perRow(page, 9_000L)
        val dao = batchedDb.networkTrackWitnessDao()
        assertEquals(1_000L, dao.byServerAndNativeId(serverId, "e1")!!.lastWitnessedAtMs)
        assertEquals(9_000L, dao.byServerAndNativeId(serverId, "e2")!!.lastWitnessedAtMs)
        assertNull(dao.byServerAndNativeId(serverId, "e3")!!.orphanedSinceMs)
        assertFalse(dao.byServerAndNativeId(serverId, "e4")!!.ghost)
        assertEquals(1_000L, dao.byServerAndNativeId(serverId, "e5")!!.lastWitnessedAtMs)
        assertEquals("N1 Later", dao.byServerAndNativeId(serverId, "n1")!!.title)
        assertEquals(8, dao.rows().size)
        assertSameRows()
    }

    @Test
    fun `a thin stamp that also changes something keeps the held values it did not carry, per-row and batched alike`() = runBlocking {
        val first = listOf(stamp("t", mbid = "11111111-2222-3333-4444-555555555555"))
        // Changes the title, carries no album, artist, number, duration, mbid or path.
        val thin = listOf(stamp("t", title = "Retitled", artist = null, album = null, track = null, duration = null, mbid = null, path = null))
        for (db in listOf(batchedDb, perRowDb)) {
            val dao = db.networkTrackWitnessDao()
            if (db === batchedDb) { dao.batched(first, 1_000L); dao.batched(thin, 2_000L) } else { dao.perRow(first, 1_000L); dao.perRow(thin, 2_000L) }
        }
        val held = batchedDb.networkTrackWitnessDao().byServerAndNativeId(serverId, "t")!!
        assertEquals("Retitled", held.title)
        assertEquals("Album", held.album)
        assertEquals("Artist/Album/t.flac", held.locatorPath)
        assertSameRows()
    }

    /** A DAO whose batch write throws [failure] on the [failOn]th call (1-based), delegating otherwise. */
    private fun failingOn(real: NetworkTrackWitnessDao, failOn: Int, failure: () -> Throwable, calls: IntArray = IntArray(1)) =
        object : NetworkTrackWitnessDao by real {
            override suspend fun upsertWitnesses(serverId: String, lane: ServerLane, stamps: List<NetworkTrackWitnessEvidence>, atMs: Long) {
                if (++calls[0] == failOn) throw failure()
                real.upsertWitnesses(serverId, lane, stamps, atMs)
            }
        }

    @Test
    fun `a failed chunk is swallowed, writes nothing of its own, and the other chunks still land`() = runBlocking {
        val stamps = (1..WITNESS_STAMP_CHUNK * 3).map { stamp("s$it") }
        val calls = IntArray(1)
        val dao = failingOn(batchedDb.networkTrackWitnessDao(), 2, { SQLiteException("disk full") }, calls)
        dao.chunked(stamps, 1_000L)
        assertEquals(3, calls[0])
        val ids = batchedDb.networkTrackWitnessDao().rows().map { it.nativeId }.toSet()
        assertEquals(WITNESS_STAMP_CHUNK * 2, ids.size)
        assertFalse(ids.any { id -> id.removePrefix("s").toInt() in WITNESS_STAMP_CHUNK + 1..WITNESS_STAMP_CHUNK * 2 })
    }

    @Test
    fun `a cancelled chunk write propagates the cancellation and stops the remaining chunks`() = runBlocking {
        val stamps = (1..WITNESS_STAMP_CHUNK * 3).map { stamp("s$it") }
        val calls = IntArray(1)
        val dao = failingOn(batchedDb.networkTrackWitnessDao(), 2, { CancellationException("cancelled") }, calls)
        assertThrows(CancellationException::class.java) { runBlocking { dao.chunked(stamps, 1_000L) } }
        assertEquals(2, calls[0])
        assertEquals(WITNESS_STAMP_CHUNK, batchedDb.networkTrackWitnessDao().rows().size)
    }
}
