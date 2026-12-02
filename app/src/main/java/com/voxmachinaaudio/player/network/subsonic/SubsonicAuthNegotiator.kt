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

package com.voxmachinaaudio.player.network.subsonic

/**
 * Auth-scheme ladder.
 *
 * **Explicit `suspend fun`, never a request-path call.** [negotiate] is
 * invoked ONLY at the three sanctioned re-trigger events (manual
 * scheme-override change / one renegotiation attempt after a positive
 * auth rejection survives the refresh-and-retry path / enrollment edit) —
 * no method in this package calls [negotiate] from a request path; callers
 * outside this package (the enrollment facade, the re-prompt flow)
 * are responsible for wiring those trigger points.
 *
 * **Persistence via narrow callback, not a direct DAO dependency.** [negotiate]
 * takes [onNegotiated] — a plain `(NegotiatedAuth) -> Unit` port,
 * mirroring [com.voxmachinaaudio.player.network.util.EgressPolicy]'s
 * own oracle idiom — rather than importing
 * [com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao]
 * directly. `network/` code does not import `data/db` types (persistence-
 * at-the-edge discipline, [com.voxmachinaaudio.player.network.util.EgressPolicy]'s
 * own KDoc "Narrow port"); the caller binds [onNegotiated] to a real
 * `ServerEndpointDossierDao.recordWitness(serverId, ServerLane.SUBSONIC,
 * "subsonic-auth", ...)` call at the edge. [ENDPOINT_CLASS_AUTH] is the
 * lane-minted `endpointClass` string the caller's binding is expected to
 * use, per [com.voxmachinaaudio.player.data.db.ServerEndpointDossierEntity]'s
 * own "open String, not a closed enum" vocabulary.
 *
 * **Two-step version ladder.** Every rung above is probed
 * FIRST at [client]'s own [SubsonicApiClient.apiVersion] (production default
 * [SubsonicApiClient.API_VERSION]). Per the Subsonic spec rule -- a client's
 * declared `v=` minor version must be `<=` the server's own minor version --
 * a genuinely legacy server answers `error.code=20`
 * (`SubsonicErrorCode.CLIENT_MUST_UPGRADE`, client's declared version too new
 * for this server) or `error.code=30` (`SubsonicErrorCode.SERVER_MUST_UPGRADE`,
 * this server's declared floor too old for the client) to EVERY rung,
 * regardless of scheme -- a scheme-ladder walk alone can never recover from
 * this, since the failure is orthogonal to auth scheme. On EITHER version-
 * mismatch code, [negotiate] retries that SAME rung exactly once, against a
 * [SubsonicApiClient.withApiVersion] instance pinned to
 * [SubsonicApiClient.FALLBACK_API_VERSION] ("1.13.0", the token+salt-auth
 * floor). Three outcomes:
 * - The fallback-version retry succeeds -> [onNegotiated] is invoked with a
 *   [NegotiatedAuth] carrying [SubsonicApiClient.FALLBACK_API_VERSION] (NOT
 *   the client's original version) -- the persisted dossier must remember
 *   which version this server actually answers to. [Result.Success] follows.
 * - The fallback-version retry ALSO answers a version-mismatch code (20/30)
 *   -> [Result.VersionIncompatible], a verdict DISTINCT from
 *   [Result.Exhausted] so a caller can surface "server API version
 *   incompatible" rather than the generic "could not sign in" ladder
 *   exhaustion message. This ladder tries no further rungs once this verdict
 *   is reached -- every rung would meet the identical server-side version
 *   floor, so continuing is pure noise, not genuine retry diversity.
 * - The fallback-version retry fails for any OTHER reason (including an
 *   attested code-40 -- see below) -> falls through to that rung's normal
 *   non-success handling, exactly as if the ORIGINAL-version probe had
 *   failed that way; the walk proceeds to the next rung.
 *
 * A code-30/20 response is a version-negotiation signal, never a credential
 * verdict -- it must never be misread as [Result.CredentialRejected] at
 * either the original-version or fallback-version probe.
 */
object SubsonicAuthNegotiator {

    /** `endpointClass` vocabulary constant for the negotiated-scheme dossier
     *  row — the caller's [negotiate] `onNegotiated` binding is expected to
     *  key its dossier write with this string. */
    const val ENDPOINT_CLASS_AUTH = "subsonic-auth"

    /**
     * The full negotiated-auth pair [negotiate] persists via [onNegotiated]
     * (not the bare [SubsonicAuthScheme]), since a successful negotiation may have landed on
     * [SubsonicApiClient.FALLBACK_API_VERSION] rather than the client's
     * original [SubsonicApiClient.apiVersion]; the dossier write must
     * remember BOTH which scheme worked and which protocol version the
     * server actually answers to.
     */
    data class NegotiatedAuth(val scheme: SubsonicAuthScheme, val apiVersion: String)

    sealed interface Result {
        /** [scheme] is negotiated; [onNegotiated] has already been invoked
         *  with the full [NegotiatedAuth] pair before this result is
         *  returned. */
        data class Success(val scheme: SubsonicAuthScheme) : Result

        /**
         * Terminal — the credential itself is wrong (an OpenSubsonic-attested
         * server's `error.code == 40`). The caller surfaces a
         * re-prompt; it must NOT re-run the ladder again without a fresh
         * credential.
         */
        data object CredentialRejected : Result

        /**
         * Every candidate rung failed WITHOUT an attested code-40 verdict —
         * a scheme/compatibility problem (legacy server, transient network
         * failure, misconfigured override), never conflated with
         * [CredentialRejected].
         */
        data object Exhausted : Result

        /**
         * Terminal, distinct from [Exhausted]. A rung
         * answered a protocol-version-mismatch code (`error.code` 20 or 30)
         * at BOTH the client's own [SubsonicApiClient.apiVersion] and the
         * [SubsonicApiClient.FALLBACK_API_VERSION] retry. The server is
         * outside this client's supported version range entirely; further
         * rungs (different auth schemes against the same version floor)
         * cannot recover, so the ladder stops here rather than reporting the
         * generic [Exhausted] a scheme/credential problem would produce.
         */
        data object VersionIncompatible : Result

        /**
         * Terminal, distinct from [Exhausted].
         * The operator EXPLICITLY chose
         * [SubsonicAuthScheme.ApiKey] as the override, and this server returned a
         * legible `openSubsonicExtensions` envelope that does NOT list
         * `apiKeyAuthentication`. This is NOT a credential problem, a version
         * problem, or a generic "nothing worked" — the server, in a response we
         * received and parsed, does not offer the sign-in method the operator
         * picked, and the truthful remedy is "choose Token or Legacy password",
         * never "check the address" ([Exhausted]'s copy).
         *
         * Fires ONLY when ALL THREE hold: [override] is
         * [SubsonicAuthScheme.ApiKey], the fingerprint envelope was positively
         * received AND carried the `openSubsonicExtensions` field (`fieldPresent`
         * — the same "attested" witness required for code-40
         * trust), and that field lacked `apiKeyAuthentication`. A fingerprint we
         * FAILED to witness — the call threw (timeout, DNS, TLS-first-contact on
         * a self-signed cert, transient 5xx), or an ok envelope with the field
         * absent entirely — does NOT mint this verdict; it falls through to the
         * rung loop, so the opportunistic TokenSalt attempt still runs and an
         * eventual [Exhausted] still reaches [enroll]'s self-signed-cert accept
         * flow. Under Auto ([override] == null) a non-attesting server likewise
         * falls through — Auto asserted no scheme, so there is no operator choice
         * to have been denied. Mirrors [VersionIncompatible]'s "a cause the
         * negotiator has positive proof of, elevated out of the silent
         * fall-through" shape: the cause is genuinely witnessed here (a received,
         * parsed extension list), never reconstructed from an absence of evidence.
         */
        data object ApiKeyNotOffered : Result
    }

    /**
     * Runs the ladder against [client]'s server for ([username], [secret]).
     *
     * 1. Unauthenticated [SubsonicApiClient.getOpenSubsonicExtensions]
     *    fingerprint — failure (thrown exception) means "non-attested",
     *    never a hard failure of [negotiate] itself.
     * 2. Walks [rungsFor]'s candidate schemes in order, [SubsonicApiClient.ping]-
     *    probing each with a freshly constructed [SubsonicCredentialProvider].
     *    First success wins: [onNegotiated] is invoked with the negotiated
     *    [NegotiatedAuth], [Result.Success] is returned.
     * 3. On an attested server, `error.code == 40` on any rung (at either
     *    probed version) is TERMINAL — returns [Result.CredentialRejected]
     *    immediately, without trying further rungs (code 40
     *    discrimination requires attestation; on a non-attested server the
     *    identical code 40 is just "try next scheme down" like any other
     *    non-ok response).
     * 4. `error.code` 20/30 (protocol version mismatch) on a rung's probe at
     *    [client]'s own version triggers a single same-rung retry at
     *    [SubsonicApiClient.FALLBACK_API_VERSION] — class KDoc "Two-step
     *    version ladder" carries the full three-outcome breakdown.
     * 5. Any other failure (attested non-40/non-20/non-30, or ANY failure on
     *    a non-attested server, including a non-[SubsonicApiException] like a
     *    connect timeout) tries the next rung.
     * 6. No rung succeeds and no terminal verdict was reached →
     *    [Result.Exhausted].
     *
     * @param hostAuthority Threaded onto each probing [SubsonicCredentialProvider]
     *   this function mints ([SubsonicCredentialProvider.hostAuthority]
     *   is a required constructor field). Expected to be the SAME canonical
     *   authority [client] was itself built against — this function does not
     *   verify that; a mismatched value would still probe correctly (only
     *   [SubsonicCredentialProvider.authQueryParams] is consulted mid-ladder,
     *   never [SubsonicCredentialProvider.hostAuthority] itself) but would hand
     *   the caller's [onNegotiated] a provider whose later reuse (once
     *   registered) points at the wrong host — the caller's responsibility to
     *   avoid, not this function's to enforce.
     */
    suspend fun negotiate(
        client: SubsonicApiClient,
        hostAuthority: String,
        username: String,
        secret: String,
        override: SubsonicAuthScheme?,
        onNegotiated: suspend (NegotiatedAuth) -> Unit,
    ): Result {
        val fingerprint = runCatching { client.getOpenSubsonicExtensions() }.getOrNull()
        // Attestation requires the openSubsonicExtensions
        // FIELD to have been explicitly present in the envelope, not merely
        // that the call itself succeeded -- an ok-with-absent-field
        // response must never grant code-40 elevated trust.
        val attested = fingerprint?.fieldPresent == true
        val attestedApiKey = fingerprint?.supportsApiKeyAuthentication == true

        // The operator EXPLICITLY chose ApiKey, and this server POSITIVELY attested a
        // legible openSubsonicExtensions envelope (attested == fieldPresent) that
        // does not list apiKeyAuthentication. That is a WITNESSED absence — the
        // server told us, in a response we received and parsed, that it does not
        // offer API-key sign-in — so the truthful remedy is "choose Token or
        // Legacy password", never "check the address" (Exhausted's copy).
        //
        // The `attested` guard is load-bearing and mirrors the attestation check's own
        // discipline three lines above: a fingerprint we FAILED to witness — the
        // call threw (timeout, DNS, TLS-first-contact on a self-signed LAN cert,
        // transient 5xx → fingerprint == null → attested == false), OR an ok
        // envelope whose openSubsonicExtensions field was absent entirely
        // (attested == false) — is NOT proof the server lacks the extension. In
        // that state we must fall through to the rung loop exactly as before, so
        // that at the enroll() call site an eventual Exhausted still routes
        // through maybeTlsFirstContact's self-signed-cert accept flow (the
        // recoverable dead-end this guard protects). The remaining rungs are still
        // walked, though for the ONE production caller that reaches this branch —
        // an ApiKey submit, whose username the UI blanks (ServersSectionSettings)
        // — the TokenSalt rung's ping cannot itself succeed for want of a
        // username; its real function here is to reach that terminal Exhausted,
        // not to opportunistically sign in. Collapsing
        // "witnessed absent" with "failed to witness" here would let a definite,
        // specific capability claim cross the seam on evidence we never had —
        // the exact inverse of the charter §I "no layer may pretend to know more
        // than it knows" law. Auto (override == null) is unaffected either way —
        // it asserted no scheme, so there is no operator choice to have denied.
        if (override == SubsonicAuthScheme.ApiKey && attested && !attestedApiKey) {
            return Result.ApiKeyNotOffered
        }

        for (scheme in rungsFor(override, attestedApiKey)) {
            val provider = SubsonicCredentialProvider(
                username = username,
                secret = secret,
                scheme = scheme,
                hostAuthority = hostAuthority,
            )
            val outcome = runCatching { client.ping(provider) }
            if (outcome.isSuccess) {
                onNegotiated(NegotiatedAuth(scheme, client.apiVersion))
                return Result.Success(scheme)
            }
            val error = outcome.exceptionOrNull()
            if (attested && error is SubsonicApiException && error.code == SubsonicErrorCode.WRONG_CREDENTIALS) {
                return Result.CredentialRejected
            }
            if (error is SubsonicApiException && error.code in SubsonicApiClient.VERSION_MISMATCH_CODES) {
                val fallbackClient = client.withApiVersion(SubsonicApiClient.FALLBACK_API_VERSION)
                val fallbackOutcome = runCatching { fallbackClient.ping(provider) }
                if (fallbackOutcome.isSuccess) {
                    onNegotiated(NegotiatedAuth(scheme, SubsonicApiClient.FALLBACK_API_VERSION))
                    return Result.Success(scheme)
                }
                val fallbackError = fallbackOutcome.exceptionOrNull()
                if (attested && fallbackError is SubsonicApiException && fallbackError.code == SubsonicErrorCode.WRONG_CREDENTIALS) {
                    return Result.CredentialRejected
                }
                if (fallbackError is SubsonicApiException && fallbackError.code in SubsonicApiClient.VERSION_MISMATCH_CODES) {
                    return Result.VersionIncompatible
                }
                // Fallback-version retry failed for some other reason -- fall
                // through to this rung's normal non-success handling below,
                // exactly as if the original-version probe had failed that way.
            }
            // Non-attested: any non-ok tries the next rung. Attested but a
            // non-40 code (41/42/43/44/other) or a non-SubsonicApiException
            // failure: also tries the next rung — neither is a hard
            // credential verdict.
        }
        return Result.Exhausted
    }

    /**
     * Rung sequencing. A manual [override] forces the ladder's start rung; the AUTO ladder
     * starts at the top. This function reconciles both under one rule.
     *
     * The full priority order is [SubsonicAuthScheme.ApiKey] >
     * [SubsonicAuthScheme.TokenSalt] > [SubsonicAuthScheme.LegacyPassword].
     * [override], when non-null, sets the START index into that order (auto
     * = index 0, i.e. starts at [SubsonicAuthScheme.ApiKey]); the walk then
     * proceeds downward from the start. Two scheme-specific gates apply
     * regardless of the start index:
     * - [SubsonicAuthScheme.ApiKey] is included ONLY when [attestedApiKey] —
     *   sending `apiKey=` to a server that never advertised the
     *   `apiKeyAuthentication` extension is a protocol violation the server
     *   cannot honour, whether or not a human chose the scheme via override.
     * - [SubsonicAuthScheme.LegacyPassword] is included ONLY when [override]
     *   IS [SubsonicAuthScheme.LegacyPassword] itself — an override that
     *   starts higher (ApiKey/TokenSalt) never auto-falls into Legacy on
     *   exhaustion; Legacy is reachable EXCLUSIVELY by being the override.
     */
    internal fun rungsFor(override: SubsonicAuthScheme?, attestedApiKey: Boolean): List<SubsonicAuthScheme> {
        val full = listOf(SubsonicAuthScheme.ApiKey, SubsonicAuthScheme.TokenSalt, SubsonicAuthScheme.LegacyPassword)
        val startIndex = override?.let { full.indexOf(it) } ?: 0
        return full.drop(startIndex).filter { scheme ->
            when (scheme) {
                SubsonicAuthScheme.ApiKey -> attestedApiKey
                SubsonicAuthScheme.LegacyPassword -> override == SubsonicAuthScheme.LegacyPassword
                SubsonicAuthScheme.TokenSalt -> true
            }
        }
    }
}
