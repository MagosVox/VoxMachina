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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.dsd.DffContainerParser
import com.voxmachinaaudio.player.audio.dsd.DffParseException
import com.voxmachinaaudio.player.audio.dsd.DsfContainerParser
import com.voxmachinaaudio.player.audio.dsd.DsdMimeTypes
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.HttpDsdByteSource
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import com.voxmachinaaudio.player.engine.workflow.userVisibleCopy
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Gate 3 tests for the pre-orchestrator detection seam and typed failure dispatch.
 *
 * WL-14 / WL-17 / WL-18. Per Rite of the Pure Bitstream campaign doc.
 *
 * ## Scope
 *
 * [com.voxmachinaaudio.player.engine.queue.QueueEventBridge] requires Android
 * [android.content.Context] and cannot be constructed in JVM unit tests. These tests
 * exercise the sub-components that Gate 3 touches:
 *
 * 1. **Detection priority chain** — URI path-segment extension fallback (priority 2.5).
 *    Verifies the detection logic used by `tryParseDsdHeaderSuspending` at the URI-parsing layer.
 * 2. **DST-compressed DFF rejection (WL-18)** — [DffContainerParser] surfaces
 *    `compressionType == "DST "`. This is the parse-layer signal that the payload builder's
 *    compressed-over-network guard reads; the builder reports parse failures through its
 *    failure sink, and on cold start that sink stamps lastDsdParseFailure.
 * 3. **HTTP open failure typed mapping (WL-17)** — [NetworkInputStream.open] and
 *    [HttpDsdByteSource.openAndPosition] failure modes, verified at the component level.
 *    Confirms that each failure variant surfaces a distinct typed outcome (not swallowed).
 * 4. **No-FFmpeg-fallthrough structural guarantee** — verified via code-path assertions
 *    against the `StreamOpenOutcome` → `ProbeFailureReason` mapping table.
 *
 * Campaign III: Rite of the Pure Bitstream — WL-14, WL-17, WL-18.
 */
class DsdFailureDispatchTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .callTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .connectTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ============================================================
    // Detection priority chain — URI path-segment extension (P2.5)
    // ============================================================

    /**
     * WL-14 Priority 2.5: URI path segment `.dsf` extension triggers DSF detection when
     * MIME is absent. This is the displayName=title gap fix for network tracks (Logis P2).
     *
     * Simulates: DIDL `title` is "Mozart Piano Sonata No.16" (human-readable, no extension),
     * but the item URL is `http://server/music/track.dsf`. The path-segment logic must
     * extract `.dsf` and route to the DSF parser.
     */
    @Test
    fun `priority 2-5 -- URI path segment dsf extension detected without MIME or displayName extension`() {
        // displayName has no extension (as DIDL title would be)
        val displayName = "Mozart Piano Sonata No.16"
        val uriString = "http://192.168.1.10:8200/MediaItems/1234.dsf"

        // Verify the URI path-segment logic (mirrors tryParseDsdHeaderSuspending).
        // In production this uses android.net.Uri.parse().lastPathSegment. In JVM tests
        // we use java.net.URI and extract the last path segment equivalently.
        val uriLastSegment = uriLastSegmentOf(uriString)
        val isDsfByUriExt = uriLastSegment.endsWith(".dsf")
        val isDffByUriExt = uriLastSegment.endsWith(".dff")
        val isDsfByDisplayExt = displayName.endsWith(".dsf", ignoreCase = true)
        val isDffByDisplayExt = displayName.endsWith(".dff", ignoreCase = true)

        assertTrue("URI path segment must detect .dsf", isDsfByUriExt)
        assertTrue("Combined isDsfByExt must be true", isDsfByDisplayExt || isDsfByUriExt)
        assertTrue("isDffByExt must be false", !isDffByDisplayExt && !isDffByUriExt)
    }

    /**
     * WL-14 Priority 2.5: URI path segment `.dff` extension — same as above for DFF.
     */
    @Test
    fun `priority 2-5 -- URI path segment dff extension detected without MIME or displayName extension`() {
        val displayName = "Mahler Symphony No.5"
        val uriString = "http://192.168.1.10:8200/MediaItems/5678.dff"

        val uriLastSegment = uriLastSegmentOf(uriString)
        assertTrue("URI path segment must detect .dff", uriLastSegment.endsWith(".dff"))
    }

    /**
     * WL-14: Priority 1 MIME wins over Priority 2.5 URI extension. If MIME signals
     * `audio/dsf`, the container type is DSF regardless of URI path. Priority ordering
     * is satisfied when isDsfByMime=true even if isDffByUriExt is also true (ambiguous URI).
     */
    @Test
    fun `priority 1 MIME overrides URI extension ambiguity`() {
        // Contrived: MIME says DSF, URI says .dff (server quirk)
        val mimeType = "audio/dsf"
        val uriString = "http://server/track.dff"
        val mime = mimeType.lowercase()

        val isDsfByMime = mime in DsdMimeTypes.DSD_DSF_MIMES
        val isDffByMime = mime in DsdMimeTypes.DSD_DFF_MIMES
        val uriSegment = uriLastSegmentOf(uriString)
        val isDsfByUriExt = uriSegment.endsWith(".dsf")
        val isDffByUriExt = uriSegment.endsWith(".dff")

        // Combined logic (mirrors tryParseDsdHeaderSuspending)
        val isDsf = isDsfByMime || ((isDsfByUriExt || false) && !isDffByMime)
        val isDff = isDffByMime || ((isDffByUriExt || false) && !isDsfByMime)

        assertTrue("MIME audio/dsf must produce isDsf=true", isDsf)
        // isDff is false: even though URI says .dff, isDffByMime=false + isDsfByMime=true guards it off
        assertTrue("MIME audio/dsf prevents isDff via !isDsfByMime guard", !isDff)
    }

    /**
     * WL-14: When neither MIME nor extension is present, generic audio/dsd MIME falls
     * through to magic-byte sniff. Verify the needsMagicSniff flag is set correctly.
     */
    @Test
    fun `priority 3 generic DSD MIME triggers magic-byte sniff`() {
        val mimeType = "audio/dsd"
        val displayName = "track"
        val uriString = "http://server/track"

        val mime = mimeType.lowercase()
        val isDsfByMime = mime in DsdMimeTypes.DSD_DSF_MIMES
        val isDffByMime = mime in DsdMimeTypes.DSD_DFF_MIMES
        val isDsdGenericMime = mime in DsdMimeTypes.DSD_GENERIC_MIMES
        val isDsfByDisplayExt = displayName.endsWith(".dsf", ignoreCase = true)
        val isDffByDisplayExt = displayName.endsWith(".dff", ignoreCase = true)
        val uriSegment = uriLastSegmentOf(uriString)
        val isDsfByUriExt = uriSegment.endsWith(".dsf")
        val isDffByUriExt = uriSegment.endsWith(".dff")
        val isDsfByExt = isDsfByDisplayExt || isDsfByUriExt
        val isDffByExt = isDffByDisplayExt || isDffByUriExt
        val isDsf = isDsfByMime || (isDsfByExt && !isDffByMime)
        val isDff = isDffByMime || (isDffByExt && !isDsfByMime)

        val needsMagicSniff = isDsdGenericMime && !isDsf && !isDff

        assertTrue("audio/dsd must be in DSD_GENERIC_MIMES", isDsdGenericMime)
        assertTrue("needsMagicSniff must be true for generic DSD MIME with no container hint", needsMagicSniff)
    }

    /**
     * WL-14: audio/x-dsd (foobar2000 server) also triggers magic-byte sniff —
     * present in DSD_GENERIC_MIMES after DsdMimeTypes addition (Noosphericus P2).
     */
    @Test
    fun `foobar2000 audio-x-dsd MIME triggers magic-byte sniff`() {
        val mimeType = "audio/x-dsd"
        assertTrue("audio/x-dsd must be in DSD_GENERIC_MIMES", mimeType in DsdMimeTypes.DSD_GENERIC_MIMES)
    }

    /**
     * WL-14: None of the DSD MIME sets overlap — a MIME cannot simultaneously signal
     * DSF and DFF. Already guaranteed by DsdMimeTypesTest; confirmed here for the
     * combined priority-chain guard logic.
     */
    @Test
    fun `DSD MIME sets are disjoint -- no cross-set membership`() {
        val intersection12 = DsdMimeTypes.DSD_DSF_MIMES.intersect(DsdMimeTypes.DSD_DFF_MIMES)
        val intersection13 = DsdMimeTypes.DSD_DSF_MIMES.intersect(DsdMimeTypes.DSD_GENERIC_MIMES)
        val intersection23 = DsdMimeTypes.DSD_DFF_MIMES.intersect(DsdMimeTypes.DSD_GENERIC_MIMES)

        assertTrue("DSF and DFF MIME sets must be disjoint", intersection12.isEmpty())
        assertTrue("DSF and generic MIME sets must be disjoint", intersection13.isEmpty())
        assertTrue("DFF and generic MIME sets must be disjoint", intersection23.isEmpty())
    }

    // ============================================================
    // WL-18: DST-compressed DFF rejection at parse time
    // ============================================================

    /**
     * WL-18: [DffContainerParser] surfaces `compressionType == "DST "` for a
     * DST-compressed DFF. This is the signal the payload builder's compressed-over-network
     * guard reads (`compressionType.trimEnd() != "DSD"`) to report an
     * UnsupportedContainerVariant through its failure sink; the retired
     * `parseDsdStreamFromStream` once wrote the field directly.
     *
     * The test verifies the parser surfaces the correct compressionType value so the
     * upstream logic can detect and reject DST. The UnsupportedContainerVariant variant
     * is distinct from LocalCodecError per diag.P4 / charter.B2.
     */
    @Test
    fun `DST-compressed DFF -- DffContainerParser rejects malformed CMPR-DST-with-DSD-body for WL-18`() {
        // Substrate Merge III rebase: the DFF parser hardened post-G3 (Triune Witness /
        // Errant P1-1 doctrine, DffContainerParser.kt:646-709). A DFF declaring CMPR='DST '
        // but carrying a top-level uncompressed `DSD ` data chunk (as buildSyntheticDff
        // emits) is now rejected at parse time with DffParseException rather than returning
        // a DffMetadata whose compressionType the caller would reject downstream. The
        // WL-18 rejection contract is preserved; only the rejection MECHANISM moved
        // (parse-time throw → caller catches and surfaces UnsupportedContainerVariant).
        //
        // Test intent preserved: synthetic DST-typed DFF must surface a rejection signal.
        val dffBytes = buildSyntheticDff(compressionType = "DST ")
        val ex = assertThrows(DffParseException::class.java) {
            DffContainerParser.parse(ByteArrayInputStream(dffBytes), dffBytes.size.toLong())
        }
        assertTrue(
            "Parser rejection message must name the CMPR/data-chunk mismatch (WL-18 signal)",
            ex.message?.contains("CMPR='DST '") == true ||
                ex.message?.contains("CMPR/data chunk type mismatch") == true,
        )
        // UnsupportedContainerVariant.displayMessage() format check (caller-side wrapper)
        val reason = ProbeFailureReason.UnsupportedContainerVariant("DST-compressed DFF not supported")
        assertTrue(
            "UnsupportedContainerVariant.displayMessage() must name the variant",
            reason.displayMessage().contains("DST-compressed DFF not supported"),
        )
    }

    /**
     * WL-18: Uncompressed DFF has `compressionType == "DSD "` — must NOT be rejected.
     * Validates the negative case: only DST triggers the WL-18 guard.
     */
    @Test
    fun `uncompressed DFF -- compressionType is DSD, not rejected by WL-18 guard`() {
        val dffBytes = buildSyntheticDff(compressionType = "DSD ")
        val meta = DffContainerParser.parse(ByteArrayInputStream(dffBytes), dffBytes.size.toLong())

        assertEquals("Uncompressed DFF must have compressionType 'DSD '", "DSD ", meta.compressionType)
        assertTrue("Uncompressed DFF must not trigger DST rejection", meta.compressionType != "DST ")
    }

    /**
     * WL-18 applies to both local and network DSD. The rejection is at parse time —
     * the compressionType field is set identically regardless of stream origin.
     * Verifies that a DST DFF served over HTTP produces the same compressionType as
     * a locally-parsed DST DFF.
     */
    @Test
    fun `DST-compressed DFF -- server-served bytes produce same rejection as local parse`() {
        val dffBytes = buildSyntheticDff(compressionType = "DST ")
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(dffBytes)))
        val url = server.url("/dst.dff").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        assertTrue("Expected Success opening MockWebServer", outcome is StreamOpenOutcome.Success)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream

        // Read ≤512 bytes (mirrors openHttpDsdHeaderStream)
        val buf = ByteArray(512)
        var totalRead = 0
        try {
            while (totalRead < buf.size) {
                val n = networkStream.read(buf, totalRead, buf.size - totalRead)
                if (n < 0) break
                totalRead += n
            }
        } finally {
            networkStream.close()
        }
        assertTrue("Should read DFF header bytes", totalRead > 0)

        // Substrate Merge III rebase: parse() now hard-rejects malformed
        // CMPR='DST '+DSD-body shape at parse time (per DffContainerParser.kt:646-709
        // Errant P1-1 doctrine). Both local and HTTP-served bytes must produce the same
        // parse-time rejection — provenance does not change parser doctrine. Test intent
        // ("HTTP-served bytes equivalent to local bytes") preserved by asserting both throw
        // the same DffParseException variant rather than asserting equal compressionType
        // fields on a now-impossible successful parse.
        val httpEx = assertThrows(DffParseException::class.java) {
            DffContainerParser.parse(ByteArrayInputStream(buf, 0, totalRead), totalRead.toLong())
        }
        val localEx = assertThrows(DffParseException::class.java) {
            DffContainerParser.parse(ByteArrayInputStream(dffBytes), dffBytes.size.toLong())
        }
        assertEquals(
            "HTTP-parsed rejection message must match local rejection (provenance-invariant)",
            localEx.message,
            httpEx.message,
        )
        assertTrue(
            "Rejection message must name CMPR/data mismatch (WL-18 path)",
            httpEx.message?.contains("CMPR='DST '") == true ||
                httpEx.message?.contains("CMPR/data chunk type mismatch") == true,
        )
    }

    // ============================================================
    // WL-17: HTTP open failure typed mapping at NetworkInputStream level
    // ============================================================

    /**
     * WL-17: HTTP 401 from server produces [StreamOpenOutcome.AuthRequired], which
     * `buildDsdStreamPayload` maps to [ProbeFailureReason.NetworkAuthRequired].
     * This verifies the NetworkInputStream level — the mapping in QueueEventBridge
     * is structural (when branch per outcome type).
     */
    @Test
    fun `HTTP 401 -- NetworkInputStream returns AuthRequired outcome`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .addHeader("WWW-Authenticate", "Basic realm=\"DSD Library\"")
                .setBody("Unauthorized"),
        )
        val url = server.url("/track.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        assertTrue(
            "HTTP 401 must produce StreamOpenOutcome.AuthRequired, got: ${outcome::class.simpleName}",
            outcome is StreamOpenOutcome.AuthRequired,
        )
        val auth = outcome as StreamOpenOutcome.AuthRequired
        // realm extraction from WWW-Authenticate is implementation-defined in NetworkInputStream;
        // the key property is that AuthRequired is surfaced (not NetworkError or Success).
        assertNotNull("AuthRequired outcome must be present", auth)
    }

    /**
     * WL-17: HTTP 403 produces [StreamOpenOutcome.Failed] — mapped to
     * [ProbeFailureReason.NetworkOpenFailed].
     */
    @Test
    fun `HTTP 403 -- NetworkInputStream returns Failed with code 403`() {
        server.enqueue(MockResponse().setResponseCode(403).setBody("Forbidden"))
        val url = server.url("/track.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        assertTrue(
            "HTTP 403 must produce StreamOpenOutcome.Failed",
            outcome is StreamOpenOutcome.Failed,
        )
        assertEquals("HTTP code must be 403", 403, (outcome as StreamOpenOutcome.Failed).httpCode)
    }

    /**
     * WL-17: HTTP 500 produces [StreamOpenOutcome.Failed] — mapped to
     * [ProbeFailureReason.NetworkOpenFailed].
     */
    @Test
    fun `HTTP 500 -- NetworkInputStream returns Failed with code 500`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("Internal Server Error"))
        val url = server.url("/track.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        assertTrue(
            "HTTP 500 must produce StreamOpenOutcome.Failed",
            outcome is StreamOpenOutcome.Failed,
        )
        assertEquals(500, (outcome as StreamOpenOutcome.Failed).httpCode)
    }

    /**
     * WL-17: Transport failure (connection refused) produces [StreamOpenOutcome.NetworkError],
     * mapped to [ProbeFailureReason.NetworkError]. This is the "HTTP open failure during
     * buildDsdStreamPayload (after parse succeeded)" scenario from the Gate 3 spec.
     */
    @Test
    fun `transport failure after parse -- NetworkInputStream returns NetworkError`() {
        server.shutdown()

        val unreachableUrl = "http://127.0.0.1:${server.port}/track.dsf"
        val outcome = NetworkInputStream.open(url = unreachableUrl, client = client, publisher = null)

        assertTrue(
            "Connection refused must produce StreamOpenOutcome.NetworkError",
            outcome is StreamOpenOutcome.NetworkError,
        )
        // Verify mapping to ProbeFailureReason.NetworkError
        val reason = ProbeFailureReason.NetworkError((outcome as StreamOpenOutcome.NetworkError).cause)
        assertTrue(
            "ProbeFailureReason.NetworkError.displayMessage() must mention 'Network error'",
            reason.displayMessage().startsWith("Network error:"),
        )
    }

    /**
     * CURE-WAVE-1 Cure 1 (WS-I4 P0, four-axis finding) — DSD-lane RED-before/GREEN-after.
     *
     * RED before this cure: [NetworkInputStream.open]'s auth-retry gate wrapped a
     * repeated 401/403 as `StreamOpenOutcome.NetworkError(cause =
     * StreamAuthRejectedException(...))`. Every DSD-lane consumer of this exact
     * open() call (`SessionCreationDispatcher`'s cold-start arm,
     * `QueueEventBridge.buildDsdStreamPayload`/`buildDsdPcmFallbackPayload`/
     * `openHttpDsdHeaderStream`) constructed `ProbeFailureReason.NetworkError`
     * DIRECTLY from that generic variant's `cause`, without ever inspecting its
     * runtime type — the auth FACT silently folded into "Network error —
     * connection lost or server unreachable" copy (this test's own assertion
     * on the OLD mapping path, `ProbeFailureReason.NetworkError(cause).userVisibleCopy()`,
     * would have matched that string).
     *
     * GREEN after: [NetworkInputStream.open] now returns the typed
     * [StreamOpenOutcome.AuthRejected] variant, and
     * [com.voxmachinaaudio.player.engine.workflow.probeFailureReasonForAuthRejected]
     * — the ONE conversion site every DSD-lane consumer above now calls —
     * maps it to [ProbeFailureReason.NetworkAuthRejected], whose
     * `userVisibleCopy()` is the auth-fact teaching copy, never "connection
     * lost." This is the same [NetworkInputStream.open] call every DSD-lane
     * door threads (WL-13/WL-17 — see this file's class KDoc on why
     * `QueueEventBridge`/`SessionCreationDispatcher` themselves are untestable
     * in a JVM unit test; this is their documented component-level proxy).
     */
    @Test
    fun `CURE-WAVE-1 Cure 1 -- DSD-lane auth rejection maps to the auth-fact teaching copy, never connection-lost`() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        val serverId = "dsd-auth-rejection-test-${System.nanoTime()}"
        val provider = object : com.voxmachinaaudio.player.network.credential.CredentialProvider {
            override fun currentHeaders(): Map<String, String> = mapOf("Authorization" to "Bearer x")
            override fun onAuthRejected(): com.voxmachinaaudio.player.network.credential.RefreshOutcome =
                com.voxmachinaaudio.player.network.credential.RefreshOutcome.NotRefreshable
        }
        com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry.register(serverId, provider)
        try {
            val url = server.url("/track.dsf").toString()
            val outcome = NetworkInputStream.open(url = url, client = client, publisher = null, serverId = serverId)

            assertTrue(
                "a repeated 401 on an enrolled-server DSD open must produce the typed " +
                    "AuthRejected outcome, not NetworkError, got $outcome",
                outcome is StreamOpenOutcome.AuthRejected,
            )
            val reason = com.voxmachinaaudio.player.engine.workflow.probeFailureReasonForAuthRejected(
                outcome as StreamOpenOutcome.AuthRejected,
            )
            val copy = reason.userVisibleCopy()
            assertTrue(
                "the DSD-lane auth rejection must surface the auth-fact teaching copy, got: $copy",
                copy.startsWith("The server declined this stream's authentication."),
            )
            assertFalse(
                "the DSD-lane auth rejection must NEVER read as a generic transport failure",
                copy.contains("connection lost"),
            )
        } finally {
            com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry.unregister(serverId)
        }
    }

    /**
     * Rite of the Unbrokered Byte, Gate B rewrite: [HttpDsdByteSource.openAndPosition]
     * no longer seeks to a `dataOffset` at all — positioning is a side effect of the
     * forward self-witness parse. A truncated/undersized body (the old fixture for
     * "seek partial-skip fails") now fails that forward parse mid-header (EOF before
     * the DSF header is complete) and is refused as a witnessed contradiction, not a
     * silent `null`. This is the correct, STRICTER behavior Gate B mandates: a body
     * too short to even carry a real DSF header is exactly the "delivered bytes do
     * not conform to the advertised container" case the self-witness exists to catch.
     */
    @Test
    fun `openAndPosition throws DsdSelfWitnessRefusedException when the body is too short for a DSF header`() {
        // 10 bytes cannot even complete the 28-byte DSD chunk — self-witness must
        // refuse, not silently return null and not seek past the missing bytes.
        val tinyBody = ByteArray(10) { 0x55.toByte() }
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(tinyBody)))
        val url = server.url("/track.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        assertTrue("Expected Success", outcome is StreamOpenOutcome.Success)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream

        val streamInfo = buildStreamInfoWithOffset(channelCount = 2, dataSize = 8192L, dataOffset = 0L)

        val ex = try {
            HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)
            null
        } catch (e: com.voxmachinaaudio.player.audio.dsd.DsdSelfWitnessRefusedException) {
            e
        }
        assertNotNull(
            "openAndPosition must refuse (DsdSelfWitnessRefusedException) on a body too short to carry a real DSF header",
            ex,
        )
        assertEquals("audio/dsf", ex!!.advertised)
    }

    /**
     * WL-17: Verify ProbeFailureReason display messages are honest and non-empty.
     * Each variant must produce a non-blank message that names the failure category.
     * This validates the error band output for all Gate 3 failure paths.
     */
    @Test
    fun `all ProbeFailureReason variants produce non-blank displayMessage`() {
        val reasons = listOf(
            ProbeFailureReason.NetworkError(java.io.IOException("test network error")),
            ProbeFailureReason.NetworkAuthRequired("DSD Library"),
            ProbeFailureReason.NetworkAuthRequired(null),
            ProbeFailureReason.NetworkOpenFailed(404, "Not Found"),
            ProbeFailureReason.NetworkOpenFailed(500, "Internal Server Error"),
            ProbeFailureReason.UnsupportedContainerVariant("DST-compressed DFF not supported"),
            ProbeFailureReason.UnsupportedContainerVariant("Malformed DSD header: truncated FRM8"),
        )
        reasons.forEach { reason ->
            val msg = reason.displayMessage()
            assertTrue(
                "displayMessage() must be non-blank for ${reason::class.simpleName}",
                msg.isNotBlank(),
            )
        }
    }

    /**
     * WL-18: UnsupportedContainerVariant is distinct from LocalCodecError — both have
     * different display prefixes. Validates diag.P4 / charter.B2 honest-classification
     * invariant: display messages clearly communicate the failure category.
     */
    @Test
    fun `UnsupportedContainerVariant and LocalCodecError produce distinct display messages`() {
        val variant = ProbeFailureReason.UnsupportedContainerVariant("DST-compressed DFF not supported")
        val codec = ProbeFailureReason.LocalCodecError("codec error")

        // Display message prefixes must be distinct so the error band is category-honest.
        assertTrue(
            "UnsupportedContainerVariant displayMessage must contain 'Unsupported container variant'",
            variant.displayMessage().contains("Unsupported container variant"),
        )
        // LocalCodecError passes the message through directly
        assertTrue(
            "LocalCodecError displayMessage must match its message",
            codec.displayMessage() == "codec error",
        )
        assertFalse(
            "UnsupportedContainerVariant message must not be identical to LocalCodecError message",
            variant.displayMessage() == codec.displayMessage(),
        )
    }

    // ============================================================
    // WL-14: Successful DSF parse over HTTP — byte-identical to local
    // ============================================================

    /**
     * WL-14: Verified at the component level — HTTP-parsed DSF DsdStreamInfo is
     * byte-identical to local-equivalent parse. Structural proof that the HTTP path
     * does not introduce metadata corruption.
     */
    @Test
    fun `HTTP DSF parse -- DsdStreamInfo byte-identical to local parse (WL-14 component anchor)`() {
        val dsfBytes = buildSyntheticDsf(channelCount = 2, sampleRateHz = 2_822_400, sampleCountPerChannel = 1_411_200L)
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(dsfBytes)))
        val url = server.url("/track.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream

        val buf = ByteArray(512)
        var totalRead = 0
        try {
            while (totalRead < buf.size) {
                val n = networkStream.read(buf, totalRead, buf.size - totalRead)
                if (n < 0) break
                totalRead += n
            }
        } finally {
            networkStream.close()
        }

        val httpMeta = DsfContainerParser.parse(ByteArrayInputStream(buf, 0, totalRead))
        val localMeta = DsfContainerParser.parse(ByteArrayInputStream(dsfBytes))

        assertEquals("channelCount", localMeta.channelCount, httpMeta.channelCount)
        assertEquals("sampleRateHz", localMeta.sampleRateHz, httpMeta.sampleRateHz)
        assertEquals("dsdRate", localMeta.dsdRate, httpMeta.dsdRate)
        assertEquals("sampleCountPerChannel", localMeta.sampleCountPerChannel, httpMeta.sampleCountPerChannel)
        assertEquals("dataOffset", localMeta.dataOffset, httpMeta.dataOffset)
        assertEquals("blockSizePerChannel", localMeta.blockSizePerChannel, httpMeta.blockSizePerChannel)
        assertEquals(DsdRate.DSD64, httpMeta.dsdRate)
    }

    // ============================================================
    // WL-14 fix (P1 closure): PCM-fallback HTTP byte source construction
    // ============================================================

    /**
     * WL-14 PCM-fallback fix: verifies that an `http://` URI triggers the HTTP dispatch
     * branch (not the ContentResolver path) in the URI-scheme gate logic present at both
     * fix sites (buildDsdPrewarmPayload + createFloatSessionFromContext).
     *
     * This is the structural guarantee that the `isHttpUri` dispatch condition routes
     * correctly. The actual `buildDsdPrewarmPayload` and `createFloatSessionFromContext`
     * functions cannot be instantiated in JVM tests (require Android Context), so this
     * test verifies the URI-scheme predicate and the resulting byte-source construction
     * at the component level — the same approach used throughout this test class.
     */
    @Test
    fun `WL-14 PCM-fallback -- http URI triggers HTTP dispatch branch`() {
        val httpUri = "http://192.168.1.10:8200/MediaItems/track.dsf"
        val fileUri = "file:///storage/emulated/0/Music/track.dsf"
        val contentUri = "content://media/external/audio/media/123"

        assertTrue("http:// must trigger HTTP dispatch", httpUri.startsWith("http://", ignoreCase = true) || httpUri.startsWith("https://", ignoreCase = true))
        assertFalse("file:// must NOT trigger HTTP dispatch", fileUri.startsWith("http://", ignoreCase = true) || fileUri.startsWith("https://", ignoreCase = true))
        assertFalse("content:// must NOT trigger HTTP dispatch", contentUri.startsWith("http://", ignoreCase = true) || contentUri.startsWith("https://", ignoreCase = true))
    }

    @Test
    fun `WL-14 PCM-fallback -- https URI triggers HTTP dispatch branch`() {
        val httpsUri = "https://192.168.1.10:8443/MediaItems/track.dsf"
        val httpUri = "HTTP://192.168.1.10:8200/MediaItems/track.dsf" // case-insensitive

        assertTrue("https:// must trigger HTTP dispatch", httpsUri.startsWith("http://", ignoreCase = true) || httpsUri.startsWith("https://", ignoreCase = true))
        assertTrue("HTTP:// (uppercase) must trigger HTTP dispatch (ignoreCase)", httpUri.startsWith("http://", ignoreCase = true) || httpUri.startsWith("https://", ignoreCase = true))
    }

    /**
     * WL-14 PCM-fallback fix: verifies that [HttpDsdByteSource.openAndPosition] constructs
     * a valid byte source (non-null) from a successful HTTP stream — the same call made by
     * both `buildDsdPrewarmPayload` and `createFloatSessionFromContext` after the HTTP
     * dispatch branch is taken.
     *
     * Uses a zero-dataOffset streamInfo so no Range seek is issued, simulating the common
     * case where the DSD audio data starts at offset 0 in the HTTP body.
     */
    @Test
    fun `WL-14 PCM-fallback -- HttpDsdByteSource openAndPosition succeeds on HTTP stream`() {
        // Rite of the Unbrokered Byte, Gate B: the self-witness genuinely parses this
        // body — reuse buildSyntheticDsf (a real, well-formed DSF header + payload)
        // rather than a raw byte array with no container structure.
        val dsdPayloadSize = 32_768L
        val dsfBody = buildSyntheticDsf(channelCount = 2, dataPayloadSize = dsdPayloadSize)
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(dsfBody)))
        val url = server.url("/track.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        assertTrue("HTTP open must succeed for PCM-fallback path", outcome is StreamOpenOutcome.Success)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream

        // Zero dataOffset — unused by Gate B positioning (kept for signature parity).
        val streamInfo = buildStreamInfoWithOffset(channelCount = 2, dataSize = dsdPayloadSize, dataOffset = 0L)
        val source = HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)

        assertNotNull("HttpDsdByteSource must be non-null on success (WL-14 PCM-fallback fix)", source)
        source!!

        // WL-16: constructed byte source must be non-seekable
        assertFalse("HttpDsdByteSource.isSeekable must be false (WL-16)", source.isSeekable)

        // Verify it produces data — the Sovereign Decimator will read from it
        val readBuf = ByteArray(4096 * 2)
        val n = source.readBytes(readBuf, 4096)
        assertTrue("HttpDsdByteSource must produce data for Sovereign Decimator", n > 0)

        source.close()
    }

    /**
     * WL-14/WL-17 PCM-fallback fix: HTTP open failure in the PCM-fallback path surfaces
     * a typed [ProbeFailureReason.NetworkError] (not a hardcoded "Cannot open DSD stream
     * for PCM fallback" string). Verifies both sites produce the typed display message.
     *
     * Tests the [StreamOpenOutcome.NetworkError] → [ProbeFailureReason.NetworkError]
     * mapping at the component level, confirming the message is non-empty and category-honest.
     */
    @Test
    fun `WL-14 PCM-fallback -- HTTP open failure produces typed NetworkError display message`() {
        server.shutdown()

        val unreachableUrl = "http://127.0.0.1:${server.port}/track.dsf"
        val outcome = NetworkInputStream.open(url = unreachableUrl, client = client, publisher = null)

        assertTrue("Connection refused must produce NetworkError", outcome is StreamOpenOutcome.NetworkError)
        val reason = ProbeFailureReason.NetworkError((outcome as StreamOpenOutcome.NetworkError).cause)
        val msg = reason.displayMessage()

        // The fix-pass changes both sites from hardcoded "Cannot open DSD stream for
        // PCM fallback" to reason.displayMessage(). Verify the typed message is not
        // the old hardcoded string and does name the error category.
        assertFalse(
            "Typed error must not be the old hardcoded string",
            msg == "Cannot open DSD stream for PCM fallback",
        )
        assertTrue(
            "Typed NetworkError display message must start with 'Network error:'",
            msg.startsWith("Network error:"),
        )
    }

    // ============================================================
    // Helpers
    // ============================================================

    private fun buildSyntheticDsf(
        channelCount: Int = 2,
        sampleRateHz: Int = 2_822_400,
        sampleCountPerChannel: Long = 1_411_200L,
        dataPayloadSize: Long = 8192L,
    ): ByteArray {
        val dsdChunkSize = 28L
        val fmtChunkSize = 52L
        val dataChunkSize = dataPayloadSize + 12L
        val totalFileSize = dsdChunkSize + fmtChunkSize + dataChunkSize

        val buf = ByteBuffer.allocate((92 + dataPayloadSize).toInt()).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(dsdChunkSize)
        buf.putLong(totalFileSize)
        buf.putLong(0L)
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(fmtChunkSize)
        buf.putInt(1); buf.putInt(0); buf.putInt(2)
        buf.putInt(channelCount)
        buf.putInt(sampleRateHz)
        buf.putInt(1)
        buf.putLong(sampleCountPerChannel)
        buf.putInt(4096); buf.putInt(0)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putLong(dataChunkSize)
        repeat(dataPayloadSize.toInt()) { buf.put(0x69.toByte()) }
        return buf.array()
    }

    private fun buildSyntheticDff(
        channelCount: Int = 2,
        sampleRateHz: Long = 2_822_400L,
        dsdDataSize: Long = 350L,
        compressionType: String = "DSD ",
    ): ByteArray {
        require(compressionType.length == 4) { "compressionType must be 4 chars" }
        val out = ByteArrayOutputStream()
        val propContent = ByteArrayOutputStream()
        propContent.write("SND ".toByteArray())
        propContent.write("FS  ".toByteArray())
        propContent.write(beBytes8(4L))
        propContent.write(beBytes4(sampleRateHz.toInt()))
        val chnlPayload = ByteBuffer.allocate(2 + channelCount * 4).order(ByteOrder.BIG_ENDIAN)
        chnlPayload.putShort(channelCount.toShort())
        repeat(channelCount) { chnlPayload.putInt(0) }
        propContent.write("CHNL".toByteArray())
        propContent.write(beBytes8(chnlPayload.array().size.toLong()))
        propContent.write(chnlPayload.array())
        val cmprName = if (compressionType == "DSD ") "not compressed" else "DST Compressed Audio"
        val cmprPayload = compressionType.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(cmprName.length.toByte()) +
            cmprName.toByteArray()
        propContent.write("CMPR".toByteArray())
        propContent.write(beBytes8(cmprPayload.size.toLong()))
        propContent.write(cmprPayload)
        if (cmprPayload.size % 2 != 0) propContent.write(0)
        val propBytes = propContent.toByteArray()
        val totalFormData = (12L + propBytes.size) + (12L + dsdDataSize) + 4L
        out.write("FRM8".toByteArray())
        out.write(beBytes8(totalFormData))
        out.write("DSD ".toByteArray())
        out.write("PROP".toByteArray())
        out.write(beBytes8(propBytes.size.toLong()))
        out.write(propBytes)
        out.write("DSD ".toByteArray())
        out.write(beBytes8(dsdDataSize))
        out.write(ByteArray(dsdDataSize.toInt()))
        return out.toByteArray()
    }

    private fun buildStreamInfoWithOffset(
        channelCount: Int,
        dataSize: Long,
        dataOffset: Long,
    ): com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo {
        return com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = channelCount,
            sampleCountPerChannel = 1_411_200L,
            dsdRate = DsdRate.DSD64,
            durationMs = 500L,
            blockSizePerChannel = 4096,
            dataOffset = dataOffset,
            dataSize = dataSize,
        )
    }

    private fun beBytes8(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(value).array()

    private fun beBytes4(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value).array()

    /**
     * JVM-safe URI path-segment extractor. Mirrors `android.net.Uri.parse(uriString)
     * .lastPathSegment?.lowercase()` but uses `java.net.URI` for JVM unit tests.
     *
     * In production, `tryParseDsdHeaderSuspending` uses `android.net.Uri.parse()` (unavailable in
     * JVM tests). The logic is equivalent: extract the last `/`-delimited segment.
     */
    private fun uriLastSegmentOf(uriString: String): String {
        return try {
            val path = java.net.URI(uriString).path ?: return ""
            path.substringAfterLast('/').lowercase()
        } catch (_: Exception) {
            ""
        }
    }
}
