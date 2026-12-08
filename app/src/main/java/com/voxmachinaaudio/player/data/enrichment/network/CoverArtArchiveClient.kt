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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Cover Art Archive front-cover client. See `Doctrine/bounded_egress_paths.md`
 * Path III.
 *
 * **The CAA egress hazard this class exists to close:** Cover Art Archive
 * 307-redirects every image byte fetch
 * off `coverartarchive.org` to the Internet Archive's own CDN
 * (`archive.org` and its `*.archive.org` regional datanode family, e.g.
 * `dn*****.ca.archive.org` — a MULTI-hop chain in the field). A naive
 * OkHttpClient with default
 * `followRedirects(true)` would silently egress wherever `Location` points —
 * unverifiable by construction, since the request URL alone never reveals
 * the actual connect-host. This client therefore:
 *
 * 1. **Disables automatic redirect-following** ([OkHttpClient.Builder.followRedirects]
 *    `= false`) on its own dedicated [client] instance.
 * 2. On a 3xx response, reads the `Location` header itself and
 *    **allowlist-checks its host** against [isAllowedIaHost] BEFORE issuing
 *    the second request — a `Location` pointing anywhere else fails CLOSED
 *    ([CoverArtResult.Silent], never followed).
 * 3. Issues the second request **GET-only, no credentials/cookies forwarded**
 *    (this [client] carries no [okhttp3.CookieJar] and no auth interceptor —
 *    there is nothing TO forward).
 * 4. Validates the (possibly redirected) response's `Content-Type` starts
 *    with `image/` — **Anubis fail-closed**: a
 *    bot-challenge HTML page served with a 200 status is never cached as
 *    art. A non-image content type is [CoverArtResult.Silent], logged
 *    distinctly from an HTTP error so backoff logic does not misread a
 *    bot-wall as ordinary congestion.
 *
 * **Rate-limited through [EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE]**
 * for BOTH legs of a redirect (the initial `coverartarchive.org` request and
 * the follow-up IA-CDN request) — the same single process-wide gate governs
 * the whole two-hop fetch.
 *
 * **The locator resolve stores a LOCATOR (URL string), not image bytes.**
 * Downloading the actual art bytes is [downloadArt]'s job; the locator
 * resolve's job is purely to RESOLVE and VALIDATE that a fetchable,
 * genuinely-image URL exists for a release (the `pending_enrichment.artLocator`
 * column).
 */
class CoverArtArchiveClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(MusicBrainzUserAgentInterceptor())
        .followRedirects(false)
        .followSslRedirects(false)
        // Explicit, bounded timeouts. See [AcoustIdApiClient]'s own matching
        // KDoc for the full "unbounded stall holds the host mutex" rationale — most
        // acute HERE, since this client follows up to [MAX_REDIRECT_HOPS]
        // hops to archive.org; each individual hop is its OWN [OkHttpClient.newCall],
        // so [callTimeout] bounds EACH hop's own connect+read+write span, not
        // the whole multi-hop chain — a stalled hop cannot hold
        // [EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE]'s single mutex
        // indefinitely.
        //
        // [readTimeout]/[callTimeout] are 60s/120s to cover the [MAX_ART_BYTES]
        // ceiling (64 MB): a legitimate 48 MB cover on a throughput-constrained link
        // must be able to finish downloading, not be truncated by a bound sized for a
        // small payload. [connectTimeout] is 10s — connection setup
        // latency has nothing to do with payload size. A large download
        // holding [EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE]'s
        // single mutex for up to 120s is an accepted, per-host, rare cost
        // (one worker, one host, occasionally) — not a regression against
        // the fleet-wide serialization [withHostThrottle] already enforces.
        //
        // Client-wide scope, not download-only — this [client] is shared by every
        // leg: the small
        // locator-resolve requests ([fetchFrontCover]'s `/front` lookups,
        // typically sub-second) AND the download leg the wider ceiling above
        // serves. The wider ceiling is harmless on the small legs — a
        // healthy locator-resolve request completes in well under a second
        // regardless of whether the bound is 15s or 60s; the bound only
        // ever bites a genuinely stalled peer, on either leg. No per-leg
        // override (a second [OkHttpClient] instance) is warranted for this
        // asymmetry.
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build(),
    private val baseUrl: String = BASE_URL,
) {

    /**
     * Resolve the front-cover locator for [releaseMbid]. See class KDoc for
     * the redirect-allowlist + Content-Type fail-closed discipline.
     *
     * [size] `null` (the default) asks the archive's `front` slot, the original
     * full-resolution image; a pixel size (e.g. 1200) asks its `front-$size`
     * derivative of that same image.
     */
    suspend fun fetchFrontCoverLocator(releaseMbid: String, size: Int? = null): CoverArtResult =
        fetchFrontCover(entityType = "release", mbid = releaseMbid, slot = frontSlot(size))

    /**
     * Resolve the BACK-cover locator for
     * [releaseMbid], at Cover Art Archive's `/back-$size` slot (`size`
     * defaults to 1200px, the same derivative resolution a sized front
     * request asks for; the unsized front leg fetches the original).
     * **Release-only** (no release-group fallback leg — a
     * release-group's "canonical" cover choice has no back-cover analogue
     * worth chasing). The caller is accept-time acquisition, not
     * a display-time live fetch.
     *
     * Rides the SAME governed [fetchFrontCover] body every other locator leg
     * uses — full redirect-allowlist / Content-Type fail-closed / rate-limit
     * discipline (class KDoc). [CoverArtResult.NoArt] here is a genuinely
     * common, honest reading (most releases carry a front cover with no back
     * scan at all) — NOT the same absence class as [fetchFrontCoverLocator]'s
     * own `NoArt`; a caller must not conflate the two into one cache/decision
     * keyspace.
     *
     * **Undocumented endpoint, field-verified.**
     * `/release/{mbid}/back-$size` is empirically confirmed
     * working against the LIVE Cover Art Archive server —
     * curl-verified to 200 with a genuine image-prefixed Content-Type body for a
     * release carrying a back scan, and a clean 404 (routed to
     * [CoverArtResult.NoArt]) for one that doesn't. It is **not** present in the
     * CAA API spec, the `libcoverart` reference client, or the MusicBrainz API
     * wiki's documented slot list — CAA documents only `front`/`back` as
     * archive-selected "canonical" images per release, not `back-$size` sized
     * derivatives. This client's own class KDoc already carries the precedent
     * for treating field-observed, unspecified CAA/IA behavior as load-bearing
     * (the multi-hop IA-CDN redirect chain); this endpoint is the same class of
     * behavior — real, observed, but with NO stability contract. If CAA ever
     * removes or reshapes it, the failure mode is a clean
     * [CoverArtResult.NoArt]/HTTP-error, not a crash — but a device re-verify is
     * owed before trusting it again after any CAA-side incident.
     */
    suspend fun fetchBackCoverLocator(releaseMbid: String, size: Int = 1200): CoverArtResult =
        fetchFrontCover(entityType = "release", mbid = releaseMbid, slot = "back-$size")

    /**
     * Resolve the front-cover locator for a RELEASE-GROUP id rather than a
     * release id — Cover Art Archive serves an identical `/front` shape at
     * `/release-group/{mbid}/front`, delegating to a release-group's
     * "canonical" cover chosen among its member releases. The ART stage's
     * fallback leg ([EnrichmentFetchPass.processArtStage]): a release
     * genuinely carrying no cover of its own
     * ([CoverArtResult.NoArt] from [fetchFrontCoverLocator]) may still
     * resolve one here via [ReleaseCandidate.releaseGroupMbid]. Identical
     * redirect-allowlist + Content-Type fail-closed discipline as the
     * release leg (class KDoc) — same [client], same rate-limit host.
     */
    suspend fun fetchReleaseGroupFrontCoverLocator(releaseGroupMbid: String, size: Int? = null): CoverArtResult =
        fetchFrontCover(entityType = "release-group", mbid = releaseGroupMbid, slot = frontSlot(size))

    /** `front` (the original) when [size] is `null`, else the `front-$size` derivative. */
    private fun frontSlot(size: Int?): String = if (size == null) "front" else "front-$size"

    /**
     * Shared body behind [fetchFrontCoverLocator] (`entityType = "release"`,
     * `slot = "front"` or `"front-$size"`), [fetchReleaseGroupFrontCoverLocator]
     * (`entityType = "release-group"`, same slots), and [fetchBackCoverLocator]
     * (`entityType = "release"`, `slot = "back-$size"`):
     * every leg is a byte-identical CAA image-slot lookup
     * differing only in the URL's entity-type and slot path segments.
     */
    private suspend fun fetchFrontCover(entityType: String, mbid: String, slot: String): CoverArtResult =
        withContext(Dispatchers.IO) {
            // mbid is externally sourced (MusicBrainz's own lookup output) —
            // path-segment-encoded via addPathSegment, never raw-interpolated
            // into the URL string.
            val requestUrl = baseUrl.toHttpUrl().newBuilder()
                .addPathSegment(entityType)
                .addPathSegment(mbid)
                .addPathSegment(slot)
                .build()
            val firstResponse = issueRequest(requestUrl)
            firstResponse.use { r1 ->
                when {
                    r1.code in 300..399 -> handleRedirect(r1.header("Location"))
                    r1.code == 404 -> CoverArtResult.NoArt
                    r1.isSuccessful -> validateImageResponse(r1, requestUrl.toString())
                    else -> classifyHttpFailure("caa", r1.code, r1.header("Retry-After"))
                }
            }
        }

    /**
     * Three-way HTTP classification — mirrors
     * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient]'s
     * own `classifyHttpFailure` shape, widened onto [CoverArtResult] (whose
     * HTTP-fallback case is [CoverArtResult.Silent], not
     * `Error`). 401/403 → FEATURE-FATAL; 429/503 → RATE-LIMITED (honoring a
     * server `Retry-After` when present); anything else falls through to
     * [CoverArtResult.Silent]. [legPrefix]
     * distinguishes the release leg (`"caa"`) from the IA-CDN redirect leg
     * (`"ia"`) in the diagnostic-only reason string, mirroring this class's
     * `"caa_http_$code"`/`"ia_http_$code"` naming.
     */
    private fun classifyHttpFailure(legPrefix: String, code: Int, retryAfterHeader: String?): CoverArtResult = when (code) {
        401, 403 -> CoverArtResult.FeatureFatal("${legPrefix}_http_$code")
        429, 503 -> CoverArtResult.RateLimited(RetryAfterParser.parseMillis(retryAfterHeader))
        else -> CoverArtResult.Silent("${legPrefix}_http_$code")
    }

    /**
     * Follow the IA redirect chain, BOUNDED to [MAX_REDIRECT_HOPS] hops — each
     * hop host-allowlist-checked ([isAllowedIaHost]) and the terminal response
     * Content-Type `image/` fail-closed ([validateImageResponse]). Tolerant of
     * the Internet Archive's MULTI-hop CDN redirect:
     * `coverartarchive.org` 307s to `archive.org/download/...`, which itself
     * 302s to a regional datanode `dn*****.ca.archive.org` — a single-hop follow
     * would read the second hop as `ia_http_302` and fail closed, stalling
     * every art fetch.
     *
     * The stored locator is the FIRST IA URL in the chain (the stable
     * `archive.org/download/...` path), not the ephemeral terminal datanode
     * URL — [downloadArt] re-resolves the chain fresh at download time, so a
     * datanode reassignment never staleness-breaks a stored locator.
     */
    private suspend fun handleRedirect(location: String?): CoverArtResult {
        val storedLocator = location
        var next: String? = location
        var hops = 0
        while (true) {
            if (next == null) return CoverArtResult.Silent("redirect_no_location")
            // Pass the already-parsed HttpUrl, not a re-parsed raw string — no
            // second raw-string re-parse of an externally-sourced Location
            // value.
            val url = next.toHttpUrlOrNull() ?: return CoverArtResult.Silent("redirect_unparseable_url")
            if (!isAllowedIaHost(url.host)) {
                return CoverArtResult.Silent("redirect_host_not_allowlisted:${url.host}")
            }
            if (hops++ >= MAX_REDIRECT_HOPS) return CoverArtResult.Silent("redirect_too_many_hops")
            val outcome = issueRequest(url).use { r ->
                when {
                    r.code == 404 -> CoverArtResult.NoArt
                    r.code in 300..399 -> { next = r.header("Location"); null } // follow next hop
                    r.isSuccessful -> validateImageResponse(r, storedLocator ?: url.toString())
                    else -> classifyHttpFailure("ia", r.code, r.header("Retry-After"))
                }
            }
            if (outcome != null) return outcome
        }
    }

    private fun validateImageResponse(response: okhttp3.Response, locator: String): CoverArtResult {
        val contentType = response.header("Content-Type")
        return if (contentType != null && contentType.startsWith("image/")) {
            CoverArtResult.Found(locator)
        } else {
            // Anubis fail-closed — a bot-challenge page or unexpected
            // body is NEVER cached as art. Logged distinctly (the
            // "content_type_not_image" prefix) from an HTTP-status Silent so
            // EnrichmentFetchPass's backoff logic does not misread a bot-wall
            // as ordinary transient congestion.
            CoverArtResult.Silent("content_type_not_image:$contentType")
        }
    }

    /**
     * Download the actual image BYTES for an already-resolved [locator].
     * Reuses this client's ENTIRE
     * governed discipline verbatim: the same rate-limited [issueRequest] (UA
     * interceptor + no-auto-redirect), the same [isAllowedIaHost] allowlist for
     * a redirect leg, and the same Content-Type `image/` fail-closed as
     * [validateImageResponse] — a bot-challenge HTML body is never returned as
     * art bytes. [locator] is usually the stable `archive.org/download/...` URL
     * the locator leg resolved, which 302s onward to the current regional datanode, so the
     * bounded multi-hop allowlisted follow ([MAX_REDIRECT_HOPS]) is exercised
     * here too — re-resolving the chain fresh so an ephemeral datanode
     * reassignment never staleness-breaks the download.
     *
     * Returns an [ArtDownloadResult]:
     * [ArtDownloadResult.Bytes] on success; [ArtDownloadResult.FeatureFatal]
     * on a 401/403 (THIS leg's own datanode auth-fatal — see that case's own
     * KDoc for why callers must NOT mirror the locator leg's pass-abandon
     * severity here); [ArtDownloadResult.RateLimited] on a 429/503 (the host
     * suspension is ALREADY recorded client-side by the time this returns —
     * [retryAfterMs] is carried additionally for a
     * fetch-time caller's own row-hint fold); [ArtDownloadResult.TooLarge] on
     * an image body over [maxBytes] (declared by Content-Length, or cut by the
     * streaming bound); [ArtDownloadResult.Failed] on everything else
     * (unparseable URL, non-allowlisted redirect, non-image Content-Type, a
     * genuinely unclassified HTTP status) — fail-closed, never a
     * partial/garbage payload. Bounded to [maxBytes] (default [MAX_ART_BYTES])
     * so a pathological original cannot OOM the worker.
     */
    suspend fun downloadArt(locator: String, maxBytes: Long = MAX_ART_BYTES): ArtDownloadResult =
        withContext(Dispatchers.IO) {
            val url = locator.toHttpUrlOrNull() ?: return@withContext ArtDownloadResult.Failed
            issueRequest(url).use { r1 ->
                when {
                    r1.code in 300..399 -> downloadFromRedirect(r1.header("Location"), maxBytes)
                    // The ONE newly-routed branch (otherwise a 401/403 would fall to
                    // the generic `else -> null`): a 401/403
                    // on the download leg's OWN request classifies
                    // FeatureFatal, same taxonomy label as the locator leg's
                    // [classifyHttpFailure] — but see [ArtDownloadResult.FeatureFatal]'s
                    // own KDoc: the SEVERITY a caller applies to it is
                    // deliberately NOT the locator leg's pass-abandon one.
                    r1.code == 401 || r1.code == 403 -> ArtDownloadResult.FeatureFatal("download_http_${r1.code}")
                    // Mirrors DiscogsImageFetcher.fetchImageBytes's own
                    // 429/503 arm exactly: record the suspension (server's
                    // own Retry-After when present) before failing closed,
                    // rather than letting the generic `else -> null` swallow
                    // the rate-limit signal. NO isSuspended pre-check on this
                    // leg — the preceding locator-resolve leg
                    // ([fetchFrontCover]) already checks it, and this class's
                    // own accepted TOCTOU (see [EnrichmentHostRateLimiter]'s
                    // class KDoc, "Accepted TOCTOU") covers the residual gap.
                    r1.code == 429 || r1.code == 503 -> recordSuspensionAndFail(r1.header("Retry-After"))
                    r1.isSuccessful -> readImageBytes(r1, maxBytes)
                    else -> ArtDownloadResult.Failed
                }
            }
        }

    private suspend fun downloadFromRedirect(location: String?, maxBytes: Long): ArtDownloadResult {
        var next: String? = location
        var hops = 0
        while (true) {
            val url = next?.toHttpUrlOrNull() ?: return ArtDownloadResult.Failed
            if (!isAllowedIaHost(url.host)) return ArtDownloadResult.Failed
            if (hops++ >= MAX_REDIRECT_HOPS) return ArtDownloadResult.Failed
            var redirected = false
            // A literal `null` from this block is the ONLY "follow the next
            // hop" signal (the 3xx branch) — every other branch returns a
            // real, non-null ArtDownloadResult (an unreadable or oversize body
            // included, mapped by [readImageBytes]), so the `outcome != null`
            // check afterward unambiguously distinguishes "keep looping"
            // from "terminal result".
            val outcome = issueRequest(url).use { r ->
                when {
                    r.code in 300..399 -> { next = r.header("Location"); redirected = true; null }
                    // Same 401/403 arm on the redirect hop's own response; this is
                    // precisely the EPHEMERAL-datanode case — callers must seal THIS
                    // candidate, never abandon the pass.
                    r.code == 401 || r.code == 403 -> ArtDownloadResult.FeatureFatal("download_redirect_http_${r.code}")
                    // Same suspension-recording arm on
                    // the redirect hop's own response, mirroring
                    // DiscogsImageFetcher.followOneRedirect's identical arm.
                    r.code == 429 || r.code == 503 -> recordSuspensionAndFail(r.header("Retry-After"))
                    r.isSuccessful -> readImageBytes(r, maxBytes)
                    else -> ArtDownloadResult.Failed
                }
            }
            if (outcome != null) return outcome
            // A null with no redirect is unreachable (every non-redirect
            // branch above returns non-null); this `redirected` guard is
            // kept as belt-and-suspenders.
            if (!redirected) return ArtDownloadResult.Failed
        }
    }

    /**
     * Records a
     * 429/503 reading from either [downloadArt]'s initial request or
     * [downloadFromRedirect]'s hop into the shared
     * [EnrichmentHostRateLimiter], honoring the server's own `Retry-After`
     * (or the limiter's own headerless fallback) — never retried in-loop,
     * the same fail-closed posture as every other failure branch on the
     * download leg.
     *
     * A thin wrapper
     * over the shared [EnrichmentHostRateLimiter.recordSuspensionAndFail].
     * It returns [ArtDownloadResult.RateLimited] carrying the parsed `retryAfterMs` —
     * the value a fetch-time caller folds into the row-level Retry-After
     * hint.
     */
    private fun recordSuspensionAndFail(retryAfterHeader: String?): ArtDownloadResult {
        val retryAfterMs = EnrichmentHostRateLimiter.recordSuspensionAndFail(
            EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE,
            retryAfterHeader,
        )
        return ArtDownloadResult.RateLimited(retryAfterMs)
    }

    private fun readImageBytes(response: okhttp3.Response, maxBytes: Long): ArtDownloadResult {
        val contentType = response.header("Content-Type")
        // Anubis fail-closed, symmetric with validateImageResponse: a
        // non-image body (bot-challenge HTML served 200) is never art bytes,
        // and is Failed whatever its size.
        if (contentType == null || !contentType.startsWith("image/")) return ArtDownloadResult.Failed
        val body = response.body ?: return ArtDownloadResult.Failed
        // A declared oversize is rejected before any body byte is read.
        if (body.contentLength() > maxBytes) return ArtDownloadResult.TooLarge
        // STREAMING hard bound — Content-Length is advisory
        // (RFC 9110 §8.6: absent on chunked, or under-declared), so the READ
        // itself must be the ceiling, not a post-materialization check. Buffer
        // at most maxBytes + 1: if that many bytes are available the body
        // is oversize and rejected WITHOUT ever fully materializing it, so a
        // mis-declared/huge original cannot OOM the worker.
        val source = body.source()
        if (source.request(maxBytes + 1)) return ArtDownloadResult.TooLarge
        return ArtDownloadResult.Bytes(source.readByteArray())
    }

    private suspend fun issueRequest(url: okhttp3.HttpUrl): okhttp3.Response =
        EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE) {
            val request = Request.Builder().url(url).get().build()
            // Cancellable, not the plain
            // blocking execute() (see OkHttpCancellableCall.kt). Covers BOTH
            // legs of a CAA redirect (this method is the sole call site for
            // both the initial coverartarchive.org request and the
            // follow-up IA-CDN request).
            client.newCall(request).executeCancellable()
        }

    companion object {
        internal const val BASE_URL = "https://coverartarchive.org"

        /** Default ceiling on a downloaded art payload ([downloadArt]'s `maxBytes`;
         *  a caller may pass a lower one).
         *  **A legitimate 4K lossless PNG runs 30–48 MB** — a lower
         *  ceiling would silently reject genuine covers, not just pathological ones,
         *  leaving the accept path with no ART to write (blank cover, no error).
         *  64 MB clears that worst legitimate case with headroom; the streaming
         *  guard ([readImageBytes]) still fails CLOSED and retryable above it —
         *  an honest absence, never corruption. The accept-path write stays
         *  header-only (no bitmap decode), so the transient cost is one
         *  `ByteArray` up to 64 MB, freed post-write. An accept that embeds
         *  the picture downloads no archive original over
         *  [MAX_EMBEDDED_PICTURES_BYTES] and takes the 1200px derivative of the
         *  same image instead, while a folder image file keeps the full-size
         *  original up to this default ceiling. Only an
         *  original within [MAX_EMBEDDED_PICTURES_BYTES] is also kept on disk, in
         *  the purgeable art cache, while an unreviewed candidate row points to
         *  its preview.
         *
         *  Written art is the original bytes, except when the pictures handed to
         *  the tag writer would exceed [MAX_EMBEDDED_PICTURES_BYTES] together: then
         *  the front is the same release's (or release group's) 1200px archive
         *  derivative, never a local re-encode, and a back that still does not fit
         *  is left out. */
        internal const val MAX_ART_BYTES: Long = 64L * 1024 * 1024

        /** Most bytes of embedded pictures (front plus back, summed) handed to the
         *  tag writer together. 7 MiB stays under every limit a written picture set
         *  can meet:
         *  - the Engine's MP4 reader reads no tags at all from an `ilst` over
         *    8 MiB (`Mp4AtomWalker`), the binding limit;
         *  - Ogg FLAC drops EVERY picture once the whole base64 comment passes
         *    16 MiB, so the sum of the pictures counts, not each one (7 MiB as
         *    base64 is about 9.3 MiB, leaving room for the text comments beside
         *    a picture set this size);
         *  - native FLAC drops a metadata block over 16 MiB, and the Engine's
         *    ID3v2 and APE readers refuse a tag over 16 MiB.
         *  One figure for every format, no per-format table. */
        internal const val MAX_EMBEDDED_PICTURES_BYTES: Int = 7 * 1024 * 1024

        /** Bounded IA redirect-chain follow. The IA CDN needs TWO hops in the
         *  field (`archive.org/download/...` 302s onward to a regional
         *  `dn*****.ca.archive.org` datanode); this caps the follow so a
         *  pathological redirect loop can never spin the fetch. Generous
         *  headroom over the real 2-hop chain. EVERY hop is still
         *  host-allowlist-checked ([isAllowedIaHost]) and the terminal body
         *  Content-Type image-fail-closed. */
        internal const val MAX_REDIRECT_HOPS = 4

        /**
         * The IA CDN host family named by `bounded_egress_paths.md` Path III.
         * **The WHOLE `archive.org` family is allowed.** A per-shard enumeration
         * would fail closed on the regional-shard family the IA CDN redirects to in
         * the field (`dn*****.ca.archive.org` — a Canadian
         * datanode), stalling every art fetch at `ia_http_302`. Any
         * `*.archive.org` subdomain is trusted; the terminal
         * Content-Type `image/` fail-closed ([validateImageResponse]) +
         * GET-only/no-credentials posture remain the actual protection, not the
         * per-shard host enumeration. The `.archive.org` suffix (with leading
         * dot) rejects look-alikes like `notarchive.org` / `archive.org.evil.com`.
         * `coverartarchive.org` is allowed (a same-family CAA-side normalization
         * redirect is not a doctrine violation).
         *
         * **This suffix check's case/homograph safety depends on `host` already
         * being canonicalized** (lower-cased + IDN-to-ASCII/punycode). Callers get
         * that for free by only ever passing a host obtained from `okhttp3.HttpUrl`
         * ([String.toHttpUrlOrNull]), which canonicalizes on parse. A future
         * refactor that hand-parses a raw `Location` string instead of routing it
         * through [String.toHttpUrlOrNull] would silently reopen the
         * `ARCHIVE.ORG.evil.com` / homograph gap — keep the `HttpUrl` parse the
         * single source of the host string.
         */
        internal fun isAllowedIaHost(host: String): Boolean =
            host == "coverartarchive.org" ||
                host == "archive.org" ||
                host.endsWith(".archive.org")

        /**
         * Recovers
         * the Internet Archive item's release MBID from an already-resolved
         * [locator], with NO new network round-trip. Field-confirmed
         * live: both the release-group-fallback front leg
         * ([fetchReleaseGroupFrontCoverLocator]) and the direct release front
         * leg ([fetchFrontCoverLocator]) terminate at an IA item identifier
         * of the literal shape `mbid-{release-mbid}` (e.g.
         * `https://archive.org/download/mbid-30702389-5c67-4438-9ea0-2351c8de0f1d/...`).
         * When the front cover fell back to a release-group's representative
         * cover, that item identifier is the RELEASE the archived image
         * actually belongs to — which may differ from the release the
         * candidate row itself names. The back leg reads this value to
         * fetch the back cover from the SAME release the front cover was
         * physically pulled from, closing the cross-pressing identity
         * mismatch (front(R') + back(R)).
         *
         * Matches a canonical lower-case hyphenated UUID only (MBIDs are
         * always lower-case hex per MusicBrainz convention) — fails CLOSED
         * (`null`) on any locator with no recoverable `mbid-{uuid}` segment,
         * a malformed/short id, or upper-case hex, rather than guessing.
         */
        private val MBID_LOCATOR_PATTERN =
            Regex("mbid-([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})")

        internal fun extractMbidFromLocator(locator: String): String? =
            MBID_LOCATOR_PATTERN.find(locator)?.groupValues?.get(1)

        /** Process-wide singleton. See
         *  [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient.shared]'s
         *  own KDoc for the full construction-site-hoist rationale; identical
         *  here, mirrored verbatim. **Intentionally process-lifetime** — the
         *  backing [OkHttpClient] is never torn down; no per-worker lifecycle
         *  should be assumed. */
        val shared: CoverArtArchiveClient by lazy { CoverArtArchiveClient() }
    }
}

/** Outcome of [CoverArtArchiveClient.fetchFrontCoverLocator]. */
sealed class CoverArtResult {
    /** A genuine, validated image locator — [locator] is the resolved image
     *  URL. The caller hands it to [CoverArtArchiveClient.downloadArt] to fetch
     *  the bytes; the LOCAL cache path — not this URL —
     *  is what ultimately lands in `pending_enrichment.artLocator`. */
    data class Found(val locator: String) : CoverArtResult()

    /** CAA answered 404 — the release genuinely carries no front cover. An
     *  honest absence, NOT a failure; [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]
     *  advances the row to terminal DONE with a null `artLocator`, never
     *  retries. */
    data object NoArt : CoverArtResult()

    /** Everything else — a non-allowlisted redirect target, a non-image
     *  Content-Type (Anubis fail-closed), an unparseable redirect, or a
     *  non-2xx/non-404 HTTP status. [reason] is diagnostic-only free text
     *  (house doctrine: callers must not branch on its string content, only
     *  on the [Silent] type) — mirrors [PendingEnrichmentEntity.failureReason]'s
     *  own posture. */
    data class Silent(val reason: String) : CoverArtResult()

    /**
     * **Feature-fatal.** HTTP 401/403 on either leg
     * (release or IA-CDN redirect) — see
     * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdLookupResult.FeatureFatal]'s
     * own KDoc for the shared pass-abandon posture
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]
     * applies uniformly. [reason] is diagnostic-only (log, never UI).
     */
    data class FeatureFatal(val reason: String) : CoverArtResult()

    /**
     * **Transient, rate-limited.** HTTP 429 or 503
     * on either leg. [retryAfterMs] is the server's own `Retry-After` hint
     * (milliseconds), or `null` when absent/unparseable. Distinct from
     * [Silent] — [Silent] stays reserved for the Anubis fail-closed /
     * non-allowlisted-redirect / unparseable-body readings this class's own
     * KDoc already documents as "NOT cached... a per-attempt condition."
     */
    data class RateLimited(val retryAfterMs: Long?) : CoverArtResult()
}

/**
 * Outcome of [CoverArtArchiveClient.downloadArt]. **A PARALLEL sealed type to
 * [CoverArtResult], NOT a `Bytes` case folded onto it** — a `Bytes` case on
 * [CoverArtResult] would force every LOCATOR caller
 * ([CoverArtArchiveClient.fetchFrontCoverLocator]/[CoverArtArchiveClient.fetchReleaseGroupFrontCoverLocator]'s
 * own callers) to exhaustively handle a variant their own leg can never
 * produce. **Mirrors [CoverArtResult]'s shape** — `Bytes` stands in
 * for `Found`, `Failed` stands in for the locator leg's catch-all
 * (`Silent`/`NoArt` collapse into one case here) — but the taxonomy differs in
 * ONE DELIBERATE way: see [FeatureFatal]'s own KDoc for why a
 * 401/403 here is NOT severity-mirrored onto the locator leg's pass-abandon
 * posture.
 */
sealed class ArtDownloadResult {
    /** The downloaded, validated image bytes — success. */
    data class Bytes(val bytes: ByteArray) : ArtDownloadResult()

    /**
     * HTTP 401/403 on either [CoverArtArchiveClient.downloadArt]'s initial
     * request or a [CoverArtArchiveClient]-internal redirect hop.
     * **Deliberately NOT mirrored onto
     * the locator leg's [CoverArtResult.FeatureFatal] pass-abandon
     * severity.** The download leg follows redirects onto EPHEMERAL
     * `archive.org` regional datanodes (unlike the locator leg's stable
     * `coverartarchive.org`), so one datanode's auth-fatal reading must NOT
     * abandon the whole fetch pass — a caller instead seals THIS
     * CANDIDATE's art null and skips it (the same shape as an honest
     * absence), then continues to the pass's NEXT candidate. See
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.resolveCandidateArt]'s
     * own handling of this case. [reason] is diagnostic-only (log, never
     * UI; never branched on by content, house doctrine).
     */
    data class FeatureFatal(val reason: String) : ArtDownloadResult()

    /**
     * HTTP 429/503 on either leg. **The client-side host-suspension
     * recording ([EnrichmentHostRateLimiter.recordSuspension], via
     * [CoverArtArchiveClient]'s own `recordSuspensionAndFail`) has ALREADY
     * happened by the time this is returned** — never
     * moved to a caller that lacks a recorder. [retryAfterMs] is carried
     * ADDITIONALLY so a fetch-time caller can ALSO fold it into
     * the row-level Retry-After hint
     * ([com.voxmachinaaudio.player.data.enrichment.EnrichmentRetryAfterHints]),
     * mirroring the locator leg's own [CoverArtResult.RateLimited]
     * composition exactly — these are two independent floors (host-suspend
     * gates every row for the host; the row hint floors THIS row alone),
     * not double-counted.
     */
    data class RateLimited(val retryAfterMs: Long?) : ArtDownloadResult()

    /** An image body over the caller's `maxBytes`, declared by its
     *  Content-Length or cut by the streaming bound. No body byte is read when
     *  the length is declared over the ceiling; otherwise at most the ceiling
     *  plus one read segment is buffered. A caller that
     *  has a smaller alternative takes it; any other treats it as [Failed]. */
    data object TooLarge : ArtDownloadResult()

    /** Everything else — an unparseable/non-allowlisted URL, the redirect
     *  hop-ceiling exceeded, a non-image Content-Type, or a genuinely
     *  unclassified HTTP status. Fail-closed, never a partial/garbage
     *  payload. */
    data object Failed : ArtDownloadResult()
}
