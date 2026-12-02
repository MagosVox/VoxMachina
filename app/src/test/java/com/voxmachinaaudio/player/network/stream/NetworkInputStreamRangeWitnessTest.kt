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

import com.voxmachinaaudio.player.data.db.AttestationSource
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [NetworkInputStream]'s `rangeWitnessSink` seam — Native
 * Tongues G2 Gate C (`memory/proposed/campaign_rite_of_the_second_tongue.md`
 * §4 Gate C, "dossier `recordWitness` wiring" carry). Mirrors
 * [NetworkInputStreamSeekEventEmissionTest]'s own MockWebServer-and-seek
 * idiom, one adjudication axis over (a real dossier write path is exercised
 * by [DossierRangeWitnessSinkTest]; this file pins the SEAM itself — that
 * the right verdict/[AttestationSource] pair reaches the sink at each
 * observation point, on every occurrence, and never for a lane that opts
 * out by passing `null`).
 */
class NetworkInputStreamRangeWitnessTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    private class RecordingSink : NetworkInputStream.RangeWitnessSink {
        data class Witness(val rangeSupported: Boolean, val attestationSource: AttestationSource)

        val witnesses = mutableListOf<Witness>()

        override fun onRangeWitness(rangeSupported: Boolean, attestationSource: AttestationSource) {
            witnesses.add(Witness(rangeSupported, attestationSource))
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `206 response witnesses rangeSupported=true with LIVE_PROBE`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("initial-body"))
        server.enqueue(MockResponse().setResponseCode(206).setBody("partial-body"))

        val sink = RecordingSink()
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url, client, rangeWitnessSink = sink)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        // open() itself never issues a Range request (rangeUnsupported is only
        // evaluated on the first seek, per NetworkInputStream's own open() KDoc)
        // — no witness yet.
        assertEquals("open() alone must not witness anything", 0, sink.witnesses.size)

        stream.seek(512L)

        assertEquals(1, sink.witnesses.size)
        assertEquals(
            RecordingSink.Witness(true, AttestationSource.LIVE_PROBE),
            sink.witnesses[0],
        )

        stream.close()
    }

    @Test
    fun `Range-ignored 200 response witnesses rangeSupported=false with INFERRED_200_FALLBACK`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("initial-body"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("x".repeat(2048)))

        val sink = RecordingSink()
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url, client, rangeWitnessSink = sink)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        stream.seek(1024L)

        assertEquals(1, sink.witnesses.size)
        assertEquals(
            RecordingSink.Witness(false, AttestationSource.INFERRED_200_FALLBACK),
            sink.witnesses[0],
        )

        stream.close()
    }

    @Test
    fun `every seek witnesses again -- not just the first (recordWitness accumulates on every call)`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("initial-body"))
        server.enqueue(MockResponse().setResponseCode(206).setBody("first-partial"))
        server.enqueue(MockResponse().setResponseCode(206).setBody("second-partial"))

        val sink = RecordingSink()
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url, client, rangeWitnessSink = sink)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        stream.seek(100L)
        stream.seek(200L)

        assertEquals(
            "two seeks must produce two witnesses, unlike SeekUnsupported's edge-detect posture",
            2,
            sink.witnesses.size,
        )
        assertTrue(sink.witnesses.all { it == RecordingSink.Witness(true, AttestationSource.LIVE_PROBE) })

        stream.close()
    }

    @Test
    fun `null sink (default) -- no crash, mirrors every DLNA-Subsonic construction site today (NT-I5)`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("initial-body"))
        server.enqueue(MockResponse().setResponseCode(206).setBody("partial"))

        val url = server.url("/track.flac").toString()
        // Default rangeWitnessSink = null — every non-Jellyfin construction site.
        val outcome = NetworkInputStream.open(url, client)
        assertTrue(outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        // Must not throw.
        stream.seek(512L)

        stream.close()
    }
}
