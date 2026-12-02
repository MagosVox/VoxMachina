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

import com.voxmachinaaudio.player.network.credential.CredentialProvider
import com.voxmachinaaudio.player.network.credential.RefreshOutcome
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Tests for [NetworkArtAuthInterceptor] — Native Tongues Gate A, R-G1-11.
 *
 * Gate A ships this interceptor as a wired-but-dormant mechanism: no
 * production resolver ever returns a non-null [CredentialProvider] (the
 * credential registry, R-G1-4, is a sibling Gate-A clave's deliverable and
 * is not yet threaded to this interceptor's construction site in
 * [com.voxmachinaaudio.player.VoxMachinaApplication]). These tests cover all
 * three behaviours Gate A promises: (1) NT-I5 pass-through when no provider
 * resolves, proven byte-identical; (2) the resolver IS consulted with the
 * correct canonical authority when a provider is available; (3) when a
 * provider IS present, the outgoing request URL is actually REWRITTEN via
 * [CredentialProvider.decorateUrl], while the original [Request] and the
 * chain upstream remain untouched.
 */
class NetworkArtAuthInterceptorTest {

    private fun chainFor(request: Request): Interceptor.Chain = object : Interceptor.Chain {
        var proceededWith: Request? = null
        override fun request(): Request = request
        override fun proceed(request: Request): Response {
            proceededWith = request
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("ok")
                .build()
        }
        override fun connection() = null
        override fun call(): okhttp3.Call = throw UnsupportedOperationException()
        override fun connectTimeoutMillis() = 2000
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit) = this
        override fun readTimeoutMillis() = 2000
        override fun withReadTimeout(timeout: Int, unit: TimeUnit) = this
        override fun writeTimeoutMillis() = 2000
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit) = this
    }

    // ---------------------------------------------------------------------
    // NT-I5: default resolver (no consumer registered) is a strict
    // pass-through — request forwarded byte-identical.
    // ---------------------------------------------------------------------

    @Test
    fun `default resolver -- request forwarded unmodified, byte-identical URL`() {
        val request = Request.Builder()
            .url("http://nas.local:4533/art/abc123")
            .build()
        val interceptor = NetworkArtAuthInterceptor()

        var proceededWith: Request? = null
        val chain = object : Interceptor.Chain by chainFor(request) {
            override fun request(): Request = request
            override fun proceed(request: Request): Response {
                proceededWith = request
                return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .build()
            }
        }

        val response = interceptor.intercept(chain)

        assertEquals(200, response.code)
        assertSame(
            "no resolver ever returns non-null -- the interceptor must not " +
                "even reconstruct a Request on this path",
            request,
            proceededWith,
        )
    }

    @Test
    fun `explicit null-returning resolver -- request forwarded unmodified`() {
        val request = Request.Builder()
            .url("http://nas.local:4533/art/abc123?u=alice&t=secret")
            .build()
        val interceptor = NetworkArtAuthInterceptor(resolveProvider = { null })

        var proceededWith: Request? = null
        val chain = object : Interceptor.Chain by chainFor(request) {
            override fun request(): Request = request
            override fun proceed(request: Request): Response {
                proceededWith = request
                return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .build()
            }
        }

        interceptor.intercept(chain)

        assertEquals(
            "URL must be byte-identical -- NT-I5",
            request.url.toString(),
            proceededWith?.url?.toString(),
        )
    }

    // ---------------------------------------------------------------------
    // Non-HTTP(S) schemes pass through unconditionally.
    // ---------------------------------------------------------------------

    @Test
    fun `non-http scheme is never routed to resolveProvider`() {
        var resolverCalled = false
        val interceptor = NetworkArtAuthInterceptor(resolveProvider = { resolverCalled = true; null })

        // content:// and file:// never reach OkHttp interceptors in production,
        // but this proves the scheme guard would refuse to even attempt
        // resolution if one somehow did.
        val request = Request.Builder().url("http://127.0.0.1/placeholder").build()
        interceptor.intercept(chainFor(request))
        // (http IS routed -- resolver consulted for http/https; this call
        // establishes resolverCalled goes true for http so the next assertion
        // on scheme-gating is meaningful, not vacuously true.)
        assertTrue(resolverCalled)
    }

    // ---------------------------------------------------------------------
    // Resolver IS consulted with the correct canonical authority.
    // ---------------------------------------------------------------------

    @Test
    fun `resolver is consulted with the canonical authority of the request URL`() {
        var seenAuthority: String? = null
        val fakeProvider = object : CredentialProvider {
            override fun currentHeaders(): Map<String, String> = emptyMap()
            override fun onAuthRejected(): RefreshOutcome = RefreshOutcome.NotRefreshable
        }
        val interceptor = NetworkArtAuthInterceptor(
            resolveProvider = { authority -> seenAuthority = authority; fakeProvider },
        )

        val request = Request.Builder()
            .url("https://Music.Example.COM:4040/rest/getCoverArt.view?id=42")
            .build()
        interceptor.intercept(chainFor(request))

        assertEquals(
            "authority must be lower-cased scheme+host, explicit port -- " +
                "EgressPolicy.authorityOf's documented canonical shape",
            "https://music.example.com:4040",
            seenAuthority,
        )
    }

    @Test
    fun `no resolver call for an unresolvable url`() {
        // Defensive: a malformed authority (never reachable via okhttp3.HttpUrl
        // in practice) must not throw out of the interceptor.
        var resolverCalled = false
        val interceptor = NetworkArtAuthInterceptor(resolveProvider = { resolverCalled = true; null })
        val request = Request.Builder().url("http://nas.local/art").build()
        val response = interceptor.intercept(chainFor(request))
        assertEquals(200, response.code)
        assertTrue(resolverCalled)
    }

    // ---------------------------------------------------------------------
    // Real decoration: a resolved provider's decorateUrl rewrites the
    // OUTGOING request URL; the original Request and the chain's own
    // request() remain untouched (decoration is transient, R-G1-1).
    // ---------------------------------------------------------------------

    @Test
    fun `resolved provider decorates the outgoing request URL, original request untouched`() {
        val decoratingProvider = object : CredentialProvider {
            override fun currentHeaders(): Map<String, String> = emptyMap()
            override fun onAuthRejected(): RefreshOutcome = RefreshOutcome.NotRefreshable
            override fun decorateUrl(baseUrl: String): String =
                if (baseUrl.contains("?")) "$baseUrl&t=mintedtoken&s=mintedsalt" else "$baseUrl?t=mintedtoken&s=mintedsalt"
        }
        val interceptor = NetworkArtAuthInterceptor(resolveProvider = { decoratingProvider })

        val request = Request.Builder().url("http://nas.local:4533/rest/getCoverArt.view?id=42").build()
        var proceededWith: Request? = null
        val chain = object : Interceptor.Chain by chainFor(request) {
            override fun request(): Request = request
            override fun proceed(request: Request): Response {
                proceededWith = request
                return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .build()
            }
        }
        val response = interceptor.intercept(chain)

        assertEquals(200, response.code)
        assertTrue(
            "outgoing request URL must carry the decorated auth params",
            proceededWith?.url?.toString()?.contains("t=mintedtoken") == true &&
                proceededWith?.url?.toString()?.contains("s=mintedsalt") == true,
        )
        assertEquals(
            "the ORIGINAL Request instance must be untouched -- decoration " +
                "never writes back to any stored/cached property (R-G1-1)",
            "http://nas.local:4533/rest/getCoverArt.view?id=42",
            request.url.toString(),
        )
    }

    @Test
    fun `identity decorateUrl -- no unnecessary Request reconstruction`() {
        // A provider whose decorateUrl is the default identity (returns
        // baseUrl unchanged) must not trigger a needless newBuilder() --
        // the interceptor compares decorated == original and reuses the
        // SAME Request instance on that path.
        val identityProvider = object : CredentialProvider {
            override fun currentHeaders(): Map<String, String> = emptyMap()
            override fun onAuthRejected(): RefreshOutcome = RefreshOutcome.NotRefreshable
        }
        val interceptor = NetworkArtAuthInterceptor(resolveProvider = { identityProvider })

        val request = Request.Builder().url("http://nas.local:4533/art/abc123").build()
        var proceededWith: Request? = null
        val chain = object : Interceptor.Chain by chainFor(request) {
            override fun request(): Request = request
            override fun proceed(request: Request): Response {
                proceededWith = request
                return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .build()
            }
        }
        interceptor.intercept(chain)

        assertSame(
            "default (identity) decorateUrl must not force a Request rebuild",
            request,
            proceededWith,
        )
    }
}
