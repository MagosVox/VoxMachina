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
import com.voxmachinaaudio.player.data.db.SongSplitOverrideEntity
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
 * Sanctum Stable-Anchor Recovery — Gate 1 WIRING seam proof (drop-on-split, the
 * LOAD-BEARING ambiguity assertion of the gate).
 *
 * See [StableAnchorRecoveryHappyPathWiringTest] KDoc for the wiring-gap rationale and
 * the one-test-per-class shape discipline this file follows.
 *
 * **Scenario:** two physical songs share identical fingerprint components, but one is
 * split into its own singleton `logical_song` group via `SongSplitOverrideEntity`
 * (the listener-split cohort). `rebuildMemberships()` then produces TWO `logical_song`
 * rows sharing one fingerprint. The resolver must DROP the fingerprint entirely — never
 * re-merge what the listener sundered, never guess which split group the historical
 * plays belong to.
 *
 * **Negative-control discipline:** this is the assertion the campaign brief mandates a
 * negative-control spot-check on. Reverting [resolveSongRefrainGroups]'s
 * `matchCount != 1` guard (e.g., to accept any matchCount, "pick first") makes THIS
 * wiring test's `StableAnchorRecoveryResolveSongRefrainGroupsTest#ambiguousFingerprint_matchesTwoLogicalSongs_drops`
 * sibling fail — confirmed by the Fabricator during this rite (see gate report).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StableAnchorRecoveryDropOnSplitWiringTest {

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
    fun `fingerprint matching two logical_song rows drops end-to-end`() = runBlocking(Dispatchers.IO) {
        val title = "Same Title"
        val artist = "Same Artist"
        val durationMs = 180_000L

        // Two physical songs with the IDENTICAL fingerprint components.
        db.songDao().upsert(
            listOf(
                song(1L, title, artist, durationMs),
                song(2L, title, artist, durationMs),
            )
        )
        // Split song 2 into its own singleton group via the split-override path, so
        // rebuildMemberships produces TWO logical_song rows sharing one fingerprint.
        db.logicalSongDao().insertSplitOverride(SongSplitOverrideEntity(songId = 2L))
        db.logicalSongDao().rebuildMemberships()

        val fp = computeFingerprint(song(1L, title, artist, durationMs))
        val dao = db.sanctumEventDao()
        dao.insert(wholeTrack(1_000L, songId = 1L, fingerprint = fp))
        dao.insert(wholeTrack(2_000L, songId = 1L, fingerprint = fp))
        dao.insert(wholeTrack(3_000L, songId = 1L, fingerprint = fp))

        val vm = SanctumViewModel(RuntimeEnvironment.getApplication())
        val trackWorkNames = vm.computeSongRefrainForTest()

        assertTrue(
            "A fingerprint matching TWO logical_song rows (listener-split cohort) must be " +
                "DROPPED, never resolved — got $trackWorkNames",
            trackWorkNames.none { it == "$title — $artist" },
        )
    }
}
