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

package com.voxmachinaaudio.player.network.credential

/**
 * Supplies per-request authentication headers for a native-tongue server
 * stream (Subsonic/Jellyfin/Plex).
 *
 * Resolved by [com.voxmachinaaudio.player.network.stream.NetworkInputStream]
 * via [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry],
 * keyed by the stable serverId string the engine layer carries. A `null` serverId, or one the
 * registry has no entry for, means
 * "unauthenticated", today's DLNA behaviour, byte-identical.
 * [currentHeaders] is consulted at open, at every user [com.voxmachinaaudio.player.network.stream.NetworkInputStream.seek],
 * and at every mid-stream reconnect attempt — headers are NEVER cached by
 * the stream itself, so a credential rotated mid-session (a refreshed Plex
 * JWT) is picked up on the very next call.
 *
 * Neither this interface nor its implementations may cause
 * credential material to reach a log line, exception message, or
 * `toString()`. [currentHeaders]'s return value is attached directly to an
 * [okhttp3.Request.Builder] and never logged by any call site
 * (see [com.voxmachinaaudio.player.network.stream.NetworkInputStream]'s
 * own note at its auth-retry call sites).
 */
interface CredentialProvider {

    /** Headers to attach to the NEXT outbound request (open, seek, or
     *  reconnect). Implementations return a fresh map each call — this
     *  object is consulted, never cached, by the stream. */
    fun currentHeaders(): Map<String, String>

    /**
     * Called AT MOST ONCE per 401/403 rejection on open/seek/reconnect,
     * before the single permitted retry (no 4-attempt backoff burn
     * on token expiry). Subsonic/Jellyfin have no refresh mechanism
     * and return [RefreshOutcome.NotRefreshable] — the retry proceeds with
     * the SAME [currentHeaders] (a genuine, unresolvable rejection then
     * surfaces on that retry too, and the caller aborts typed via
     * [com.voxmachinaaudio.player.network.stream.NetworkInputStream.StreamAuthRejectedException]).
     * Plex implements JWT refresh here and returns
     * [RefreshOutcome.Refreshed] once a fresh token is stored, so the retry
     * picks it up via the very next [currentHeaders] call — this hook is the
     * entire Plex integration point; no rework of this interface or of
     * [com.voxmachinaaudio.player.network.stream.NetworkInputStream]'s
     * retry ladder is required to slot Plex refresh in.
     */
    fun onAuthRejected(): RefreshOutcome

    /**
     * Decorates [baseUrl] with query-carried auth material for the NEXT
     * outbound request.
     * Default
     * identity (returns [baseUrl] unchanged): Jellyfin/Plex/no-auth lanes
     * carry auth exclusively via [currentHeaders] and never override this.
     * Subsonic is the sole override — Subsonic/OpenSubsonic have
     * no header-carried auth scheme; `u=`/`t=`/`s=`/`apiKey=` are query
     * params, so header-only [currentHeaders] cannot carry them.
     *
     * **Fresh-per-invocation contract — mirrors [currentHeaders].**
     * Implementations mint a fresh salt/token on EVERY call (open, every
     * user [com.voxmachinaaudio.player.network.stream.NetworkInputStream.seek],
     * and every mid-stream reconnect and auth-retry attempt); the decorated
     * string is NEVER cached by the implementation or the caller. The three
     * sanctioned call sites (grep-pinned) pass the return value INLINE
     * into [okhttp3.Request.Builder.url] and never assign it to a stored or
     * cached property — [baseUrl] itself is the credential-free identity
     * that survives for the life of its owner; decoration is transient.
     *
     * Same discipline as [currentHeaders]: no implementation may
     * cause the decorated (credentialed) string to reach a log line,
     * exception message, or `toString()` — only [baseUrl] (or an
     * already-redacted form) may appear in diagnostics.
     */
    fun decorateUrl(baseUrl: String): String = baseUrl
}

/**
 * Outcome of [CredentialProvider.onAuthRejected]. An enum (not a Boolean) so
 * a future lane whose refresh can fail independently of "this lane never
 * refreshes at all" slots a distinct case in without reshaping
 * [CredentialProvider]'s contract.
 */
enum class RefreshOutcome {
    /** A fresh credential was obtained and stored; the retry should pick it
     *  up via the next [CredentialProvider.currentHeaders] call. */
    Refreshed,

    /** This lane has no refresh mechanism (Subsonic/Jellyfin) — the
     *  single permitted retry proceeds with the same headers. */
    NotRefreshable,
}
