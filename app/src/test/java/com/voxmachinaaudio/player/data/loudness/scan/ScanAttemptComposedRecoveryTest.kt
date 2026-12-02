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
import android.content.Context
import android.content.SharedPreferences
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the Released Measure G2, I15: the COMPOSED path. The real [SharedPrefsScanAttemptMarkers] (Robolectric
 * preferences, an injected write clock) under the real [guarding], then the real [LoudnessAttemptRecovery.recover] with
 * a scripted exit source and an in-memory failure ledger.
 *
 * A process death cannot run `finally`, so the crash is modelled in two honest halves: what the "disk" holds at the
 * instant of the decode is copied out from INSIDE the guarded block (a durable `commit()` already happened), and that
 * copy is what the next "process" recovers from. Pure `guarding` semantics (clear on throw / on cancel) are asserted on
 * the live store.
 *
 * TA1: guarded decode throws or is cancelled; the persisted entry is read from the real preference file.
 * TA2: a file that ends the process is counted exactly once on the next start; a bystander exit (user swipe) charges
 *      nothing; a decode that merely throws, or is cancelled, leaves nothing behind to charge.
 * TA3: I15; campaign section 6c G2 item 4 (mark inside the try, clear under NonCancellable, recovery rules).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScanAttemptComposedRecoveryTest {

    private val main = "com.voxmachinaaudio.player"
    private lateinit var livePrefs: SharedPreferences
    private lateinit var diskAfterCrash: SharedPreferences

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        livePrefs = app.getSharedPreferences("composed_live", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        diskAfterCrash = app.getSharedPreferences("composed_disk", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
    }

    private class MemFailureDao : LoudnessScanFailureDao {
        val rows = LinkedHashMap<Long, LoudnessScanFailureEntity>()
        var upserts = 0
        override suspend fun countLowBandParked(): Int = 0
        override suspend fun findBySongId(songId: Long) = rows[songId]
        override suspend fun upsert(row: LoudnessScanFailureEntity) { upserts++; rows[row.songId] = row }
        override suspend fun clearOnSuccess(songId: Long) { rows.remove(songId) }
        override suspend fun deleteForSongs(songIds: List<Long>) { songIds.forEach { rows.remove(it) } }
        override suspend fun deleteOrphans(): Int = 0
        override suspend fun countParked(): Int = rows.values.count { it.parked }
    }

    private class Exits(private val lookup: ProcessExitLookup) : ProcessExitReasonSource {
        override fun newestMainProcessExit(mainProcessName: String): ProcessExitLookup = lookup
    }

    /** Run a guarded decode on the live store that throws; copy what was durable mid-decode into [diskAfterCrash]. */
    private fun crashedDecodeLeavesDisk(songId: Long, writeMs: Long) = runBlocking {
        val live = SharedPrefsScanAttemptMarkers(livePrefs, clock = { writeMs })
        var duringDecode: Map<Long, Long> = emptyMap()
        val thrown = runCatching {
            live.guarding(songId) {
                duringDecode = SharedPrefsScanAttemptMarkers(livePrefs).snapshot() // a second reader of the same file
                throw IllegalStateException("decoder blew up")
            }
        }.exceptionOrNull()
        assertTrue("the throw propagated", thrown is IllegalStateException)
        assertEquals("durable and stamped before the decode ran", mapOf(songId to writeMs), duringDecode)
        assertTrue("a decode that merely throws leaves nothing behind", live.snapshot().isEmpty())
        val edit = diskAfterCrash.edit()
        duringDecode.forEach { (id, ms) -> edit.putLong(id.toString(), ms) }
        assertTrue(edit.commit())
    }

    private suspend fun recoverFromDisk(lookup: ProcessExitLookup, dao: MemFailureDao): Int =
        LoudnessAttemptRecovery.recover(
            currentProcessName = main, mainProcessName = main,
            markers = SharedPrefsScanAttemptMarkers(diskAfterCrash), exits = Exits(lookup),
            failureDao = dao, processStartMs = 10_000L,
        )

    // TA1: a qualifying native crash after the write; asserts one strike, the entry cleared, and a second start charging nothing.
    @Test
    fun `a decode that kills the process is charged once on the next start and then cleared`() = runBlocking {
        crashedDecodeLeavesDisk(songId = 7L, writeMs = 1_000L)
        val dao = MemFailureDao()

        val first = recoverFromDisk(ProcessExitLookup.Found(ApplicationExitInfo.REASON_CRASH_NATIVE, 5_000L), dao)
        val second = recoverFromDisk(ProcessExitLookup.Found(ApplicationExitInfo.REASON_CRASH_NATIVE, 5_000L), dao)

        assertEquals(1, first)
        assertEquals("not charged twice", 0, second)
        assertEquals(1, dao.upserts)
        assertEquals(1, dao.rows[7L]?.failCount)
        assertTrue("entry cleared", SharedPrefsScanAttemptMarkers(diskAfterCrash).snapshot().isEmpty())
    }

    // TA1: the same left-behind entry, but the exit is a user swipe; asserts no strike and the entry cleared.
    @Test
    fun `a non-qualifying exit charges nothing and still clears the entry`() = runBlocking {
        crashedDecodeLeavesDisk(songId = 7L, writeMs = 1_000L)
        val dao = MemFailureDao()

        val charged = recoverFromDisk(ProcessExitLookup.Found(ApplicationExitInfo.REASON_USER_REQUESTED, 5_000L), dao)

        assertEquals(0, charged)
        assertNull(dao.rows[7L])
        assertTrue(SharedPrefsScanAttemptMarkers(diskAfterCrash).snapshot().isEmpty())
    }

    // TA1: a qualifying exit that predates the entry's write (an older death); asserts no strike.
    @Test
    fun `a qualifying exit older than the write charges nothing`() = runBlocking {
        crashedDecodeLeavesDisk(songId = 7L, writeMs = 6_000L)
        val dao = MemFailureDao()

        val charged = recoverFromDisk(ProcessExitLookup.Found(ApplicationExitInfo.REASON_CRASH, 5_000L), dao)

        assertEquals(0, charged)
        assertTrue(SharedPrefsScanAttemptMarkers(diskAfterCrash).snapshot().isEmpty())
    }

    // TA1: cancel the job while it sits inside the guarded block; asserts the persisted entry is gone.
    @Test
    fun `cancelling a job inside the guarded block clears its entry`() = runBlocking {
        val markers = SharedPrefsScanAttemptMarkers(livePrefs, clock = { 1_000L })
        val inside = CompletableDeferred<Map<Long, Long>>()
        val job = launch(Dispatchers.Default) {
            markers.guarding(9L) {
                inside.complete(markers.snapshot())
                awaitCancellation()
            }
        }
        assertEquals("marked while the decode runs", mapOf(9L to 1_000L), inside.await())

        job.cancelAndJoin()

        assertTrue("no leaked entry after cancellation", markers.snapshot().isEmpty())
    }

    // TA1: a store whose mark commits and then throws CancellationException (cancellation landing inside mark);
    //      asserts the entry that was committed is still cleared (mark sits INSIDE the try).
    @Test
    fun `a cancellation raised from mark after the commit still clears the entry`() = runBlocking {
        val real = SharedPrefsScanAttemptMarkers(livePrefs, clock = { 1_000L })
        val cancelAfterCommit = object : ScanAttemptMarkers by real {
            override suspend fun mark(songId: Long) {
                real.mark(songId)
                assertEquals("committed before the throw", mapOf(songId to 1_000L), real.snapshot())
                throw CancellationException("cancelled inside mark")
            }
        }

        val thrown = runCatching { cancelAfterCommit.guarding(3L) { error("the block must not run") } }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertTrue("no leak", real.snapshot().isEmpty())
    }
}
