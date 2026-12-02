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

import com.voxmachinaaudio.player.data.FilesystemScanPolicy
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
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
 * P0-B WIRING seam proof — Rite of the Reunified Annal (Logis P0-B: the load-bearing test).
 *
 * **The gap this closes.** The pure [mergeAlbumRefrainGroups] / [parseOsAlbumArtId] /
 * [renderStoredAlbumRefrainName] functions are unit-proven in isolation, but NO test drove
 * the WIRING that assembles them inside the ViewModel:
 *
 * ```
 *   songDao.albumArtUriToAlbumId()      // live osId → current-synthetic map build
 *     → mergeAlbumRefrainGroups(...)    // remap POSITIVE frozen OS id → current synthetic
 *     → songDao.findFirstSongByAlbumId(m.effectiveId)   // live-join RECOVERY (historical-only)
 *     → RefrainState.Ready.albumWorkNames
 * ```
 *
 * A revert of `m.effectiveId` back to `m.id` (the ORIGINAL P0-B bug shape) COMPILES and
 * passes every existing pure test, yet silently breaks historical recovery — the live-join
 * would run against the frozen POSITIVE OS id, which no live song carries post-re-key, so
 * the name never resolves and the album orphans. This test drives the REAL
 * [SanctumViewModel.computeAlbumRefrainForTest] (the same body [SanctumViewModel.refrainState]
 * consumes) against a real Room DB and asserts the recovered album NAME appears — so an
 * `effectiveId → id` revert turns it RED. (Revert-bite confirmed by the Fabricator during
 * the rite: temporarily reverting `m.effectiveId` to `m.id` in `computeAlbumRefrain` makes
 * this test fail; restoring makes it pass.)
 *
 * **Scenario.** One live MediaStore song whose `albumArtUri` encodes OS id N and whose
 * CURRENT `albumId` is the NEGATIVE synthetic hash (post-G2 re-key). A HISTORICAL
 * `sanctum_events` `whole_track` group frozen on the POSITIVE OS id N, with NULL stored
 * display (pre-G3 shape) and NO forward-stamped rows. Recovery MUST remap +N → the negative
 * synthetic, then live-join that synthetic id to recover the album name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReunifiedAnnalRefrainRecoveryWiringTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() = runBlocking {
        // a class earlier in this fork may have left the singleton open
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        // The ViewModel reads through AppDatabase.getInstance(application); obtain that same
        // singleton here so seeds are visible to the VM. Clear any residue from a prior test
        // sharing the JVM-persistent on-disk instance. The production singleton is built
        // WITHOUT allowMainThreadQueries, so DB access must run off Robolectric's main thread.
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        withContext(Dispatchers.IO) { db.clearAllTables() }
    }

    @After
    fun tearDown() = runBlocking {
        withContext(Dispatchers.IO) { db.clearAllTables() }
        // Cross-class Robolectric harness discipline (Sanctum Stable-Anchor Recovery
        // Gate 1 finding) — see SanctumWriter.resetForTest KDoc.
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
    }

    private fun song(
        id: Long,
        album: String,
        artist: String,
        albumId: Long,
        albumArtUri: String?,
    ) = SongEntity(
        id = id,
        title = "Track $id",
        artist = artist,
        album = album,
        albumId = albumId,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = albumArtUri,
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

    private fun historicalWholeTrack(startTs: Long, positiveOsAlbumId: Long) = SanctumEventEntity(
        startTs = startTs,
        endTs = startTs + 180_000L,
        dayKey = "2026-05-25",
        axis = "session",
        value = "whole_track",
        intValue = null,
        songId = null,
        albumId = positiveOsAlbumId,
        artistId = null,
        deviceKey = null,
        localHour = 12,
        // Pre-G3 historical shape: NO forward-denormalized display stamp.
        albumDisplayName = null,
        albumDisplayArtist = null,
    )

    @Test
    fun `historical positive-OS group is remapped and its album name recovered via live-join`() = runBlocking(Dispatchers.IO) {
        val osId = 4242L
        val albumName = "Bocanada"
        val artist = "Gustavo Cerati"
        // The current (post-re-key) synthetic id is NEGATIVE (fnv1aNegative always is).
        val currentSyntheticId = FilesystemScanPolicy.syntheticAlbumId(albumName, artist)
        assertTrue("Precondition: synthetic album id is negative", currentSyntheticId < 0L)

        val songDao = db.songDao()
        val sanctumEventDao = db.sanctumEventDao()

        // Live MediaStore row: albumArtUri carries the OS id; albumId now the negative synthetic.
        songDao.upsert(
            listOf(
                song(
                    id = 1L,
                    album = albumName,
                    artist = artist,
                    albumId = currentSyntheticId,
                    albumArtUri = "content://media/external/audio/albumart/$osId",
                )
            )
        )

        // Historical whole_track group frozen on the POSITIVE OS id, no forward stamp.
        // Three rows clear REFRAIN_FLOOR (3) so the merged group is not floored out.
        sanctumEventDao.insert(historicalWholeTrack(1_000L, positiveOsAlbumId = osId))
        sanctumEventDao.insert(historicalWholeTrack(2_000L, positiveOsAlbumId = osId))
        sanctumEventDao.insert(historicalWholeTrack(3_000L, positiveOsAlbumId = osId))

        // Build the REAL ViewModel (reads the same singleton DB) and invoke the real seam.
        val vm = SanctumViewModel(RuntimeEnvironment.getApplication())
        val albumWorkNames = vm.computeAlbumRefrainForTest()

        assertTrue(
            "Historical positive-OS group must be remapped to the current synthetic id and " +
                "its album name RECOVERED via live-join findFirstSongByAlbumId(effectiveId). " +
                "An effectiveId→id revert breaks this (live-join runs against the orphaned " +
                "positive OS id → no name). got=$albumWorkNames",
            albumWorkNames.any { it.startsWith(albumName) && it.contains(artist) },
        )
    }
}
