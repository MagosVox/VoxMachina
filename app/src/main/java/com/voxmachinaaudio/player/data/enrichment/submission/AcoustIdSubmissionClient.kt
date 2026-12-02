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

package com.voxmachinaaudio.player.data.enrichment.submission

import com.voxmachinaaudio.player.BuildConfig
import com.voxmachinaaudio.player.data.enrichment.SubmittableFingerprintCandidate
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzUserAgentInterceptor
import com.voxmachinaaudio.player.data.enrichment.network.RetryAfterParser
import com.voxmachinaaudio.player.data.enrichment.network.executeCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * AcoustID `/v2/submit` client.
 *
 * **Confined to `data/enrichment/submission/` — deliberately OUTSIDE
 * `data/enrichment/network`, the package kept permanently submit-free.**
 * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdNoSubmitSourceGrepTest]
 * greps that package's source for `/v2/submit` and any `fun submit*` —
 * this class's package placement is
 * exactly what makes that pass meaningful (see that test's own
 * KDoc/assertion for the package-isolation check).
 *
 * **Two-key contract.** `client` = the SAME app-level
 * [BuildConfig.ACOUSTID_API_KEY]
 * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient]
 * already uses for `/v2/lookup` (AcoustID's protocol identifies the
 * *application* by this key regardless of read or write); `user` = the
 * listener's OWN personal key, loaded from [AcoustIdKeystore] by the caller
 * and passed in explicitly (this class holds no [android.content.Context] and
 * therefore cannot read the keystore itself — a deliberate seam: the caller,
 * not this client, is responsible for resolving "whose key" before a
 * request is ever built, keeping the user-key-only rule enforceable at a
 * single call site rather than trusting every future caller to pass the
 * right key).
 *
 * **Batch shape.** Indexed `.0`, `.1`, … tuples: `fingerprint.N` +
 * `duration.N`, with optional `track.N`/`artist.N`/`album.N` — this class
 * always includes the optional fields when
 * [SubmittableFingerprintCandidate]'s non-null title/artist/album are
 * non-blank (never a metadata floor; a blank string is sent as absent rather
 * than as an empty-string
 * value, which AcoustID's own form-parameter convention treats as "no
 * value" more predictably than an empty string would).
 *
 * **Rate limit — the SAME [EnrichmentHostRateLimiter.Host.ACOUSTID] mutex
 * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient.lookup]
 * uses, never a new [EnrichmentHostRateLimiter.Host] entry** (the 3/s
 * guideline is global-per-app, so submit MUST share the same host mutex as
 * lookup — shared budget, no new Host, no independent limiter). A submit
 * batch therefore competes with any concurrently-running lookup pass for the
 * same ~334ms-spaced slot, by design.
 *
 * **Async response, minimal status parsing.**
 * AcoustID's `/v2/submit` returns `status: "ok"` plus a per-tuple
 * `{index, id, status}` array — this class parses that shape into
 * [AcoustIdSubmitResult.Ok]'s [SubmissionAck] list WITHOUT asserting an
 * exhaustive `status` enum (the observed vocabulary is `pending`/`imported`;
 * a `failed` class is implied but unconfirmed) — [SubmissionAck.status] is a
 * raw [String], carried through opaquely. Resolved outcomes come from
 * `/v2/submission_status` ([submissionStatus]).
 *
 * **Shape mirrors [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient]**
 * — same OkHttp shell
 * (bounded timeouts, [MusicBrainzUserAgentInterceptor], no redirects),
 * [executeCancellable] for the same cooperative-cancellation reason that
 * class's own KDoc explains, `POST` with a
 * [okhttp3.FormBody] rather than `GET` query params (fingerprints are long)
 * rather than the JSON body
 * [com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzApiClient]
 * uses (AcoustID's submit endpoint is documented `application/x-www-form-
 * urlencoded`, not JSON).
 *
 * **Shares [EnrichmentHostRateLimiter.Host.ACOUSTID]'s suspension state with
 * lookup, not just its throttle mutex.** [submit]
 * checks [EnrichmentHostRateLimiter.isSuspended] BEFORE dispatching — the
 * exact same check-before-send posture [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]
 * already applies before calling into [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient.lookup] —
 * and records its OWN server-issued backoff via [EnrichmentHostRateLimiter.recordSuspension]
 * on a 429/503, using the same [RetryAfterParser.parseMillis] that class's
 * own `classifyHttpFailure` uses. Without this, a submit batch could
 * fire straight into an active lookup-recorded suspension window (or vice
 * versa) — the two paths would share a rate-limit MUTEX but not the suspension
 * DEADLINE, defeating the whole point of a shared host budget.
 */
class AcoustIdSubmissionClient(
    private val appClientKey: String = BuildConfig.ACOUSTID_API_KEY,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(MusicBrainzUserAgentInterceptor())
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build(),
    private val baseUrl: String = BASE_URL,
) {

    /**
     * Submits [candidates] to AcoustID under [userKey] — the listener's own
     * personal key ([AcoustIdKeystore.load], resolved by the caller).
     * A blank [appClientKey] or blank [userKey] fails fast with
     * [AcoustIdSubmitResult.FeatureFatal] and issues NO request — the exact
     * "blank/missing key never even sent" posture
     * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient.lookup]'s
     * own KDoc documents for the app key, extended here to the user key (a
     * blank user key would otherwise submit under an empty `user` parameter,
     * which AcoustID would reject anyway after wasting a rate-limit slot and
     * a round trip). An empty [candidates] list is a no-op — [AcoustIdSubmitResult.Ok]
     * with an empty ack list, no request issued (nothing to batch).
     */
    suspend fun submit(candidates: List<SubmittableFingerprintCandidate>, userKey: String): AcoustIdSubmitResult =
        withContext(Dispatchers.IO) {
            if (appClientKey.isBlank()) {
                return@withContext AcoustIdSubmitResult.FeatureFatal(FEATURE_FATAL_BLANK_APP_KEY)
            }
            if (userKey.isBlank()) {
                return@withContext AcoustIdSubmitResult.FeatureFatal(FEATURE_FATAL_BLANK_USER_KEY)
            }
            if (candidates.isEmpty()) {
                return@withContext AcoustIdSubmitResult.Ok(emptyList())
            }
            // Check-before-send, sharing the SAME
            // suspension state lookup already checks via EnrichmentFetchPass
            // (class KDoc above). No request is even attempted while the
            // host is under an earlier Retry-After/503 deadline.
            if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.ACOUSTID)) {
                return@withContext AcoustIdSubmitResult.Suspended
            }

            val formBuilder = FormBody.Builder()
                .add("client", appClientKey)
                .add("user", userKey)
                // Optional per AcoustID /v2/submit — the app's version, used only for
                // their contributor statistics/diagnostics. A top-level param (NOT indexed
                // per-tuple), placed alongside client/user. Good-citizen courtesy.
                .add("clientversion", BuildConfig.VERSION_NAME)
            candidates.forEachIndexed { index, candidate ->
                formBuilder.add("fingerprint.$index", candidate.fingerprint)
                formBuilder.add("duration.$index", candidate.durationSeconds.toString())
                if (candidate.title.isNotBlank()) formBuilder.add("track.$index", candidate.title)
                if (candidate.artist.isNotBlank()) formBuilder.add("artist.$index", candidate.artist)
                if (candidate.album.isNotBlank()) formBuilder.add("album.$index", candidate.album)
            }

            val request = Request.Builder()
                .url("$baseUrl/v2/submit")
                .post(formBuilder.build())
                .build()

            val response = EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.ACOUSTID) {
                client.newCall(request).executeCancellable()
            }
            response.use { r ->
                val body = r.body.string()
                if (!r.isSuccessful) {
                    // 429/503 records a HOST-level
                    // suspension (the same shared deadline the check above
                    // consults), using the server's own Retry-After when
                    // present — mirrors AcoustIdApiClient.classifyHttpFailure's
                    // own 429/503 handling one layer up.
                    if (r.code == 429 || r.code == 503) {
                        EnrichmentHostRateLimiter.recordSuspension(
                            EnrichmentHostRateLimiter.Host.ACOUSTID,
                            RetryAfterParser.parseMillis(r.header("Retry-After")),
                        )
                    }
                    return@withContext AcoustIdSubmitResult.Error(r.code)
                }
                parseSubmitResponse(body)
            }
        }

    /**
     * AcoustID `/v2/submission_status` GET — [ContributionPass] Phase B's own
     * bounded-poll batch call. Uses the SAME
     * [client] OkHttp shell (bounded timeouts, [MusicBrainzUserAgentInterceptor],
     * no redirects) and the SAME [EnrichmentHostRateLimiter.Host.ACOUSTID]
     * throttle/suspension state [submit] already shares with
     * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient.lookup]
     * — no new process-singleton, no new host mutex.
     *
     * **GET with REPEATED `id=` query parameters, not one call per
     * id** — `client=<appClientKey>` once, `id=<submissionId>` once per entry
     * in [ids]; Phase B batches status GETs (no per-row
     * polling) to bound a [ContributionWorker] pass's wall-time under
     * WorkManager's own [androidx.work.CoroutineWorker] execution ceiling. An
     * empty [ids] is a no-op — [AcoustIdSubmissionStatusResult.Ok] with an
     * empty map, no request issued.
     *
     * Parses `submissions[]` → per-id `{id, status, result.id?}` into
     * [AcoustIdSubmissionStatusResult.Ok.statuses], keyed by AcoustID's own
     * `id` string (the SAME submission id [submit]'s own
     * [SubmissionAck.id] returned). **[SubmissionStatusEntry.resultMbid] is
     * parsed but deliberately never persisted anywhere** (a possible future
     * re-loop into the enrichment pipeline is out of scope).
     */
    suspend fun submissionStatus(ids: List<String>): AcoustIdSubmissionStatusResult =
        withContext(Dispatchers.IO) {
            if (appClientKey.isBlank()) {
                return@withContext AcoustIdSubmissionStatusResult.FeatureFatal(FEATURE_FATAL_BLANK_APP_KEY)
            }
            if (ids.isEmpty()) {
                return@withContext AcoustIdSubmissionStatusResult.Ok(emptyMap())
            }
            if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.ACOUSTID)) {
                return@withContext AcoustIdSubmissionStatusResult.Suspended
            }

            val urlBuilder = "$baseUrl/v2/submission_status".toHttpUrl().newBuilder()
                .addQueryParameter("client", appClientKey)
            ids.forEach { id -> urlBuilder.addQueryParameter("id", id) }
            val request = Request.Builder().url(urlBuilder.build()).get().build()

            val response = EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.ACOUSTID) {
                client.newCall(request).executeCancellable()
            }
            response.use { r ->
                val body = r.body.string()
                if (!r.isSuccessful) {
                    if (r.code == 429 || r.code == 503) {
                        EnrichmentHostRateLimiter.recordSuspension(
                            EnrichmentHostRateLimiter.Host.ACOUSTID,
                            RetryAfterParser.parseMillis(r.header("Retry-After")),
                        )
                    }
                    return@withContext AcoustIdSubmissionStatusResult.Error(r.code)
                }
                parseSubmissionStatusResponse(body)
            }
        }

    private fun parseSubmissionStatusResponse(body: String): AcoustIdSubmissionStatusResult {
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return AcoustIdSubmissionStatusResult.Error(code = -1)
        }
        if (json.optString("status") != "ok") {
            val error = json.optJSONObject("error")
            val errorCode = error?.optInt("code", -1) ?: -1
            return AcoustIdSubmissionStatusResult.Error(errorCode)
        }
        val submissions = json.optJSONArray("submissions") ?: return AcoustIdSubmissionStatusResult.Ok(emptyMap())
        val statuses = buildMap {
            for (i in 0 until submissions.length()) {
                val entry = submissions.optJSONObject(i) ?: continue
                val id = entry.optString("id").takeIf { it.isNotEmpty() } ?: continue
                val resultMbid = entry.optJSONObject("result")?.optString("id")?.takeIf { it.isNotEmpty() }
                put(id, SubmissionStatusEntry(id = id, status = entry.optString("status"), resultMbid = resultMbid))
            }
        }
        return AcoustIdSubmissionStatusResult.Ok(statuses)
    }

    private fun parseSubmitResponse(body: String): AcoustIdSubmitResult {
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return AcoustIdSubmitResult.Error(code = -1)
        }
        if (json.optString("status") != "ok") {
            val error = json.optJSONObject("error")
            val errorCode = error?.optInt("code", -1) ?: -1
            return AcoustIdSubmitResult.Error(errorCode)
        }
        val submissions = json.optJSONArray("submissions") ?: return AcoustIdSubmitResult.Ok(emptyList())
        val acks = buildList {
            for (i in 0 until submissions.length()) {
                val entry = submissions.optJSONObject(i) ?: continue
                add(
                    SubmissionAck(
                        // `optInt("index", i)`'s fallback to the loop
                        // position `i` is speculative — a hedge against an
                        // undocumented AcoustID partial-batch response shape
                        // that omits `index` on some entries; every observed
                        // response carries it explicitly, so this fallback
                        // is untested against a real server response.
                        index = entry.optInt("index", i),
                        id = entry.optString("id").takeIf { it.isNotEmpty() },
                        status = entry.optString("status"),
                    ),
                )
            }
        }
        return AcoustIdSubmitResult.Ok(acks)
    }

    companion object {
        internal const val BASE_URL = "https://api.acoustid.org"

        /** [AcoustIdSubmitResult.FeatureFatal.reason] for a blank/missing app
         *  key fail-fast. */
        internal const val FEATURE_FATAL_BLANK_APP_KEY = "acoustid_submit_blank_client_key"

        /** [AcoustIdSubmitResult.FeatureFatal.reason] for a blank/missing
         *  personal user key fail-fast. */
        internal const val FEATURE_FATAL_BLANK_USER_KEY = "acoustid_submit_blank_user_key"
    }
}

/** Outcome of [AcoustIdSubmissionClient.submit]. */
sealed class AcoustIdSubmitResult {
    /** AcoustID accepted the batch; [acks] carries one [SubmissionAck] per
     *  accepted tuple (possibly fewer than the submitted count if AcoustID
     *  rejected individual tuples within an otherwise-ok batch — this class
     *  does not itself reconcile that count against what was sent). */
    data class Ok(val acks: List<SubmissionAck>) : AcoustIdSubmitResult()

    /** Non-2xx HTTP response, or an unparseable/non-"ok" body. [code] is the
     *  HTTP status, AcoustID's own body-embedded `error.code` when present on
     *  an otherwise-2xx-but-non-"ok" body, or `-1` for a malformed body. */
    data class Error(val code: Int) : AcoustIdSubmitResult()

    /** The whole submission is broken by config — a blank app or user key,
     *  never even sent. [reason] is diagnostic-only. */
    data class FeatureFatal(val reason: String) : AcoustIdSubmitResult()

    /** [EnrichmentHostRateLimiter.isSuspended] was
     *  `true` for [EnrichmentHostRateLimiter.Host.ACOUSTID] immediately
     *  before this call would have dispatched; no request was issued. A
     *  known, bounded backoff window (shared with the lookup path), not a
     *  failure — the caller should invite a retry shortly rather than
     *  treating this like [Error]. */
    data object Suspended : AcoustIdSubmitResult()
}

/**
 * One accepted submission tuple's async acknowledgement. [status] is AcoustID's
 * OWN raw string (observed: `pending`/`imported`; a `failed` class is implied
 * but unconfirmed) — deliberately NOT modeled as an exhaustive enum (do NOT
 * hard-code an exhaustive submission_status enum without an empirical poll).
 * Final outcomes come from `/v2/submission_status`.
 */
data class SubmissionAck(
    val index: Int,
    val id: String?,
    val status: String,
)

/** Outcome of [AcoustIdSubmissionClient.submissionStatus]. Mirrors
 *  [AcoustIdSubmitResult]'s shape exactly
 *  (same four-way split: accepted / non-2xx-or-unparseable / config-fatal /
 *  shared-host-suspended) rather than inventing a parallel taxonomy. */
sealed class AcoustIdSubmissionStatusResult {
    /** AcoustID answered; [statuses] maps each RESOLVED submission id to its
     *  [SubmissionStatusEntry] — an id AcoustID's response omitted (e.g. one
     *  it does not recognize) is simply absent from this map, not an error;
     *  the caller ([ContributionPass]) leaves that row's own
     *  [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.submissionStatus]
     *  untouched and counts the poll attempt regardless. */
    data class Ok(val statuses: Map<String, SubmissionStatusEntry>) : AcoustIdSubmissionStatusResult()

    /** Non-2xx HTTP response, or an unparseable/non-"ok" body. [code] is the
     *  HTTP status, AcoustID's own body-embedded `error.code` when present,
     *  or `-1` for a malformed body. */
    data class Error(val code: Int) : AcoustIdSubmissionStatusResult()

    /** A blank/missing [AcoustIdSubmissionClient]-level app key — never even
     *  sent. [reason] is diagnostic-only. */
    data class FeatureFatal(val reason: String) : AcoustIdSubmissionStatusResult()

    /** Mirrors [AcoustIdSubmitResult.Suspended] — the shared
     *  [EnrichmentHostRateLimiter.Host.ACOUSTID] budget is currently under an
     *  earlier Retry-After/503 deadline (possibly recorded by [submit] or
     *  [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient.lookup]
     *  itself); no request was issued. */
    data object Suspended : AcoustIdSubmissionStatusResult()
}

/** One resolved `/v2/submission_status` entry. [resultMbid] is parsed but
 *  deliberately discarded by every current caller — carried
 *  here for completeness/future use, not because anything persists it today. */
data class SubmissionStatusEntry(
    val id: String,
    val status: String,
    val resultMbid: String?,
)
