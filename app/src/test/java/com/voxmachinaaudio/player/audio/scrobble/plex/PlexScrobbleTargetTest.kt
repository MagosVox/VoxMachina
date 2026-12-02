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

package com.voxmachinaaudio.player.audio.scrobble.plex

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.network.plex.PlexAccountApiClient
import com.voxmachinaaudio.player.network.plex.PlexApiClient
import com.voxmachinaaudio.player.network.plex.PlexClientIdentity
import com.voxmachinaaudio.player.network.plex.PlexCredentialProvider
import com.voxmachinaaudio.player.network.plex.PlexCredentialShape
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [PlexScrobbleTarget] — Native Tongues G4 Gate B, deliverable
 * 7. Mirrors [com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTargetTest]'s
 * own worked template (Antecessor ADAPTABLE).
 */
class PlexScrobbleTargetTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: PlexApiClient
    private lateinit var credentialProvider: PlexCredentialProvider

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        apiClient = PlexApiClient(hostAuthority, OkHttpClient())
        credentialProvider = PlexCredentialProvider(PlexAccountApiClient(), PlexClientIdentity("d", "n", "v", "1"), PlexCredentialShape.Opaque("tok"))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun target(partKey: String? = "/library/parts/1/x", enabled: Boolean = true) =
        PlexScrobbleTarget("server-1", apiClient, credentialProvider, partKeyForNativeSongId = { partKey }, enabledProvider = { enabled })

    @Test
    fun `serviceId carries the plex prefix and serverId`() {
        assertEquals("${ScrobbleDispatchRegistry.PLEX_PREFIX}server-1", target().serviceId)
    }

    @Test
    fun `isInterested is false when nativeSongId is null`() {
        val meta = ScrobbleMetadata.fromDidl(title = "t", artist = "a", album = null, durationMs = 1000, nativeSongId = null, sourceServerId = null, mbid = null)
        assertFalse(target().isInterested(meta!!))
    }

    @Test
    fun `isInterested is false for a different server's track`() {
        val meta = ScrobbleMetadata.fromDidl(title = "t", artist = "a", album = null, durationMs = 1000, nativeSongId = "100", sourceServerId = "other-server", mbid = null)
        assertFalse(target().isInterested(meta!!))
    }

    @Test
    fun `isInterested is true for a matching native track`() {
        val meta = ScrobbleMetadata.fromDidl(title = "t", artist = "a", album = null, durationMs = 1000, nativeSongId = "100", sourceServerId = "server-1", mbid = null)
        assertTrue(target().isInterested(meta!!))
    }

    @Test
    fun `nowPlaying issues a state=playing timeline call`() = runBlocking {
        server.enqueue(MockResponse().setBody(""))
        val meta = ScrobbleMetadata.fromDidl(title = "t", artist = "a", album = null, durationMs = 1000, nativeSongId = "100", sourceServerId = "server-1", mbid = null)
        target().nowPlaying(meta!!)
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("state=playing"))
        assertTrue(recorded.path!!.contains("ratingKey=100"))
    }

    @Test
    fun `nowPlaying is a no-op when disabled`() = runBlocking {
        val meta = ScrobbleMetadata.fromDidl(title = "t", artist = "a", album = null, durationMs = 1000, nativeSongId = "100", sourceServerId = "server-1", mbid = null)
        target(enabled = false).nowPlaying(meta!!)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `nowPlaying is a no-op when no Part key resolvable`() = runBlocking {
        val meta = ScrobbleMetadata.fromDidl(title = "t", artist = "a", album = null, durationMs = 1000, nativeSongId = "100", sourceServerId = "server-1", mbid = null)
        target(partKey = null).nowPlaying(meta!!)
        assertEquals(0, server.requestCount)
    }
}
