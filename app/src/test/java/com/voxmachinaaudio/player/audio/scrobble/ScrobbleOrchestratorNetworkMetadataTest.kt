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
import org.junit.Test
import java.time.Instant

/**
 * End-to-orchestrator acceptance of NETWORK-track scrobble metadata — SNC
 * Resurrection II Gate 5 build item 3.
 *
 * Before the unwall, `NetworkExtensions.toPlaybackRequest` forced
 * `scrobbleMetadata = null`, so [ScrobbleOrchestrator.onTrackSessionStarted]
 * bailed for every network session. These tests prove the DIDL-built metadata
 * ([ScrobbleMetadata.fromDidl]) is ACCEPTED by the orchestrator's admission
 * gate — a tracker is armed, and delivered playback past the threshold
 * produces DAO rows and a Now Playing call — including the duration-absent
 * case, which arms the 4-minute arm rather than bailing.
 *
 * Same pure-JVM harness as [ScrobbleOrchestratorTest] ([TestScope] +
 * [UnconfinedTestDispatcher] as the injected IO dispatcher).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScrobbleOrchestratorNetworkMetadataTest {

    private class FakeScrobbleTarget(
        override val serviceId: String,
    ) : ScrobbleTarget {
        val nowPlayingCalls = mutableListOf<ScrobbleMetadata>()
        override fun isEnabled(): Boolean = true
        override suspend fun nowPlaying(meta: ScrobbleMetadata) {
            nowPlayingCalls += meta
        }
    }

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

    private val startedAt: Instant = Instant.ofEpochMilli(1_000_000L)

    private fun TestScope.buildOrchestrator(
        target: FakeScrobbleTarget,
        dao: FakeScrobbleDao,
    ): ScrobbleOrchestrator = ScrobbleOrchestrator(
        targets = listOf(target),
        scrobbleDao = dao,
        scope = this,
        enqueueWork = {},
        ioDispatcher = UnconfinedTestDispatcher(testScheduler),
    )

    @Test
    fun `DIDL-built network metadata is accepted — tracker armed, threshold fires row and now playing`() =
        runTest {
            val target = FakeScrobbleTarget("lastfm")
            val dao = FakeScrobbleDao()
            val orchestrator = buildOrchestrator(target, dao)

            val networkMeta = ScrobbleMetadata.fromDidl(
                title = "Aria in D Minor",
                artist = "Johann Sebastian Bach",
                album = "Goldberg Variations",
                durationMs = 240_000L, // threshold = 120_000 ms
            )

            orchestrator.onTrackSessionStarted(meta = networkMeta, startedAt = startedAt)
            orchestrator.onFramesDelivered(120_000L)
            testScheduler.advanceUntilIdle()

            assertEquals(
                "onTrackSessionStarted must no longer bail on network metadata — " +
                    "the threshold crossing must persist exactly one pending row",
                1,
                dao.insertedRows.size,
            )
            assertEquals(1, target.nowPlayingCalls.size)
            assertEquals("Johann Sebastian Bach", target.nowPlayingCalls.single().artist)
            assertEquals("Aria in D Minor", target.nowPlayingCalls.single().trackTitle)
        }

    @Test
    fun `duration-absent network metadata arms the 4-minute arm instead of bailing`() =
        runTest {
            val target = FakeScrobbleTarget("listenbrainz")
            val dao = FakeScrobbleDao()
            val orchestrator = buildOrchestrator(target, dao)

            val meta = ScrobbleMetadata.fromDidl(
                title = "Untimed Stream",
                artist = "Some Artist",
                album = null,
                durationMs = null, // → durationMs = 0 → fixed 240_000 ms arm
            )

            orchestrator.onTrackSessionStarted(meta = meta, startedAt = startedAt)
            orchestrator.onFramesDelivered(239_999L)
            testScheduler.advanceUntilIdle()
            assertEquals("below the 4-minute arm — nothing fires", 0, dao.insertedRows.size)

            orchestrator.onFramesDelivered(1L)
            testScheduler.advanceUntilIdle()
            assertEquals("crossing 240s of delivered playback scrobbles", 1, dao.insertedRows.size)
            assertEquals(1, target.nowPlayingCalls.size)
        }

    @Test
    fun `DIDL-sparse mapping result null still yields no scrobble — local-track semantics unchanged`() =
        runTest {
            val target = FakeScrobbleTarget("lastfm")
            val dao = FakeScrobbleDao()
            val orchestrator = buildOrchestrator(target, dao)

            // fromDidl on an artist-less item returns null; the orchestrator's
            // existing null-admission path (shared with the file picker) holds.
            val meta = ScrobbleMetadata.fromDidl(
                title = "Orphan Stream",
                artist = null,
                album = null,
                durationMs = 100_000L,
            )
            orchestrator.onTrackSessionStarted(meta = meta, startedAt = startedAt)
            orchestrator.onFramesDelivered(9_000_000L)
            testScheduler.advanceUntilIdle()

            assertEquals(0, dao.insertedRows.size)
            assertEquals(0, target.nowPlayingCalls.size)
        }
}
