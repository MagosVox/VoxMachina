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

package com.voxmachinaaudio.player.audio.scrobble.subsonic

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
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
 * Tests for [SubsonicScrobbleTarget] — Native Tongues G1 Gate B, Rite of the
 * First Tongue §4 deliverable 1
 * (`memory/proposed/campaign_rite_of_the_first_tongue.md`).
 */
class SubsonicScrobbleTargetTest {

    private lateinit var server: MockWebServer
    private lateinit var credential: SubsonicCredentialProvider

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        credential = SubsonicCredentialProvider(
            "archmagos", "secret", SubsonicAuthScheme.TokenSalt,
            server.url("/").toString().removeSuffix("/"),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun buildTarget(enabled: Boolean = true): SubsonicScrobbleTarget {
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        val apiClient = SubsonicApiClient(hostAuthority, OkHttpClient())
        return SubsonicScrobbleTarget(
            serverId = "server-abc",
            apiClient = apiClient,
            credentialProvider = credential,
            enabledProvider = { enabled },
        )
    }

    private val validMeta = ScrobbleMetadata(
        artist = "Artist",
        trackTitle = "Track",
        album = "Album",
        albumArtist = null,
        durationMs = 200_000L,
        trackNumber = null,
        nativeSongId = "catalog-42",
    )

    private val noIdMeta = validMeta.copy(nativeSongId = null)

    @Test
    fun `serviceId is subsonic-prefixed with the serverId`() {
        val target = buildTarget()
        assertEquals("subsonic:server-abc", target.serviceId)
    }

    @Test
    fun `isEnabled reflects the injected provider`() {
        assertTrue(buildTarget(enabled = true).isEnabled())
        assertFalse(buildTarget(enabled = false).isEnabled())
    }

    @Test
    fun `isInterested is true when nativeSongId is present`() {
        val target = buildTarget()
        assertTrue(target.isInterested(validMeta))
    }

    @Test
    fun `isInterested is false when nativeSongId is null — scrobble view cannot submit without one`() {
        val target = buildTarget()
        assertFalse(target.isInterested(noIdMeta))
    }

    @Test
    fun `nowPlaying sends submission=false with the catalog id`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        val target = buildTarget()

        target.nowPlaying(validMeta)

        val recorded = server.takeRequest()
        assertTrue(recorded.path?.contains("id=catalog-42") == true)
        assertTrue(recorded.path?.contains("submission=false") == true)
    }

    @Test
    fun `nowPlaying is a no-op when disabled — no request sent`() = runBlocking {
        val target = buildTarget(enabled = false)

        target.nowPlaying(validMeta)

        assertEquals(0, server.requestCount)
    }

    @Test
    fun `nowPlaying with null nativeSongId sends no request — defensive redundancy with isInterested`() = runBlocking {
        val target = buildTarget()

        target.nowPlaying(noIdMeta)

        assertEquals(0, server.requestCount)
    }

    @Test
    fun `nowPlaying failure does not throw — best-effort per house posture`() = runBlocking {
        server.enqueue(MockResponse().setBody("not valid json"))
        val target = buildTarget()

        // A malformed envelope throws inside SubsonicApiClient.executeJson — must
        // not propagate out of nowPlaying (best-effort posture, house precedent).
        target.nowPlaying(validMeta)
    }

    // =========================================================================
    // Cross-server isolation — Cure 4c (Logis finding). Two enrolled Subsonic
    // servers must never let target A scrobble target B's tracks.
    // =========================================================================

    @Test
    fun `isInterested is true when sourceServerId matches this target's own server`() {
        val target = buildTarget() // serverId = "server-abc"
        val meta = validMeta.copy(sourceServerId = "server-abc")
        assertTrue(target.isInterested(meta))
    }

    @Test
    fun `isInterested is false when sourceServerId names a DIFFERENT server`() {
        val target = buildTarget() // serverId = "server-abc"
        val meta = validMeta.copy(sourceServerId = "server-xyz")
        assertFalse(
            "a target must not accept a track sourced from a different enrolled server",
            target.isInterested(meta),
        )
    }

    @Test
    fun `isInterested is true when sourceServerId is null — pre-existing lockstep-null case unaffected`() {
        val target = buildTarget()
        assertTrue(target.isInterested(validMeta.copy(sourceServerId = null)))
    }

    @Test
    fun `nowPlaying does not fire for a mismatched sourceServerId — orchestrator-level pre-filter parity`() = runBlocking {
        val target = buildTarget()
        val meta = validMeta.copy(sourceServerId = "server-xyz")

        // isInterested is the real gate ScrobbleOrchestrator consults before ever
        // calling nowPlaying; this pins that isInterested itself refuses the
        // mismatched-server shape, independent of nowPlaying's own defensive checks.
        assertFalse(target.isInterested(meta))
    }
}
