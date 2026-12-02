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

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [BackfillOrderingInputAssembler] — Rite of the Unbidden Level, Gate 5.
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.2, §13 G3
 * CARRIED (a), G5.
 *
 * Proves the G5 live-wiring gap the campaign doc names: real Sanctum-seeded
 * play history + a real in-memory Room database → real
 * [BackfillOrderingCascade] tier promotion — the exact upgrader-cohort
 * criterion (§16) unsatisfiable at G3's dormant-empty-input state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillOrderingInputAssemblerTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun song(
        id: Long,
        albumId: Long = 0L,
        artist: String = "Artist $id",
        canonicalLocation: String = "/storage/x/$id",
    ): SongEntity = SongEntity(
        id = id,
        title = "Title $id",
        artist = artist,
        album = "Album",
        albumId = albumId,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        // Distinct per-id fileName — SongEntity carries a UNIQUE index on
        // (canonicalLocation, fileName); the folder-sibling test deliberately
        // shares canonicalLocation across songs, so fileName must differ per
        // row or the second upsert violates the unique constraint.
        fileName = "track$id.flac",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
    )

    private fun wholeTrackPlay(songId: Long, startTs: Long): SanctumEventEntity = SanctumEventEntity(
        startTs = startTs,
        endTs = startTs + 200_000L,
        dayKey = "2026-07-07",
        axis = "session",
        value = "whole_track",
        songId = songId,
        localHour = 12,
    )

    @Test
    fun `assemblePlayedNeighborhood resolves album siblings of a recently-played track`() = runBlocking {
        // songId=1 (albumId=10) was just played; songId=2 shares its album;
        // songId=3 does not. Only songId=2 should be promoted as an album sibling.
        db.songDao().upsert(
            listOf(
                song(1L, albumId = 10L),
                song(2L, albumId = 10L),
                song(3L, albumId = 20L),
            ),
        )
        db.sanctumEventDao().insertAll(listOf(wholeTrackPlay(songId = 1L, startTs = 1_000L)))

        val inputs = BackfillOrderingInputAssembler.assemblePlayedNeighborhood(
            songDao = db.songDao(),
            sanctumEventDao = db.sanctumEventDao(),
        )

        assertTrue("album siblings must include songId=1 (the played track itself, same albumId)", 1L in inputs.albumSiblingSongIds)
        assertTrue("album siblings must include songId=2 (shares albumId=10)", 2L in inputs.albumSiblingSongIds)
        assertTrue("songId=3 (different album) must NOT be promoted as an album sibling", 3L !in inputs.albumSiblingSongIds)
    }

    @Test
    fun `assemblePlayedNeighborhood resolves artist siblings case-and-whitespace-insensitively`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, artist = "  Radiohead "),
                song(2L, artist = "radiohead"),
                song(3L, artist = "Someone Else"),
            ),
        )
        db.sanctumEventDao().insertAll(listOf(wholeTrackPlay(songId = 1L, startTs = 1_000L)))

        val inputs = BackfillOrderingInputAssembler.assemblePlayedNeighborhood(
            songDao = db.songDao(),
            sanctumEventDao = db.sanctumEventDao(),
        )

        assertTrue("case/whitespace-folded artist match must be promoted", 2L in inputs.artistSiblingSongIds)
        assertTrue("a different artist must not be promoted", 3L !in inputs.artistSiblingSongIds)
    }

    @Test
    fun `assemblePlayedNeighborhood resolves folder siblings by canonicalLocation`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, canonicalLocation = "/music/albumFolder"),
                song(2L, canonicalLocation = "/music/albumFolder"),
                song(3L, canonicalLocation = "/music/otherFolder"),
            ),
        )
        db.sanctumEventDao().insertAll(listOf(wholeTrackPlay(songId = 1L, startTs = 1_000L)))

        val inputs = BackfillOrderingInputAssembler.assemblePlayedNeighborhood(
            songDao = db.songDao(),
            sanctumEventDao = db.sanctumEventDao(),
        )

        assertTrue(2L in inputs.folderSiblingSongIds)
        assertTrue(3L !in inputs.folderSiblingSongIds)
    }

    @Test
    fun `a deleted-since-play songId is silently skipped, not an error`() = runBlocking {
        // songId=99 was played but no longer exists in the live library.
        db.sanctumEventDao().insertAll(listOf(wholeTrackPlay(songId = 99L, startTs = 1_000L)))

        val inputs = BackfillOrderingInputAssembler.assemblePlayedNeighborhood(
            songDao = db.songDao(),
            sanctumEventDao = db.sanctumEventDao(),
        )

        assertEquals(emptyList<Long>(), inputs.albumSiblingSongIds)
        assertEquals(emptyList<Long>(), inputs.artistSiblingSongIds)
        assertEquals(emptyList<Long>(), inputs.folderSiblingSongIds)
    }

    @Test
    fun `assembleSanctumHotSet orders by play count descending, empty for a fresh install`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        // songId=2 played 3 times, songId=1 played once.
        db.sanctumEventDao().insertAll(
            listOf(
                wholeTrackPlay(songId = 1L, startTs = 1_000L),
                wholeTrackPlay(songId = 2L, startTs = 2_000L),
                wholeTrackPlay(songId = 2L, startTs = 3_000L),
                wholeTrackPlay(songId = 2L, startTs = 4_000L),
            ),
        )

        val hotSet = BackfillOrderingInputAssembler.assembleSanctumHotSet(sanctumEventDao = db.sanctumEventDao())
        assertEquals(listOf(2L, 1L), hotSet.orderedSongIds)
    }

    @Test
    fun `assembleSanctumHotSet is empty for a fresh install with no listening history`() = runBlocking {
        val hotSet = BackfillOrderingInputAssembler.assembleSanctumHotSet(sanctumEventDao = db.sanctumEventDao())
        assertEquals(emptyList<Long>(), hotSet.orderedSongIds)
    }

    // =========================================================================
    // End-to-end proof: real assembler output actually reorders
    // BackfillOrderingCascade.order's result — the upgrader-cohort criterion
    // (§16) this whole gap exists to satisfy.
    // =========================================================================

    @Test
    fun `assembled played-neighborhood inputs actually promote a sibling ahead of an unrelated cheapest-first candidate`() = runBlocking {
        // songId=1 was just played (album=10). songId=2 shares its album — should
        // be promoted to PLAYED_NEIGHBORHOOD even though it is NOT the cheapest
        // candidate (higher bit depth/sample rate would otherwise sort it later).
        db.songDao().upsert(
            listOf(
                song(1L, albumId = 10L),
                song(2L, albumId = 10L).copy(bitDepth = 24, sampleRate = 192_000),
                song(3L, albumId = 20L), // unrelated, cheap, no promotion signal
            ),
        )
        db.sanctumEventDao().insertAll(listOf(wholeTrackPlay(songId = 1L, startTs = 1_000L)))

        val playedNeighborhood = BackfillOrderingInputAssembler.assemblePlayedNeighborhood(
            songDao = db.songDao(),
            sanctumEventDao = db.sanctumEventDao(),
        )
        val candidates = db.songDao().backfillCandidates()
        val ordered = BackfillOrderingCascade.order(
            candidates = candidates,
            playedNeighborhood = playedNeighborhood,
            sanctumHotSet = BackfillOrderingCascade.SanctumHotSetInputs(),
        )

        val songId2Entry = ordered.first { it.songId == 2L }
        assertEquals(
            "the real assembled input must promote songId=2 to PLAYED_NEIGHBORHOOD despite its higher decode cost",
            BackfillOrderingCascade.Tier.PLAYED_NEIGHBORHOOD,
            songId2Entry.tier,
        )
    }
}
