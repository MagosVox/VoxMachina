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

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * A governed, NON-CACHED image-byte fetch for the
 * Discogs edition picker's own thumbnail (transient Discogs art preview).
 * `Doctrine/bounded_egress_paths.md` Path V.
 *
 * **Mirrors [CoverArtArchiveClient]'s own governed-fetch discipline**
 * — a dedicated [OkHttpClient] with
 * [OkHttpClient.Builder.followRedirects] `= false`, a manual `Location`
 * host-allowlist check before ever following a redirect (mirrors
 * [CoverArtArchiveClient.isAllowedIaHost] — here, [isAllowedImageHost]),
 * GET-only with no credentials/cookies forwarded (this [client] carries
 * neither a [okhttp3.CookieJar] nor an auth interceptor), and a
 * Content-Type "image" prefix fail-closed on the terminal response (a
 * non-image body, e.g. a bot-challenge or error page served
 * 200, is never treated as art). Rate-limited through
 * [EnrichmentHostRateLimiter.Host.DISCOGS] — the SAME gate
 * [DiscogsApiClient] itself already funnels every `/database/search`/
 * `/releases/{id}` call through, so a burst of picker-open thumbnail fetches
 * shares one budget with the metadata lookups.
 *
 * **HARD RULES this class exists under:**
 *  - **Display-only.** The returned bytes are for an in-memory `Bitmap` the
 *    caller decodes, shows, and discards — never written into a tag, never
 *    embedded, never handed to a write/apply path of any kind.
 *  - **NEVER persisted.** This class has no disk-cache leg, no call anywhere
 *    to [com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCache] —
 *    a fresh fetch happens every time the view needs the bytes again (the
 *    caller MAY hold the decoded `Bitmap` for the composable's own
 *    lifecycle, but this class itself remembers nothing between calls).
 *  - **Fetched on demand, held for the view only** — no eager/background
 *    prefetch of every candidate's image; a caller fetches exactly the
 *    image(s) actually rendered.
 *
 * **NO Coil dependency** — this project's existing OkHttp remote-fetch
 * pattern ([CoverArtArchiveClient]) is reused instead of introducing a new
 * image-loading library for one small, governed leg.
 *
 * **[EnrichmentHostRateLimiter.Host.DISCOGS] is honored
 * BOTH directions, mirroring every other [EnrichmentHostRateLimiter.Host.DISCOGS]
 * caller ([DiscogsApiClient]/[com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchPass]):**
 * [fetchImageBytes] checks [EnrichmentHostRateLimiter.isSuspended] BEFORE
 * ever dispatching (a suspended host skips straight to `null` — the
 * caller's own placeholder — never an HTTP attempt), and a 429/503 response
 * on either the initial request or the one allowlisted redirect hop
 * calls [EnrichmentHostRateLimiter.recordSuspension] with the server's own
 * `Retry-After` (or the headerless fallback margin) before returning `null`
 * — never retried in-loop, exactly this class's own fail-closed
 * posture for every other failure mode.
 *
 * **`i.discogs.com`** is the actual
 * `cover_image`/`thumb` CDN host (verified live; serves via an `imgproxy` `rs:fit:...`
 * transform path) — a future maintainer should NOT "fix" [isAllowedImageHost]
 * to a differently-named host sourced from an out-of-date forum post or
 * third-party API wrapper; this is the confirmed, currently-serving host.
 */
class DiscogsImageFetcher(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(MusicBrainzUserAgentInterceptor())
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build(),
) {
    /**
     * Fetches the image bytes at [imageUrl] — `null` on ANY failure
     * (unparseable URL, non-`https` scheme, non-allowlisted host on either
     * the initial request or a redirect target, the host currently
     * [EnrichmentHostRateLimiter.isSuspended], a non-2xx HTTP status, a
     * Content-Type not starting with "image", an oversize body, or a raw
     * `java.io.IOException` from the underlying OkHttp call — the no-response
     * outage case: DNS failure, connect/read timeout, or a mid-stream
     * connection reset)
     * — fail-closed, never a partial/garbage payload, and never an uncaught
     * throw into a caller's composition coroutine.
     * Bounded to [MAX_IMAGE_BYTES] so a pathological response can never OOM
     * the caller. [imageUrl] is expected to already be an `i.discogs.com`
     * URL (Discogs' own `cover_image`/`thumb` field,
     * [DiscogsSearchCandidate.imageUrl]'s own KDoc) — a URL on any other
     * host fails closed at the FIRST hop too, not only on redirect.
     */
    suspend fun fetchImageBytes(imageUrl: String): ByteArray? = withContext(Dispatchers.IO) {
        val url = imageUrl.toHttpUrlOrNull() ?: return@withContext null
        if (!isAllowedImageUrl(url)) return@withContext null
        // Checked BEFORE dispatch, mirroring
        // DiscogsFetchPass's own isSuspended guard ahead of every
        // Host.DISCOGS call; a suspended host never even attempts the HTTP
        // request.
        if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.DISCOGS)) {
            Log.w(TAG, "fetchImageBytes: Host.DISCOGS is currently suspended -- skipping, no request attempted")
            return@withContext null
        }
        // The whole
        // OUTER issueRequest(url).use block is wrapped here, NOT just
        // issueRequest's own executeCancellable() call, because
        // readImageBytes' source.request(...)/source.readByteArray() (a
        // MID-STREAM connection reset, the single most likely flaky-network
        // manifestation) throw AFTER issueRequest already returned, outside
        // its own body — an issueRequest-only catch would miss that case.
        // This wrap transitively covers followOneRedirect's own hop too.
        // Fail-closed to null, this class's own existing ByteArray? contract
        // for every other failure branch (mirrors CoverArtArchiveClient's
        // containment); the caller already renders the placeholder on null.
        try {
            issueRequest(url).use { r1 ->
                when {
                    r1.code in 300..399 -> followOneRedirect(r1.header("Location"))
                    r1.code == 429 || r1.code == 503 -> recordSuspensionAndFail(r1.header("Retry-After"))
                    r1.isSuccessful -> readImageBytes(r1)
                    else -> null
                }
            }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "fetchImageBytes: IOException (${e.javaClass.simpleName}) -- failing closed to null")
            null
        }
    }

    /**
     * ONE allowlisted redirect hop (Discogs' own CDN has never been observed
     * to multi-hop the way Cover Art Archive's IA redirect does —
     * [CoverArtArchiveClient]'s own class KDoc — so this stays single-hop
     * rather than porting that class's bounded-multi-hop loop wholesale;
     * a second hop fails closed, same as a non-allowlisted host).
     */
    private suspend fun followOneRedirect(location: String?): ByteArray? {
        val url = location?.toHttpUrlOrNull() ?: return null
        if (!isAllowedImageUrl(url)) return null
        return issueRequest(url).use { r2 ->
            when {
                // A SECOND 3xx here (this hop's own response redirecting yet
                // again) is a deliberate fail-closed branch,
                // not silent `when`-exhaustion into the generic `else`
                // (still `null`, single-hop only — this class's own KDoc).
                r2.code in 300..399 -> null
                r2.code == 429 || r2.code == 503 -> recordSuspensionAndFail(r2.header("Retry-After"))
                r2.isSuccessful -> readImageBytes(r2)
                else -> null
            }
        }
    }

    /**
     * Mirrors [DiscogsFetchPass]'s own
     * `DiscogsSearchResult.RateLimited`/`recordSuspension` handling: a
     * 429/503 records the suspension (server `Retry-After` when present,
     * [EnrichmentHostRateLimiter.recordSuspension]'s own headerless fallback
     * otherwise) and fails closed — never retried in-loop, same posture as
     * every other failure branch in this class.
     *
     * The recording itself delegates to the shared
     * [EnrichmentHostRateLimiter.recordSuspensionAndFail], shared with
     * [CoverArtArchiveClient]; this thin wrapper is
     * still `Host.DISCOGS`, still returns `null` (this class's own
     * `ByteArray?` contract).
     */
    private fun recordSuspensionAndFail(retryAfterHeader: String?): ByteArray? {
        EnrichmentHostRateLimiter.recordSuspensionAndFail(EnrichmentHostRateLimiter.Host.DISCOGS, retryAfterHeader)
        return null
    }

    private fun readImageBytes(response: okhttp3.Response): ByteArray? {
        val contentType = response.header("Content-Type")
        // Anubis fail-closed — mirrors CoverArtArchiveClient.readImageBytes
        // exactly.
        if (contentType == null || !contentType.startsWith("image/")) return null
        val body = response.body ?: return null
        if (body.contentLength() > MAX_IMAGE_BYTES) return null
        val source = body.source()
        // STREAMING hard bound — the READ itself is the ceiling (Content-Length
        // is advisory), mirrors CoverArtArchiveClient.readImageBytes exactly.
        if (source.request(MAX_IMAGE_BYTES + 1)) return null
        return source.readByteArray()
    }

    private suspend fun issueRequest(url: okhttp3.HttpUrl): okhttp3.Response =
        EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.DISCOGS) {
            val request = Request.Builder().url(url).get().build()
            client.newCall(request).executeCancellable()
        }

    companion object {
        private const val TAG = "DiscogsImageFetcher"

        /** Hard ceiling on a fetched thumbnail — Discogs' own `cover_image`/
         *  `thumb` images are small (search-result thumbnails, never
         *  full-resolution originals); this bound exists purely so a
         *  pathological response can never OOM the caller. Generous
         *  headroom over any genuine Discogs thumbnail. */
        internal const val MAX_IMAGE_BYTES: Long = 4L * 1024 * 1024

        /**
         * R-ART-PREVIEW's own host allowlist — Discogs serves its search
         * thumbnails/cover images from the `i.discogs.com` CDN exclusively.
         * Mirrors [CoverArtArchiveClient.isAllowedIaHost]'s own
         * suffix-match shape and its own case/homograph-safety note: this
         * check's safety depends on `host` already being canonicalized
         * (lower-cased/IDN-to-ASCII), which every caller here gets for free
         * by only ever passing a host obtained from `okhttp3.HttpUrl`
         * ([String.toHttpUrlOrNull]).
         */
        internal fun isAllowedImageHost(host: String): Boolean =
            host == "i.discogs.com"

        /**
         * TLS-scheme check — [CoverArtArchiveClient]
         * never checks `scheme` (`coverartarchive.org`/
         * IA are trusted to redirect HTTPS-only in practice); this class closes
         * the gap. Rejects a non-`https` URL
         * (either the initial [imageUrl] or a `Location` redirect target)
         * even if the host itself is allowlisted — a scheme downgrade is
         * refused before any request is issued.
         */
        internal fun isAllowedImageUrl(url: okhttp3.HttpUrl): Boolean =
            url.scheme == "https" && isAllowedImageHost(url.host)

        /** Process-wide singleton — mirrors [CoverArtArchiveClient.shared]'s
         *  own construction-site-hoist rationale verbatim. */
        val shared: DiscogsImageFetcher by lazy { DiscogsImageFetcher() }
    }
}
