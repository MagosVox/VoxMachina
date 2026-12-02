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
 * Sanctum Stable-Anchor Recovery — Gate 1 WIRING seam proof (recompute-trigger union).
 *
 * See [StableAnchorRecoveryHappyPathWiringTest] KDoc for the wiring-gap rationale and
 * the one-test-per-class shape discipline this file follows.
 *
 * **Scenario:** post-restore, the library has re-scanned and `rebuildMemberships()` has
 * run, but NO new Sanctum event has fired. [SanctumViewModel.refrainState]'s recompute
 * ticker is unioned with `logicalSongDao.membershipCountFlow()` (campaign doc §4) so the
 * Refrain resolves without waiting for a fresh write — this test drives the underlying
 * [SanctumViewModel.computeSongRefrainForTest] body directly (the wiring under test is
 * the DAO batched-join resolution, which does not depend on `StateFlow` collection
 * timing; the ticker-union itself is a `combine()` wiring visible by inspection at
 * [SanctumViewModel.refrainState]'s declaration site).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StableAnchorRecoveryPostRestoreTriggerWiringTest {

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
    fun `post-restore membership rebuild resolves refrainState without a new Sanctum event`() = runBlocking(Dispatchers.IO) {
        val title = "Puente"
        val artist = "Gustavo Cerati"
        val fp = computeFingerprint(song(1L, title, artist))

        // Seed the Sanctum event FIRST (simulating a restored archive) — no library row,
        // no membership yet. This is the "restore landed, library not yet re-scanned" instant.
        val dao = db.sanctumEventDao()
        dao.insert(wholeTrack(1_000L, songId = 999L, fingerprint = fp)) // stale stamped songId
        dao.insert(wholeTrack(2_000L, songId = 999L, fingerprint = fp))
        dao.insert(wholeTrack(3_000L, songId = 999L, fingerprint = fp))

        // NOW the library re-scans on the new device and rebuilds membership — this is the
        // ONLY signal that fires (no new sanctum_events row).
        db.songDao().upsert(listOf(song(1L, title, artist)))
        db.logicalSongDao().rebuildMemberships()

        val vm = SanctumViewModel(RuntimeEnvironment.getApplication())
        val trackWorkNames = vm.computeSongRefrainForTest()

        assertTrue(
            "Post-restore membership rebuild (no new Sanctum event) must resolve the " +
                "fingerprint to the CURRENT songId's title/artist — got $trackWorkNames",
            trackWorkNames.any { it == "$title — $artist" },
        )
    }
}
