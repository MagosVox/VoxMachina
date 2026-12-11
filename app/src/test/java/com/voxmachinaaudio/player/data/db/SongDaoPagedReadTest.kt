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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * In-memory Room proof of the keyset-paged song reads, the change ticker.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SongDaoPagedReadTest {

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
        Dispatchers.resetMain()
    }

    private fun song(
        id: Long,
        artResolved: Boolean = false,
        wide: Boolean = false,
    ): SongEntity {
        fun w(prefix: String, n: Int) = if (wide) (prefix + id).padEnd(n, 'x') else "$prefix$id"
        return SongEntity(
            id = id,
            title = w("t", 200),
            artist = w("a", 200),
            album = w("b", 200),
            albumId = id / 3,
            durationMs = 1000L,
            uri = w("content://song/", 600),
            albumArtUri = if (wide) w("content://art/", 120) else null,
            embeddedArtPath = null,
            artResolved = artResolved,
            canonicalLocation = w("loc/", 400),
            treeAuthority = if (wide) w("auth", 80) else null,
            parentDocId = if (wide) w("doc", 400) else null,
            dateAdded = 0L,
            bitDepth = 24,
            sampleRate = 96000,
            albumArtist = w("aa", 200),
            fileName = w("f", 255),
            mimeType = if (wide) "x".repeat(20) else "audio/flac",
            mbid = if (wide) "m".repeat(36) else null,
            compressionType = if (wide) "c".repeat(30) else null,
            containerFormat = if (wide) "k".repeat(30) else null,
            codec = if (wide) "d".repeat(30) else null,
        )
    }

    private val mixedIds = listOf(
        Long.MIN_VALUE + 1, -1_000_000L, -42L, -3L, -1L, 1L, 2L, 7L, 50L, 1_000_000L, Long.MAX_VALUE,
    )

    @Test
    fun `unresolvedArtPage honours artResolved and the keyset, count matches`() = runBlocking {
        val dao = db.songDao()
        val resolved = setOf(-3L, 7L)
        dao.upsert(mixedIds.map { song(it, artResolved = it in resolved) })

        val expected = mixedIds.filter { it !in resolved }.sorted()
        assertEquals(expected.size, dao.unresolvedArtCount())

        val all = dao.unresolvedArtPage(KEYSET_START_ID, 1000).map { it.songId }
        assertEquals(expected, all)

        val limited = dao.unresolvedArtPage(KEYSET_START_ID, 3).map { it.songId }
        assertEquals(expected.take(3), limited)

        val after = dao.unresolvedArtPage(-3L, 1000).map { it.songId }
        assertEquals(expected.filter { it > -3L }, after)

        val drained = drainKeyset(2, { it.songId }) { a, l -> dao.unresolvedArtPage(a, l) }.map { it.songId }
        assertEquals(expected, drained)
    }

    @Test
    fun `unresolved art work-list drain resolving rows as it goes visits each once`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(mixedIds.map { song(it) })
        val visited = mutableListOf<Long>()
        forEachKeysetPage(3, { it: UnresolvedArtWithApic -> it.songId }, { a, l -> dao.unresolvedArtPage(a, l) }) { rows ->
            rows.forEach { dao.updateArt(it.songId, null); visited += it.songId }
        }
        assertEquals(mixedIds.sorted(), visited)
        assertEquals(0, dao.unresolvedArtCount())
    }

    @Test
    fun `availableSongsPage drained equals a single full select of the same projection`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(mixedIds.map { song(it, artResolved = it % 2L == 0L) })

        val paged = drainKeyset(3, { it.id }) { a, l -> dao.availableSongsPage(a, l) }
        val full = dao.availableSongsPage(KEYSET_START_ID, Int.MAX_VALUE)

        assertEquals(mixedIds.size, paged.size)
        assertEquals(mixedIds.sorted(), paged.map { it.id })
        assertEquals(full, paged)
        // Whole table, resolved and unresolved alike.
        assertTrue(paged.any { it.id % 2L == 0L } && paged.any { it.id % 2L != 0L })
    }

    @Test
    fun `songsChangeTicker re-emits after an UPDATE-only write`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(listOf(song(1L), song(2L)))
        withTimeout(20_000) {
            val first = dao.songsChangeTicker().first()
            assertEquals(2L, first)
            val emissions = async(Dispatchers.Default) {
                dao.songsChangeTicker().take(2).toList()
            }
            // Give the collector a moment to subscribe, then write (retry until the re-emission lands).
            var tries = 0
            while (!emissions.isCompleted && tries++ < 100) {
                delay(100)
                dao.updateArt(1L, null) // UPDATE-only: row count unchanged
            }
            assertEquals(listOf(2L, 2L), emissions.await())
        }
    }

    // ---- Drain-equals-full-select for the other paged lanes ----

    @Test
    fun `allIdsPage drained equals the full id list`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(mixedIds.map { song(it) })
        val drained = drainKeyset(3, { it: Long -> it }) { a, l -> dao.allIdsPage(a, l) }
        assertEquals(mixedIds.sorted(), drained)
        assertEquals(drained, dao.allIdsPage(KEYSET_START_ID, Int.MAX_VALUE))
        assertEquals(mixedIds.sorted(), dao.allIds())
    }

    @Test
    fun `backfillCandidatesPage join lane drains equal to a single read`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(mixedIds.map { song(it) }) // no loudness rows: every song is an unmeasured candidate
        val full = dao.backfillCandidatesPage(KEYSET_START_ID, Int.MAX_VALUE)
        val drained = drainKeyset(3, { it.id }) { a, l -> dao.backfillCandidatesPage(a, l) }
        assertEquals(mixedIds.sorted(), full.map { it.id })
        assertEquals(full, drained)
        assertEquals(full, dao.backfillCandidates())
    }

    @Test
    fun `tagEnrichmentCandidatesPage drains equal to a single read`() = runBlocking {
        val dao = db.songDao()
        // song(): lastEnrichedDateModified is null and genre is null, so every row satisfies the predicate.
        dao.upsert(mixedIds.map { song(it) })
        val full = dao.tagEnrichmentCandidatesPage(KEYSET_START_ID, Int.MAX_VALUE)
        val drained = drainKeyset(3, { it.id }) { a, l -> dao.tagEnrichmentCandidatesPage(a, l) }
        assertEquals(mixedIds.sorted(), full.map { it.id })
        assertEquals(full, drained)
    }

    // ---- EXPLAIN QUERY PLAN (report only; asserts nothing about the plan) ----

    private fun plan(sql: String, vararg args: Any): List<String> =
        db.openHelper.readableDatabase.query("EXPLAIN QUERY PLAN $sql", args).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("detail"))) }
        }

    @Test
    fun `explain query plan for the ordered limited join lanes`() {
        val proj = "SELECT songs.id AS id, songs.durationMs AS durationMs FROM"
        val lanes = mapOf(
            "staleTruePeakCandidatesPage" to
                "SELECT songs.id " + STALE_LANE_FROM_JOINS +
                "WHERE lm.measuredAtMs < 5 AND (lsf.parked IS NULL OR lsf.parked = 0) AND songs.id > -9223372036854775807 ORDER BY songs.id LIMIT 200",
            "staleDsdDecimatorCandidatesPage" to
                "SELECT songs.id " + STALE_LANE_FROM_JOINS +
                "WHERE lm.measuredAtMs < 5 AND (lsf.parked IS NULL OR lsf.parked = 0) AND (LOWER(songs.mimeType) IN ('audio/dsf') OR RTRIM(songs.compressionType) IN ('DSD')) AND songs.id > -9223372036854775807 ORDER BY songs.id LIMIT 200",
            "backfillCandidatesPage" to
                "SELECT songs.id " + BACKFILL_CANDIDATE_FROM_JOINS +
                "WHERE lm.songId IS NULL AND (lsf.parked IS NULL OR lsf.parked = 0) AND songs.id > -9223372036854775807 ORDER BY songs.id LIMIT 200",
        )
        for ((name, sql) in lanes) println("EXPLAIN $name -> " + plan(sql))
        assertTrue(proj.isNotEmpty())
    }
}
