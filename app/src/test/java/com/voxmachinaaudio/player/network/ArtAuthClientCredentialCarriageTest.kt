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

package com.voxmachinaaudio.player.network

import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.util.EgressPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Behavioral regression guard — Walked Seam G1 P2-4 / CURE 4. A cover-art
 * request sent through the SHARED art-auth client
 * ([VoxNetworkModule.buildArtAuthenticatedClient]) for an ENROLLED,
 * credentialed authority must carry the resolved provider's auth on the wire.
 *
 * This is the regression guard for the exact bug P2-4 fixed: the notification /
 * MediaSession art fetch formerly used the bare `descriptionClient` (no
 * [NetworkArtAuthInterceptor]), so cover art for credentialed servers went out
 * unauthenticated and the server answered 401/blank. The cure routes both art
 * paths (Coil loader + `PlaybackService`) through the shared factory, whose
 * registry-backed resolver ([com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.resolveArtProvider]
 * → [CredentialProviderRegistry]) decorates the outgoing URL with the enrolled
 * credential.
 *
 * **Robolectric+Room, MockWebServer over loopback** — mirrors
 * [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptorEgressAdmissionTest]'s
 * real-DB shape. The loopback peer is a1-admitted, so the guarded
 * `descriptionClient` ancestry lets the decorated request reach the server; the
 * recorded path is then inspected for the auth query params the resolver mints.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ArtAuthClientCredentialCarriageTest {

    private lateinit var server: MockWebServer
    private lateinit var hostAuthority: String
    private val serverId = "art-srv-1"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        // Canonical authority for the MockWebServer origin — the SAME shape
        // NetworkArtAuthInterceptor computes from the request URL and the DAO
        // is queried with.
        hostAuthority = EgressPolicy.authorityOf(server.url("/").toUrl())

        EgressPolicy.resetForTest()
        CredentialProviderRegistry.resetForTest()
        AppDatabase.resetForTest()

        val db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        runBlocking {
            db.serverEnrollmentDao().enroll(
                ServerEnrollmentEntity(
                    serverId = serverId,
                    lane = ServerLane.SUBSONIC,
                    hostAuthority = hostAuthority,
                    friendlyName = "Art Test Server",
                    createdAt = 1_000L,
                ),
            )
        }
        // The enrolled server's credential provider, keyed by serverId exactly
        // as the enroll facade registers it (R-G1-4 / R-G1-10).
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider(
                username = "archmagos",
                secret = "s3cr3t",
                scheme = SubsonicAuthScheme.TokenSalt,
                hostAuthority = hostAuthority,
            ),
        )
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        EgressPolicy.resetForTest()
        AppDatabase.resetForTest()
        server.shutdown()
    }

    @Test
    fun `art request for an enrolled credentialed authority carries the resolved provider's auth`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("art-bytes"))

        val client = VoxNetworkModule.buildArtAuthenticatedClient(RuntimeEnvironment.getApplication())
        // A credential-free cover-art base URL, as SubsonicApiClient.buildCoverArtUrl produces.
        val request = Request.Builder()
            .url(server.url("/rest/getCoverArt.view?id=al1&v=1.16.1&c=VoxMachina"))
            .build()

        // Run off the main thread: the interceptor's registry-backed resolver
        // issues a *Blocking Room query, which must not run on the Robolectric
        // main thread.
        val response = withContext(Dispatchers.IO) { client.newCall(request).execute() }
        response.close()

        val recorded = server.takeRequest()
        val path = recorded.path ?: ""
        assertTrue("TokenSalt auth must carry u=archmagos on the wire: $path", path.contains("u=archmagos"))
        assertTrue("TokenSalt auth must carry a minted token t=: $path", Regex("[?&]t=").containsMatchIn(path))
        assertTrue("TokenSalt auth must carry a minted salt s=: $path", Regex("[?&]s=").containsMatchIn(path))
    }

    @Test
    fun `art request for a NON-enrolled authority carries no auth -- NT-I5 pass-through`() = runBlocking {
        // Unregister so the authority resolves no provider — the interceptor
        // must leave the request byte-identical (no auth appended).
        CredentialProviderRegistry.unregister(serverId)
        server.enqueue(MockResponse().setResponseCode(200).setBody("art-bytes"))

        val client = VoxNetworkModule.buildArtAuthenticatedClient(RuntimeEnvironment.getApplication())
        val request = Request.Builder()
            .url(server.url("/rest/getCoverArt.view?id=al1&v=1.16.1&c=VoxMachina"))
            .build()

        val response = withContext(Dispatchers.IO) { client.newCall(request).execute() }
        response.close()

        val recorded = server.takeRequest()
        val path = recorded.path ?: ""
        assertFalse("no provider resolves ⇒ no auth on the wire (NT-I5): $path", path.contains("u=archmagos"))
        assertFalse(Regex("[?&]s=").containsMatchIn(path))
    }
}
