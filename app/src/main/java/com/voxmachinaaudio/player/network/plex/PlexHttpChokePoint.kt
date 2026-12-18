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

package com.voxmachinaaudio.player.network.plex

import com.voxmachinaaudio.player.data.enrichment.network.executeCancellable
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject

/**
 * Shared HTTP-issuing + status-typing choke point for BOTH Plex clients —
 * [PlexAccountApiClient] (plex.tv account service: PIN flow, `/resources`)
 * and [PlexApiClient] (the resolved per-server PMS client: sections, search,
 * timeline).
 *
 * **Why one choke point shared by two host-scoped classes, not one client
 * per lane (Subsonic/Jellyfin idiom).** Subsonic and Jellyfin are each a
 * single self-hosted origin — one `hostAuthority`, one client class. Plex is
 * structurally a TWO-host protocol: `plex.tv` (the account service — PIN
 * issuance, token exchange, `/resources` server discovery) and the resolved
 * PMS server itself (browse/search/timeline/stream, a `hostAuthority` only
 * known AFTER `/resources` resolution succeeds). Splitting into
 * [PlexAccountApiClient] (host fixed to [PlexAccountApiClient.PLEX_TV_AUTHORITY])
 * and [PlexApiClient] (host is the caller-supplied resolved PMS authority)
 * keeps each class's own [PlexAccountApiClient]/`PlexApiClient`
 * literal-string-prefix discipline honest — neither class ever decomposes or
 * reassembles a URL via an HTTP library's own builder, matching the
 * BINDING OBLIGATION
 * ([com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]'s own
 * KDoc) — while this file is the ONE place both classes' response-status
 * typing logic lives, so the [PlexApiException.AuthRejected]/[PlexApiException.OpsFailure]
 * classification rule is never duplicated or allowed to drift between them.
 *
 * Mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient.executeAndReadBody]'s
 * exact status-typing rule: 401 → [PlexApiException.AuthRejected]; any other
 * non-2xx → [PlexApiException.OpsFailure]; a caught [java.io.IOException] →
 * [PlexApiException.OpsFailure] with `httpCode = 0` and `cause` threaded
 * (see [PlexApiException]'s own "`cause` threading" KDoc).
 */
internal object PlexHttpChokePoint {

    /**
     * Executes [request] and returns the response body as a String. A 2xx
     * response's body is returned unparsed for the caller's own
     * shape-specific parse (bare JSON for [PlexAccountApiClient], a
     * `MediaContainer` envelope for [PlexApiClient]).
     *
     * **`Retry-After` threading.**
     * A non-2xx response's `Retry-After` header (SECONDS
     * form only — see [parseRetryAfterMs]) is parsed HERE, the one place this
     * choke point still holds the live [Response], and threaded onto
     * [PlexApiException.OpsFailure.retryAfterMs] so a caller
     * ([PlexAccountApiClient.getResources]) can honor it without this
     * function leaking the [Response] object itself past its own `use` block.
     *
     * **Cancellation-aware.** The
     * request is issued through [Call.executeCancellable] rather than a bare
     * blocking `execute()`, so a coroutine cancellation (a rapid Search-again /
     * lane-switch away from a slow Plex fetch) promptly `cancel()`s the in-flight
     * [okhttp3.Call] rather than stranding the CONNECT + RESPONSE-HEADER-READ
     * phase to its transport timeout. Because ALL Plex suspend funs of both
     * [PlexAccountApiClient] and [PlexApiClient] funnel through this one
     * function, that cancellation-awareness lands for the whole Plex lane at
     * this single site. [Call.executeCancellable] keeps `execute()` SYNCHRONOUS
     * and passes the thrown exception through UNCHANGED — the [java.io.IOException]
     * this function catches to type [PlexApiException.OpsFailure]/[PlexApiException.AuthRejected]
     * is preserved exactly (a `Call.enqueue`-based bridge would re-wrap it and
     * corrupt that typing — see [Call.executeCancellable]'s own KDoc).
     * On cancellation the continuation
     * resumes with [kotlinx.coroutines.CancellationException] (structured
     * concurrency) while the in-flight [okhttp3.Call] is `cancel()`ed — the
     * socket-interrupt `IOException` `execute()` then throws is swallowed by
     * [Call.executeCancellable] (its continuation is no longer active), so a
     * cancelled fetch is NEVER re-typed as a `OpsFailure` server verdict. The
     * `catch (IOException) -> OpsFailure(0, …)` path below remains for a genuine
     * NON-cancellation transport fault (DNS/connect/read failure on a live poll).
     *
     * **Scope boundary — the body-read is NOT cancellable.**
     * [Call.executeCancellable]'s hook covers only
     * the `execute()` window (connect + response-header parse). The subsequent
     * `response.use { it.body.string() }` below is a SECOND blocking read with
     * no suspension point, so a cancellation arriving after the headers have
     * landed but mid-body is observed only when that read completes or its own
     * `readTimeout` fires — the same "stranded to timeout" shape, narrowed to
     * the body-transfer phase. This is an INHERITED trait of the reused
     * mechanism (the enrichment lane carries it identically),
     * accepted here rather than cured.
     *
     * **Why the residual is benign.**
     * A HUNG CONNECT is squarely
     * in the `execute()` window and IS cancelled promptly — that is what this
     * function's discriminating test proves (`SocketPolicy.NO_RESPONSE`). The
     * PIN poll, however, is NOT a long-poll that hangs in the header wait: it
     * is a fast `200` whose pending steady state `{"authToken": null}` rides
     * the BODY ([PlexAccountApiClient.pollPinOnce]), driven on a cadence with a
     * cancellable `delay(pollIntervalMs)` between polls
     * ([PlexPinFlow.pollUntilApprovedOrTimeout]). So a cancel during PIN
     * enrolment lands either in that inter-poll `delay` (a genuine suspension
     * point, cleanly cancelled) or in the poll's own body-read — which is
     * uncancellable but sub-millisecond, the body being a few bytes. The poll
     * is safe for those two reasons, NOT because the header phase covers it.
     * The residual only bites materially where the body is LARGE and the path
     * is SLOW: a body-heavy endpoint (`/library/sections`, `/library/sections/{key}/all`) over
     * a throughput-capped route (Plex Relay). Its UX consequence is nil-visible
     * — a cancelled coroutine whose late body-read completes on a live
     * `withContext` has its result dropped by structured-concurrency teardown
     * (the Job is already cancelled), and the UI has already re-probed, so the
     * cost is only a few seconds of background bandwidth on the (possibly few,
     * under rapid Search-again) abandoned fetches, never a freeze or a stale
     * readout. A cancellable body-read is a NEW mechanism, not built here;
     * it would be taken up only if a field report
     * ever warrants it.
     */
    suspend fun executeAndReadBody(client: OkHttpClient, request: Request): String {
        val response: Response = try {
            client.newCall(request).executeCancellable()
        } catch (e: java.io.IOException) {
            throw PlexApiException.OpsFailure(0, e.message, cause = e)
        }
        response.use {
            val bodyString = it.body.string()
            if (it.code == 401) throw PlexApiException.AuthRejected(it.code)
            if (!it.isSuccessful) {
                throw PlexApiException.OpsFailure(
                    it.code,
                    // Raw HTTP body NOT echoed into the exception
                    // (log/crash-safe) — a server error body can carry request material back;
                    // see the Jellyfin sibling site. HTTP code + Retry-After are the kept signal.
                    serverMessage = null,
                    retryAfterMs = parseRetryAfterMs(it.header("Retry-After")),
                )
            }
            return bodyString
        }
    }

    /**
     * Parses an HTTP `Retry-After` header value in its SECONDS-delta form
     * (`"120"` → 120,000ms) — the ONLY form this function attempts.
     * `Retry-After` may alternatively carry an HTTP-date
     * (`"Wed, 21 Oct 2026 07:28:00 GMT"`); this function does not parse that
     * form (named non-goal, not a silent gap — a date-shaped or otherwise
     * unparseable value returns `null`, identical to an absent header, and
     * every caller already has a default-backoff fallback for `null`). A
     * negative or zero value also returns `null` — a `Retry-After` claiming
     * "immediately" or "in the past" carries no useful wait instruction over
     * the caller's own default.
     */
    internal fun parseRetryAfterMs(headerValue: String?): Long? {
        val seconds = headerValue?.trim()?.toLongOrNull() ?: return null
        if (seconds <= 0) return null
        return seconds * 1_000L
    }

    /**
     * `null`-safe string read for a plex.tv account-service field — returns
     * `null` for an ABSENT key, a present JSON-null value, AND an empty
     * string alike, so a caller's `!= null` / `?: throw` answers "a genuine
     * value arrived," never "the key merely exists as text."
     *
     * **The hazard this closes.**
     * [JSONObject.optString] runs `JSONObject.NULL.toString()` for a present
     * JSON-null value and returns the LITERAL 4-character string `"null"` —
     * non-empty, so a bare `optString(k).takeIf { it.isNotEmpty() }` KEEPS it
     * and a caller's null-check is defeated. Plex's pending-PIN poll answers
     * `{"authToken": null}` as its documented steady state
     * ([PlexAccountApiClient.pollPinOnce]), so this trap fired on every PIN
     * enrolment: a still-pending poll read as approved. Presence is checked
     * via [JSONObject.has]/[JSONObject.isNull] BEFORE the string coercion —
     * the same guard idiom already forged for `Int` at
     * `MusicBrainzApiClient.optIntOrNull`. A genuine literal string `"null"`
     * (a real value that happens to spell those four characters) is preserved,
     * distinct from a JSON-null.
     */
    fun optStringOrNull(obj: JSONObject, key: String): String? =
        if (obj.has(key) && !obj.isNull(key)) obj.optString(key).takeIf { it.isNotEmpty() } else null

    /** Parses [body] as a bare JSON object (the plex.tv account-service
     *  envelope shape — no `MediaContainer` wrapper). */
    fun parseJsonObject(body: String): JSONObject = try {
        JSONObject(body)
    } catch (e: JSONException) {
        throw PlexApiException.MalformedEnvelope("body is not a JSON object: ${e.message}")
    }

    /**
     * Parses [body] as a `{"MediaContainer": {...}}` envelope (every PMS
     * `/library`/`/playlists`/`:/timeline` JSON response shape) and returns the
     * inner `MediaContainer` object. Thrown [PlexApiException.MalformedEnvelope]
     * covers both "not valid JSON at all" and "valid JSON but no
     * `MediaContainer` key" — a PMS response that answers 2xx with neither
     * shape has nothing this client can safely interpret.
     */
    fun parseMediaContainer(body: String): JSONObject {
        val root = parseJsonObject(body)
        return root.optJSONObject("MediaContainer")
            ?: throw PlexApiException.MalformedEnvelope("response missing MediaContainer")
    }
}
