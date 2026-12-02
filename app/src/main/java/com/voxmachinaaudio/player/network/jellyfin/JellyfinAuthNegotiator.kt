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
 * Enrollment-time Jellyfin auth negotiation.
 * Idiom mirrors [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator]:
 * an `object` of `suspend fun`s invoked ONLY at enrollment/edit-credentials
 * trigger points (never from a request path), persisting via a narrow
 * `onNegotiated` callback port rather than importing
 * [com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao]
 * directly (`network/` does not import `data/db` — see that negotiator's
 * own KDoc "Persistence via narrow callback, not a direct DAO dependency").
 *
 * **Two independent rungs, not a ladder.** Unlike Subsonic's three-scheme
 * priority walk, Jellyfin has exactly two, MUTUALLY EXCLUSIVE entry points
 * a caller picks explicitly ([negotiatePassword] vs. the Quick Connect
 * step functions below) — there is no auto-fallback from one to the other;
 * Quick Connect is presented as "the courteous alternative within the
 * same dialog", a user choice, not a probed rung order.
 *
 * **Quick Connect is CALLER-DRIVEN, not an internal loop.** [initiateQuickConnect]
 * returns a code+secret pair for display; [pollQuickConnectOnce] issues
 * EXACTLY ONE `/QuickConnect/Connect` poll per call — the UI layer
 * owns the bounded poll cadence/cancellation, so this object exposes a suspend poll-once and never builds an
 * unbounded internal loop. [completeQuickConnect] performs
 * the final token exchange once a poll observes approval.
 */
object JellyfinAuthNegotiator {

    /** `endpointClass` vocabulary constant for the negotiated-auth dossier
     *  row — mirrors [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.ENDPOINT_CLASS_AUTH]. */
    const val ENDPOINT_CLASS_AUTH: String = "jellyfin-auth"

    /** The full negotiated-auth tuple [negotiatePassword]/[completeQuickConnect]
     *  persist via `onNegotiated` — the caller's binding is expected to
     *  write [accessToken]/[userId] to the credential store and
     *  [serverVersionOrBuild]/[credentialShape] to the endpoint dossier
     *  (`serverVersionOrBuild` sourced from [fingerprint], corroboration
     *  only — never treated as identity). */
    data class NegotiatedAuth(
        val accessToken: String,
        val userId: String,
        val serverId: String?,
        val credentialShape: JellyfinCredentialShapeKind,
        val serverVersionOrBuild: String?,
        /** [JellyfinAuthResult.userName] passthrough:
         *  the display identifier a Quick-Connect-negotiated
         *  enrollment stores (see
         *  [com.voxmachinaaudio.player.network.credential.NetworkCredential.TokenWithUsername]). */
        val userName: String? = null,
    )

    /** Terminal negotiation verdict — a single rung (password OR Quick
     *  Connect exchange), so this is a binary credential/ops split rather
     *  than Subsonic's multi-rung [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.Result.Exhausted]. */
    sealed interface Result {
        /** [onNegotiated] has already been invoked with the full
         *  [NegotiatedAuth] before this result is returned. */
        data class Success(val accessToken: String, val userId: String) : Result

        /** HTTP 401 from the auth-exchange endpoint itself — a genuine
         *  credential verdict (a positive
         *  credential rejection is only ever declared from the
         *  auth-exchange endpoint's own typed response, never inferred). */
        data object CredentialRejected : Result

        /** Any other failure — network error, malformed envelope, non-401
         *  ops failure. NEVER conflated with [CredentialRejected] (
         *  "ops failure ... is never a hard credential verdict"). */
        data object Unreachable : Result
    }

    /**
     * `GET /System/Info/Public` fingerprint — UNAUTHENTICATED, corroboration
     * ONLY (never treated as identity). Returns `null` on ANY
     * failure (thrown exception, malformed body) — mirrors
     * [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.negotiate]'s
     * own `getOpenSubsonicExtensions` call: "failure ... means
     * 'non-attested', never a hard failure of [negotiate] itself." Bounded
     * by [client]'s own [okhttp3.OkHttpClient] timeout configuration —
     * Jellyfin has a documented history of 5-15s stalls behind
     * misconfigured reverse proxies; this function adds no timeout of its
     * own on top of the client's.
     */
    suspend fun fingerprint(client: JellyfinApiClient, identity: JellyfinDeviceIdentity): JellyfinSystemInfoPublic? =
        runCatching { client.getSystemInfoPublic(identity) }.getOrNull()

    /**
     * Password rung — `AuthenticateByName`. Runs [fingerprint] first
     * (corroboration only, its failure does not abort this call) to
     * populate [NegotiatedAuth.serverVersionOrBuild] — UNLESS the caller
     * already holds one ([prefetchedFingerprint]): the
     * enrollment facade's confirm-before-credentials gate performs
     * its own `/System/Info/Public` round trip BEFORE permitting any
     * credential POST, and hands the result here so the wire carries
     * exactly one fingerprint GET per negotiation, not two.
     */
    suspend fun negotiatePassword(
        client: JellyfinApiClient,
        identity: JellyfinDeviceIdentity,
        username: String,
        password: String,
        prefetchedFingerprint: JellyfinSystemInfoPublic? = null,
        onNegotiated: suspend (NegotiatedAuth) -> Unit,
    ): Result {
        val fingerprintResult = prefetchedFingerprint ?: fingerprint(client, identity)
        val outcome = runCatching { client.authenticateByName(identity, username, password) }
        val auth = outcome.getOrNull()
        if (auth != null) {
            val negotiated = NegotiatedAuth(
                accessToken = auth.accessToken,
                userId = auth.userId,
                serverId = auth.serverId,
                credentialShape = JellyfinCredentialShapeKind.PASSWORD,
                serverVersionOrBuild = fingerprintResult?.version,
                userName = auth.userName,
            )
            onNegotiated(negotiated)
            return Result.Success(auth.accessToken, auth.userId)
        }
        return classifyFailure(outcome.exceptionOrNull())
    }

    /**
     * `GET /QuickConnect/Enabled` capability probe — ADVISORY
     * discipline: "at least one field report shows the disabled
     * case surfacing as a 401-class status on the use endpoints rather than
     * a clean probe boolean" — so ANY failure (thrown exception, malformed
     * body) degrades to [QuickConnectAvailability.Unavailable], never
     * thrown onward. Only a clean `true` body reports [QuickConnectAvailability.Available].
     */
    sealed interface QuickConnectAvailability {
        data object Available : QuickConnectAvailability
        data object Unavailable : QuickConnectAvailability
    }

    suspend fun quickConnectAvailability(
        client: JellyfinApiClient,
        identity: JellyfinDeviceIdentity,
    ): QuickConnectAvailability {
        val enabled = runCatching { client.quickConnectEnabled(identity) }.getOrNull()
        return if (enabled == true) QuickConnectAvailability.Available else QuickConnectAvailability.Unavailable
    }

    /** `GET /QuickConnect/Initiate` — returns `null` on ANY failure (the
     *  caller's UI degrades to password entry  exactly like a
     *  negative [quickConnectAvailability] probe). */
    suspend fun initiateQuickConnect(
        client: JellyfinApiClient,
        identity: JellyfinDeviceIdentity,
    ): JellyfinQuickConnectInitiation? =
        runCatching { client.quickConnectInitiate(identity) }.getOrNull()

    /** ONE poll of `/QuickConnect/Connect?secret=`. [QuickConnectPollOutcome.Failed]
     *  on any thrown exception — the caller decides whether to keep polling
     *  (transient network blip) or abort (bounded-window expiry); this
     *  function never retries internally. */
    sealed interface QuickConnectPollOutcome {
        data object Pending : QuickConnectPollOutcome
        data object Approved : QuickConnectPollOutcome
        data object Failed : QuickConnectPollOutcome
    }

    suspend fun pollQuickConnectOnce(
        client: JellyfinApiClient,
        identity: JellyfinDeviceIdentity,
        secret: String,
    ): QuickConnectPollOutcome {
        val poll = runCatching { client.quickConnectConnect(identity, secret) }.getOrNull()
            ?: return QuickConnectPollOutcome.Failed
        return if (poll.authenticated) QuickConnectPollOutcome.Approved else QuickConnectPollOutcome.Pending
    }

    /**
     * Final Quick Connect token exchange — `AuthenticateWithQuickConnect`.
     * Callers invoke this ONLY after [pollQuickConnectOnce] returns
     * [QuickConnectPollOutcome.Approved]; calling it earlier simply yields
     * whatever the server answers (typically a credential-rejection-shaped
     * failure, since the secret has not been approved yet) — this function
     * does not itself re-check approval state. Runs [fingerprint] first,
     * identically to [negotiatePassword] — including that method's
     * [prefetchedFingerprint] reuse contract.
     */
    suspend fun completeQuickConnect(
        client: JellyfinApiClient,
        identity: JellyfinDeviceIdentity,
        secret: String,
        prefetchedFingerprint: JellyfinSystemInfoPublic? = null,
        onNegotiated: suspend (NegotiatedAuth) -> Unit,
    ): Result {
        val fingerprintResult = prefetchedFingerprint ?: fingerprint(client, identity)
        val outcome = runCatching { client.authenticateWithQuickConnect(identity, secret) }
        val auth = outcome.getOrNull()
        if (auth != null) {
            val negotiated = NegotiatedAuth(
                accessToken = auth.accessToken,
                userId = auth.userId,
                serverId = auth.serverId,
                credentialShape = JellyfinCredentialShapeKind.TOKEN_ONLY,
                serverVersionOrBuild = fingerprintResult?.version,
                userName = auth.userName,
            )
            onNegotiated(negotiated)
            return Result.Success(auth.accessToken, auth.userId)
        }
        return classifyFailure(outcome.exceptionOrNull())
    }

    private fun classifyFailure(error: Throwable?): Result =
        if (error is JellyfinApiException.AuthRejected) Result.CredentialRejected else Result.Unreachable
}
