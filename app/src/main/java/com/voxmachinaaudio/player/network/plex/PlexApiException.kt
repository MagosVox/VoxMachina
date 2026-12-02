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

/**
 * Typed Plex REST error taxonomy, thrown at [PlexApiClient]/[PlexAccountApiClient]'s shared
 * envelope-parsing choke point ([PlexHttpChokePoint.executeAndReadBody]).
 * Mirrors the house idiom exactly —
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiException] is
 * this class's own worked template:
 * typed exceptions thrown from one narrow set of places, never invented
 * per-endpoint.
 *
 * **No credentials in messages.** No subclass message ever embeds `X-Plex-Token` or any other
 * credential material — [AuthRejected] carries only the HTTP status;
 * [OpsFailure] carries only the caught transport exception's own `message`
 * (the `httpCode == 0` shape) and is `null` on an HTTP non-2xx — the raw
 * HTTP response body is deliberately NOT captured,
 * because a server error body can echo request material back into logcat /
 * crash logs. Mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiException.OpsFailure]'s
 * identical discipline; see [OpsFailure]'s own KDoc for the full contract.
 *
 * **`cause` threading.** [OpsFailure]
 * carries the original [Throwable] (typically the [java.io.IOException]
 * [PlexHttpChokePoint.executeAndReadBody] catches) as this exception's own
 * [Throwable.cause]
 * (as in [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiException]'s
 * own KDoc), so
 * [com.voxmachinaaudio.player.network.trust.TlsRefusalClassifier] can
 * find a [com.voxmachinaaudio.player.network.trust.TlsTrustLadder]
 * refusal in this lane's cause chain.
 */
sealed class PlexApiException(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /**
     * HTTP 401 — the operative `X-Plex-Token` header was rejected. Carries
     * only the HTTP code; never the token that produced it.
     */
    class AuthRejected(val httpCode: Int) :
        PlexApiException("Plex auth rejected (HTTP $httpCode)")

    /**
     * Any other non-2xx HTTP response, OR a transport-level [java.io.IOException]
     * ([httpCode] `0` in that case — see [PlexHttpChokePoint.executeAndReadBody]).
     * [serverMessage] carries ONLY the caught transport exception's own
     * `message` (the `httpCode == 0` shape). On an HTTP non-2xx it is `null`:
     * the raw response body is deliberately NOT captured
     * — a server error body can echo request material back and
     * OpsFailure folds serverMessage into its exception message, which reaches
     * logcat / crash logs verbatim. HTTP code + [retryAfterMs] are the kept
     * signal. [cause] is the caught exception itself.
     *
     * @property retryAfterMs
     *   [PlexHttpChokePoint.executeAndReadBody]'s own
     *   parse of the response's `Retry-After` header (seconds-value form
     *   ONLY — Plex/HTTP's `Retry-After` may alternatively carry an
     *   HTTP-date, which this parse does not attempt; a date-shaped value
     *   reads as unparseable, same as an absent header). `null` when the
     *   header is absent, unparseable, or this is the transport-failure
     *   (`httpCode == 0`) shape — a caller ([PlexAccountApiClient.getResources])
     *   falls back to its own default backoff in every `null` case.
     */
    class OpsFailure(val httpCode: Int, val serverMessage: String?, cause: Throwable? = null, val retryAfterMs: Long? = null) :
        PlexApiException(
            "Plex request failed (HTTP $httpCode)" +
                (serverMessage?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
            cause,
        )

    /**
     * A 2xx response whose body could not be parsed into the shape the
     * calling method expected — reserved for a body that is not even valid
     * JSON, or is missing a field with no safe default (e.g. `authToken`
     * absent from an otherwise-200 PIN-poll response is NOT this — that is
     * the documented "still pending" steady state, see [PlexAccountApiClient.pollPinOnce] —
     * but `code`/`id` absent from a PIN-CREATE response has no safe
     * fallback and IS this).
     */
    class MalformedEnvelope(reason: String) :
        PlexApiException("Plex response malformed: $reason")
}
