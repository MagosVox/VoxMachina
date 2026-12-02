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

package com.voxmachinaaudio.player.audio.scrobble.lastfm

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [LastFmTarget]:
 * - nowPlaying calls the API client when a session key is present
 * - nowPlaying gracefully no-ops when session key is null
 * - nowPlaying swallows exceptions from the API client
 */
class LastFmTargetTest {

    private val testMeta = ScrobbleMetadata(
        artist = "Tool",
        trackTitle = "Lateralus",
        album = "Lateralus",
        albumArtist = "Tool",
        durationMs = 561_000,
        trackNumber = 9,
    )

    @Test
    fun `serviceId is lastfm`() {
        val target = LastFmTarget(
            apiClient = FakeApiClient(),
            sessionKeyProvider = { null },
        )
        assertEquals("lastfm", target.serviceId)
    }

    @Test
    fun `nowPlaying calls API when session key present`() = runBlocking {
        val fake = FakeApiClient()
        val target = LastFmTarget(
            apiClient = fake,
            sessionKeyProvider = { "session_abc" },
        )

        target.nowPlaying(testMeta)

        assertEquals(1, fake.nowPlayingCalls.size)
        assertEquals("session_abc", fake.nowPlayingCalls[0].second)
        assertEquals("Tool", fake.nowPlayingCalls[0].first.artist)
    }

    @Test
    fun `nowPlaying skips when session key is null`() = runBlocking {
        val fake = FakeApiClient()
        val target = LastFmTarget(
            apiClient = fake,
            sessionKeyProvider = { null },
        )

        target.nowPlaying(testMeta)

        assertTrue(fake.nowPlayingCalls.isEmpty())
    }

    @Test
    fun `nowPlaying swallows API exceptions`() = runBlocking {
        val fake = FakeApiClient(throwOnNowPlaying = true)
        val target = LastFmTarget(
            apiClient = fake,
            sessionKeyProvider = { "session_abc" },
        )

        // Should not throw
        target.nowPlaying(testMeta)

        assertEquals(1, fake.nowPlayingCalls.size)
    }

    // ---- test double ----

    private class FakeApiClient(
        private val throwOnNowPlaying: Boolean = false,
    ) : LastFmApiClient(
        apiKey = "fake_key",
        apiSecret = "fake_secret",
    ) {
        val nowPlayingCalls = mutableListOf<Pair<ScrobbleMetadata, String>>()

        override suspend fun updateNowPlaying(meta: ScrobbleMetadata, sessionKey: String) {
            nowPlayingCalls.add(meta to sessionKey)
            if (throwOnNowPlaying) throw LastFmApiException(16, "Simulated failure")
        }
    }
}
