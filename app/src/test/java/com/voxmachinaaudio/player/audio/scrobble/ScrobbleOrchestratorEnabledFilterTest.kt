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
 * Tests for the enabled-flag pre-filter added in Gate 2 (G2.3) of the
 * Rite of the Voiced Attestation.
 *
 * Covers acceptance criteria A7 and A8.
 *
 * Rite of the Voiced Attestation — Gate 2.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScrobbleOrchestratorEnabledFilterTest {

    // -------------------------------------------------------------------------
    // Test doubles
    // -------------------------------------------------------------------------

    private class FakeScrobbleTarget(
        override val serviceId: String,
        private val enabled: Boolean,
    ) : ScrobbleTarget {
        val nowPlayingCalls = mutableListOf<ScrobbleMetadata>()

        override fun isEnabled(): Boolean = enabled

        override suspend fun nowPlaying(meta: ScrobbleMetadata) {
            nowPlayingCalls += meta
        }
    }

    private class FakeScrobbleDao : ScrobbleDao {
        val insertedRows = mutableListOf<PendingScrobbleEntity>()

        override suspend fun insert(entry: PendingScrobbleEntity) { insertedRows += entry }
        override suspend fun deleteById(id: Long) = Unit
        override suspend fun getAll(): List<PendingScrobbleEntity> = emptyList()
        override suspend fun getByServiceId(serviceId: String): List<PendingScrobbleEntity> = emptyList()
        override suspend fun markDeadLettered(id: Long, deadLetteredAtMs: Long) = Unit
        override suspend fun getDeadLettered(): List<PendingScrobbleEntity> = emptyList()
        // Rite of the Walked Seam, Gate 4, P1-10 (NT-I13): test double for the new reKeyService member.
        override suspend fun reKeyService(oldServiceId: String, newServiceId: String): Int = 0
    }

    private val validMeta = ScrobbleMetadata(
        artist = "Artist",
        trackTitle = "Track",
        album = "Album",
        albumArtist = null,
        durationMs = 120_000L,
        trackNumber = null,
    )

    private val startedAt: Instant = Instant.ofEpochMilli(1_000_000L)

    private fun TestScope.buildOrchestrator(
        targets: List<ScrobbleTarget>,
        dao: ScrobbleDao = FakeScrobbleDao(),
    ): ScrobbleOrchestrator = ScrobbleOrchestrator(
        targets = targets,
        scrobbleDao = dao,
        scope = this,
        enqueueWork = {},
        ioDispatcher = UnconfinedTestDispatcher(testScheduler),
    )

    // -------------------------------------------------------------------------
    // A7: disabled target receives no DAO row and no nowPlaying call
    // -------------------------------------------------------------------------

    /**
     * **TA1 — What this tests:**
     * [ScrobbleOrchestrator.dispatchThresholdReached] pre-filters its targets via
     * [ScrobbleTarget.isEnabled] BEFORE the DAO insert loop and the nowPlaying loop.
     * A target with `isEnabled() == false` receives neither a [ScrobbleDao.insert]
     * call nor a [ScrobbleTarget.nowPlaying] call when the threshold is crossed.
     *
     * **TA2 — User-observable behavior protected:**
     * "Toggling off stops scrobbling — no rows accumulate while disabled, no Now Playing
     * requests fire." Charter §I.2: policy (the persisted toggle) precedes runtime.
     *
     * **TA3 — Preserved semantics:**
     * [enginseer_compact_iii.md] Standing Law XXVI (Listener-Field Assigner Invariant —
     * Rite of the Voiced Attestation, Gate 2); charter.§I.2 Policy precedes runtime.
     */
    @Test
    fun `A7 — disabled target receives no DAO insert and no nowPlaying call on threshold`() =
        runTest {
            val disabledTarget = FakeScrobbleTarget("lastfm", enabled = false)
            val dao = FakeScrobbleDao()
            val orchestrator = buildOrchestrator(targets = listOf(disabledTarget), dao = dao)

            orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
            orchestrator.onFramesDelivered(60_000L) // cross threshold
            testScheduler.advanceUntilIdle()

            assertEquals(
                "Disabled target must not receive a DAO insert",
                0, dao.insertedRows.size,
            )
            assertEquals(
                "Disabled target must not receive a nowPlaying call",
                0, disabledTarget.nowPlayingCalls.size,
            )
        }

    // -------------------------------------------------------------------------
    // A8: one enabled, one disabled — only enabled receives row + nowPlaying
    // -------------------------------------------------------------------------

    /**
     * **TA1 — What this tests:**
     * When Last.fm is enabled and ListenBrainz is disabled, the orchestrator's
     * per-target enabled filter is applied independently: only the enabled target
     * receives a DAO row and a nowPlaying call.
     *
     * **TA2 — User-observable behavior protected:**
     * "Per-service toggle granularity is honored — disabling one service does not
     * affect the other."
     *
     * **TA3 — Preserved semantics:**
     * charter.§I.2 Policy precedes runtime. The per-service toggle is policy; each
     * service's runtime path is gated on its own policy state.
     */
    @Test
    fun `A8 — one service enabled one disabled — only enabled service receives row and nowPlaying`() =
        runTest {
            val lastFmTarget = FakeScrobbleTarget("lastfm", enabled = true)
            val listenBrainzTarget = FakeScrobbleTarget("listenbrainz", enabled = false)
            val dao = FakeScrobbleDao()
            val orchestrator = buildOrchestrator(
                targets = listOf(lastFmTarget, listenBrainzTarget),
                dao = dao,
            )

            orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
            orchestrator.onFramesDelivered(60_000L)
            testScheduler.advanceUntilIdle()

            assertEquals(
                "Only one DAO row should be inserted (Last.fm only)",
                1, dao.insertedRows.size,
            )
            assertEquals(
                "The inserted row must be for Last.fm",
                "lastfm", dao.insertedRows[0].serviceId,
            )
            assertEquals(
                "Last.fm target must receive exactly one nowPlaying call",
                1, lastFmTarget.nowPlayingCalls.size,
            )
            assertEquals(
                "ListenBrainz target must receive no nowPlaying call",
                0, listenBrainzTarget.nowPlayingCalls.size,
            )
        }

    /**
     * Symmetric case: ListenBrainz enabled, Last.fm disabled.
     *
     * **TA1:** Orchestrator filter is symmetric — the enabled check is per-target,
     * not hardcoded to a particular service.
     *
     * **TA2:** Same as A8: per-service toggle granularity.
     *
     * **TA3:** charter.§I.2.
     */
    @Test
    fun `A8 symmetric — listenbrainz enabled lastfm disabled — only listenbrainz receives row and nowPlaying`() =
        runTest {
            val lastFmTarget = FakeScrobbleTarget("lastfm", enabled = false)
            val listenBrainzTarget = FakeScrobbleTarget("listenbrainz", enabled = true)
            val dao = FakeScrobbleDao()
            val orchestrator = buildOrchestrator(
                targets = listOf(lastFmTarget, listenBrainzTarget),
                dao = dao,
            )

            orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
            orchestrator.onFramesDelivered(60_000L)
            testScheduler.advanceUntilIdle()

            assertEquals(1, dao.insertedRows.size)
            assertEquals("listenbrainz", dao.insertedRows[0].serviceId)
            assertEquals(0, lastFmTarget.nowPlayingCalls.size)
            assertEquals(1, listenBrainzTarget.nowPlayingCalls.size)
        }

    /**
     * **TA1:** When both services are disabled, zero rows are inserted and zero
     * nowPlaying calls are made — `enqueueWork` is still called (the worker may drain
     * pre-existing rows from before the disable).
     *
     * **TA2:** "Toggling both services off stops all scrobbling."
     *
     * **TA3:** charter.§I.2.
     */
    @Test
    fun `A7 extended — both targets disabled — no rows inserted no nowPlaying calls`() =
        runTest {
            val lastFmTarget = FakeScrobbleTarget("lastfm", enabled = false)
            val listenBrainzTarget = FakeScrobbleTarget("listenbrainz", enabled = false)
            val dao = FakeScrobbleDao()
            var enqueueCount = 0
            val orchestrator = ScrobbleOrchestrator(
                targets = listOf(lastFmTarget, listenBrainzTarget),
                scrobbleDao = dao,
                scope = this,
                enqueueWork = { enqueueCount++ },
                ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            )

            orchestrator.onTrackSessionStarted(meta = validMeta, startedAt = startedAt)
            orchestrator.onFramesDelivered(60_000L)
            testScheduler.advanceUntilIdle()

            assertEquals(0, dao.insertedRows.size)
            assertEquals(0, lastFmTarget.nowPlayingCalls.size)
            assertEquals(0, listenBrainzTarget.nowPlayingCalls.size)
            // enqueueWork fires regardless — the worker may have pre-existing rows to drain.
            assertEquals(1, enqueueCount)
        }
}
