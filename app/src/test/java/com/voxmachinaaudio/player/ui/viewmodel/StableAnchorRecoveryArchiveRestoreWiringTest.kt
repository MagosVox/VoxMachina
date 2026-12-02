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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Sanctum Stable-Anchor Recovery — Gate 1 WIRING seam proof (archive-restore /
 * cross-device re-key scenario — the headline scenario Gate 1 exists to recover).
 *
 * See [StableAnchorRecoveryHappyPathWiringTest] KDoc for the wiring-gap rationale and
 * the one-test-per-class shape discipline this file follows.
 *
 * **Scenario.** Simulates a `.vox-annal` restore onto a NEW device: the stamped
 * `songFingerprint` survives (deterministic function of text), but the stamped `songId` (999L
 * below) does NOT exist on the new device — MediaStore reassigned every `_ID`. After
 * the new device's library scan runs and `rebuildMemberships()` completes, the resolver
 * must recover the CURRENT songId (1L) via the fingerprint match, never the stale
 * stamped songId.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StableAnchorRecoveryArchiveRestoreWiringTest {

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
    fun `archive restore onto new device resolves current re-keyed songId via fingerprint`() = runBlocking(Dispatchers.IO) {
        val title = "Bocanada"
        val artist = "Gustavo Cerati"
        val fp = computeFingerprint(song(1L, title, artist))

        // Historical event stamped on the OLD device: songId 999 (does not exist here).
        val dao = db.sanctumEventDao()
        dao.insert(wholeTrack(1_000L, songId = 999L, fingerprint = fp))
        dao.insert(wholeTrack(2_000L, songId = 999L, fingerprint = fp))
        dao.insert(wholeTrack(3_000L, songId = 999L, fingerprint = fp))

        // NEW device: MediaStore re-scans and assigns a DIFFERENT current songId (1L).
        db.songDao().upsert(listOf(song(1L, title, artist)))
        db.logicalSongDao().rebuildMemberships()

        val vm = SanctumViewModel(RuntimeEnvironment.getApplication())
        val trackWorkNames = vm.computeSongRefrainForTest()

        assertTrue(
            "Archive-restore-onto-new-device must resolve via songFingerprint to the " +
                "CURRENT re-keyed songId (1L, '$title — $artist'), never the stale stamped " +
                "songId (999L, which does not exist on this device) — got $trackWorkNames",
            trackWorkNames.any { it == "$title — $artist" },
        )

        // Confirm the stale songId truly does not resolve (sanity: findSongById(999) is null).
        assertNull(db.songDao().findSongById(999L))
    }
}
