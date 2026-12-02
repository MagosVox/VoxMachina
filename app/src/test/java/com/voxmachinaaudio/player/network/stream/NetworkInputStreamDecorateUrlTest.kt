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

package com.voxmachinaaudio.player.network.stream

import com.voxmachinaaudio.player.network.credential.CredentialProvider
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.credential.RefreshOutcome
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behavior pins for [CredentialProvider.decorateUrl]'s fresh-per-invocation
 * contract as consumed by [NetworkInputStream] — Native Tongues G1 Gate A,
 * R-G1-1 (`memory/proposed/campaign_rite_of_the_first_tongue.md` §2, NT-I3).
 * Sibling of [CredentialProviderDecorateUrlGrepTest] (source-structural
 * "where"); this file proves the runtime "how often/how fresh."
 *
 * Also pins R-G1-4's registry-miss behaviour end to end through this class's
 * [serverId]-based resolution: a serverId that resolves to nothing decorates
 * nothing (NT-I5 parity with the pre-G1 unauthenticated path).
 */
class NetworkInputStreamDecorateUrlTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private lateinit var serverId: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build()
        serverId = "decorate-url-test-${System.nanoTime()}"
    }

    @After
    fun tearDown() {
        server.shutdown()
        CredentialProviderRegistry.unregister(serverId)
    }

    /** Appends a monotonically increasing `salt=N` query param on every call — the
     *  freshness witness this test file reads back off the recorded request URLs. */
    private class CountingDecoratingProvider : CredentialProvider {
        val decorateUrlCallCount = AtomicInteger(0)

        override fun currentHeaders(): Map<String, String> = emptyMap()
        override fun onAuthRejected(): RefreshOutcome = RefreshOutcome.NotRefreshable

        override fun decorateUrl(baseUrl: String): String {
            val n = decorateUrlCallCount.incrementAndGet()
            val sep = if (baseUrl.contains("?")) "&" else "?"
            return "$baseUrl${sep}salt=$n"
        }
    }

    @Test
    fun `open, seek, and mid-stream reconnect each mint a fresh decorateUrl call`() {
        val body = "0123456789ABCDEF" // 16 bytes; truncation delivers 8
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(body)
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        server.enqueue(MockResponse().setResponseCode(206).setBody(body.substring(8)))

        val provider = CountingDecoratingProvider()
        CredentialProviderRegistry.register(serverId, provider)

        val outcome = NetworkInputStream.open(
            url = server.url("/track.flac").toString(),
            client = client,
            midStreamReconnectBackoffMs = 20L,
            serverId = serverId,
        )
        assertTrue("expected Success, got $outcome", outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        assertEquals("decorateUrl called once at open", 1, provider.decorateUrlCallCount.get())
        val openRequest = server.takeRequest()
        assertTrue("open request must carry the open-time salt", openRequest.path?.contains("salt=1") == true)

        // Trigger a mid-stream reconnect by reading through the truncated body.
        val buf = ByteArray(16)
        var total = 0
        while (total < 16) {
            val n = stream.read(buf, total, 16 - total)
            if (n < 0) break
            total += n
        }
        stream.close()

        assertEquals(
            "decorateUrl called again for the reconnect attempt -- fresh, never cached",
            2,
            provider.decorateUrlCallCount.get(),
        )
        val reconnectRequest = server.takeRequest()
        assertTrue(
            "reconnect request must carry a DIFFERENT (fresh) salt than the open request",
            reconnectRequest.path?.contains("salt=2") == true,
        )
    }

    @Test
    fun `seek mints its own fresh decorateUrl call, distinct from open's`() {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("0123456789"))
        server.enqueue(MockResponse().setResponseCode(206).setBody("56789"))

        val provider = CountingDecoratingProvider()
        CredentialProviderRegistry.register(serverId, provider)

        val outcome = NetworkInputStream.open(
            url = server.url("/track.flac").toString(),
            client = client,
            serverId = serverId,
        )
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream
        try {
            assertEquals(1, provider.decorateUrlCallCount.get())
            val openRequest = server.takeRequest()
            assertTrue(openRequest.path?.contains("salt=1") == true)

            stream.seek(5L)

            assertEquals("seek mints its own fresh salt", 2, provider.decorateUrlCallCount.get())
            val seekRequest = server.takeRequest()
            assertTrue("seek request carries the seek-time salt, distinct from open's", seekRequest.path?.contains("salt=2") == true)
        } finally {
            stream.close()
        }
    }

    @Test
    fun `a serverId that misses the registry decorates nothing -- request URL unchanged, NT-I5`() {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("FAKE-AUDIO"))

        val outcome = NetworkInputStream.open(
            url = server.url("/track.flac").toString(),
            client = client,
            // serverId is set but nothing is registered for it -- a registry miss.
            serverId = serverId,
        )

        assertTrue(outcome is StreamOpenOutcome.Success)
        (outcome as StreamOpenOutcome.Success).stream.close()

        val request = server.takeRequest()
        assertFalse("a registry miss must not decorate the request URL", request.path.orEmpty().contains("salt="))
    }
}
