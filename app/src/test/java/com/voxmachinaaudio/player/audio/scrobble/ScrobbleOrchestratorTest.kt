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

package com.voxmachinaaudio.player.audio.scrobble

import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDao
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Unit tests for [ScrobbleOrchestrator].
 *
 * Pure JVM — no Robolectric, no Android. Uses [TestScope] and [runTest] to drive
 * coroutine dispatch. [UnconfinedTestDispatcher] is injected as the [ScrobbleOrchestrator]'s
 * IO dispatcher so that launched coroutines execute eagerly within virtual-time control
 * rather than escaping to the real Dispatchers.IO thread pool.
 *
 * A fake [ScrobbleTarget] and a fake [ScrobbleDao] provide observable side effects
 * without any I/O.
 *
 * Rite of Attestation — Gate A.4.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScrobbleOrchestratorTest {

    // -------------------------------------------------------------------------
    // Test doubles
    // -------------------------------------------------------------------------

    private class FakeScrobbleTarget(
        override val serviceId: String,
        private val enabled: Boolean = true,
    ) : ScrobbleTarget {
        val nowPlayingCalls = mutableListOf<ScrobbleMetadata>()

        // Gate 2: override isEnabled() so tests control enabled state explicitly.
        override fun isEnabled(): Boolean = enabled

        override suspend fun nowPlaying(meta: ScrobbleMetadata) {
            nowPlayingCalls += meta
        }
    }

    /**
     * In-memory [ScrobbleDao] — implements only the methods called by
     * [ScrobbleOrchestrator] (insert). Other methods are stubs that satisfy
     * the interface contract without Room.
     */
    private class FakeScrobbleDao : ScrobbleDao {
        val insertedRows = mutableListOf<PendingScrobbleEntity>()

        override suspend fun insert(entry: PendingScrobbleEntity) {
            insertedRows += entry
        }

        override suspend fun deleteById(id: Long) = Unit

        override suspend fun getAll(): List<PendingScrobbleEntity> = emptyList()

        override suspend fun getByServiceId(serviceId: String): List<PendingScrobbleEntity> =
            emptyList()

        override suspend fun markDeadLettered(id: Long, deadLetteredAtMs: Long) = Unit

        override suspend fun getDeadLettered(): List<PendingScrobbleEntity> = emptyList()
        // Rite of the Walked Seam, Gate 4, P1-10 (NT-I13): test double for the new reKeyService member.
        override suspend fun reKeyService(oldServiceId: String, newServiceId: String): Int = 0
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private val validMeta = ScrobbleMetadata(
        artist = "Artist",
        trackTitle = "Track",
        album = "Album",
        albumArtist = null,
        durationMs = 120_000L, // threshold = 60_000 ms
        trackNumber = null,
    )

    private val startedAt: Instant = Instant.ofEpochMilli(1_000_000L)

    /**
     * Builds an orchestrator whose IO work runs on [UnconfinedTestDispatcher],
     * keeping all coroutines within the [TestScope]'s virtual-time control so
     * that [testScheduler.advanceUntilIdle()] reliably drains pending work.
     */
    private fun TestScope.buildOrchestrator(
        targets: List<ScrobbleTarget>,
        dao: ScrobbleDao = FakeScrobbleDao(),
        enqueueWork: () -> Unit = {},
    ): ScrobbleOrchestrator = ScrobbleOrchestrator(
        targets = targets,
        scrobbleDao = dao,
        scope = this,
        enqueueWork = enqueueWork,
        ioDispatcher = UnconfinedTestDispatcher(testScheduler),
    )

    // -------------------------------------------------------------------------
    // Test cases
    // -------------------------------------------------------------------------

    @Test
    fun `onTrackSessionStarted with null meta — no tracker armed, onFramesDelivered is a no-op`() =
        runTest {
            val target = FakeScrobbleTarget("lastfm")
            val dao = FakeScrobbleDao()
            val orchestrator = buildOrchestrator(targets = listOf(target), dao = dao)

            orchestrator.onTrackSessionStarted(meta = null, startedAt = startedAt)
            // Deliver far more than any possible threshold — must not fire anything.
            orchestrator.onFramesDelivered(9_000_000L)

            testScheduler.advanceUntilIdle()

            assertEquals(0, target.nowPlayingCalls.size)
            assertEquals(0, dao.insertedRows.size)
        }

    @Test
    fun `onTrackSessionStarted with valid meta — tracker armed`() = runTest {
        val target = FakeScrobbleTarget("lastfm")
        val dao = FakeScrobbleDao()
        val orchestrator = buildOrchestrator(targets = listOf(target), dao = dao)

        orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
        // Deliver just below the threshold — tracker should be armed but not fired.
        orchestrator.onFramesDelivered(59_999L)

        testScheduler.advanceUntilIdle()

        // No nowPlaying or DB row yet — threshold not reached.
        assertEquals(0, target.nowPlayingCalls.size)
        assertEquals(0, dao.insertedRows.size)

        // Now cross the threshold.
        orchestrator.onFramesDelivered(1L)

        testScheduler.advanceUntilIdle()

        assertEquals(1, target.nowPlayingCalls.size)
        assertEquals(1, dao.insertedRows.size)
    }

    @Test
    fun `onFramesDelivered accumulates and fires callback at threshold — nowPlaying called and DB entry inserted`() =
        runTest {
            val target = FakeScrobbleTarget("lastfm")
            val dao = FakeScrobbleDao()
            var enqueueCount = 0
            val orchestrator = buildOrchestrator(
                targets = listOf(target),
                dao = dao,
                enqueueWork = { enqueueCount++ },
            )

            orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)

            // Accumulate in 1-second chunks to just below threshold (59 s).
            repeat(59) { orchestrator.onFramesDelivered(1_000L) }
            testScheduler.advanceUntilIdle()
            assertEquals(0, target.nowPlayingCalls.size)

            // One more second crosses 60 s threshold.
            orchestrator.onFramesDelivered(1_000L)
            testScheduler.advanceUntilIdle()

            assertEquals(1, target.nowPlayingCalls.size)
            assertEquals(validMeta, target.nowPlayingCalls[0])
            assertEquals(1, dao.insertedRows.size)
            assertEquals("lastfm", dao.insertedRows[0].serviceId)
            assertEquals(validMeta.artist, dao.insertedRows[0].artist)
            assertEquals(validMeta.trackTitle, dao.insertedRows[0].trackTitle)
            assertEquals(1, enqueueCount)
        }

    @Test
    fun `onTrackSessionEnded clears tracker — subsequent onFramesDelivered is a no-op`() =
        runTest {
            val target = FakeScrobbleTarget("lastfm")
            val dao = FakeScrobbleDao()
            val orchestrator = buildOrchestrator(targets = listOf(target), dao = dao)

            orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
            orchestrator.onFramesDelivered(30_000L) // below threshold

            orchestrator.onTrackSessionEnded()

            // Deliver threshold-crossing amount after session ended — must not fire.
            orchestrator.onFramesDelivered(60_000L)
            testScheduler.advanceUntilIdle()

            assertEquals(0, target.nowPlayingCalls.size)
            assertEquals(0, dao.insertedRows.size)
        }

    @Test
    fun `onSeek resets tracker accumulator — threshold not re-fired after seek then re-accumulate below threshold`() =
        runTest {
            val target = FakeScrobbleTarget("lastfm")
            val dao = FakeScrobbleDao()
            val orchestrator = buildOrchestrator(targets = listOf(target), dao = dao)

            // validMeta threshold = 60_000 ms.
            orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)

            // Accumulate 55 seconds — 5 short of threshold.
            orchestrator.onFramesDelivered(55_000L)

            // Seek resets the accumulator.
            orchestrator.onSeek()

            // Accumulate 55 seconds again — still 5 short of threshold from reset origin.
            orchestrator.onFramesDelivered(55_000L)
            testScheduler.advanceUntilIdle()

            assertEquals(0, target.nowPlayingCalls.size)
            assertEquals(0, dao.insertedRows.size)

            // Push past the new threshold to verify tracker is still operational.
            orchestrator.onFramesDelivered(5_001L)
            testScheduler.advanceUntilIdle()

            assertEquals(1, target.nowPlayingCalls.size)
        }

    @Test
    fun `null meta after valid session — tracker cleared, no crash`() = runTest {
        val target = FakeScrobbleTarget("lastfm")
        val dao = FakeScrobbleDao()
        val orchestrator = buildOrchestrator(targets = listOf(target), dao = dao)

        // Start a valid session, accumulate some time.
        orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
        orchestrator.onFramesDelivered(30_000L)

        // Next track has no metadata — clears the tracker.
        orchestrator.onTrackSessionStarted(meta = null, startedAt = startedAt)

        // Deliver far past any threshold — must not fire.
        orchestrator.onFramesDelivered(9_000_000L)
        testScheduler.advanceUntilIdle()

        assertEquals(0, target.nowPlayingCalls.size)
        assertEquals(0, dao.insertedRows.size)
    }

    @Test
    fun `multiple targets — each receives nowPlaying and a DB row on threshold`() = runTest {
        val targetA = FakeScrobbleTarget("lastfm")
        val targetB = FakeScrobbleTarget("listenbrainz")
        val dao = FakeScrobbleDao()
        val orchestrator = buildOrchestrator(targets = listOf(targetA, targetB), dao = dao)

        orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
        orchestrator.onFramesDelivered(60_000L) // exactly at threshold
        testScheduler.advanceUntilIdle()

        assertEquals(1, targetA.nowPlayingCalls.size)
        assertEquals(1, targetB.nowPlayingCalls.size)
        assertEquals(2, dao.insertedRows.size)
        assertTrue(dao.insertedRows.any { it.serviceId == "lastfm" })
        assertTrue(dao.insertedRows.any { it.serviceId == "listenbrainz" })
    }

    @Test
    fun `empty targets list — threshold fires enqueueWork but no DB rows or nowPlaying calls`() =
        runTest {
            val dao = FakeScrobbleDao()
            var enqueueCount = 0
            val orchestrator = buildOrchestrator(
                targets = emptyList(),
                dao = dao,
                enqueueWork = { enqueueCount++ },
            )

            orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
            orchestrator.onFramesDelivered(60_000L)
            testScheduler.advanceUntilIdle()

            assertEquals(0, dao.insertedRows.size)
            // enqueueWork still fires — the worker may drain any pre-existing queue entries.
            assertEquals(1, enqueueCount)
        }

    // -------------------------------------------------------------------------
    // Gate B deliverable 2: registerTarget/unregisterTarget
    // (Rite of the First Tongue — memory/proposed/campaign_rite_of_the_first_tongue.md §4)
    // -------------------------------------------------------------------------

    @Test
    fun `registerTarget makes a newly-added target receive the next threshold dispatch`() = runTest {
        val dao = FakeScrobbleDao()
        val orchestrator = buildOrchestrator(targets = emptyList(), dao = dao)
        val lateTarget = FakeScrobbleTarget("subsonic:server-1")

        orchestrator.registerTarget(lateTarget)

        orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
        orchestrator.onFramesDelivered(60_000L)
        testScheduler.advanceUntilIdle()

        assertEquals(1, lateTarget.nowPlayingCalls.size)
        assertEquals(1, dao.insertedRows.size)
        assertEquals("subsonic:server-1", dao.insertedRows[0].serviceId)
    }

    @Test
    fun `unregisterTarget removes a target from future dispatch`() = runTest {
        val dao = FakeScrobbleDao()
        val target = FakeScrobbleTarget("subsonic:server-1")
        val orchestrator = buildOrchestrator(targets = listOf(target), dao = dao)

        orchestrator.unregisterTarget("subsonic:server-1")

        orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
        orchestrator.onFramesDelivered(60_000L)
        testScheduler.advanceUntilIdle()

        assertEquals(0, target.nowPlayingCalls.size)
        assertEquals(0, dao.insertedRows.size)
    }

    @Test
    fun `isInterested false excludes a target from both the DAO insert and nowPlaying — mirrors isEnabled`() = runTest {
        val dao = FakeScrobbleDao()
        val uninterestedTarget = object : ScrobbleTarget {
            override val serviceId: String = "subsonic:server-1"
            val nowPlayingCalls = mutableListOf<ScrobbleMetadata>()
            override fun isEnabled(): Boolean = true
            override fun isInterested(meta: ScrobbleMetadata): Boolean = false
            override suspend fun nowPlaying(meta: ScrobbleMetadata) { nowPlayingCalls += meta }
        }
        val orchestrator = buildOrchestrator(targets = listOf(uninterestedTarget), dao = dao)

        orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
        orchestrator.onFramesDelivered(60_000L)
        testScheduler.advanceUntilIdle()

        assertEquals(0, uninterestedTarget.nowPlayingCalls.size)
        assertEquals(0, dao.insertedRows.size)
    }

    @Test
    fun `unregisterTarget for a serviceId with no matching target is a no-op`() = runTest {
        val dao = FakeScrobbleDao()
        val target = FakeScrobbleTarget("lastfm")
        val orchestrator = buildOrchestrator(targets = listOf(target), dao = dao)

        orchestrator.unregisterTarget("subsonic:no-such-server")

        orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
        orchestrator.onFramesDelivered(60_000L)
        testScheduler.advanceUntilIdle()

        assertEquals(1, target.nowPlayingCalls.size)
    }
}
