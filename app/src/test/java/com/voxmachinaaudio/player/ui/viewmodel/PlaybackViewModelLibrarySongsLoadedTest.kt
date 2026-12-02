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

import com.voxmachinaaudio.player.data.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [PlaybackViewModel.librarySongsLoaded], the twin of `manualPlaylistsLoaded` (D-RESTORED-GHOST-FLASH, Rite of
 * the Borne Scroll). The collector's own ordering (list first, flag second) is pinned at the source by
 * `RestoredGhostFlashWiringGrepTest`; this class pins the flag's observable contract through the test seed, which
 * mirrors the collector's step.
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelLibrarySongsLoadedTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun song(id: Long) = Song(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://s/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = id,
        bitDepth = 16,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = 1,
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = id,
        fileSize = id * 1000L,
    )

    /**
     * TA1: Reads `librarySongsLoaded` and `allSongsUnfiltered` on a freshly constructed view model; then collects the
     *   flag on an unconfined dispatcher (so each emission is observed at the instant it is written), calls
     *   `seedSongsForTest` with two songs, and records the library list as it stood when the flag first read true;
     *   then seeds a second, empty list and reads the flag again.
     * TA2: A restored playlist page and the Playlists tab hold their verdict until the library has been read, and
     *   release it only with the songs already in place - so the moment the page says "unavailable" the songs it
     *   compares against are the real ones, never the seed. A library that is truly empty still releases it.
     * TA3: Preserves D-RESTORED-GHOST-FLASH (the flag is the twin of `manualPlaylistsLoaded`: false at construction,
     *   true only after the list is written, one-way) and `attestation.TA1` for the source pin beside it.
     */
    @Test
    fun `librarySongsLoaded is false at construction, true only with the list in place, and one-way`() {
        val vm = PlaybackViewModel()
        assertFalse(vm.librarySongsLoaded.value)
        assertEquals(emptyList<Song>(), vm.allSongsUnfiltered.value)

        var listWhenFlagFirstTrue: List<Song>? = null
        // Dispatchers.Unconfined from a thread with no running unconfined loop resumes the collector INLINE at
        // the write, so it reads the library as it stands at the instant the flag turns true.
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val job = scope.launch {
            vm.librarySongsLoaded.collect { loaded ->
                if (loaded && listWhenFlagFirstTrue == null) listWhenFlagFirstTrue = vm.allSongsUnfiltered.value
            }
        }
        val songs = listOf(song(1), song(2))
        vm.seedSongsForTest(songs)

        assertTrue(vm.librarySongsLoaded.value)
        assertEquals("the flag never reads true before the list is in place", songs, listWhenFlagFirstTrue)

        vm.seedSongsForTest(emptyList())
        assertTrue("a truly empty library still reads as loaded, and the flag never resets", vm.librarySongsLoaded.value)
        job.cancel()
    }
}
