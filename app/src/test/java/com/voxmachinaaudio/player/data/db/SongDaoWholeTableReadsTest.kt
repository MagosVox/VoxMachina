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

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [SongDao.identityRecomputeCandidates], [SongDao.albumArtUriToAlbumId], [SongDao.allScanDirCache], [SongDao.allScanDirCacheKeys] and [SongDao.allMediaStoreIdsWithModified]
 * through their public names, against more than one 200-row page and mixed-sign ids.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SongDaoWholeTableReadsTest : PagedReadTestBase() {

    /** Albums of three songs; an even album is fully enriched, an odd album has one enriched song. */
    private fun enrichedLibrary(): Pair<List<SongEntity>, Set<Long>> {
        val ids = mixedIds
        val songs = ids.mapIndexed { i, id ->
            val g = i / 3
            val enriched = g % 2 == 0 || i % 3 == 0
            song(id, album = "Alb $g", artist = "Artist $g").copy(
                albumArtist = null,
                lastEnrichedDateModified = if (enriched) 1L else null,
            )
        }
        val expected = songs.indices.filter { (it / 3) % 2 == 0 }.map { songs[it].id }.toSet()
        return songs to expected
    }

    @Test
    fun `identityRecomputeCandidates returns every row of every fully enriched album`() = runBlocking {
        val dao = db.songDao()
        val (songs, expected) = enrichedLibrary()
        dao.upsert(songs)

        assertEquals(expected, pagedRead("songs") { dao.identityRecomputeCandidates() }.map { it.id }.toSet())
        assertEquals(expected.size, dao.identityRecomputeCandidates().size)
        assertTrue(expected.size > 200)

        // Deleting rows before the read: an album with a missing song stays fully enriched.
        val gone = every(7)
        exec("DELETE FROM songs WHERE id IN (${gone.joinToString(",")})")
        assertEquals(expected - gone.toSet(), dao.identityRecomputeCandidates().map { it.id }.toSet())

        // An UPDATE un-enriching one song removes its whole album from the read.
        val victim = songs.take(3).first { it.id !in gone }.id
        exec("UPDATE songs SET lastEnrichedDateModified = NULL WHERE id = $victim")
        val after = dao.identityRecomputeCandidates().map { it.id }.toSet()
        val albumOfVictim = songs.take(3).map { it.id }.toSet()
        assertTrue(after.intersect(albumOfVictim).isEmpty())
        assertEquals(expected - gone.toSet() - albumOfVictim, after)
        val projected = dao.identityRecomputeCandidates().first { it.id == songs[6].id }
        assertEquals("Alb 2", projected.album)
        assertEquals("Artist 2", projected.artist)
    }

    @Test
    fun `albumArtUriToAlbumId matches the direct read, ordered by albumId`() = runBlocking {
        val dao = db.songDao()
        val art = "content://media/external/audio/albumart/"
        val songs = mixedIds.mapIndexed { i, id ->
            val s = song(id).copy(albumId = (i / 7).toLong() - 30L)
            when {
                i % 4 == 3 -> s
                i % 4 == 2 -> s.copy(albumArtUri = "content://other/$id")
                else -> s.copy(albumArtUri = "$art$id")
            }
        }
        dao.upsert(songs)

        fun check() {
            val got = runBlocking { dao.albumArtUriToAlbumId() }
            val direct = db.openHelper.readableDatabase.query(
                "SELECT albumArtUri, albumId FROM songs " +
                    "WHERE albumArtUri LIKE 'content://media/external/audio/albumart/%'",
            ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getLong(1)) } }
            assertEquals(direct.sortedBy { it.first }, got.map { it.albumArtUri to it.albumId }.sortedBy { it.first })
            assertEquals(got.map { it.albumId }.sorted(), got.map { it.albumId })
            assertTrue(got.all { it.albumArtUri!!.startsWith(art) })
        }
        check()
        assertTrue(runBlocking { pagedRead("songs") { dao.albumArtUriToAlbumId() } }.size > 200)
        exec("DELETE FROM songs WHERE id IN (${every(5).joinToString(",")})")
        check()
        exec("UPDATE songs SET albumId = albumId + 1000 WHERE id IN (${every(3).joinToString(",")})")
        check()
    }

    private fun cacheRows(): List<ScanDirCacheEntity> {
        // Authorities that are prefixes of one another and differ in case and punctuation; two
        // directories with an empty-string-adjacent id; more than two 2000-row pages.
        val authorities = listOf("a", "a.b", "a%", "A", "com.android.externalstorage.documents", "z")
        return (0 until 4500).map {
            ScanDirCacheEntity(authorities[it % authorities.size], if (it % 997 == 0) "" else "primary:Music/dir$it", it * 11L - 20_000L)
        }
    }

    private fun directCache(): List<ScanDirCacheEntity> = db.openHelper.readableDatabase.query(
        "SELECT treeAuthority, parentDocId, latestMtime FROM filesystem_dir_cache ORDER BY treeAuthority, parentDocId",
    ).use { c -> buildList { while (c.moveToNext()) add(ScanDirCacheEntity(c.getString(0), c.getString(1), c.getLong(2))) } }

    @Test
    fun `allScanDirCache and allScanDirCacheKeys equal the table in key order across pages`() = runBlocking {
        val dao = db.songDao()
        val rows = cacheRows()
        dao.upsertDirCache(rows)
        assertEquals(rows.size, directCache().size)

        val all = pagedRead("filesystem_dir_cache") { dao.allScanDirCache() }
        assertEquals(directCache(), all)
        assertEquals(rows.toSet(), all.toSet())
        val keys = pagedRead("filesystem_dir_cache") { dao.allScanDirCacheKeys() }
        assertEquals(directCache().map { SongDao.DirCacheKey(it.treeAuthority, it.parentDocId) }, keys)
        // The empty directory id of an authority is read, not skipped by the seed.
        assertTrue(all.any { it.parentDocId.isEmpty() })

        exec("DELETE FROM filesystem_dir_cache WHERE latestMtime % 4 = 0")
        exec("UPDATE filesystem_dir_cache SET latestMtime = latestMtime + 1 WHERE parentDocId LIKE '%7'")
        assertEquals(directCache(), dao.allScanDirCache())
        assertEquals(directCache().map { SongDao.DirCacheKey(it.treeAuthority, it.parentDocId) }, dao.allScanDirCacheKeys())
    }

    @Test
    fun `allMediaStoreIdsWithModified equals the MediaStore rows in id order across pages`() = runBlocking {
        val dao = db.songDao()
        val songs = mixedIds.mapIndexed { i, id ->
            song(id).copy(sourceType = if (i % 3 == 0) 1 else 0, dateModified = i * 5L)
        }
        dao.upsert(songs)
        fun direct() = db.openHelper.readableDatabase.query(
            "SELECT id, dateModified FROM songs WHERE sourceType = 0 ORDER BY id",
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getLong(1)) } }

        val got = pagedRead("songs") { dao.allMediaStoreIdsWithModified() }
        assertTrue(got.size > 200)
        assertEquals(direct(), got.map { it.id to it.dateModified })
        exec("DELETE FROM songs WHERE id IN (${every(4).joinToString(",")})")
        exec("UPDATE songs SET dateModified = dateModified + 1 WHERE id IN (${every(3).joinToString(",")})")
        assertEquals(direct(), dao.allMediaStoreIdsWithModified().map { it.id to it.dateModified })
    }
}
