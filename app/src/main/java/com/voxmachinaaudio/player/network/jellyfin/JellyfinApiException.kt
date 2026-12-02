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

package com.voxmachinaaudio.player.network.jellyfin

/**
 * Typed Jellyfin REST error taxonomy, thrown at [JellyfinApiClient]'s
 * envelope-parsing choke points — mirrors the house idiom
 * ([com.voxmachinaaudio.player.network.subsonic.SubsonicApiException],
 * [com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzAuthException]):
 * typed exceptions thrown from one narrow set of places, never invented
 * per-endpoint.
 *
 *  No subclass message ever embeds a password, access token, or
 * `Authorization` header value — [AuthRejected] carries only the HTTP
 * status; [OpsFailure] carries only the caught transport exception's own
 * `message` (the `httpCode == 0` shape) and is `null` on an HTTP non-2xx —
 * the raw HTTP response body is deliberately NOT captured,
 * because a server error body can echo request material (a token-
 * bearing URL, a submitted field) into logcat / crash logs. See
 * [OpsFailure]'s own KDoc for the full contract.
 *
 * **`cause` threading .** [OpsFailure]
 * carries the ORIGINAL [Throwable] (typically the [java.io.IOException]
 * [JellyfinApiClient.executeAndReadBody] caught) as this exception's own
 * [Throwable.cause]. Keeping it matters: dropping the caught exception (a bare `String`)
 * would silently erase
 * [com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinMismatchException]/
 * `.PinRequiredException` from the Jellyfin lane's own cause chain the
 * instant a TLS-trust refusal reaches this choke point. See
 * [com.voxmachinaaudio.player.network.trust.TlsRefusalClassifier]'s own
 * class KDoc for the full cause-chain account.
 */
sealed class JellyfinApiException(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /**
     * HTTP 401 — the operative `Authorization` header (or the credential a
     * pre-auth exchange call submitted) was rejected. Carries only the HTTP
     * code; never the header/credential value that produced it.
     */
    class AuthRejected(val httpCode: Int) :
        JellyfinApiException("Jellyfin auth rejected (HTTP $httpCode)")

    /**
     * Any other non-2xx HTTP response, OR a transport-level [java.io.IOException]
     * ([httpCode] `0` in that case — see [JellyfinApiClient.executeAndReadBody]).
     * [serverMessage] carries ONLY the caught transport exception's own
     * `message` (the `httpCode == 0` shape). On an HTTP non-2xx it is `null`:
     * the raw response body is deliberately NOT captured
     * — a server error body can echo request material (a token-bearing
     * URL, a submitted field) and OpsFailure folds serverMessage into its
     * exception message, which reaches logcat / crash logs verbatim. The HTTP
     * code is the diagnostic that survives; the body is not. [cause] is the
     * caught exception itself — see this class's own KDoc "`cause` threading".
     */
    class OpsFailure(val httpCode: Int, val serverMessage: String?, cause: Throwable? = null) :
        JellyfinApiException(
            "Jellyfin request failed (HTTP $httpCode)" +
                (serverMessage?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
            cause,
        )

    /**
     * A 2xx response whose body could not be parsed into the shape the
     * calling method expected — Jellyfin's cross-version JSON drift (this
     * class's own package KDoc "lenient JSON parsing") means most field
     * absence is tolerated silently; this is reserved for a body that is
     * not even valid JSON, or is missing a field with no safe default
     * (e.g. `AccessToken` absent from an otherwise-`200` auth response).
     */
    class MalformedEnvelope(reason: String) :
        JellyfinApiException("Jellyfin response malformed: $reason")
}
