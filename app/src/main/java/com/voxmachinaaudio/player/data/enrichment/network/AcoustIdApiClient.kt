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

import com.voxmachinaaudio.player.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * AcoustID `/v2/lookup` client. See `Doctrine/bounded_egress_paths.md` Path III.
 *
 * **`/v2/lookup` ONLY. There is no `submit` function, no `/v2/submit` URL
 * constant, and no code path anywhere in this class that could construct a
 * submit request.**
 * `/v2/submit` writes a PERMANENT, PUBLIC, API-key-attributed
 * fingerprint↔MBID record into AcoustID's own database — a materially
 * different privacy/legal act than a read, and one the privacy copy
 * ("sends a fingerprint, receives tags") does not cover. This file's own
 * absence of a submit path is asserted by
 * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdNoSubmitSourceGrepTest],
 * which greps this ENTIRE package's source for the literal string
 * `"/v2/submit"` and any function named `submit` — a source-grep test in the
 * codebase's existing idiom (see e.g.
 * [com.voxmachinaaudio.player.data.CoalescedEnrichmentTier1ExclusionSourceGrepTest]).
 *
 * **Shape mirrors [com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzApiClient]**:
 * thin OkHttp wrapper, all I/O on
 * [Dispatchers.IO], [org.json.JSONObject] parsing, no third-party
 * serialization dependency.
 *
 * **Rate-limited through [EnrichmentHostRateLimiter.Host.ACOUSTID]** — every
 * call to [lookup] funnels through the single process-wide gate,
 * never a per-instance limiter.
 */
class AcoustIdApiClient(
    private val apiKey: String = BuildConfig.ACOUSTID_API_KEY,
    private val client: OkHttpClient = OkHttpClient.Builder()
        // Parity with
        // [MusicBrainzApiClient]/[CoverArtArchiveClient], both of which
        // already attach [MusicBrainzUserAgentInterceptor] so their host
        // sees a descriptive `VoxMachina/<version> ( https://voxmachina.audio )`
        // UA instead of OkHttp's bare default. AcoustID's real per-track
        // identity is the `client` (API key) query parameter, unaffected by
        // this — this is hygiene/future-proofing, not a functional
        // requirement AcoustID currently enforces.
        .addInterceptor(MusicBrainzUserAgentInterceptor())
        .followRedirects(false)
        .followSslRedirects(false)
        // Explicit, bounded
        // timeouts. Without these OkHttp's defaults apply (10s connect/read/
        // write, NO callTimeout at all — an unbounded whole-call ceiling), so
        // a stalled connect or a slow-trickling response could hold this
        // client's single [EnrichmentHostRateLimiter.Host.ACOUSTID] mutex
        // indefinitely, serializing-blocking every OTHER row targeting this
        // host behind it. [callTimeout] is the outermost ceiling — bounds
        // connect+write+read+redirects as ONE whole-call budget, mirroring
        // [CoverArtArchiveClient]'s own multi-hop-redirect concern (that
        // class's own class KDoc) even though this client itself never
        // redirects.
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build(),
    private val baseUrl: String = BASE_URL,
) {

    /**
     * Look up candidate MusicBrainz recordings for a track by its Chromaprint
     * [fingerprint] and [durationSeconds] (AcoustID's lookup accuracy
     * degrades sharply without a duration hint — the API contract requires
     * it). Requests `meta=recordings+releasegroups`.
     *
     * This produces raw fetch results — it does NOT compute confidence tiers
     * (that is the matching engine's job). [AcoustIdLookupResult.Matched] simply
     * names AcoustID's own highest-scored candidate recording; no ranking
     * logic beyond "AcoustID's own `score` field, descending" lives here.
     */
    suspend fun lookup(fingerprint: String, durationSeconds: Int): AcoustIdLookupResult =
        withContext(Dispatchers.IO) {
            // A blank/missing API key is FEATURE-FATAL,
            // fail-fast: NO request is issued. A blank BuildConfig key
            // would otherwise sail through as an ordinary-looking request AND
            // net a 401/403 anyway, wasting a rate-limit slot and a round trip
            // to learn what is already knowable locally.
            if (apiKey.isBlank()) {
                return@withContext AcoustIdLookupResult.FeatureFatal(FEATURE_FATAL_BLANK_API_KEY)
            }
            val url = "$baseUrl/v2/lookup".toHttpUrl().newBuilder()
                .addQueryParameter("client", apiKey)
                .addQueryParameter("fingerprint", fingerprint)
                .addQueryParameter("duration", durationSeconds.toString())
                // AcoustID splits `meta`'s multi-value list on a LITERAL `+`. OkHttp's
                // addQueryParameter percent-encodes `+` to `%2B` (RFC-3986-correct, to
                // disambiguate from an encoded space), which AcoustID does NOT decode back
                // into the delimiter — it then silently returns each result WITHOUT the
                // requested `recordings`/`releasegroups` expansion, so parseLookupResponse
                // (which requires a `recordings` array to extract the MBID) falls through to
                // NoMatch for EVERY track regardless of fingerprint quality — a systemic
                // 100% no-match. addEncodedQueryParameter passes the `+` through verbatim,
                // restoring the metadata expansion. (Empirically
                // confirmed by direct HTTP replay against live AcoustID.)
                .addEncodedQueryParameter("meta", "recordings+releasegroups")
                .build()
            val request = Request.Builder().url(url).get().build()

            val response = EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.ACOUSTID) {
                // Cancellable, not the
                // plain blocking execute() (see OkHttpCancellableCall.kt).
                client.newCall(request).executeCancellable()
            }
            response.use { r ->
                val body = r.body.string()
                if (!r.isSuccessful) {
                    return@withContext classifyHttpFailure(r.code, r.header("Retry-After"), body)
                }
                parseLookupResponse(body)
            }
        }

    /**
     * Three-way HTTP classification — mirrors
     * [com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzApiClient]'s
     * typed-exception precedent, but as a sealed-result case rather than a
     * thrown type (this class's shape, `AcoustIdLookupResult.Error`
     * is a value, not an exception). 401/403 → FEATURE-FATAL
     * defensively (kept in case AcoustID ever answers invalid-key with those
     * codes); 429/503 → RATE-LIMITED (transient, honoring a server
     * `Retry-After` when present).
     *
     * **AcoustID's REAL convention for
     * invalid-key is HTTP `400` with a body-embedded `error.code = 4`, not
     * 401/403.** Parsing `error.code` only on a 2xx
     * response ([parseLookupResponse]'s own `status != "ok"` branch) would send a
     * genuine bad-key response straight into the generic
     * [AcoustIdLookupResult.Error] bucket, silently defeating the whole
     * feature-fatal pause-and-preserve protection (a synthetic HTTP-200 fixture
     * would mask this). So every OTHER non-2xx,
     * non-401/403/429/503 code (`400` included) has its body parsed for
     * `error.code`; code 4 → FEATURE-FATAL; anything else (unparseable body,
     * absent `error` object, or a different code) falls through to
     * [AcoustIdLookupResult.Error].
     */
    private fun classifyHttpFailure(code: Int, retryAfterHeader: String?, body: String): AcoustIdLookupResult = when (code) {
        401, 403 -> AcoustIdLookupResult.FeatureFatal("acoustid_http_$code")
        429, 503 -> AcoustIdLookupResult.RateLimited(RetryAfterParser.parseMillis(retryAfterHeader))
        else -> {
            if (parseErrorCode(body) == ACOUSTID_ERROR_CODE_INVALID_KEY) {
                AcoustIdLookupResult.FeatureFatal("acoustid_error_code_invalid_key")
            } else {
                // The RAW HTTP status,
                // never a body-embedded error.code (see AcoustIdLookupResult.Error's
                // own class KDoc for why the two origins must not collide).
                AcoustIdLookupResult.Error.Http(code)
            }
        }
    }

    /**
     * Best-effort extraction of AcoustID's own body-embedded `error.code`
     * — `null` for an unparseable body, a missing `error`
     * object, or an `error` object with no `code` field (distinct from a
     * present `code: 0`, which [org.json.JSONObject.optInt]'s own default
     * would otherwise conflate with "absent").
     */
    private fun parseErrorCode(body: String): Int? {
        val json = try {
            JSONObject(body)
        } catch (e: org.json.JSONException) {
            return null
        }
        val error = json.optJSONObject("error") ?: return null
        return if (error.has("code")) error.optInt("code") else null
    }

    private fun parseLookupResponse(body: String): AcoustIdLookupResult {
        val json = try {
            JSONObject(body)
        } catch (e: org.json.JSONException) {
            // A body-origin reading
            // (unparseable 2xx body), never a raw HTTP status.
            return AcoustIdLookupResult.Error.Body(code = -1)
        }
        if (json.optString("status") != "ok") {
            // Parse the body-embedded `error.code`/`error.message`
            // rather than discarding the body (mirroring
            // LastFmApiException's own body-parse shape). AcoustID's
            // documented code 4 is "invalid API key" — a genuinely FEATURE-
            // FATAL config problem, not a per-track transient; every other
            // error.code falls through to Error(code),
            // carrying AcoustID's own code instead of a
            // fabricated -1 when one was parseable.
            val error = json.optJSONObject("error")
            val errorCode = error?.optInt("code", -1) ?: -1
            if (errorCode == ACOUSTID_ERROR_CODE_INVALID_KEY) {
                return AcoustIdLookupResult.FeatureFatal("acoustid_error_code_invalid_key")
            }
            // Body-origin (AcoustID's
            // own error.code on a 2xx response), never a raw HTTP status.
            return AcoustIdLookupResult.Error.Body(errorCode)
        }
        val results = json.optJSONArray("results") ?: return AcoustIdLookupResult.NoMatch
        var best: Pair<String, Double>? = null
        for (i in 0 until results.length()) {
            val result = results.optJSONObject(i) ?: continue
            val score = result.optDouble("score", 0.0)
            val recordings = result.optJSONArray("recordings") ?: continue
            for (j in 0 until recordings.length()) {
                val recordingId = recordings.optJSONObject(j)?.optString("id")?.takeIf { it.isNotEmpty() }
                    ?: continue
                if (best == null || score > best!!.second) {
                    best = recordingId to score
                }
            }
        }
        val winner = best ?: return AcoustIdLookupResult.NoMatch
        return AcoustIdLookupResult.Matched(recordingMbid = winner.first, score = winner.second)
    }

    companion object {
        internal const val BASE_URL = "https://api.acoustid.org"

        /** AcoustID's own documented `error.code` for "invalid API key". */
        internal const val ACOUSTID_ERROR_CODE_INVALID_KEY = 4

        /** [AcoustIdLookupResult.FeatureFatal.reason] for the blank/missing
         *  key fail-fast. */
        internal const val FEATURE_FATAL_BLANK_API_KEY = "acoustid_blank_api_key"

        /**
         * Process-wide singleton: [EnrichmentFetchWorker.doWork]
         * would otherwise reconstruct a fresh [AcoustIdApiClient] (and its own
         * [OkHttpClient] connection pool) on every `doWork()` invocation —
         * immaterial at a 24h cadence, a real cost once the
         * self-rechain drops the effective tick to ~60s
         * ([com.voxmachinaaudio.player.data.scan.ReChainDecision.RECHAIN_DELAY_SECONDS]).
         * Mirrors [EnrichmentHostRateLimiter]'s own process-wide `object`
         * discipline. Client behavior (the `meta` percent-encoding fix,
         * rate-limiting via [EnrichmentHostRateLimiter]) is the same as a
         * per-call instance — this
         * is purely a construction-site hoist, never a behavioral edit.
         *
         * **Intentionally process-lifetime — never torn down.** The backing
         * [OkHttpClient] (and its connection pool/dispatcher threads) lives
         * for as long as the process does; there is no per-worker
         * `shutdown()`/`close()` call anywhere in this codebase, by design —
         * a future maintainer should not assume this client follows a
         * per-`doWork()` or per-worker-instance lifecycle.
         */
        val shared: AcoustIdApiClient by lazy { AcoustIdApiClient() }
    }
}

/** Outcome of [AcoustIdApiClient.lookup]. No confidence-tier
 *  classification. */
sealed class AcoustIdLookupResult {
    /** AcoustID returned at least one candidate recording; [recordingMbid] is
     *  the highest-[score]d candidate's MusicBrainz recording id. */
    data class Matched(val recordingMbid: String, val score: Double) : AcoustIdLookupResult()

    /** AcoustID responded successfully but returned no candidate recordings
     *  — a genuine, deterministic "no match" (not a transient failure; the
     *  same fingerprint will not resolve differently on retry). */
    data object NoMatch : AcoustIdLookupResult()

    /**
     * Non-2xx HTTP response, or an unparseable/non-"ok" body. [code]'s
     * MEANING depends on which of the two leaf types below produced it —
     * transient (network/5xx) vs terminal (4xx, malformed) discrimination is
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]'s
     * concern, not this client's.
     *
     * **Dual-origin split.** A single `Error(code: Int)` shape
     * would conflate TWO unrelated numeric spaces under one field: a raw HTTP
     * status ([classifyHttpFailure], `AcoustIdApiClient.kt`) and an
     * AcoustID body-embedded `error.code` ([parseLookupResponse]'s own
     * `status != "ok"` branch — `-1` for an unparseable body). A bare
     * `when (result.code)` could not tell the two apart, so a body
     * error-code that numerically equalled 400/404 could misroute to
     * permanent-terminal alongside a genuine HTTP 400/404 — a real (if
     * near-impossible in practice, AcoustID body codes are a 1–6 enum) seam
     * the charter's "no probably-fine crossing a seam uninspected" forbids.
     * [Http] and [Body] discriminate by ORIGIN, not by an overloaded numeric
     * value — [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.processMbidStage]'s
     * permanent-direct-terminal routing (400/404 → terminal) applies ONLY to
     * [Http]; a [Body] reading is always treated as transient, regardless of
     * its own numeric value.
     */
    sealed class Error : AcoustIdLookupResult() {
        abstract val code: Int

        /** The raw HTTP status code ([AcoustIdApiClient]'s own
         *  `classifyHttpFailure`) for a non-2xx response that fell through
         *  every other classified bucket (401/403/429/503, and the
         *  body-embedded invalid-key code). */
        data class Http(override val code: Int) : Error()

        /** AcoustID's own body-embedded `error.code` on an otherwise-2xx
         *  response whose `status` field was not `"ok"`
         *  ([AcoustIdApiClient.parseLookupResponse]), or `-1` for a body
         *  that failed to parse as JSON at all. Never a raw HTTP status. */
        data class Body(override val code: Int) : Error()
    }

    /**
     * **Feature-fatal.** The whole feature is broken
     * by config (a 401/403, AcoustID's own `error.code = 4` "invalid API
     * key", or a blank/missing key never even sent) — NOT a per-track
     * condition. [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]
     * mirrors [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.Verdict.Halt]'s
     * whole-pass-abandon shape on this case: the row this happened on, and
     * every remaining row this pass, is left AT ITS CURRENT STAGE — never
     * advanced, never marked FAILED, never charged an attempt — and
     * simply resumes on the next run once the key is fixed. [reason] is
     * diagnostic-only (log, never UI).
     */
    data class FeatureFatal(val reason: String) : AcoustIdLookupResult()

    /**
     * **Transient, rate-limited.** HTTP 429 or 503.
     * [retryAfterMs] is the server's own `Retry-After` hint (milliseconds),
     * or `null` when absent/unparseable — either way this is the ordinary
     * `EnrichmentBackoff` retry path, never a row-fatal or feature-fatal
     * outcome.
     */
    data class RateLimited(val retryAfterMs: Long?) : AcoustIdLookupResult()
}
