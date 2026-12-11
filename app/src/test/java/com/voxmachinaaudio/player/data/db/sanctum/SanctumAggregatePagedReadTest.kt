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


package com.voxmachinaaudio.player.data.db.sanctum

import com.voxmachinaaudio.player.data.db.PagedReadTestBase
import com.voxmachinaaudio.player.data.db.LogicalSongEntity
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The aggregate and projection reads over `sanctum_events`, `sanctum_song_witness` and the logical-song
 * join, through their public names, each against more than one page and mixed-sign keys.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SanctumAggregatePagedReadTest : PagedReadTestBase() {

    private fun pairs(sql: String): List<Pair<Long, Long>> =
        db.openHelper.readableDatabase.query(sql).use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0) to c.getLong(1)) }
        }

    /** [n] rows `1..n` of one axis and value, columns given as SQL expressions of `n`. */
    private fun bulk(n: Int, axis: String, value: String, extraCols: String = "", extraExprs: String = "", start: String = "n * 10") = exec(
        "INSERT INTO sanctum_events (startTs, endTs, dayKey, axis, value, localHour$extraCols) " +
            "WITH RECURSIVE c(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM c WHERE n < $n) " +
            "SELECT $start, 5, 'd', '$axis', '$value', n % 24$extraExprs FROM c",
    )

    /** More than 5000 whole-track sessions over distinct, mixed-sign songs; wayward completions on the first 700. */
    private fun seedCounts() {
        bulk(5600, "session", "whole_track", ", songId", ", (n - 2800) * 1000003")
        bulk(700, "heretical_completion", "whole_track", ", songId", ", (n - 2800) * 1000003")
        bulk(300, "penitent_completion", "x", ", songId", ", (n - 2800) * 1000003")
        bulk(200, "session", "whole_track")
        bulk(200, "session", "partial_track", ", songId", ", n")
    }

    private val countsDirect =
        "SELECT songId, COUNT(*) FROM sanctum_events WHERE (axis = 'session' AND value = 'whole_track' " +
            "OR axis = 'heretical_completion' AND value = 'whole_track' OR axis = 'penitent_completion') " +
            "AND songId IS NOT NULL %s GROUP BY songId ORDER BY songId"

    @Test
    fun `whole-track count reads equal their direct reads across pages`() = runBlocking {
        seedCounts()
        val dao = db.sanctumEventDao()
        val all = pagedRead("sanctum_events") { dao.wholeTrackCountsAllTimeUnion() }
        assertTrue(all.size > 5000)
        assertTrue(all.any { it.songId < 0 } && all.any { it.songId > 0 })
        assertEquals(pairs(countsDirect.format("")), all.map { it.songId to it.cnt.toLong() })

        val since = 1_000L
        val sinceDirect = pairs(countsDirect.format("AND startTs >= $since"))
        val got = pagedRead("sanctum_events") { dao.wholeTrackCountsSinceUnion(since) }
        assertTrue(got.size > 5000)
        assertEquals(sinceDirect, got.map { it.songId to it.cnt.toLong() })

        exec("DELETE FROM sanctum_events WHERE id % 4 = 0")
        exec("UPDATE sanctum_events SET songId = songId + 1 WHERE id % 7 = 0")
        assertEquals(pairs(countsDirect.format("")), dao.wholeTrackCountsAllTimeUnion().map { it.songId to it.cnt.toLong() })
        assertEquals(
            pairs(countsDirect.format("AND startTs >= $since")),
            dao.wholeTrackCountsSinceUnion(since).map { it.songId to it.cnt.toLong() },
        )
    }

    @Test
    fun `timestamp and signature reads equal their direct reads across pages`() = runBlocking {
        seedCounts()
        val dao = db.sanctumEventDao()
        val since = 500L
        val whole = "axis = 'session' AND value = 'whole_track' AND songId IS NOT NULL AND startTs >= $since"

        val stamps = pagedRead("sanctum_events") { dao.wholeTrackTimestampsSince(since) }
        assertTrue(stamps.size > 5000)
        assertEquals(
            pairs("SELECT songId, startTs FROM sanctum_events WHERE $whole ORDER BY songId, startTs"),
            stamps.map { it.songId to it.startTs },
        )

        val chunk = pagedRead("sanctum_events") { dao.chunkSignatureSourceSince(since) }
        assertEquals(
            pairs("SELECT songId, localHour FROM sanctum_events WHERE $whole ORDER BY id"),
            chunk.map { it.songId to it.localHour.toLong() },
        )

        val fate = pagedRead("sanctum_events") { dao.sessionEventsForFateScan(since) }
        assertTrue(fate.size > 1000)
        assertEquals(
            pairs("SELECT songId, startTs FROM sanctum_events WHERE axis = 'session' AND songId IS NOT NULL AND startTs >= $since ORDER BY startTs, id"),
            fate.map { it.songId!! to it.startTs },
        )
        assertEquals(
            strings("SELECT value FROM sanctum_events WHERE axis = 'session' AND songId IS NOT NULL AND startTs >= $since ORDER BY startTs, id"),
            fate.map { it.value },
        )

        exec("DELETE FROM sanctum_events WHERE id % 5 = 0")
        exec("UPDATE sanctum_events SET startTs = startTs + 1 WHERE id % 3 = 0")
        assertEquals(
            pairs("SELECT songId, startTs FROM sanctum_events WHERE $whole ORDER BY songId, startTs"),
            dao.wholeTrackTimestampsSince(since).map { it.songId to it.startTs },
        )
        assertEquals(
            pairs("SELECT songId, localHour FROM sanctum_events WHERE $whole ORDER BY id"),
            dao.chunkSignatureSourceSince(since).map { it.songId to it.localHour.toLong() },
        )
        assertEquals(
            pairs("SELECT songId, startTs FROM sanctum_events WHERE axis = 'session' AND songId IS NOT NULL AND startTs >= $since ORDER BY startTs, id"),
            dao.sessionEventsForFateScan(since).map { it.songId!! to it.startTs },
        )
    }

    @Test
    fun `penitentSessionsForDeviceKey equals the direct read in start order across pages`() = runBlocking {
        bulk(5300, "penitent_listening", "pv", ", deviceKey", ", 'devA'", start = "(n * 7919) % 10007")
        bulk(100, "penitent_listening", "pv", ", deviceKey", ", 'devB'")
        val dao = db.sanctumEventDao()
        val direct = "SELECT startTs FROM sanctum_events WHERE axis = 'penitent_listening' AND deviceKey = 'devA' ORDER BY startTs, id"
        val got = pagedRead("sanctum_events") { dao.penitentSessionsForDeviceKey("devA") }
        assertEquals(5300, got.size)
        assertEquals(longs(direct), got.map { it.startTs })
        assertEquals(100, dao.penitentSessionsForDeviceKey("devB").size)
        assertTrue(dao.penitentSessionsForDeviceKey("none").isEmpty())

        exec("DELETE FROM sanctum_events WHERE id % 4 = 0")
        exec("UPDATE sanctum_events SET startTs = startTs + 3 WHERE id % 3 = 0")
        assertEquals(longs(direct), dao.penitentSessionsForDeviceKey("devA").map { it.startTs })
    }

    @Test
    fun `allAlbumGroups equals the grouped direct read across pages`() = runBlocking {
        // 1300 albums of mixed sign, two whole-track plays each, plus rows the read excludes.
        bulk(2600, "session", "whole_track", ", albumId, albumDisplayName, albumDisplayArtist",
            ", ((n + 1) / 2 - 650) * 100003, 'alb' || ((n + 1) / 2), 'art' || (n % 5)")
        bulk(50, "session", "partial_track", ", albumId", ", n + 5000000")
        bulk(50, "session", "whole_track")
        val dao = db.sanctumEventDao()
        val direct =
            "SELECT albumId, COUNT(*) FROM sanctum_events WHERE axis = 'session' AND value = 'whole_track' " +
                "AND albumId IS NOT NULL GROUP BY albumId ORDER BY albumId"
        val got = pagedRead("sanctum_events") { dao.allAlbumGroups() }
        assertEquals(1300, got.size)
        assertTrue(got.any { it.id < 0 } && got.any { it.id > 0 })
        assertEquals(pairs(direct), got.map { it.id to it.plays.toLong() })
        assertTrue(got.all { it.displayName != null && it.displayArtist != null })

        exec("DELETE FROM sanctum_events WHERE id % 3 = 0")
        exec("UPDATE sanctum_events SET albumId = albumId + 1 WHERE id % 11 = 0")
        assertEquals(pairs(direct), dao.allAlbumGroups().map { it.id to it.plays.toLong() })
    }

    /** Text fingerprints of mixed case and accents: [i] to its text. */
    private fun printOf(i: Int) = when (i % 4) {
        0 -> "fp$i"
        1 -> "FP$i"
        2 -> "\u00e9$i"
        else -> "a b$i"
    }

    @Test
    fun `allSongFingerprintGroups equals the grouped direct read across pages`() = runBlocking {
        val dao = db.sanctumEventDao()
        val events = (0 until 10_600).map { n ->
            SanctumEventEntity(
                startTs = n * 10L, endTs = 5L, dayKey = "d", axis = "session", value = "whole_track",
                localHour = 1, songFingerprint = printOf(n / 2),
            )
        } + (0 until 40).map { SanctumEventEntity(startTs = 1L, endTs = 5L, dayKey = "d", axis = "session", value = "partial_track", localHour = 1, songFingerprint = "zz$it") }
        dao.insertAll(events)
        val direct = "SELECT songFingerprint, COUNT(*) FROM sanctum_events WHERE axis = 'session' AND value = 'whole_track' " +
            "AND songFingerprint IS NOT NULL GROUP BY songFingerprint ORDER BY songFingerprint"
        fun grouped() = db.openHelper.readableDatabase.query(direct).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0) to c.getInt(1)) }
        }
        val got = pagedRead("sanctum_events") { dao.allSongFingerprintGroups() }
        assertEquals(5300, got.size)
        assertEquals(grouped(), got.map { it.fingerprint to it.plays })

        exec("DELETE FROM sanctum_events WHERE id % 3 = 0")
        exec("UPDATE sanctum_events SET songFingerprint = songFingerprint || 'x' WHERE id % 7 = 0")
        assertEquals(grouped(), dao.allSongFingerprintGroups().map { it.fingerprint to it.plays })
    }

    @Test
    fun `songFingerprintRecencyCandidates equals the unpaged direct read across pages`() = runBlocking {
        val dao = db.logicalSongDao()
        val songIds = (0 until 1500).map { if (it % 2 == 0) -(it * 9_000_011L) - 1 else it * 13L + 7 }
        // The memberships name songs and groups: lift the foreign keys for the bulk seed only.
        exec("PRAGMA foreign_keys = OFF")
        val groups = (0 until 1300).map { dao.insertLogicalSong(LogicalSongEntity(fingerprint = printOf(it))) }
        groups.forEachIndexed { i, g -> dao.insertMembership(SongLogicalMembershipEntity(songIds[i], g)) }
        // Groups 0, 7, 14, ... hold a second member.
        (0 until 1300 step 7).forEachIndexed { k, i ->
            if (1300 + k < songIds.size) dao.insertMembership(SongLogicalMembershipEntity(songIds[1300 + k], groups[i]))
        }
        // Events for most fingerprints (not every one), some by a song that is not a member.
        val events = (0 until 1300).filter { it % 9 != 0 }.map { i ->
            SanctumEventEntity(
                startTs = 1000L + i, endTs = 5L, dayKey = "d", axis = "session", value = "whole_track",
                localHour = 1, songId = songIds[i], songFingerprint = printOf(i),
            )
        }
        db.sanctumEventDao().insertAll(events)

        val direct =
            "SELECT ls.fingerprint, slm.songId, (SELECT COUNT(*) FROM logical_song ls2 WHERE ls2.fingerprint = ls.fingerprint), " +
                "IFNULL((SELECT MAX(se.startTs) FROM sanctum_events se WHERE se.axis = 'session' AND se.value = 'whole_track' " +
                "AND se.songFingerprint = ls.fingerprint AND se.songId = slm.songId), 0) " +
                "FROM logical_song ls JOIN song_logical_membership slm ON slm.logicalSongId = ls.id " +
                "WHERE ls.fingerprint IN (SELECT songFingerprint FROM sanctum_events WHERE axis = 'session' " +
                "AND value = 'whole_track' AND songFingerprint IS NOT NULL) ORDER BY ls.fingerprint, slm.songId"
        fun directRows() = db.openHelper.readableDatabase.query(direct).use { c ->
            buildList { while (c.moveToNext()) add(listOf(c.getString(0), c.getLong(1), c.getInt(2).toLong(), c.getLong(3))) }
        }
        val got = pagedRead("sanctum_events") { db.sanctumEventDao().songFingerprintRecencyCandidates() }
        assertTrue(got.size > 1000)
        assertEquals(directRows(), got.map { listOf(it.fingerprint, it.songId, it.matchCount.toLong(), it.recencyTs) })

        exec("DELETE FROM sanctum_events WHERE id % 4 = 0")
        exec("DELETE FROM song_logical_membership WHERE songId IN (${every(5, songIds).joinToString(",")})")
        assertEquals(
            directRows(),
            db.sanctumEventDao().songFingerprintRecencyCandidates().map { listOf(it.fingerprint, it.songId, it.matchCount.toLong(), it.recencyTs) },
        )
        exec("PRAGMA foreign_keys = ON")
    }

    @Test
    fun `sanctum song witness reads equal the table in fingerprint order across pages`() = runBlocking {
        val dao = db.sanctumSongWitnessDao()
        dao.insertAll((0 until 5300).map { SanctumSongWitnessEntity(printOf(it), "t$it", if (it % 3 == 0) null else "a$it", it * 5L, -it.toLong()) })
        val direct = strings("SELECT fingerprint FROM sanctum_song_witness ORDER BY fingerprint")
        val prints = pagedRead("sanctum_song_witness") { dao.selectAllFingerprints() }
        assertEquals(5300, prints.size)
        assertEquals(direct, prints)
        val rows = pagedRead("sanctum_song_witness") { dao.selectAll() }
        assertEquals(direct, rows.map { it.fingerprint })
        assertEquals(strings("SELECT title FROM sanctum_song_witness ORDER BY fingerprint"), rows.map { it.title })

        exec("DELETE FROM sanctum_song_witness WHERE lastWitnessTs % 4 = 0")
        exec("UPDATE sanctum_song_witness SET title = 'upd' WHERE lastWitnessTs % 3 = 0")
        assertEquals(strings("SELECT fingerprint FROM sanctum_song_witness ORDER BY fingerprint"), dao.selectAllFingerprints())
        assertEquals(
            strings("SELECT title FROM sanctum_song_witness ORDER BY fingerprint"),
            dao.selectAll().map { it.title },
        )
    }
}
