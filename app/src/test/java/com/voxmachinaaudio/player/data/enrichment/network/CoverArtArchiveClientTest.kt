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

package com.voxmachinaaudio.player.data.enrichment.network

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

/**
 * [CoverArtArchiveClient] — Rite of the Attested Identity, Gate 3 ("Network
 * drip"). `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G3,
 * §7 INV-5. All HTTP against a fake [MockWebServer] — never the real Cover
 * Art Archive / Internet Archive services.
 *
 * **Redirect-to-real-host tests use a loopback [Dns] override** — the
 * production [CoverArtArchiveClient.isAllowedIaHost] check is asserted
 * against the LITERAL hostname string in the `Location` header (e.g.
 * `"archive.org"`), then the (test-only) DNS override routes that hostname
 * to the loopback [MockWebServer] instance so the "allowlisted redirect IS
 * followed" path is exercised end-to-end without ever touching the real
 * internet — the client under test runs its REAL allowlist logic, only DNS
 * resolution is faked.
 */
class CoverArtArchiveClientTest {

    private lateinit var server: MockWebServer

    // Resolves every hostname to loopback — lets a Location header naming
    // "archive.org" / "coverartarchive.org" actually connect to the local
    // MockWebServer instance, so the redirect-follow branch is exercised for
    // real (not merely unit-tested against the bare predicate).
    private val loopbackDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        EnrichmentHostRateLimiter.resetForTest()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun clientUnderTest(): CoverArtArchiveClient = CoverArtArchiveClient(
        client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(loopbackDns)
            .build(),
        baseUrl = server.url("/").toString().trimEnd('/'),
    )

    // -- Allowlist predicate (pure, no I/O) --------------------------------

    @Test
    fun `isAllowedIaHost accepts coverartarchive-org`() {
        assertTrue(CoverArtArchiveClient.isAllowedIaHost("coverartarchive.org"))
    }

    @Test
    fun `isAllowedIaHost accepts archive-org`() {
        assertTrue(CoverArtArchiveClient.isAllowedIaHost("archive.org"))
    }

    @Test
    fun `isAllowedIaHost accepts a us archive-org shard`() {
        assertTrue(CoverArtArchiveClient.isAllowedIaHost("ia801234.us.archive.org"))
    }

    @Test
    fun `isAllowedIaHost accepts a ca archive-org datanode`() {
        // The regional-shard family the IA CDN began redirecting to in the
        // field (2026-08) — dn*****.ca.archive.org. Broadened allowlist
        // (Regent-ruled 2026-08-06: "as long as it's IA, it's fine").
        assertTrue(CoverArtArchiveClient.isAllowedIaHost("dn721609.ca.archive.org"))
    }

    @Test
    fun `isAllowedIaHost rejects an unrelated host`() {
        assertFalse(CoverArtArchiveClient.isAllowedIaHost("evil.example.com"))
    }

    @Test
    fun `isAllowedIaHost rejects a host that merely contains archive-org as a substring`() {
        // e.g. "archive.org.evil.com" must NOT pass a naive substring/contains check.
        assertFalse(CoverArtArchiveClient.isAllowedIaHost("archive.org.evil.com"))
        assertFalse(CoverArtArchiveClient.isAllowedIaHost("notus.archive.org.attacker.net"))
    }

    // -- extractMbidFromLocator (pure, no I/O) — Rite of the Graven Verso, GV-18 --

    @Test
    fun `extractMbidFromLocator recovers the release mbid from an IA release-group-fallback locator`() {
        assertEquals(
            "30702389-5c67-4438-9ea0-2351c8de0f1d",
            CoverArtArchiveClient.extractMbidFromLocator(
                "https://archive.org/download/mbid-30702389-5c67-4438-9ea0-2351c8de0f1d/mbid-30702389-5c67-4438-9ea0-2351c8de0f1d-1200.jpg",
            ),
        )
    }

    @Test
    fun `extractMbidFromLocator recovers the release mbid from a direct release-leg locator`() {
        assertEquals(
            "aaaaaaaa-1111-2222-3333-444444444444",
            CoverArtArchiveClient.extractMbidFromLocator(
                "https://archive.org/download/mbid-aaaaaaaa-1111-2222-3333-444444444444/cover.jpg",
            ),
        )
    }

    @Test
    fun `extractMbidFromLocator returns null for a locator with no mbid- segment`() {
        assertNull(CoverArtArchiveClient.extractMbidFromLocator("https://example.invalid/art.jpg"))
    }

    @Test
    fun `extractMbidFromLocator returns null for a malformed, short id — fails closed, never guesses`() {
        assertNull(
            CoverArtArchiveClient.extractMbidFromLocator("https://archive.org/download/mbid-1234/cover.jpg"),
        )
    }

    @Test
    fun `extractMbidFromLocator returns null for upper-case hex — MBIDs are canonically lower-case`() {
        assertNull(
            CoverArtArchiveClient.extractMbidFromLocator(
                "https://archive.org/download/mbid-AAAAAAAA-1111-2222-3333-444444444444/cover.jpg",
            ),
        )
    }

    // -- No-redirect happy path --------------------------------------------

    @Test
    fun `a direct 200 image response is Found`() = runTest {
        server.enqueue(
            MockResponse(code = 200, body = "fake-image-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        val result = clientUnderTest().fetchFrontCoverLocator("release-1")
        assertTrue(result is CoverArtResult.Found)
    }

    @Test
    fun `a direct 404 is NoArt — honest absence, not a failure`() = runTest {
        server.enqueue(MockResponse(code = 404))
        val result = clientUnderTest().fetchFrontCoverLocator("release-1")
        assertEquals(CoverArtResult.NoArt, result)
    }

    // -- Redirect allowlist ---------------------------------------------

    @Test
    fun `a redirect to an allowlisted IA host is followed and validated`() = runTest {
        val port = server.port
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", "http://archive.org:$port/image/1.jpg").build(),
        )
        server.enqueue(
            MockResponse(code = 200, body = "fake-image-bytes")
                .newBuilder().addHeader("Content-Type", "image/png").build(),
        )

        val result = clientUnderTest().fetchFrontCoverLocator("release-1")

        assertTrue("expected Found, got $result", result is CoverArtResult.Found)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a TWO-hop IA redirect chain (307 then 302) is followed to the image — field regression`() = runTest {
        // The IA CDN's real 2026-08 topology: coverartarchive.org 307 ->
        // archive.org/download 302 -> dn*.ca.archive.org 200 image. The prior
        // single-hop follow failed closed on the second 302 (ia_http_302),
        // stalling every art fetch. Both intermediate hosts are .archive.org.
        val port = server.port
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", "http://archive.org:$port/download/mbid/x.jpg").build(),
        )
        server.enqueue(
            MockResponse(code = 302)
                .newBuilder().addHeader("Location", "http://dn721609.ca.archive.org:$port/0/items/x.jpg").build(),
        )
        server.enqueue(
            MockResponse(code = 200, body = "fake-image-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )

        val result = clientUnderTest().fetchFrontCoverLocator("release-1")

        assertTrue("expected Found across a 2-hop chain, got $result", result is CoverArtResult.Found)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `the stored locator is the FIRST IA url, not the ephemeral terminal datanode`() = runTest {
        val port = server.port
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", "http://archive.org:$port/download/mbid/x.jpg").build(),
        )
        server.enqueue(
            MockResponse(code = 302)
                .newBuilder().addHeader("Location", "http://dn721609.ca.archive.org:$port/0/items/x.jpg").build(),
        )
        server.enqueue(
            MockResponse(code = 200, body = "fake-image-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )

        val result = clientUnderTest().fetchFrontCoverLocator("release-1") as CoverArtResult.Found

        // Store the STABLE archive.org/download url — downloadArt re-resolves
        // the chain fresh, so an ephemeral datanode reassignment never
        // staleness-breaks the stored locator.
        assertTrue(
            "locator should be the stable archive.org/download url, not the dn* datanode; got ${result.locator}",
            result.locator.contains("/download/") && !result.locator.contains("dn721609"),
        )
    }

    @Test
    fun `a redirect chain exceeding the hop ceiling fails closed to Silent`() = runTest {
        val port = server.port
        // Every hop targets an allowlisted host, so ONLY the bounded hop
        // ceiling stops the follow — a pathological IA redirect loop can never
        // spin the fetch.
        repeat(CoverArtArchiveClient.MAX_REDIRECT_HOPS + 2) {
            server.enqueue(
                MockResponse(code = 302)
                    .newBuilder().addHeader("Location", "http://archive.org:$port/hop$it.jpg").build(),
            )
        }
        val result = clientUnderTest().fetchFrontCoverLocator("release-1")
        assertTrue("expected Silent (hop ceiling), got $result", result is CoverArtResult.Silent)
    }

    @Test
    fun `a redirect to a NON-allowlisted host is refused — never followed, fails closed to Silent`() = runTest {
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", "http://evil.example.com/image/1.jpg").build(),
        )
        // No second response enqueued — if the client wrongly followed the
        // redirect, MockWebServer would either serve a leftover/empty
        // response or the test would hang; asserting requestCount == 1 below
        // proves it was never even attempted.

        val result = clientUnderTest().fetchFrontCoverLocator("release-1")

        assertTrue("expected Silent, got $result", result is CoverArtResult.Silent)
        assertEquals(
            "the disallowed redirect must never be followed — exactly ONE request issued",
            1,
            server.requestCount,
        )
    }

    // -- Anubis fail-closed on Content-Type -------------------------------

    @Test
    fun `a 200 response with a non-image Content-Type fails closed to Silent — Anubis bot-wall`() = runTest {
        server.enqueue(
            MockResponse(code = 200, body = "<html>are you a robot?</html>")
                .newBuilder().addHeader("Content-Type", "text/html").build(),
        )
        val result = clientUnderTest().fetchFrontCoverLocator("release-1")
        assertTrue("expected Silent (fail-closed), got $result", result is CoverArtResult.Silent)
    }

    @Test
    fun `a 200 response after a followed redirect with a non-image Content-Type also fails closed`() = runTest {
        val port = server.port
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", "http://archive.org:$port/image/1.jpg").build(),
        )
        server.enqueue(
            MockResponse(code = 200, body = "<html>are you a robot?</html>")
                .newBuilder().addHeader("Content-Type", "text/html").build(),
        )

        val result = clientUnderTest().fetchFrontCoverLocator("release-1")

        assertTrue("expected Silent (fail-closed), got $result", result is CoverArtResult.Silent)
    }

    @Test
    fun `a missing Content-Type header fails closed to Silent`() = runTest {
        server.enqueue(MockResponse(code = 200, body = "bytes-of-unknown-type"))
        val result = clientUnderTest().fetchFrontCoverLocator("release-1")
        assertTrue(result is CoverArtResult.Silent)
    }

    // -- R7-C: release-group front-cover fallback leg -----------------------
    // (remediation doc §6 R7-C) — fetchReleaseGroupFrontCoverLocator hits the
    // SAME /front shape at /release-group/{mbid}/front, sharing the extracted
    // fetchFrontCover private body with fetchFrontCoverLocator (class KDoc).

    @Test
    fun `fetchReleaseGroupFrontCoverLocator requests the release-group front endpoint`() = runTest {
        server.enqueue(
            MockResponse(code = 200, body = "fake-image-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )

        clientUnderTest().fetchReleaseGroupFrontCoverLocator("rg-1")

        val request = server.takeRequest()
        assertTrue(
            "expected /release-group/rg-1/front, got ${request.url}",
            request.url.encodedPath.contains("/release-group/rg-1/front"),
        )
    }

    @Test
    fun `fetchReleaseGroupFrontCoverLocator a direct 200 image response is Found`() = runTest {
        server.enqueue(
            MockResponse(code = 200, body = "fake-image-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        val result = clientUnderTest().fetchReleaseGroupFrontCoverLocator("rg-1")
        assertTrue(result is CoverArtResult.Found)
    }

    @Test
    fun `fetchReleaseGroupFrontCoverLocator a direct 404 is NoArt — honest absence`() = runTest {
        server.enqueue(MockResponse(code = 404))
        val result = clientUnderTest().fetchReleaseGroupFrontCoverLocator("rg-1")
        assertEquals(CoverArtResult.NoArt, result)
    }

    @Test
    fun `fetchReleaseGroupFrontCoverLocator applies the SAME redirect allowlist as the release leg`() = runTest {
        val port = server.port
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", "http://evil.example.com/image/1.jpg").build(),
        )

        val result = clientUnderTest().fetchReleaseGroupFrontCoverLocator("rg-1")

        assertTrue("expected Silent (fail-closed), got $result", result is CoverArtResult.Silent)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `fetchReleaseGroupFrontCoverLocator applies the SAME Content-Type Anubis fail-closed as the release leg`() = runTest {
        server.enqueue(
            MockResponse(code = 200, body = "<html>are you a robot?</html>")
                .newBuilder().addHeader("Content-Type", "text/html").build(),
        )
        val result = clientUnderTest().fetchReleaseGroupFrontCoverLocator("rg-1")
        assertTrue("expected Silent (fail-closed), got $result", result is CoverArtResult.Silent)
    }

    // -- Noosphericus G3 fixup: malformed-id encoding lock-in ----------------
    // Pins addPathSegment (not raw string interpolation) into a REGRESSION
    // test — a future refactor back to interpolation, or a switch to
    // addEncodedPathSegment, must fail this test.

    @Test
    fun `a malformed releaseMbid is percent-encoded as a SINGLE path segment — never smuggled into the query string`() = runTest {
        server.enqueue(
            MockResponse(code = 200, body = "fake-image-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )

        clientUnderTest().fetchFrontCoverLocator("abc?evil=1")

        val request = server.takeRequest()
        val url = request.url
        // A SINGLE path segment (percent-encoded) under release/. The "?" is
        // escaped to %3F so it can never reopen the query string; "=" is a
        // legal path sub-delim (RFC 3986) and stays literal — the
        // queryParameterNames assertion is what actually proves no smuggling.
        assertEquals("the malformed id decodes back to exactly ONE path segment", "abc?evil=1", url.pathSegments[url.pathSegments.size - 2])
        assertTrue("expected the id path-segment-encoded, got: $url", url.encodedPath.contains("/release/abc%3Fevil=1/front"))
        assertFalse("evil must NOT be smuggled in as a real query parameter", url.queryParameterNames.contains("evil"))
    }

    @Test
    fun `a path-traversal-shaped releaseMbid stays a single encoded segment — never escapes release front`() = runTest {
        server.enqueue(
            MockResponse(code = 200, body = "fake-image-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )

        clientUnderTest().fetchFrontCoverLocator("abc/../x")

        val request = server.takeRequest()
        val path = request.url.encodedPath
        assertTrue("expected a single encoded segment, got: $path", path.contains("/release/abc%2F..%2Fx/front"))
        assertTrue("must remain under /release/, never traverse out", path.startsWith("/release/"))
    }

    // -- downloadArt — byte fetch, fail-closed (Rite of the Sealed Cover) -------
    // Widened to ArtDownloadResult by the Rite of the Swept Margins, Gate A.

    @Test
    fun `downloadArt returns Bytes for a 200 image response`() = runTest {
        server.enqueue(
            MockResponse(code = 200, body = "the-image-bytes")
                .newBuilder().addHeader("Content-Type", "image/png").build(),
        )
        val result = clientUnderTest().downloadArt(server.url("/img").toString())
        assertTrue("expected Bytes, got $result", result is ArtDownloadResult.Bytes)
        assertEquals("the-image-bytes", (result as ArtDownloadResult.Bytes).bytes.decodeToString())
    }

    @Test
    fun `downloadArt now succeeds for a 13 MB body — rejected under the former 12 MB ceiling, Rite of the Landed Likeness`() = runTest {
        // A legitimate 4K lossless PNG runs 30-48 MB; the former 12 MB
        // MAX_ART_BYTES ceiling wrongly rejected genuine covers this size.
        // 13 MB proves the specific former-ceiling regression; well under
        // the new 64 MB bound.
        val thirteenMb = 13L * 1024 * 1024
        val bytes = ByteArray(thirteenMb.toInt()) { 0x2A }
        server.enqueue(
            MockResponse(code = 200)
                .newBuilder()
                .body(okio.Buffer().write(bytes))
                .addHeader("Content-Type", "image/png")
                .build(),
        )
        val downloaded = clientUnderTest().downloadArt(server.url("/img").toString())
        assertTrue(
            "a 13 MB body must now download bit-exact — it was wrongly rejected under the former 12 MB ceiling",
            downloaded is ArtDownloadResult.Bytes,
        )
        assertEquals(thirteenMb, (downloaded as ArtDownloadResult.Bytes).bytes.size.toLong())
    }

    @Test
    fun `downloadArt returns Failed for a non-image Content-Type — Anubis fail-closed`() = runTest {
        server.enqueue(
            MockResponse(code = 200, body = "<html>bot challenge</html>")
                .newBuilder().addHeader("Content-Type", "text/html").build(),
        )
        assertEquals(ArtDownloadResult.Failed, clientUnderTest().downloadArt(server.url("/img").toString()))
    }

    @Test
    fun `downloadArt returns Failed on an unclassified HTTP error`() = runTest {
        server.enqueue(MockResponse(code = 500))
        assertEquals(ArtDownloadResult.Failed, clientUnderTest().downloadArt(server.url("/img").toString()))
    }

    // -- Rite of the Swept Margins, Gate A (SM-INV-1/2, A-3) — 401/403 on the
    // download leg: FeatureFatal, but the SEVERITY a caller applies is NOT
    // the locator leg's pass-abandon one (proven at the EnrichmentFetchPass
    // caller level; this suite only proves the CLASSIFICATION itself).

    @Test
    fun `downloadArt classifies a 401 on the initial request as FeatureFatal`() = runTest {
        server.enqueue(MockResponse(code = 401))
        val result = clientUnderTest().downloadArt(server.url("/img").toString())
        assertTrue("expected FeatureFatal, got $result", result is ArtDownloadResult.FeatureFatal)
    }

    @Test
    fun `downloadArt classifies a 403 on the initial request as FeatureFatal`() = runTest {
        server.enqueue(MockResponse(code = 403))
        val result = clientUnderTest().downloadArt(server.url("/img").toString())
        assertTrue("expected FeatureFatal, got $result", result is ArtDownloadResult.FeatureFatal)
    }

    @Test
    fun `downloadArt classifies a 401 from a redirect hop as FeatureFatal — the ephemeral-datanode case`() = runTest {
        val port = server.port
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", "http://archive.org:$port/image/1.jpg").build(),
        )
        server.enqueue(MockResponse(code = 401))
        val result = clientUnderTest().downloadArt(server.url("/img").toString())
        assertTrue("expected FeatureFatal, got $result", result is ArtDownloadResult.FeatureFatal)
    }

    // -- Rite of the Landed Likeness, Edit C (LL-INV-6) — download-leg suspension recording --
    // Widened (Swept Margins Gate A) to also assert the returned RateLimited value.

    @Test
    fun `downloadArt records a host suspension on a 429 with Retry-After and returns RateLimited with the parsed value — LL-INV-6`() = runTest {
        server.enqueue(MockResponse(code = 429).newBuilder().addHeader("Retry-After", "7").build())
        val result = clientUnderTest().downloadArt(server.url("/img").toString())
        assertTrue("expected RateLimited, got $result", result is ArtDownloadResult.RateLimited)
        assertEquals(7_000L, (result as ArtDownloadResult.RateLimited).retryAfterMs)
        assertTrue(
            "a 429 on the download leg must record a host suspension, not silently swallow the signal",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE),
        )
    }

    @Test
    fun `downloadArt records a host suspension on a headerless 429 — LL-INV-6, courtesy fallback engages`() = runTest {
        // No Retry-After header at all -- proves recordSuspension's own
        // headerless 30s courtesy fallback engages on the DOWNLOAD leg too,
        // not only when a server-provided Retry-After is present (the two
        // sibling tests above both carry one).
        server.enqueue(MockResponse(code = 429))
        val result = clientUnderTest().downloadArt(server.url("/img").toString())
        assertTrue("expected RateLimited (headerless), got $result", result is ArtDownloadResult.RateLimited)
        assertNull(
            "no Retry-After header -- the parsed value itself is null (the limiter's own headerless fallback margin is internal, not reflected in this value)",
            (result as ArtDownloadResult.RateLimited).retryAfterMs,
        )
        assertTrue(
            "a headerless 429 on the download leg must still record a host suspension via the headerless courtesy fallback",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE),
        )
    }

    @Test
    fun `downloadArt records a host suspension on a 503 from a redirect hop — LL-INV-6`() = runTest {
        val port = server.port
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", "http://archive.org:$port/image/1.jpg").build(),
        )
        server.enqueue(MockResponse(code = 503).newBuilder().addHeader("Retry-After", "9").build())
        val result = clientUnderTest().downloadArt(server.url("/img").toString())
        assertTrue("expected RateLimited, got $result", result is ArtDownloadResult.RateLimited)
        assertEquals(9_000L, (result as ArtDownloadResult.RateLimited).retryAfterMs)
        assertTrue(
            "a 503 on the redirect hop must record a host suspension too",
            EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE),
        )
    }

    @Test
    fun `downloadArt refuses a NON-allowlisted redirect — never followed`() = runTest {
        server.enqueue(
            MockResponse(code = 302)
                .newBuilder().addHeader("Location", "http://evil.example.com/img.jpg").build(),
        )
        assertEquals(ArtDownloadResult.Failed, clientUnderTest().downloadArt(server.url("/img").toString()))
        assertEquals("must NOT follow a non-allowlisted redirect", 1, server.requestCount)
    }

    @Test
    fun `downloadArt follows an allowlisted redirect and returns the bytes`() = runTest {
        val port = server.port
        server.enqueue(
            MockResponse(code = 307)
                .newBuilder().addHeader("Location", "http://archive.org:$port/real.jpg").build(),
        )
        server.enqueue(
            MockResponse(code = 200, body = "redirected-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        val result = clientUnderTest().downloadArt(server.url("/img").toString())
        assertTrue("expected Bytes, got $result", result is ArtDownloadResult.Bytes)
        assertEquals("redirected-bytes", (result as ArtDownloadResult.Bytes).bytes.decodeToString())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `downloadArt follows a TWO-hop IA chain and returns the bytes`() = runTest {
        // Mirrors the resolve-leg field regression on the byte-download path:
        // archive.org/download 302 -> dn*.ca.archive.org 200 image.
        val port = server.port
        server.enqueue(
            MockResponse(code = 302)
                .newBuilder().addHeader("Location", "http://archive.org:$port/download/x.jpg").build(),
        )
        server.enqueue(
            MockResponse(code = 302)
                .newBuilder().addHeader("Location", "http://dn5.ca.archive.org:$port/0/items/x.jpg").build(),
        )
        server.enqueue(
            MockResponse(code = 200, body = "redirected-bytes")
                .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
        )
        val result = clientUnderTest().downloadArt(server.url("/img").toString())
        assertTrue("expected Bytes, got $result", result is ArtDownloadResult.Bytes)
        assertEquals("redirected-bytes", (result as ArtDownloadResult.Bytes).bytes.decodeToString())
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `downloadArt fails closed on a redirect chain exceeding the hop ceiling`() = runTest {
        // Symmetric to the resolve-leg hop-ceiling test — the download leg's
        // bounded loop must also terminate to Failed (never spin) on a
        // pathological all-allowlisted redirect loop.
        val port = server.port
        repeat(CoverArtArchiveClient.MAX_REDIRECT_HOPS + 2) {
            server.enqueue(
                MockResponse(code = 302)
                    .newBuilder().addHeader("Location", "http://archive.org:$port/hop$it.jpg").build(),
            )
        }
        assertEquals(ArtDownloadResult.Failed, clientUnderTest().downloadArt(server.url("/img").toString()))
    }

    // -- downloadArt: caller ceiling and the typed over-ceiling result ----------

    /**
     * A response that declares [declaredLength] bytes but carries only a few and then drops
     * the connection. A client that reads the body hits a stream error; a client that
     * rejects on the header alone returns a result without touching it.
     */
    private fun declaredOnly(declaredLength: Long, contentType: String = "image/jpeg"): MockResponse =
        MockResponse(code = 200)
            .newBuilder()
            .body(okio.Buffer().write(ByteArray(16)))
            .setHeader("Content-Length", declaredLength)
            .addHeader("Content-Type", contentType)
            .onResponseEnd(mockwebserver3.SocketEffect.CloseSocket())
            .build()

    private val sevenMib = 7L * 1024 * 1024

    @Test
    fun `downloadArt returns TooLarge on the first hop when the declared length is over the caller ceiling, without reading the body`() = runTest {
        // The body is cut short after 16 bytes, so only a header reject can produce TooLarge.
        server.enqueue(declaredOnly(declaredLength = 4096))
        val result = clientUnderTest().downloadArt(server.url("/img").toString(), maxBytes = 1024)
        assertEquals(ArtDownloadResult.TooLarge, result)
    }

    @Test
    fun `downloadArt returns TooLarge for a chunked body streamed past the caller ceiling`() = runTest {
        server.enqueue(
            MockResponse(code = 200)
                .newBuilder()
                .chunkedBody(okio.Buffer().write(ByteArray(64 * 1024)), 8 * 1024)
                .addHeader("Content-Type", "image/png")
                .build(),
        )
        val result = clientUnderTest().downloadArt(server.url("/img").toString(), maxBytes = 1024)
        assertEquals(ArtDownloadResult.TooLarge, result)
    }

    @Test
    fun `downloadArt returns TooLarge when a redirect hop declares a length over the caller ceiling`() = runTest {
        val port = server.port
        server.enqueue(
            MockResponse(code = 302).newBuilder().addHeader("Location", "http://archive.org:$port/real.jpg").build(),
        )
        server.enqueue(declaredOnly(declaredLength = 4096))
        val result = clientUnderTest().downloadArt(server.url("/img").toString(), maxBytes = 1024)
        assertEquals(ArtDownloadResult.TooLarge, result)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `downloadArt returns TooLarge at the end of a two-hop redirect chain over the caller ceiling`() = runTest {
        val port = server.port
        server.enqueue(
            MockResponse(code = 302).newBuilder().addHeader("Location", "http://archive.org:$port/download/x.jpg").build(),
        )
        server.enqueue(
            MockResponse(code = 302).newBuilder().addHeader("Location", "http://dn5.ca.archive.org:$port/0/items/x.jpg").build(),
        )
        server.enqueue(declaredOnly(declaredLength = 4096))
        val result = clientUnderTest().downloadArt(server.url("/img").toString(), maxBytes = 1024)
        assertEquals(ArtDownloadResult.TooLarge, result)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `downloadArt returns TooLarge for a chunked body streamed past the ceiling on a redirect hop`() = runTest {
        val port = server.port
        server.enqueue(
            MockResponse(code = 307).newBuilder().addHeader("Location", "http://archive.org:$port/real.jpg").build(),
        )
        server.enqueue(
            MockResponse(code = 200)
                .newBuilder()
                .chunkedBody(okio.Buffer().write(ByteArray(64 * 1024)), 8 * 1024)
                .addHeader("Content-Type", "image/jpeg")
                .build(),
        )
        val result = clientUnderTest().downloadArt(server.url("/img").toString(), maxBytes = 1024)
        assertEquals(ArtDownloadResult.TooLarge, result)
    }

    @Test
    fun `downloadArt returns Failed, never TooLarge, for an oversize body that is not an image`() = runTest {
        // The content type is judged first: a bot-challenge page is never "a picture that was too big".
        server.enqueue(declaredOnly(declaredLength = 4096, contentType = "text/html"))
        assertEquals(
            ArtDownloadResult.Failed,
            clientUnderTest().downloadArt(server.url("/img").toString(), maxBytes = 1024),
        )
    }

    @Test
    fun `downloadArt returns Failed for an oversize non-image body on a redirect hop`() = runTest {
        val port = server.port
        server.enqueue(
            MockResponse(code = 302).newBuilder().addHeader("Location", "http://archive.org:$port/real.jpg").build(),
        )
        server.enqueue(declaredOnly(declaredLength = 4096, contentType = "text/html"))
        assertEquals(
            ArtDownloadResult.Failed,
            clientUnderTest().downloadArt(server.url("/img").toString(), maxBytes = 1024),
        )
    }

    @Test
    fun `downloadArt passes a body of exactly the ceiling`() = runTest {
        val body = ByteArray(sevenMib.toInt()) { 0x2A }
        server.enqueue(
            MockResponse(code = 200).newBuilder().body(okio.Buffer().write(body)).addHeader("Content-Type", "image/jpeg").build(),
        )
        val result = clientUnderTest().downloadArt(server.url("/img").toString(), maxBytes = sevenMib)
        assertTrue("expected Bytes at exactly the ceiling, got $result", result is ArtDownloadResult.Bytes)
        assertEquals(sevenMib, (result as ArtDownloadResult.Bytes).bytes.size.toLong())
    }

    @Test
    fun `downloadArt returns TooLarge for a body one byte over the ceiling`() = runTest {
        val body = ByteArray(sevenMib.toInt() + 1) { 0x2A }
        server.enqueue(
            MockResponse(code = 200).newBuilder().body(okio.Buffer().write(body)).addHeader("Content-Type", "image/jpeg").build(),
        )
        assertEquals(
            ArtDownloadResult.TooLarge,
            clientUnderTest().downloadArt(server.url("/img").toString(), maxBytes = sevenMib),
        )
    }

    @Test
    fun `downloadArt with no caller ceiling returns TooLarge for a declared length over 64 MiB`() = runTest {
        server.enqueue(declaredOnly(declaredLength = 64L * 1024 * 1024 + 1))
        val result = clientUnderTest().downloadArt(server.url("/img").toString())
        assertEquals(ArtDownloadResult.TooLarge, result)
    }

    @Test
    fun `downloadArt with no caller ceiling still takes an 8 MiB body`() = runTest {
        val body = ByteArray(8 * 1024 * 1024) { 0x2A }
        server.enqueue(
            MockResponse(code = 200).newBuilder().body(okio.Buffer().write(body)).addHeader("Content-Type", "image/png").build(),
        )
        val result = clientUnderTest().downloadArt(server.url("/img").toString())
        assertTrue("expected Bytes, got $result", result is ArtDownloadResult.Bytes)
        assertEquals(body.size, (result as ArtDownloadResult.Bytes).bytes.size)
    }

    // -- RB-B (error taxonomy) -------------------------------------------------

    @Test
    fun `HTTP 401 on the release leg classifies as FeatureFatal`() = runTest {
        server.enqueue(MockResponse(code = 401))
        val result = clientUnderTest().fetchFrontCoverLocator("release-1")
        assertTrue(result is CoverArtResult.FeatureFatal)
    }

    @Test
    fun `HTTP 403 on the release leg classifies as FeatureFatal`() = runTest {
        server.enqueue(MockResponse(code = 403))
        val result = clientUnderTest().fetchFrontCoverLocator("release-1")
        assertTrue(result is CoverArtResult.FeatureFatal)
    }

    @Test
    fun `HTTP 503 on the release leg classifies as RateLimited, not Silent`() = runTest {
        server.enqueue(MockResponse(code = 503))
        val result = clientUnderTest().fetchFrontCoverLocator("release-1")
        assertTrue(result is CoverArtResult.RateLimited)
    }

    @Test
    fun `HTTP 429 on the release leg parses a numeric Retry-After header`() = runTest {
        server.enqueue(MockResponse(code = 429).newBuilder().addHeader("Retry-After", "12").build())
        val result = clientUnderTest().fetchFrontCoverLocator("release-1") as CoverArtResult.RateLimited
        assertEquals(12_000L, result.retryAfterMs)
    }

    @Test
    fun `a genuinely-unclassified HTTP error still falls to Silent, unchanged`() = runTest {
        server.enqueue(MockResponse(code = 500))
        val result = clientUnderTest().fetchFrontCoverLocator("release-1")
        assertTrue(result is CoverArtResult.Silent)
    }

    @Test
    fun `a front locator asked at size 1200 requests the front-1200 slot on both entity types, and unsized stays on front`() = runTest {
        // TA1: asks the release and release-group front wrappers once unsized and once with size = 1200 against a
        //   scripted 200 image; asserts the four request paths and that every answer is Found.
        // TA2: the smaller archive cover is fetched from the same release or release group the original came from,
        //   while every other caller (no size) keeps getting the original.
        // TA3: one governed body serves every slot; a new slot is a slot string, never a second code path.
        repeat(4) {
            server.enqueue(
                MockResponse(code = 200, body = "fake-image-bytes")
                    .newBuilder().addHeader("Content-Type", "image/jpeg").build(),
            )
        }
        val client = clientUnderTest()

        val results = listOf(
            client.fetchFrontCoverLocator("rel-1"),
            client.fetchFrontCoverLocator("rel-1", size = 1200),
            client.fetchReleaseGroupFrontCoverLocator("rg-1"),
            client.fetchReleaseGroupFrontCoverLocator("rg-1", size = 1200),
        )

        assertTrue("every slot resolves: $results", results.all { it is CoverArtResult.Found })
        assertEquals(
            listOf("/release/rel-1/front", "/release/rel-1/front-1200", "/release-group/rg-1/front", "/release-group/rg-1/front-1200"),
            List(4) { server.takeRequest().url.encodedPath },
        )
    }
}
