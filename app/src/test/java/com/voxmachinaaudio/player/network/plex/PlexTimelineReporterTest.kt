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

package com.voxmachinaaudio.player.network.plex

import com.voxmachinaaudio.player.audio.report.PlaySessionContext
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Unit tests for [PlexTimelineReporter] — synchronous session capture,
 * bounded cadence, and its wire call. Native Tongues G4 Gate B, deliverable
 * 6. Mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporterTest]'s
 * own worked template (Antecessor ADAPTABLE).
 *
 * **Rite of the Walked Seam, Gate 4, P1-11 (NT-I13):** now [RobolectricTestRunner]
 * + `ShadowLog` (mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporterTest]'s
 * own idiom) so the registry-miss diagnostic log can be inspected directly,
 * rather than only its zero-network-calls side effect.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlexTimelineReporterTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: PlexApiClient
    private val serverId = "server-1"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        apiClient = PlexApiClient(hostAuthority, OkHttpClient())
        CredentialProviderRegistry.register(
            serverId,
            PlexCredentialProvider(PlexAccountApiClient(), PlexClientIdentity("d", "n", "v", "1"), PlexCredentialShape.Opaque("tok")),
        )
        ShadowLog.reset()
    }

    @After
    fun tearDown() {
        server.shutdown()
        CredentialProviderRegistry.resetForTest()
        ShadowLog.reset()
    }

    private fun reporter(scope: TestScope, cadenceMs: Long = 10_000L) =
        PlexTimelineReporter(
            client = apiClient,
            serverId = serverId,
            scope = scope,
            ioDispatcher = scope.testScheduler.let { kotlinx.coroutines.test.UnconfinedTestDispatcher(it) },
            progressCadenceMs = cadenceMs,
        )

    @Test
    fun `playing sends a state=playing timeline call`() = runTest {
        server.enqueue(MockResponse().setBody(""))
        val r = reporter(this)
        r.playing(PlaySessionContext("100", serverId, 0L))
        advanceUntilIdle()
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("state=playing"))
        assertTrue(recorded.path!!.contains("ratingKey=100"))
    }

    @Test
    fun `progress with no active session is a silent no-op`() = runTest {
        val r = reporter(this)
        r.progress(PlaySessionContext("100", serverId, 5000L))
        advanceUntilIdle()
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `progress is cadence-gated`() = runTest {
        server.enqueue(MockResponse().setBody(""))
        val r = reporter(this, cadenceMs = 999_999_999L)
        r.playing(PlaySessionContext("100", serverId, 0L))
        advanceUntilIdle()
        server.takeRequest() // consume the playing() call

        val countAfterPlaying = server.requestCount
        r.progress(PlaySessionContext("100", serverId, 1000L))
        advanceUntilIdle()
        assertEquals("cadence window has not elapsed, no second call expected", countAfterPlaying, server.requestCount)
    }

    @Test
    fun `stopped sends state=stopped and clears the session`() = runTest {
        server.enqueue(MockResponse().setBody(""))
        server.enqueue(MockResponse().setBody(""))
        val r = reporter(this)
        r.playing(PlaySessionContext("100", serverId, 0L))
        advanceUntilIdle()
        server.takeRequest()

        r.stopped(PlaySessionContext("100", serverId, 42_000L))
        advanceUntilIdle()
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("state=stopped"))
        assertTrue(recorded.path!!.contains("time=42000"))

        // a second stopped() after clearing must be a silent no-op
        val countAfterFirstStopped = server.requestCount
        r.stopped(PlaySessionContext("100", serverId, 99_000L))
        advanceUntilIdle()
        assertEquals(countAfterFirstStopped, server.requestCount)
    }

    // Rite of the Walked Seam, Gate 4, P0-2 (NT-I13/NT-I8): the pre-cure
    // `partKeyForNativeSongId` resolver/gate is deleted entirely (see
    // sendReport's own KDoc and PlexApiClient.reportTimeline's own KDoc) —
    // this class no longer needs a Part key to send a report at all, so
    // the sibling "no partKey resolvable" no-op case this test once proved
    // is now a structural impossibility, not a case to test.
    @Test
    fun `playing sends the key param derived from ratingKey, never a Part path`() = runTest {
        server.enqueue(MockResponse().setBody(""))
        val r = reporter(this)
        r.playing(PlaySessionContext("100", serverId, 0L))
        advanceUntilIdle()
        val recorded = server.takeRequest()
        val decodedPath = java.net.URLDecoder.decode(recorded.path!!, "UTF-8")
        assertTrue(decodedPath.contains("key=/library/metadata/100"))
    }

    @Test
    fun `unregistered credential is a silent no-op`() = runTest {
        CredentialProviderRegistry.unregister(serverId)
        val r = reporter(this)
        r.playing(PlaySessionContext("100", serverId, 0L))
        advanceUntilIdle()
        assertEquals(0, server.requestCount)
    }

    // Rite of the Walked Seam, Gate 4, P1-11 (NT-I13): a registry miss on an
    // enrolled server is diagnosable, not wholly silent.
    @Test
    fun `unregistered credential logs a diagnostic warning naming the server and item`() = runTest {
        CredentialProviderRegistry.unregister(serverId)
        val r = reporter(this)
        r.playing(PlaySessionContext("100", serverId, 0L))
        advanceUntilIdle()

        val warned = ShadowLog.getLogs().any { entry ->
            entry.tag == "PlexTimelineReporter" &&
                entry.msg?.contains(serverId) == true &&
                entry.msg?.contains("100") == true
        }
        assertTrue("a registry-miss must log a diagnostic warning naming the server and item", warned)
    }
}
