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

package com.voxmachinaaudio.player.data.loudness.scan

import android.app.ApplicationExitInfo
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Released Measure G2, I15: [LoudnessAttemptRecovery.recover] over an in-memory marker store, a scripted
 * exit-reason source and an in-memory failure ledger. Pure JVM, no Robolectric; the ledger's own wall-clock stamp is
 * the only clock read and no assertion depends on it.
 *
 * TA1: each test seeds markers, scripts the system's exit record, runs recover and reads the ledger and the markers.
 * TA2: a file that kills the process is counted once; the strike is never earned by an innocent bystander (user swipe,
 *      idle stop, a different process, an attempt of this run, an unplugged volume).
 * TA3: I15; campaign section 6c G2 item 4 (F8 list, API 29, `:tagworker` guard, previous-run-only).
 */
class LoudnessAttemptRecoveryTest {

    private val main = "com.voxmachinaaudio.player"

    private class MemMarkers(initial: Map<Long, Long>) : ScanAttemptMarkers {
        val map = LinkedHashMap(initial)
        override suspend fun mark(songId: Long) { map[songId] = 0L }
        override suspend fun clear(songId: Long) { map.remove(songId) }
        override fun snapshot(): Map<Long, Long> = LinkedHashMap(map)
        override fun clearIfWrittenAt(songId: Long, writeMs: Long) { if (map[songId] == writeMs) map.remove(songId) }
    }

    private class Exits(private val lookup: ProcessExitLookup) : ProcessExitReasonSource {
        var queriedFor: String? = null
        override fun newestMainProcessExit(mainProcessName: String): ProcessExitLookup {
            queriedFor = mainProcessName
            return lookup
        }
    }

    private open class MemFailureDao(vararg seeded: LoudnessScanFailureEntity) : LoudnessScanFailureDao {
        val rows = LinkedHashMap<Long, LoudnessScanFailureEntity>().apply { seeded.forEach { put(it.songId, it) } }
        val upserts = mutableListOf<LoudnessScanFailureEntity>()
        override suspend fun countLowBandParked(): Int = 0
        override suspend fun findBySongId(songId: Long) = rows[songId]
        override suspend fun upsert(row: LoudnessScanFailureEntity) { upserts += row; rows[row.songId] = row }
        override suspend fun clearOnSuccess(songId: Long) { rows.remove(songId) }
        override suspend fun deleteForSongs(songIds: List<Long>) { songIds.forEach { rows.remove(it) } }
        override suspend fun deleteOrphans(): Int = 0
        override suspend fun countParked(): Int = rows.values.count { it.parked }
    }

    private suspend fun recover(
        markers: MemMarkers,
        lookup: ProcessExitLookup,
        dao: LoudnessScanFailureDao = MemFailureDao(),
        current: String? = main,
        processStartMs: Long = 10_000L,
        shouldCharge: suspend (Long) -> Boolean = { true },
        exits: Exits = Exits(lookup),
    ): Int = LoudnessAttemptRecovery.recover(
        currentProcessName = current, mainProcessName = main, markers = markers, exits = exits,
        failureDao = dao, processStartMs = processStartMs, shouldCharge = shouldCharge,
    )

    // TA1: for each reason on the list, two markers written at 1000 / 2000 and an exit at 5000; asserts both are
    //      charged once (failCount 1, one upsert each) and both markers are gone.
    @Test
    fun `each qualifying reason charges each marked id once and clears the markers`() = runBlocking {
        assertEquals(
            setOf(
                ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
                ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED,
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ),
            LoudnessAttemptRecovery.QUALIFYING_EXIT_REASONS,
        )
        for (reason in LoudnessAttemptRecovery.QUALIFYING_EXIT_REASONS) {
            val markers = MemMarkers(mapOf(1L to 1_000L, 2L to 2_000L))
            val dao = MemFailureDao()
            val charged = recover(markers, ProcessExitLookup.Found(reason, 5_000L), dao)
            assertEquals("reason $reason", 2, charged)
            assertEquals(1, dao.rows[1L]?.failCount)
            assertEquals(1, dao.rows[2L]?.failCount)
            assertEquals("exactly one upsert each", 2, dao.upserts.size)
            assertTrue("markers cleared (reason $reason)", markers.map.isEmpty())
        }
    }

    @Test
    fun `a charge builds on the prior count and the third strike parks`() = runBlocking {
        val dao = MemFailureDao(LoudnessScanFailureEntity(songId = 1L, failCount = 2, lastFailedAtMs = 0L, parked = false))
        val markers = MemMarkers(mapOf(1L to 1_000L))
        recover(markers, ProcessExitLookup.Found(ApplicationExitInfo.REASON_CRASH_NATIVE, 5_000L), dao)
        assertEquals(3, dao.rows[1L]?.failCount)
        assertTrue("parked at the threshold", dao.rows[1L]?.parked == true)
    }

    @Test
    fun `a non-qualifying reason charges nothing but still clears the markers`() = runBlocking {
        val nonQualifying = listOf(
            ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_EXIT_SELF,
            ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_PERMISSION_CHANGE,
            ApplicationExitInfo.REASON_DEPENDENCY_DIED, ApplicationExitInfo.REASON_OTHER,
            ApplicationExitInfo.REASON_USER_STOPPED, ApplicationExitInfo.REASON_UNKNOWN,
        )
        for (reason in nonQualifying) {
            val markers = MemMarkers(mapOf(1L to 1_000L))
            val dao = MemFailureDao()
            val charged = recover(markers, ProcessExitLookup.Found(reason, 5_000L), dao)
            assertEquals("reason $reason", 0, charged)
            assertTrue(dao.upserts.isEmpty())
            assertTrue("cleared (reason $reason)", markers.map.isEmpty())
        }
    }

    @Test
    fun `no exit record for the main process charges nothing`() = runBlocking {
        val markers = MemMarkers(mapOf(1L to 1_000L))
        val dao = MemFailureDao()
        assertEquals(0, recover(markers, ProcessExitLookup.None, dao))
        assertTrue(dao.upserts.isEmpty())
        assertTrue(markers.map.isEmpty())
    }

    @Test
    fun `an exit older than the marker write is not this attempt's end`() = runBlocking {
        val markers = MemMarkers(mapOf(1L to 9_000L))
        val dao = MemFailureDao()
        // A crash at 5000 happened BEFORE the marker was written at 9000: the newest record cannot be its end.
        assertEquals(0, recover(markers, ProcessExitLookup.Found(ApplicationExitInfo.REASON_CRASH, 5_000L), dao, processStartMs = 20_000L))
        assertTrue(dao.upserts.isEmpty())
        assertTrue(markers.map.isEmpty())
    }

    // TA1: Unsupported (API 29: no exit records); asserts every remaining marker is charged.
    @Test
    fun `Unsupported (API 29) charges every remaining marker`() = runBlocking {
        val markers = MemMarkers(mapOf(1L to 1_000L, 2L to 2_000L))
        val dao = MemFailureDao()
        assertEquals(2, recover(markers, ProcessExitLookup.Unsupported, dao))
        assertEquals(1, dao.rows[1L]?.failCount)
        assertEquals(1, dao.rows[2L]?.failCount)
        assertTrue(markers.map.isEmpty())
    }

    // TA1: the current process is `<pkg>:tagworker` (and a null name); asserts nothing is charged, nothing cleared, and
    //      the exit source is not even consulted.
    // TA2: the tag worker's own start must not consume the main process's evidence.
    @Test
    fun `a tagworker or unnamed current process does nothing`() = runBlocking {
        for (name in listOf("$main:tagworker", null)) {
            val markers = MemMarkers(mapOf(1L to 1_000L))
            val dao = MemFailureDao()
            val exits = Exits(ProcessExitLookup.Found(ApplicationExitInfo.REASON_CRASH, 5_000L))
            assertEquals(0, recover(markers, ProcessExitLookup.None, dao, current = name, exits = exits))
            assertTrue(dao.upserts.isEmpty())
            assertEquals("markers untouched for $name", mapOf(1L to 1_000L), markers.map)
            assertNull("exit source not consulted for $name", exits.queriedFor)
        }
    }

    // TA1: process start at 10000; markers at 9000 (previous run) and 10500 (written by THIS process); asserts only
    //      the previous run's is charged and cleared; this run's stays.
    @Test
    fun `a marker written after process start is untouched`() = runBlocking {
        val markers = MemMarkers(mapOf(1L to 9_000L, 2L to 10_500L))
        val dao = MemFailureDao()
        val charged = recover(
            markers, ProcessExitLookup.Found(ApplicationExitInfo.REASON_LOW_MEMORY, 20_000L), dao, processStartMs = 10_000L,
        )
        assertEquals(1, charged)
        assertEquals(1, dao.rows[1L]?.failCount)
        assertNull(dao.rows[2L])
        assertEquals("this run's marker is another attempt's", mapOf(2L to 10_500L), markers.map)
    }

    // TA1: shouldCharge false for song 1 (absent volume), true for song 2; asserts only song 2 is charged and both
    //      markers are cleared.
    @Test
    fun `shouldCharge false (absent volume) charges none but clears`() = runBlocking {
        val markers = MemMarkers(mapOf(1L to 1_000L, 2L to 2_000L))
        val dao = MemFailureDao()
        val charged = recover(
            markers, ProcessExitLookup.Found(ApplicationExitInfo.REASON_CRASH_NATIVE, 5_000L), dao,
            shouldCharge = { it != 1L },
        )
        assertEquals(1, charged)
        assertNull("the absent-volume track is not charged", dao.rows[1L])
        assertEquals(1, dao.rows[2L]?.failCount)
        assertTrue(markers.map.isEmpty())
    }

    @Test
    fun `an empty marker set does not consult the exit source`() = runBlocking {
        val exits = Exits(ProcessExitLookup.Found(ApplicationExitInfo.REASON_CRASH, 5_000L))
        assertEquals(0, recover(MemMarkers(emptyMap()), ProcessExitLookup.None, exits = exits))
        assertNull(exits.queriedFor)
    }

    @Test
    fun `a throwing charge leaves its marker and the others proceed`() = runBlocking {
        val markers = MemMarkers(mapOf(1L to 1_000L, 2L to 2_000L))
        val dao = object : MemFailureDao() {
            override suspend fun findBySongId(songId: Long): LoudnessScanFailureEntity? =
                if (songId == 1L) throw IllegalStateException("db down") else null
        }
        val charged = recover(markers, ProcessExitLookup.Found(ApplicationExitInfo.REASON_CRASH, 5_000L), dao)
        assertEquals(1, charged)
        assertEquals("the failed charge keeps its marker for the next start", mapOf(1L to 1_000L), markers.map)
    }
}
