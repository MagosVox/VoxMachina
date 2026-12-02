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

import com.voxmachinaaudio.player.network.credential.CredentialProvider
import com.voxmachinaaudio.player.network.credential.RefreshOutcome

/**
 * The two Plex token shapes a [PlexCredentialProvider] may hold.
 * plex.tv silently returns a LEGACY opaque token (no error) when
 * strong-PIN/JWK registration is malformed — a client that assumes JWT shape
 * unconditionally enrolls "successfully" and fails opaquely at first refresh,
 * weeks later. [PlexCredentialShapeKind.of] is the ONE discrimination site
 * both enroll and [onAuthRejected] (this class) consult — never a
 * second, independently-maintained shape check.
 */
sealed interface PlexCredentialShape {
    /** The token string this shape wraps — carried here (not just on
     *  [PlexCredentialProvider.token]) so [PlexCredentialShapeKind.of] can be
     *  re-run against a freshly-obtained token at refresh time without the
     *  caller having to re-derive the shape separately. */
    val token: String

    /** Legacy opaque token (no `eyJ` prefix) — CANNOT be silently
     *  refreshed: Plex exposes no re-authentication call this client can
     *  drive without a fresh, user-interactive PIN-link approval. Mirrors
     *  [com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialShape.TokenOnly]'s
     *  own "nothing to re-authenticate WITH" posture. */
    data class Opaque(override val token: String) : PlexCredentialShape {
        override fun toString(): String = "Opaque(token=<redacted>)"
    }

    /** JWT-shaped token (`eyJ` prefix, base64url header). Silently
     *  ROTATED (a genuinely NEW token string, not a re-validation of
     *  this one) via [onAuthRejected]'s renewal ladder — see
     *  [PlexCredentialProvider]'s own class KDoc "Refresh mechanism — REAL
     *  rotation" for the full nonce→assertion→token mechanism. */
    data class Jwt(override val token: String) : PlexCredentialShape {
        override fun toString(): String = "Jwt(token=<redacted>)"
    }
}

/** Sole classification site for [PlexCredentialShape] — every future caller
 *  (the enroll flow AND [PlexCredentialProvider.onAuthRejected]'s own
 *  post-renewal re-classification) discriminates through [of], never a
 *  second inline `startsWith("eyJ")` check. */
object PlexTokenShape {
    /** JWT-shaped tokens begin with the base64url encoding of `{"` — `eyJ` —
     *  the standard, universally-relied-upon JWT sniff (no full parse or
     *  signature verification attempted; this is shape discrimination, not
     *  validation, mirroring [PlexHostnameClassifier]'s own "classification,
     *  not validation" posture for a different seam). */
    fun of(token: String): PlexCredentialShape =
        if (token.startsWith("eyJ")) PlexCredentialShape.Jwt(token) else PlexCredentialShape.Opaque(token)
}

/**
 * [CredentialProvider] for the Plex lane.
 * Header-carried auth only ([decorateUrl] stays at its interface
 * default): `X-Plex-Token` rides the header, never a URL query
 * parameter (Plex itself accepts the
 * query-param form and even proxy-logs it there; the no-credentials-in-URLs rule outranks that
 * convention).
 *
 * **Refresh mechanism — real rotation.** The device-keypair rotation lifecycle
 * (per `pkkid/python-plexapi`'s `MyPlexJWTLogin` reference implementation) works as follows:
 * 1. At PIN creation ([PlexAccountApiClient.createPin]), the device generates
 *    an Ed25519 keypair ([PlexEd25519.generate]) and includes the PUBLIC JWK
 *    (`kty=OKP`/`crv=Ed25519`/`x`/`kid`) in the `POST /api/v2/pins` body
 *    (a flat jwk-only body, no `strong` key; see [PlexAccountApiClient.createPin]). The PRIVATE half is held on the in-flight
 *    enroll-flow object until enrollment completes,
 *    then persisted per-serverId via
 *    [com.voxmachinaaudio.player.network.credential.PlexDeviceKeyStore.store]
 *    — mirroring [com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystore]'s
 *    own "persist once identity is known" posture, in a sibling store rather
 *    than a conflated [com.voxmachinaaudio.player.network.credential.NetworkCredential]
 *    variant (see [com.voxmachinaaudio.player.network.credential.PlexDeviceKeyStore]'s
 *    own KDoc for why).
 * 2. The PIN-poll response returns a genuine `eyJ`-prefixed JWT, valid 7 days.
 * 3. ROTATION ([defaultReAuthenticate]): [PlexAccountApiClient.fetchAuthNonce]
 *    (`GET clients.plex.tv/api/v2/auth/nonce`, a 5-minute single-use
 *    challenge) → [PlexDeviceAssertionJwt.build] signs a fresh
 *    device-assertion JWT (`aud=plex.tv`, `iss=clientIdentifier`, `kid`
 *    matching the registered JWK, `nonce` = the fetched challenge) with the
 *    PERSISTED PRIVATE key → [PlexAccountApiClient.rotateToken]
 *    (`POST clients.plex.tv/api/v2/auth/token`) → a NEW 7-day JWT, persisted
 *    via [tokenPersister] and re-shape-checked via [PlexTokenShape.of]. This
 *    works even after the held token has already expired — a genuine
 *    rotation, not a mere liveness re-validation.
 *
 * **[keyPairProvider] — the SAME injectable-port discipline [reAuthenticate]
 * itself uses, deliberately NOT a `Context`/`EncryptedSharedPreferences`
 * dependency inside this `network/` class.** This package must never import
 * `android.content.Context`/`androidx.security.crypto` directly (the same
 * "persistence-at-the-edge" discipline
 * [com.voxmachinaaudio.player.network.util.EgressPolicy]'s own KDoc
 * documents for its own oracle ports) — the ACTUAL
 * [com.voxmachinaaudio.player.network.credential.PlexDeviceKeyStore.load]
 * call is wiring done at the edge, bound into a plain
 * `() -> PlexEd25519KeyPair?` function the same way
 * [com.voxmachinaaudio.player.network.util.EgressPolicy.install]'s own
 * oracle is bound at the edge. **Production default returns `null`** — until
 * a real binding is wired, [defaultReAuthenticate] treats a `null`
 * keypair as a TRANSIENT ops condition (re-arms after backoff, never a
 * credential verdict) rather than pretending rotation succeeded or silently
 * downgrading to the old probe — an honest "this plumbing is not wired yet"
 * rather than a masked failure.
 *
 * **Posture stays reactive-to-401.**
 * This class issues no proactive pre-expiry refresh —
 * renewal is driven ENTIRELY by [onAuthRejected] being called after a live
 * 401, never a background timer racing the JWT's own 7-day clock. A named
 * non-goal.
 *
 * **[PlexCredentialShape.Opaque]/[PlexCredentialShape.Jwt] branch —
 * mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProvider]'s
 * own two-shape [onAuthRejected] EXACTLY**, substituting [reAuthenticate]
 * (the real nonce→assertion→token rotation above) for
 * `authenticateByNameBlocking` at every step — the state machine itself is
 * the same; only what [reAuthenticate] does inside it:
 * - [PlexCredentialShape.Opaque]: every rejection is immediately positive —
 *   ZERO network calls, [RefreshOutcome.NotRefreshable] returned
 *   immediately (a legacy opaque token was never registered with a JWK at
 *   all — there is no rotation mechanism this shape could even attempt).
 * - [PlexCredentialShape.Jwt]: the SAME five-case state machine
 *   [JellyfinCredentialProvider]'s own class KDoc documents verbatim
 *   (single-flight attempt per 401 event; success re-arms; a positively-
 *   rejected renewal call latches TERMINAL; a transient ops failure re-arms
 *   after a backoff, never a credential verdict; a prompt re-rejection
 *   within the renewal window earns ONE bounded extra retry cycle before
 *   latching) — the SAME [JellyfinCredentialProvider.MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES]-shaped
 *   bound, the SAME `synchronized(stateLock)` single-flight discipline (this
 *   provider's `onAuthRejected` is likewise a PLAIN, non-`suspend` interface
 *   method invoked from [com.voxmachinaaudio.player.network.stream.NetworkInputStream]'s
 *   own blocking I/O thread). On a successful rotation, [shape] is
 *   reassigned to [PlexTokenShape.of] the NEW token (never mutated in
 *   place — a fresh [PlexCredentialShape.Jwt] value) and [tokenPersister]
 *   is invoked with the new token BEFORE [RefreshOutcome.Refreshed] is
 *   returned, so [currentHeaders]'s very next call already reads the
 *   rotated token.
 *
 * **Lifecycle.** REGISTER-ONCE at enrollment, identical to
 * [JellyfinCredentialProvider]'s own corrected KDoc — see that class for the
 * full "why a one-shot latch is wrong under this lifecycle" reasoning, ported
 * here verbatim rather than re-litigated.
 *
 * **Cheap construction.** No I/O in the constructor.
 *
 * **No token in strings.** [toString] never surfaces the held token.
 */
class PlexCredentialProvider(
    private val accountClient: PlexAccountApiClient,
    private val identity: PlexClientIdentity,
    initialShape: PlexCredentialShape,
    private val renewalPromptRejectionWindowMs: Long = DEFAULT_RENEWAL_PROMPT_REJECTION_WINDOW_MS,
    private val transientFailureBackoffMs: Long = DEFAULT_TRANSIENT_FAILURE_BACKOFF_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The signing-material port — see class KDoc "[keyPairProvider]"
     *  paragraph. Production default `{ null }` (no real binding wired
     *  yet); [defaultReAuthenticate] treats a `null` result as a
     *  transient ops condition, never a credential verdict. */
    private val keyPairProvider: () -> PlexEd25519KeyPair? = { null },
    /** Persists a freshly-rotated token — the production wiring
     *  binds this to
     *  [com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystore.store]
     *  with a `serverId`-scoped [com.voxmachinaaudio.player.network.credential.NetworkCredential.Token].
     *  Default no-op keeps this class pure — mirrors
     *  [keyPairProvider]'s own edge-binding discipline. */
    private val tokenPersister: (String) -> Unit = {},
    /** Injectable renewal primitive — see class KDoc "Refresh mechanism —
     *  REAL rotation". Production default drives the real
     *  nonce→assertion→token rotation via [accountClient]/[identity]/
     *  [keyPairProvider]; returns the NEW token string on success, `null`
     *  on a clean rotation rejection, or throws on an ops failure. Test-only
     *  override lets a unit test drive the state machine without real HTTP. */
    private val reAuthenticate: (String) -> String? = { token -> defaultReAuthenticate(accountClient, identity, keyPairProvider(), token) },
) : CredentialProvider {

    companion object {
        const val DEFAULT_RENEWAL_PROMPT_REJECTION_WINDOW_MS: Long = 60_000L
        const val DEFAULT_TRANSIENT_FAILURE_BACKOFF_MS: Long = 30_000L
        const val MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES: Int = 2

        /**
         * Real production renewal primitive — the
         * nonce→assertion→token rotation, class KDoc "Refresh mechanism —
         * REAL rotation" steps 3. [currentToken] is UNUSED by this
         * implementation (kept as a parameter only for [reAuthenticate]'s
         * own signature stability with the test-injectable override —
         * rotation authenticates via the SIGNED ASSERTION, never the old
         * bearer token itself). Returns the NEW token string on success;
         * `null` on a caught [PlexApiException.AuthRejected] from
         * [PlexAccountApiClient.rotateToken] itself (a clean negative — the
         * device registration was genuinely revoked/rejected); any OTHER
         * exception (a `null` [keyPair] — no binding wired —
         * [PlexApiException.OpsFailure]/[PlexApiException.MalformedEnvelope]
         * from either leg, a raw [java.io.IOException]) is deliberately NOT
         * caught here and propagates to [onAuthRejected]'s own
         * `runCatching { reAuthenticate(...) }` call, which is what lets that
         * caller distinguish "rotation proved the device dead" (`null`) from
         * "rotation itself failed for ops/plumbing reasons, never a
         * credential verdict" (throws) — see [onAuthRejected]'s own
         * three-way `rotated` fork.
         */
        @Suppress("UNUSED_PARAMETER")
        private fun defaultReAuthenticate(
            client: PlexAccountApiClient,
            identity: PlexClientIdentity,
            keyPair: PlexEd25519KeyPair?,
            currentToken: String,
        ): String? = kotlinx.coroutines.runBlocking {
            checkNotNull(keyPair) { "Plex device keypair unavailable -- keyPairProvider wiring not yet installed" }
            try {
                val nonce = client.fetchAuthNonce(identity)
                val assertion = PlexDeviceAssertionJwt.build(keyPair, identity.clientIdentifier, nonce, System.currentTimeMillis() / 1000L)
                client.rotateToken(identity, assertion)
            } catch (e: PlexApiException.AuthRejected) {
                null
            }
        }
    }

    @Volatile
    private var shape: PlexCredentialShape = initialShape

    private val stateLock = Any()
    private var lastSuccessfulRenewalAtMs: Long? = null
    private var lastTransientFailureAtMs: Long? = null
    private var consecutivePromptRejectionCycles = 0

    @Volatile
    private var positivelyRejected = false

    override fun currentHeaders(): Map<String, String> =
        PlexIdentityHeaders.build(identity) + ("X-Plex-Token" to shape.token)

    override fun onAuthRejected(): RefreshOutcome {
        val currentShape = shape
        return when (currentShape) {
            is PlexCredentialShape.Opaque -> {
                positivelyRejected = true
                RefreshOutcome.NotRefreshable
            }
            is PlexCredentialShape.Jwt -> synchronized(stateLock) {
                val now = clock()

                if (positivelyRejected) return@synchronized RefreshOutcome.NotRefreshable

                val successAt = lastSuccessfulRenewalAtMs
                if (successAt != null && now - successAt < renewalPromptRejectionWindowMs) {
                    consecutivePromptRejectionCycles++
                    if (consecutivePromptRejectionCycles >= MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES) {
                        positivelyRejected = true
                        return@synchronized RefreshOutcome.NotRefreshable
                    }
                } else {
                    consecutivePromptRejectionCycles = 0
                }

                val transientAt = lastTransientFailureAtMs
                if (transientAt != null && now - transientAt < transientFailureBackoffMs) {
                    return@synchronized RefreshOutcome.NotRefreshable
                }

                val rotated = runCatching { reAuthenticate(currentShape.token) }
                val newToken = rotated.getOrNull()
                if (rotated.isSuccess && newToken != null) {
                    // Rotation succeeded -- a genuinely NEW token, not the
                    // same one re-validated. Reassign shape (never mutate in
                    // place), persist BEFORE returning Refreshed so
                    // currentHeaders' very next call already reads it.
                    shape = PlexTokenShape.of(newToken)
                    tokenPersister(newToken)
                    lastSuccessfulRenewalAtMs = now
                    lastTransientFailureAtMs = null
                    RefreshOutcome.Refreshed
                } else if (rotated.isSuccess) {
                    // reAuthenticate completed and returned null -- a clean
                    // negative (rotateToken itself caught AuthRejected --
                    // the device registration was genuinely rejected), not
                    // an exception -- treated as a positive rejection, same
                    // as Jellyfin's own case 3.
                    positivelyRejected = true
                    RefreshOutcome.NotRefreshable
                } else {
                    // reAuthenticate THREW (nonce/token-endpoint ops failure,
                    // a malformed envelope, or keyPairProvider() returning
                    // null -- no binding wired) -- never a
                    // credential verdict, Re-arm after backoff.
                    lastTransientFailureAtMs = now
                    RefreshOutcome.NotRefreshable
                }
            }
        }
    }

    /** Mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProvider.hasPositivelyRejected]'s
     *  own observability hook. */
    fun hasPositivelyRejected(): Boolean = positivelyRejected

    override fun toString(): String = "PlexCredentialProvider(shape=${shape::class.simpleName}, token=<redacted>)"
}
