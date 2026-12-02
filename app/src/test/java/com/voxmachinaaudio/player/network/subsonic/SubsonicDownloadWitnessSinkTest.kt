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

package com.voxmachinaaudio.player.network.subsonic

import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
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

/**
 * Unit tests for [isDownloadsDisabledFailure] (the pure typed-failure
 * adjudicator) and [subsonicDownloadWitnessSink] (the production factory) —
 * Rite of the Compelled Raw (single-gate rite, `memory/proposed/
 * campaign_rite_of_the_compelled_raw.md`). Sibling of
 * [com.voxmachinaaudio.player.network.stream.DossierRangeWitnessSinkTest]'s
 * own factory-scope-hand-off coverage shape.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubsonicDownloadWitnessSinkTest {

    private val downloadUrl = "https://nas.local:4040/rest/download.view?id=123&v=1.16.1&c=VoxMachina"
    private val streamUrl = "https://nas.local:4040/rest/stream.view?id=123&format=raw&v=1.16.1&c=VoxMachina"

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- isDownloadsDisabledFailure ---------------------------------------

    /**
     * TA1 (what tested): Calls `isDownloadsDisabledFailure(downloadUrl, StreamOpenOutcome.Failed(403, ...))`;
     *   asserts `true`.
     * TA2 (user-observable): a server that plainly refuses `download.view` with HTTP 403
     *   is recognized on the FIRST failed track, so every subsequent track on that server
     *   plays instead of also failing "unplayable".
     * TA3 (semantics): CR-I3's typed-failure adjudication table (campaign doc §3) — an
     *   explicit HTTP refusal is one of the two conservative typed signals, never
     *   `NetworkError` ambiguity.
     */
    @Test
    fun `explicit HTTP 403 on a download-view URL is a witnessed downloads-disabled failure`() {
        assertTrue(
            isDownloadsDisabledFailure(downloadUrl, StreamOpenOutcome.Failed(httpCode = 403, reason = "Forbidden")),
        )
    }

    /**
     * TA1 (what tested): Calls `isDownloadsDisabledFailure` with a `TranscodingRefused(advertised="audio/flac",
     *   observed="application/xml")` outcome for a download-view URL; asserts `true`.
     * TA2 (user-observable): the ACTUAL Navidrome `EnableDownloads=false` wire shape
     *   (source-verified against `navidrome/navidrome@master`) is recognized, not just a
     *   hypothetical HTTP-403 case — without this, a real Navidrome deployment with
     *   downloads disabled would never self-heal and every track would stay unplayable.
     * TA3 (semantics): CR-I2/CR-I1 — the fallback engages on a witnessed typed refusal;
     *   `application/xml` on a `download.view` response is conclusive proof the endpoint
     *   answered a protocol envelope, not media.
     */
    @Test
    fun `a Subsonic protocol envelope (application-xml) on a download-view URL is a witnessed downloads-disabled failure -- the verified Navidrome shape`() {
        assertTrue(
            isDownloadsDisabledFailure(
                downloadUrl,
                StreamOpenOutcome.TranscodingRefused(advertised = "audio/flac", observed = "application/xml"),
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `isDownloadsDisabledFailure` with `text/xml; charset=utf-8`
     *   and `APPLICATION/JSON` observed Content-Types; asserts both `true`.
     * TA2 (user-observable): a server serializing the SAME protocol-envelope refusal with
     *   a charset parameter or in JSON (rather than bare `application/xml`) still triggers
     *   the fallback — a user is not left permanently stuck because of a minor header
     *   formatting difference between server implementations/versions.
     * TA3 (semantics): mirrors `TranscodingDetector.normalizeMime`'s own parameter-strip +
     *   lowercase normalization contract (I20) applied to this adjudicator's own check.
     */
    @Test
    fun `text-xml and application-json envelope shapes are also recognized, charset parameters included`() {
        assertTrue(
            isDownloadsDisabledFailure(
                downloadUrl,
                StreamOpenOutcome.TranscodingRefused(advertised = "audio/flac", observed = "text/xml; charset=utf-8"),
            ),
        )
        assertTrue(
            isDownloadsDisabledFailure(
                downloadUrl,
                StreamOpenOutcome.TranscodingRefused(advertised = "audio/flac", observed = "APPLICATION/JSON"),
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `isDownloadsDisabledFailure` with a `TranscodingRefused`
     *   whose observed MIME is `audio/mpeg` (a real audio family, not a protocol envelope);
     *   asserts `false`.
     * TA2 (user-observable): a server genuinely transcoding FLAC to MP3 on `download.view`
     *   must NOT be misdiagnosed as "downloads disabled" — the existing transcode-refusal
     *   surface (already user-visible, unrelated to this rite) is left untouched, and this
     *   rite's fallback never masks a real fidelity violation.
     * TA3 (semantics): CR-I1/CR-I2 boundary — this rite changes which URL is built on a
     *   witnessed downloads-disabled verdict only, never widens what counts as "disabled".
     */
    @Test
    fun `a genuine transcode -- non-envelope-shaped observed MIME -- is NOT a downloads-disabled witness`() {
        assertFalse(
            isDownloadsDisabledFailure(
                downloadUrl,
                StreamOpenOutcome.TranscodingRefused(advertised = "audio/flac", observed = "audio/mpeg"),
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `isDownloadsDisabledFailure` against `streamUrl` (a
     *   `stream.view?format=raw` URL) with both a 403 `Failed` and an envelope-shaped
     *   `TranscodingRefused` outcome; asserts `false` for both.
     * TA2 (user-observable): once a user's server has already fallen back to the
     *   `format=raw` fetch, a failure on THAT fetch is never misread as a fresh
     *   "downloads disabled" signal — no infinite fallback loop, no wrong diagnosis
     *   surfaced to the user.
     * TA3 (semantics): CR-I1 — `format=raw` is the compelled-raw lever, never itself
     *   classified into this rite's downloads-disabled taxonomy.
     */
    @Test
    fun `CR-I1 pin -- the stream-view format=raw fallback URL is NEVER adjudicated as a downloads-disabled failure, whatever the outcome`() {
        assertFalse(
            isDownloadsDisabledFailure(streamUrl, StreamOpenOutcome.Failed(httpCode = 403, reason = "Forbidden")),
        )
        assertFalse(
            isDownloadsDisabledFailure(
                streamUrl,
                StreamOpenOutcome.TranscodingRefused(advertised = "audio/flac", observed = "application/xml"),
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `isDownloadsDisabledFailure` with `Failed(httpCode=404)`
     *   for a download-view URL; asserts `false`.
     * TA2 (user-observable): a single mistyped/stale track id (404) on an otherwise
     *   downloads-ENABLED server does not wrongly flip that server's tracks to the
     *   fallback URL — bounding the named residual documented in this adjudicator's own
     *   KDoc to the envelope-shaped case only.
     * TA3 (semantics): CR-I3's typed set is narrow by design — only 403 and
     *   envelope-shaped refusals qualify.
     */
    @Test
    fun `a non-403 Failed outcome on a download-view URL is never a witness -- for example 404`() {
        assertFalse(
            isDownloadsDisabledFailure(downloadUrl, StreamOpenOutcome.Failed(httpCode = 404, reason = "Not Found")),
        )
    }

    /**
     * TA1 (what tested): Calls `isDownloadsDisabledFailure` with a `NetworkError` outcome
     *   for a download-view URL; asserts `false`.
     * TA2 (user-observable): a transient Wi-Fi hiccup or DNS blip while opening
     *   `download.view` never permanently pessimizes a server to the fallback URL — a user
     *   on a healthy, downloads-enabled server keeps getting the primary, highest-trust
     *   fetch even through occasional network weather.
     * TA3 (semantics): CR-I3 verbatim — "never on transport-level NetworkError ambiguity
     *   alone".
     */
    @Test
    fun `CR-I3 -- NetworkError is never a witness, network weather is never conflated with a typed refusal`() {
        assertFalse(
            isDownloadsDisabledFailure(downloadUrl, StreamOpenOutcome.NetworkError(cause = java.io.IOException("boom"))),
        )
    }

    // ---- isDownloadsDisabledFailure -- Success arm (cure wave finding W-3) ----

    /**
     * TA1 (what tested): Opens a REAL `download.view` URL (paren-balanced
     *   query string containing `/download.view?`) against a MockWebServer
     *   answering the Navidrome `EnableDownloads=false` shape (HTTP 200,
     *   `Content-Type: application/xml`, protocol-envelope body) with
     *   `advertisedMimeType = "audio/dsf"` (a DSD-family MIME); asserts the
     *   outcome is `StreamOpenOutcome.Success` (NOT `TranscodingRefused` —
     *   [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.compare]'s
     *   WL-19 DSD short-circuit fires first), then asserts
     *   `isDownloadsDisabledFailure` on that `Success` outcome is `true`.
     * TA2 (user-observable): a DSD track on a Navidrome server with downloads
     *   disabled now self-heals to `stream.view?format=raw` on the SECOND
     *   attempt, the same as every other codec family — before this cure the
     *   WL-19 short-circuit hid this cohort from the `TranscodingRefused`-keyed
     *   arm entirely, so a DSD listener on such a server stayed permanently
     *   stuck (every replay re-paying the doomed probe, surfacing as an opaque
     *   DSD parse failure) even after this rite shipped for every other format.
     * TA3 (semantics): cure wave finding W-3 (Noosphericus P1-1) — the third
     *   adjudicator arm, keyed on `Success` + envelope-shaped
     *   `NetworkInputStream.observedContentType` on a `download.view` URL.
     */
    @Test
    fun `W-3 -- a DSD-advertised track against a downloads-disabled Navidrome envelope surfaces as Success, not TranscodingRefused, and the Success arm still witnesses it`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/xml")
                .setBody(
                    """<subsonic-response status="failed" version="1.16.1"><error code="50" message="downloads are disabled"/></subsonic-response>""",
                ),
        )
        val realDownloadUrl = server.url("/rest/download.view")
            .newBuilder()
            .addQueryParameter("id", "s1")
            .addQueryParameter("v", "1.16.1")
            .addQueryParameter("c", "VoxMachina")
            .build()
            .toString()
        val outcome = NetworkInputStream.open(
            url = realDownloadUrl,
            client = OkHttpClient(),
            advertisedMimeType = "audio/dsf",
        )
        assertTrue(
            "WL-19's DSD short-circuit fires before the header-mismatch refusal can -- the outcome " +
                "must be Success, never TranscodingRefused, for a DSD-advertised track",
            outcome is StreamOpenOutcome.Success,
        )
        assertTrue(
            "the Success arm must witness the envelope-shaped Content-Type the DSD short-circuit " +
                "let through as a downloads-disabled failure",
            isDownloadsDisabledFailure(realDownloadUrl, outcome),
        )
        (outcome as StreamOpenOutcome.Success).stream.close()
    }

    /**
     * TA1 (what tested): Opens a REAL `download.view` URL against a MockWebServer
     *   answering a genuine DSD delivery (HTTP 200, `Content-Type: audio/x-dsf`,
     *   binary body) with `advertisedMimeType = "audio/dsf"`; asserts the outcome
     *   is `Success` and `isDownloadsDisabledFailure` on it is `false`.
     * TA2 (user-observable): a healthy Navidrome server with downloads ENABLED
     *   serving a genuine DSD file is never misdiagnosed as downloads-disabled —
     *   the new Success arm does not manufacture a false fallback for the
     *   overwhelming majority of DSD listeners whose server works correctly.
     * TA3 (semantics): W-3's own envelope-shape bound — a genuine audio-family
     *   Content-Type (even a DSD one) never satisfies [isEnvelopeShapedContentType],
     *   so the new arm cannot widen the false-positive class beyond arm 2's own
     *   bound.
     */
    @Test
    fun `W-3 negative -- a genuine DSD delivery -- binary body, audio-x-dsf Content-Type -- Success is never witnessed as downloads-disabled`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/x-dsf")
                .setBody("fake-dsd-bytes-not-an-envelope"),
        )
        val realDownloadUrl = server.url("/rest/download.view")
            .newBuilder()
            .addQueryParameter("id", "s1")
            .addQueryParameter("v", "1.16.1")
            .addQueryParameter("c", "VoxMachina")
            .build()
            .toString()
        val outcome = NetworkInputStream.open(
            url = realDownloadUrl,
            client = OkHttpClient(),
            advertisedMimeType = "audio/dsf",
        )
        assertTrue(outcome is StreamOpenOutcome.Success)
        assertFalse(
            "a genuine DSD binary delivery must never be witnessed as a downloads-disabled failure",
            isDownloadsDisabledFailure(realDownloadUrl, outcome),
        )
        (outcome as StreamOpenOutcome.Success).stream.close()
    }

    /**
     * TA1 (what tested): Opens a REAL `download.view` URL against a MockWebServer
     *   answering a clean 200 with `Content-Type: audio/flac` (an ordinary,
     *   non-DSD, non-envelope successful open) with `advertisedMimeType =
     *   "audio/flac"`; asserts the outcome is `Success` and
     *   `isDownloadsDisabledFailure` on it is `false`.
     * TA2 (user-observable): the overwhelming majority cohort — a healthy
     *   server, an ordinary lossless format, downloads enabled — is completely
     *   unaffected by the new Success arm; no new false-positive surface for
     *   non-DSD formats either.
     * TA3 (semantics): W-3's Success arm only fires on an envelope-shaped
     *   Content-Type; a genuine audio MIME on a successful open never satisfies
     *   that bound, matching arm 2's existing regression coverage.
     */
    @Test
    fun `W-3 regression -- an ordinary clean Success -- audio-flac Content-Type -- is never witnessed as downloads-disabled`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody("fake-flac-bytes"),
        )
        val realDownloadUrl = server.url("/rest/download.view")
            .newBuilder()
            .addQueryParameter("id", "s1")
            .addQueryParameter("v", "1.16.1")
            .addQueryParameter("c", "VoxMachina")
            .build()
            .toString()
        val outcome = NetworkInputStream.open(
            url = realDownloadUrl,
            client = OkHttpClient(),
            advertisedMimeType = "audio/flac",
        )
        assertTrue(outcome is StreamOpenOutcome.Success)
        assertFalse(isDownloadsDisabledFailure(realDownloadUrl, outcome))
        (outcome as StreamOpenOutcome.Success).stream.close()
    }

    /**
     * TA1 (what tested): Opens a REAL `stream.view?format=raw` URL (not
     *   `download.view`) against a MockWebServer answering an envelope-shaped
     *   200 (`Content-Type: application/xml`); asserts the outcome is `Success`
     *   and `isDownloadsDisabledFailure` on it is `false`.
     * TA2 (user-observable): mirrors the existing CR-I1 pin for arms 1/2 — once
     *   a server has already fallen back to `format=raw`, a response on THAT
     *   fetch (however shaped) is never misread as a fresh downloads-disabled
     *   signal, whichever arm would otherwise fire.
     * TA3 (semantics): CR-I1 — `isDownloadUrl` gates all three arms identically;
     *   the Success arm inherits the SAME URL-shape boundary, not a wider one.
     */
    @Test
    fun `W-3 CR-I1 pin -- the stream-view format=raw fallback URL is never witnessed as downloads-disabled via the Success arm either`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/xml")
                .setBody(
                    """<subsonic-response status="failed" version="1.16.1"><error code="50" message="downloads are disabled"/></subsonic-response>""",
                ),
        )
        val realStreamUrl = server.url("/rest/stream.view")
            .newBuilder()
            .addQueryParameter("id", "s1")
            .addQueryParameter("format", "raw")
            .addQueryParameter("v", "1.16.1")
            .addQueryParameter("c", "VoxMachina")
            .build()
            .toString()
        val outcome = NetworkInputStream.open(
            url = realStreamUrl,
            client = OkHttpClient(),
            advertisedMimeType = "audio/dsf",
        )
        assertTrue(outcome is StreamOpenOutcome.Success)
        assertFalse(isDownloadsDisabledFailure(realStreamUrl, outcome))
        (outcome as StreamOpenOutcome.Success).stream.close()
    }

    // ---- subsonicDownloadWitnessSink ---------------------------------------

    /**
     * TA1 (what tested): Constructs a [subsonicDownloadWitnessSink] over a
     *   [FakeServerEndpointDossierDao] and an `UnconfinedTestDispatcher`-backed scope;
     *   calls `onDownloadCapabilityWitness(false, LIVE_PROBE)`; asserts the DAO row's
     *   fields after `advanceUntilIdle()`.
     * TA2 (user-observable): the persisted verdict is the ONE mechanism a subsequent
     *   track's URL choice reads — a wrong field here (wrong endpointClass, wrong lane,
     *   a `true` written instead of `false`) means either the fallback never engages
     *   (track stays unplayable) or engages on the wrong server.
     * TA3 (semantics): mirrors
     *   `com.voxmachinaaudio.player.network.stream.DossierRangeWitnessSinkTest`'s own
     *   factory-scope-hand-off coverage shape (Antecessor ADAPTABLE precedent).
     */
    @Test
    fun `onDownloadCapabilityWitness hands off to the scope -- dao is untouched until the coroutine runs`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val dao = FakeServerEndpointDossierDao()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val sink = subsonicDownloadWitnessSink(dao = dao, scope = scope, serverId = "sub-1", clock = { 5_000L })

        sink.onDownloadCapabilityWitness(downloadsEnabled = false, attestationSource = AttestationSource.LIVE_PROBE)
        advanceUntilIdle()

        assertEquals(1, dao.recordedCalls.size)
        val row = dao.recordedCalls[0]
        assertEquals("sub-1", row.serverId)
        assertEquals(ServerLane.SUBSONIC, row.lane)
        assertEquals(SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD, row.endpointClass)
        assertEquals(false, row.rangeSupported)
        assertEquals(AttestationSource.LIVE_PROBE, row.attestationSource)
        assertEquals(5_000L, row.lastAttestedAtMs)
        assertNull("no version signal for this row shape", row.serverVersionOrBuild)
        assertNull(
            "negotiatedScheme is a subsonic-auth-only column -- never written by this sink",
            row.negotiatedScheme,
        )

        scope.cancel()
    }
}
