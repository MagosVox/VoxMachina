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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import com.voxmachinaaudio.player.data.dedup.computeFingerprint
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Sanctum Stable-Anchor Recovery — Gate 1 WIRING seam proof (happy path).
 *
 * **The gap this closes.** [resolveSongRefrainGroups] is unit-proven in isolation
 * ([StableAnchorRecoveryResolveSongRefrainGroupsTest]), but that test hand-constructs
 * candidate rows — it does not drive the batched-SQL DAO queries
 * ([com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.allSongFingerprintGroups],
 * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.songFingerprintRecencyCandidates])
 * or the live-join render step. This drives the REAL
 * [SanctumViewModel.computeSongRefrainForTest] (the same body
 * [SanctumViewModel.refrainState] consumes) against a real Room DB, mirroring the album
 * axis's [ReunifiedAnnalRefrainRecoveryWiringTest] precedent — including its ONE-test-
 * per-class shape (the process-singleton [AppDatabase] / `SanctumWriter` pair does not
 * tolerate multiple [SanctumViewModel] constructions safely across `@Test` methods
 * sharing one Robolectric-hosted JVM; splitting into single-test classes matches the
 * precedent and avoids a cold-isolation connection-pool race the Fabricator hit when
 * this was drafted as one multi-method class).
 *
 * **Scenario:** one stamped fingerprint, one matching `logical_song`, one member,
 * resolves through the full chain to a rendered "$title — $artist" work name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StableAnchorRecoveryHappyPathWiringTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() = runBlocking {
        // a class earlier in this fork may have left the singleton open
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        withContext(Dispatchers.IO) { db.clearAllTables() }
    }

    @After
    fun tearDown() = runBlocking {
        withContext(Dispatchers.IO) { db.clearAllTables() }
        // Cross-class Robolectric harness discipline — see SanctumWriter.resetForTest KDoc.
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
    }

    private fun song(id: Long, title: String, artist: String, durationMs: Long = 180_000L) = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = "Some Album",
        albumId = 1L,
        durationMs = durationMs,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/music",
        fileName = "track$id.flac",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        dateModified = 1000L,
        sourceType = SongEntity.SOURCE_FILESYSTEM,
        albumArtist = artist,
        lastEnrichedDateModified = null,
        albumMedia = null,
    )

    private fun wholeTrack(startTs: Long, songId: Long?, fingerprint: String?) = SanctumEventEntity(
        startTs = startTs,
        endTs = startTs + 180_000L,
        dayKey = "2026-07-04",
        axis = "session",
        value = "whole_track",
        intValue = null,
        songId = songId,
        albumId = null,
        artistId = null,
        deviceKey = null,
        localHour = 12,
        songFingerprint = fingerprint,
    )

    @Test
    fun `happy path — stamped fingerprint resolves to rendered work name`() = runBlocking(Dispatchers.IO) {
        val title = "Echoes"
        val artist = "Pink Floyd"
        val fp = computeFingerprint(song(1L, title, artist))

        db.songDao().upsert(listOf(song(1L, title, artist)))
        db.logicalSongDao().rebuildMemberships()

        val dao = db.sanctumEventDao()
        dao.insert(wholeTrack(1_000L, songId = 1L, fingerprint = fp))
        dao.insert(wholeTrack(2_000L, songId = 1L, fingerprint = fp))
        dao.insert(wholeTrack(3_000L, songId = 1L, fingerprint = fp))

        val vm = SanctumViewModel(RuntimeEnvironment.getApplication())
        val trackWorkNames = vm.computeSongRefrainForTest()

        assertTrue(
            "Expected the stamped fingerprint to resolve to '$title — $artist'; got $trackWorkNames",
            trackWorkNames.any { it == "$title — $artist" },
        )
    }
}
