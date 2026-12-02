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

package com.voxmachinaaudio.player.audio.source.network

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Unit tests for the Charitable Wire H3 routing fork in [NetworkDownloadStream.open]
 * (Risen Wire Gate 3): a [TranscodingVerdict.Transcoded] verdict whose observed MIME is
 * `application/octet-stream` becomes [DownloadFailureReason.MimeUnverifiable] (E16);
 * every other mismatch keeps [DownloadFailureReason.TranscodingRejected] (E15).
 *
 * H3 gate invariants under test:
 * 1. [TranscodingDetector.compare] semantics unchanged — pinned via the WL-19 DSD
 *    short-circuit case (octet-stream against DSD stays Clean, no false E16).
 * 2. The fork keys on observed == octet-stream (normalized); `serverFriendlyName`
 *    is carried into the variant.
 * 4. Non-octet-stream mismatches route to TranscodingRejected byte-identically —
 *    no E15 regression (the base case is pinned in [NetworkDownloadStreamTest]; the
 *    boundary case is pinned here).
 *
 * MockWebServer suite (house idiom, sibling of [NetworkDownloadStreamTest]).
 */
class NetworkDownloadStreamMimeUnverifiableTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build()
        tempDir = createTempDir("vox-mime-unverifiable-test")
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun buildStream(outputName: String, friendlyName: String? = "Synology NAS"): NetworkDownloadStream =
        NetworkDownloadStream(
            url = server.url("/track.flac").toString(),
            downloadClient = client,
            advertisedMimeType = "audio/flac",
            sink = FileDownloadSink(File(tempDir, outputName)),
            serverFriendlyName = friendlyName,
        )

    private fun enqueueBody(contentType: String, body: String = "octet-bytes") {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", contentType)
                .setHeader("Content-Length", body.length.toString())
                .setBody(body),
        )
    }

    // ---------------------------------------------------------------------------
    // The E16 fork — octet-stream observed
    // ---------------------------------------------------------------------------

    @Test
    fun `octet-stream observed against advertised flac returns MimeUnverifiable with zero bytes written`() {
        enqueueBody(contentType = "application/octet-stream")
        val outputFile = File(tempDir, "unverifiable.flac")
        val stream = buildStream("unverifiable.flac")

        val outcome = stream.open()
        stream.close()

        assertTrue("Expected Failed but got $outcome", outcome is NetworkDownloadStream.OpenOutcome.Failed)
        val reason = (outcome as NetworkDownloadStream.OpenOutcome.Failed).reason
        assertTrue("Expected MimeUnverifiable but got $reason", reason is DownloadFailureReason.MimeUnverifiable)
        val unverifiable = reason as DownloadFailureReason.MimeUnverifiable
        assertEquals("advertised MIME must be preserved raw", "audio/flac", unverifiable.advertised)
        assertEquals("serverFriendlyName must be carried into the variant", "Synology NAS", unverifiable.serverFriendlyName)
        assertFalse("No bytes may be written on an E16 refusal", outputFile.exists())
    }

    @Test
    fun `octet-stream with parameters and mixed case still routes to MimeUnverifiable`() {
        enqueueBody(contentType = "Application/Octet-Stream; charset=binary")
        val stream = buildStream("unverifiable-params.flac")

        val outcome = stream.open()
        stream.close()

        val reason = (outcome as NetworkDownloadStream.OpenOutcome.Failed).reason
        assertTrue(
            "Parameterized/mixed-case octet-stream must still route to MimeUnverifiable, got $reason",
            reason is DownloadFailureReason.MimeUnverifiable,
        )
    }

    @Test
    fun `null serverFriendlyName is carried as null`() {
        enqueueBody(contentType = "application/octet-stream")
        val stream = buildStream("unverifiable-noname.flac", friendlyName = null)

        val outcome = stream.open()
        stream.close()

        val reason = (outcome as NetworkDownloadStream.OpenOutcome.Failed).reason
        assertNull((reason as DownloadFailureReason.MimeUnverifiable).serverFriendlyName)
    }

    // ---------------------------------------------------------------------------
    // Invariant 4 — non-octet-stream mismatches keep the E15 path
    // ---------------------------------------------------------------------------

    @Test
    fun `genuine MIME mismatch still returns TranscodingRejected - no E15 regression`() {
        enqueueBody(contentType = "audio/mpeg")
        val stream = buildStream("mismatch.flac")

        val outcome = stream.open()
        stream.close()

        val reason = (outcome as NetworkDownloadStream.OpenOutcome.Failed).reason
        assertTrue(
            "audio/mpeg vs audio/flac must remain TranscodingRejected, got $reason",
            reason is DownloadFailureReason.TranscodingRejected,
        )
        val rejected = reason as DownloadFailureReason.TranscodingRejected
        assertEquals("audio/flac", rejected.advertised)
        assertEquals("audio/mpeg", rejected.observed)
    }

    // ---------------------------------------------------------------------------
    // Invariant 1 — detector semantics untouched (WL-19 DSD short-circuit pinned)
    // ---------------------------------------------------------------------------

    @Test
    fun `DSD advertised against octet-stream stays Clean - no false E16 refusal`() {
        // WL-19: BubbleUPnP/MediaTomb serve DSD as octet-stream; the detector rules
        // Clean before any Transcoded verdict exists for the H3 fork to inspect.
        val body = "dsd-bytes"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/octet-stream")
                .setHeader("Content-Length", body.length.toString())
                .setBody(body),
        )
        val stream = NetworkDownloadStream(
            url = server.url("/track.dsf").toString(),
            downloadClient = client,
            advertisedMimeType = "audio/x-dsf",
            sink = FileDownloadSink(File(tempDir, "track.dsf")),
            serverFriendlyName = "Synology NAS",
        )

        val outcome = stream.open()
        stream.close()

        assertTrue(
            "DSD + octet-stream must open Successfully (WL-19 Clean), got $outcome",
            outcome is NetworkDownloadStream.OpenOutcome.Success,
        )
    }

    @Test
    fun `matching MIME opens Successfully - the fork admits no clean traffic`() {
        enqueueBody(contentType = "audio/flac", body = "flac-bytes")
        val stream = buildStream("clean.flac")

        val outcome = stream.open()
        stream.close()

        assertTrue("Matching MIME must open Successfully, got $outcome", outcome is NetworkDownloadStream.OpenOutcome.Success)
    }
}
