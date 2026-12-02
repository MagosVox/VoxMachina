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

import com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor
import com.voxmachinaaudio.player.network.util.EgressPolicy
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Rite of the Unbrokered Byte, Gate C — §9 item 7
 * (INV-BYTE-IDENTICAL-AT-ZERO-ENROLLMENT + the named test gap:
 * "the existing NT-I5 tests use empty DAOs only").
 *
 * The DLNA lane's admission story (a1 — private-space connected address) must be
 * COMPLETELY INDIFFERENT to the enrollment store's contents: enrolling native-
 * tongue servers (Subsonic/Jellyfin/Plex) must not alter one byte of a
 * discovery-derived DLNA stream open — not the admission verdict, not the
 * request the server receives, not the delivered body. The pre-existing NT-I5
 * pins prove the EMPTY-store direction; this file closes the gap in the other
 * direction, with enrollments PRESENT.
 *
 * The full production shape is exercised: [SsrfGuardInterceptor] as a network
 * interceptor (the [com.voxmachinaaudio.player.network.VoxNetworkModule]
 * WL-25 registration), a real MockWebServer round-trip through
 * [NetworkInputStream.open] in its DLNA shape (no serverId, no advertised MIME,
 * no declared transcode — nothing for [com.voxmachinaaudio.player.network.util.FidelityWitness]
 * to refuse on), and a byte-for-byte comparison of the delivered stream between
 * the zero-enrollment baseline and the enrollments-present run.
 */
class DlnaEnrollmentsPresentByteParityTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    /** Deterministic pseudo-audio body — large enough to span several reads. */
    private val body: ByteArray = ByteArray(64 * 1024) { i -> (i * 31 + 7).toByte() }

    @Before
    fun setUp() {
        EgressPolicy.resetForTest()
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        client = OkHttpClient.Builder()
            .addNetworkInterceptor(SsrfGuardInterceptor())
            .callTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        EgressPolicy.resetForTest()
        server.shutdown()
    }

    private fun openAndDrain(url: String): ByteArray {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody(Buffer().write(body)),
        )
        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        assertTrue(
            "DLNA-shaped open must succeed (a1 private-space admission), got $outcome",
            outcome is StreamOpenOutcome.Success,
        )
        val stream = (outcome as StreamOpenOutcome.Success).stream
        return try {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = stream.read(buf, 0, buf.size)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } finally {
            stream.close()
        }
    }

    @Test
    fun `DLNA stream open delivers byte-identical body whether the enrollment store is empty or populated`() {
        val url = server.url("/dlna/track.flac").toString()

        // Baseline — zero enrollments (EgressPolicy uninstalled: pure a1 posture).
        val baseline = openAndDrain(url)
        assertArrayEquals("baseline read must deliver the full body", body, baseline)
        val baselineRequest = server.takeRequest()

        // Enrollments PRESENT — a populated oracle (native-tongue servers enrolled,
        // none of them this DLNA host). The DLNA open must be indifferent.
        EgressPolicy.install { authority ->
            authority in setOf(
                "https://music.example.com:4040",
                "https://jellyfin.example.com:8920",
                "http://nas.internal:32400",
            )
        }
        val withEnrollments = openAndDrain(url)
        val enrolledRequest = server.takeRequest()

        assertArrayEquals(
            "the delivered byte stream must be identical with enrollments present " +
                "(INV-BYTE-IDENTICAL-AT-ZERO-ENROLLMENT, both directions)",
            baseline,
            withEnrollments,
        )
        assertEquals(
            "the request line the server receives must be identical",
            baselineRequest.requestLine,
            enrolledRequest.requestLine,
        )
        assertEquals(
            "no auth material may appear on a DLNA request in either posture",
            baselineRequest.getHeader("Authorization"),
            enrolledRequest.getHeader("Authorization"),
        )
    }

    @Test
    fun `EgressPolicy a1 private-space admission is indifferent to a populated enrollment store`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        // Empty store.
        EgressPolicy.install { false }
        val emptyVerdict = EgressPolicy.isAdmitted("http://127.0.0.1:8080/track.flac", loopback)
        // Populated store.
        EgressPolicy.resetForTest()
        EgressPolicy.install { authority -> authority == "https://music.example.com:4040" }
        val populatedVerdict = EgressPolicy.isAdmitted("http://127.0.0.1:8080/track.flac", loopback)

        assertTrue("private-space always admitted (a1) with empty store", emptyVerdict)
        assertTrue("private-space always admitted (a1) with populated store", populatedVerdict)
    }
}
