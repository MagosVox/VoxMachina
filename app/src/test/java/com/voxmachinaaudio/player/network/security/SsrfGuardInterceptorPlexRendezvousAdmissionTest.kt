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

package com.voxmachinaaudio.player.network.security

import com.voxmachinaaudio.player.network.util.EgressPolicy
import okhttp3.Address
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.Handshake
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * End-to-end pin: [SsrfGuardInterceptor] carries the (a3) Plex cloud-
 * rendezvous exception through unchanged — Native Tongues G4 Gate A ("The
 * Warded Gate"), GT-1/GT-7. Plain-JVM (no Robolectric/Room needed — a3's
 * lane-existence oracle is a narrow `() -> Boolean`, same as
 * [com.voxmachinaaudio.player.network.util.EgressPolicyPlexRendezvousTest]'s
 * own posture); no real DNS lookup of `plex.tv` occurs — the stubbed
 * [Connection] supplies a literal peer [InetAddress] directly, mirroring
 * [SsrfGuardInterceptorEgressAdmissionTest]'s own `connectionTo` helper.
 */
class SsrfGuardInterceptorPlexRendezvousAdmissionTest {

    @Before
    fun setUp() {
        EgressPolicy.resetForTest()
    }

    @After
    fun tearDown() {
        EgressPolicy.resetForTest()
    }

    private fun chainFor(request: Request, connection: Connection): Interceptor.Chain =
        object : Interceptor.Chain {
            override fun request(): Request = request
            override fun proceed(request: Request): Response =
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("ok").build()
            override fun connection(): Connection = connection
            override fun call(): Call = throw UnsupportedOperationException("not used in stub")
            override fun connectTimeoutMillis(): Int = 2000
            override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
            override fun readTimeoutMillis(): Int = 2000
            override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
            override fun writeTimeoutMillis(): Int = 2000
            override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        }

    private fun connectionTo(peerIp: String): Connection {
        val address = Address(
            "server.local", 80, Dns.SYSTEM, SocketFactory.getDefault(), null, null, null,
            Authenticator.NONE, null, listOf(Protocol.HTTP_1_1), listOf(ConnectionSpec.CLEARTEXT),
            ProxySelector.getDefault(),
        )
        val route = Route(address, Proxy.NO_PROXY, InetSocketAddress(InetAddress.getByName(peerIp), 80))
        return object : Connection {
            override fun route(): Route = route
            override fun socket(): Socket = Socket()
            override fun handshake(): Handshake? = null
            override fun protocol(): Protocol = Protocol.HTTP_1_1
        }
    }

    private fun assertRefused(chain: Interceptor.Chain) {
        val thrown = try {
            SsrfGuardInterceptor().intercept(chain)
            null
        } catch (e: SsrfGuardInterceptor.SyntheticSsrfRefusalException) {
            e
        }
        assertNotNull("expected a thrown SyntheticSsrfRefusalException", thrown)
    }

    @Test
    fun `plex-tv is refused when zero Plex enrollments exist -- byte-identical to pre-G4`() {
        val request = Request.Builder().url("https://plex.tv/api/v2/resources").build()
        assertRefused(chainFor(request, connectionTo("203.0.113.20")))
    }

    @Test
    fun `plex-tv is admitted once a Plex enrollment exists`() {
        EgressPolicy.installPlexLaneOracle { true }
        val request = Request.Builder().url("https://plex.tv/api/v2/resources").build()
        val response = SsrfGuardInterceptor().intercept(chainFor(request, connectionTo("203.0.113.21")))
        assertEquals(200, response.code)
    }

    @Test
    fun `a lookalike plex-direct host stays refused even once a Plex enrollment exists`() {
        EgressPolicy.installPlexLaneOracle { true }
        val request = Request.Builder().url("https://evilplex.direct/library/parts/1/file").build()
        assertRefused(chainFor(request, connectionTo("203.0.113.22")))
    }

    @Test
    fun `an unenrolled non-Plex public host is unaffected by the Plex lane oracle`() {
        EgressPolicy.installPlexLaneOracle { true }
        val request = Request.Builder().url("https://not-enrolled.example.com/track.flac").build()
        assertRefused(chainFor(request, connectionTo("203.0.113.23")))
    }
}
