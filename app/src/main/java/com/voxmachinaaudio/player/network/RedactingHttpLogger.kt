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

package com.voxmachinaaudio.player.network

import android.util.Log
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/**
 * DEBUG-only OkHttp application interceptor that logs method, a REDACTED
 * request URL, and response code/latency — replacing the stock
 * [okhttp3.logging.HttpLoggingInterceptor] at `Level.BASIC`, which logged
 * full request URLs with no query-param redaction facility.
 *
 * **Why this exists.** Once [com.voxmachinaaudio.player.network.credential.CredentialProvider.decorateUrl]
 * lands, auth material for Subsonic/OpenSubsonic servers is carried
 * as QUERY PARAMETERS on the request URL itself (`u=`, `p=`, `t=`, `s=`,
 * `apiKey=`; Jellyfin/Plex may carry a bearer token the same way via
 * `jwt=`-shaped params on some deployments) — there is no header-carried
 * scheme to redact instead (no header-carried auth exists in
 * Subsonic/OpenSubsonic). A DEBUG-only interceptor that logs the raw URL
 * would put a live credential into logcat on every request. This class
 * exists so the redaction wall lands in the SAME gate that introduces
 * `decorateUrl` — a dormant surface (query-carried auth) must
 * never be activated unwalled.
 *
 * **What is redacted.** The VALUE of any query parameter whose NAME is in
 * [AUTH_PARAM_NAMES] is replaced with [REDACTED_VALUE]; the parameter NAME
 * is preserved (useful for scheme diagnosis in logcat — "was this a
 * token+salt or legacy password attempt" — without ever printing the
 * secret itself). All other query parameters, the scheme, host, port, and
 * path are logged verbatim. Header VALUES are never logged by this class —
 * this preserves the pre-existing posture ([okhttp3.logging.HttpLoggingInterceptor.Level.BASIC]
 * never printed headers either); this class does not print header NAMES or
 * bodies at all.
 *
 * **Where it is applied.** Registered on [VoxNetworkModule.httpClient] only,
 * at the same [com.voxmachinaaudio.player.BuildConfig.DEBUG] gate the
 * stock interceptor used. Every derived client
 * ([VoxNetworkModule.descriptionClient], [VoxNetworkModule.streamingClient],
 * [VoxNetworkModule.downloadClient]) inherits it via [okhttp3.OkHttpClient.newBuilder]
 * — `newBuilder()` copies the parent's application-interceptor list, so no
 * derived client needs its own registration. The Coil `artClient` built in
 * [com.voxmachinaaudio.player.VoxMachinaApplication] is built off
 * `descriptionClient.newBuilder()` and is therefore covered by the same
 * ancestry — see that class's KDoc for the covering note.
 *
 * **Header wall — preventive.** As of this
 * class's introduction, [intercept] prints NO header material of any kind —
 * there is no live leak to cure. This is a *preventive* obligation:
 * Jellyfin carries auth in a header
 * (`Authorization: MediaBrowser Client="...", Device="...", DeviceId="...",
 * Version="...", Token="..."`, per `JellyfinCredentialProvider`), and any
 * header logging this class or a future one gains MUST route the header
 * value through [redactHeaderValue] rather than printing it verbatim. The
 * contract: [redactHeaderValue] passes every header through UNCHANGED except
 * `Authorization` (matched case-insensitively, any scheme), whose entire
 * value is replaced with [REDACTED_HEADER_VALUE] — never a sub-field
 * `Token="..."` regex extraction, which is brittle against comma- or
 * quote-bearing content inside the `Client`/`Device` fields of the same
 * header value (a regex anchored on `Token="([^"]*)"` would mis-split on a
 * `Device` value containing an embedded quote, either under- or
 * over-redacting). [RedactingHttpLoggerSourceGrepTest] pins that this file
 * contains no `request.headers`/`response.headers` access that bypasses
 * [redactHeaderValue].
 */
internal class RedactingHttpLogger(
    private val tag: String = "VoxHttp",
) : Interceptor {

    internal companion object {
        /**
         * Query-parameter names whose VALUES carry authentication material
         * across the shipped and forthcoming native-tongue lanes. Matched by
         * exact name — each lane's own param casing is the source of truth,
         * so both casings a lane is known to use are listed rather than
         * folding to a single case:
         *  - Subsonic/OpenSubsonic: token+salt (`t`, `s`), API key
         *    (`apiKey`), username/legacy-password (`u`, `p` —
         *    manual-override-only).
         *  - Jellyfin: API-key-shaped query param, both casings seen across
         *    deployments/proxies (`api_key`, `ApiKey`), plus a generic
         *    `token` param some Jellyfin/reverse-proxy setups carry on the
         *    URL rather than a header.
         *  - Plex: `X-Plex-Token`, the header name Plex also accepts as a
         *    literal query-parameter name on direct requests.
         *  - `jwt` — a bearer param some Jellyfin/Plex deployments carry on
         *    the URL rather than a header, distinct from the above.
         *  - `deviceJWT` — the PIN-poll
         *    device-assertion query parameter [com.voxmachinaaudio.player.network.plex.PlexAccountApiClient.pollPinOnce]
         *    now sends (traced to `MyPlexJWTLogin._checkLogin`, cached
         *    reference `myplex.py` ~:2431-2450), a signed JWT, so it must
         *    never reach logcat unredacted. Listed with its own exact
         *    reference casing, matching this set's own established
         *    "list the case a lane actually uses as its own literal entry"
         *    precedent (`apiKey`/`ApiKey`) — [redact]'s query-param match is
         *    exact-case membership, NOT case-insensitive like
         *    [redactHeaderValue]'s header-value path; only ONE casing of this
         *    param is known (the reference's own), so only one entry is
         *    added.
         * None of these lanes are wired to live traffic yet (Subsonic is the only
         * shipped lane); this set is widened
         * ahead of the Jellyfin/Plex lanes landing so the redaction wall is
         * never a step behind the credential surface it exists to cover.
         */
        internal val AUTH_PARAM_NAMES: Set<String> = setOf(
            "u", "p", "t", "s", "apiKey", "jwt",
            "api_key", "ApiKey", "token", "X-Plex-Token", "deviceJWT",
            // Credential params the exact-case set missed:
            // `salt` (Subsonic long-form of `s`), `password` (legacy plaintext long-form
            // of `p`), `access_token` (OAuth-style bearer in a query position).
            "salt", "password", "access_token",
        )

        /**
         * Lower-cased projection of [AUTH_PARAM_NAMES] for case-INSENSITIVE matching
         * Query-parameter NAMES are not case-normalized by
         * servers or hand-built URLs — a `Token`, `APIKEY`, or `Salt` would slip past the
         * exact-case `name in AUTH_PARAM_NAMES` test and leak its value into
         * logcat. Matching `name.lowercase()` against this set closes the casing gap
         * without enumerating every spelling. Underscore vs no-underscore forms
         * (`api_key` / `apikey`) stay distinct strings — both are retained above.
         */
        internal val AUTH_PARAM_NAMES_LC: Set<String> =
            AUTH_PARAM_NAMES.mapTo(HashSet(AUTH_PARAM_NAMES.size)) { it.lowercase() }

        internal const val REDACTED_VALUE = "[redacted]"

        /**
         * Marker substituted for the entire value of an `Authorization`
         * header when routed through [redactHeaderValue]. Deliberately
         * distinct from [REDACTED_VALUE] (query-param redaction) so a
         * logcat reader can tell header-wall redaction from query-param
         * redaction apart at a glance.
         */
        internal const val REDACTED_HEADER_VALUE = "***"

        /**
         * Header name whose value is ALWAYS whole-value redacted by
         * [redactHeaderValue], regardless of scheme (`MediaBrowser`,
         * `Bearer`, `Basic`, ...) — matched case-insensitively per HTTP
         * header-name semantics (RFC 7230 §3.2, header field names are
         * case-insensitive).
         */
        private const val AUTHORIZATION_HEADER_NAME = "Authorization"

        /**
         * The X-Plex-Token HEADER carrier.
         * Credential carriage is HEADER ONLY. Plex's own convention also
         * accepts this same name as a literal query-PARAMETER — that shape
         * is already covered by [AUTH_PARAM_NAMES] (`"X-Plex-Token"`)
         * — this constant covers the HEADER
         * shape this codebase actually uses (the header-only rule outranks Plex's
         * own query-param convention; see [PlexIdentityHeaders][com.voxmachinaaudio.player.network.plex.PlexIdentityHeaders]'s
         * own KDoc). Matched case-insensitively, same as
         * [AUTHORIZATION_HEADER_NAME].
         */
        private const val PLEX_TOKEN_HEADER_NAME = "X-Plex-Token"

        /**
         * Redacts a single header (name, value) pair for logging.
         *
         * Returns [value] UNCHANGED for every header name except
         * [AUTHORIZATION_HEADER_NAME] or [PLEX_TOKEN_HEADER_NAME] (both
         * case-insensitive matches) — the two carriers of bearer/scheme-
         * tagged credential material this codebase introduces. On a name
         * match, the ENTIRE value is replaced with [REDACTED_HEADER_VALUE],
         * never a sub-field extraction: a `Token="..."` regex is brittle
         * against comma/quote content legitimately present in adjacent
         * fields of the same `MediaBrowser` header value
         * — [PLEX_TOKEN_HEADER_NAME]'s
         * own value has no such adjacent-field structure to protect, but the
         * whole-value discipline is applied uniformly rather than carrying
         * two different redaction shapes for two header names. Any header
         * logging this file gains MUST call this function rather than
         * printing `value` directly — [RedactingHttpLoggerSourceGrepTest]
         * pins the obligation.
         *
         * `internal` for direct unit testing without exercising a full
         * OkHttp call, matching [redact]'s existing visibility.
         */
        internal fun redactHeaderValue(name: String, value: String): String =
            if (name.equals(AUTHORIZATION_HEADER_NAME, ignoreCase = true) ||
                name.equals(PLEX_TOKEN_HEADER_NAME, ignoreCase = true)
            ) {
                REDACTED_HEADER_VALUE
            } else {
                value
            }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        Log.d(tag, "--> ${request.method} ${redact(request.url)}")
        val startNs = System.nanoTime()
        val response = chain.proceed(request)
        val tookMs = (System.nanoTime() - startNs) / 1_000_000L
        Log.d(tag, "<-- ${response.code} ${redact(response.request.url)} (${tookMs}ms)")
        return response
    }

    /**
     * Renders [url] with the value of every query parameter named in
     * [AUTH_PARAM_NAMES] replaced by [REDACTED_VALUE]. Non-auth parameters,
     * and the scheme/host/port/path, are unchanged. `internal` for direct
     * unit testing without exercising a full OkHttp call.
     */
    internal fun redact(url: HttpUrl): String {
        if (url.querySize == 0) return url.toString()
        val builder = url.newBuilder().query(null)
        for (i in 0 until url.querySize) {
            val name = url.queryParameterName(i)
            val rawValue = url.queryParameterValue(i)
            val outValue = if (name.lowercase() in AUTH_PARAM_NAMES_LC) REDACTED_VALUE else rawValue
            if (outValue == null) {
                builder.addQueryParameter(name, null)
            } else {
                builder.addQueryParameter(name, outValue)
            }
        }
        return builder.build().toString()
    }
}
