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

import org.json.JSONObject

/**
 * Constructs the compact-serialized (`header.claims.signature`) JWS
 * device-assertion JWT [PlexAccountApiClient.rotateToken] presents to
 * `POST clients.plex.tv/api/v2/auth/token`.
 *
 * **Every literal below is traced to a specific line of
 * `pkkid/python-plexapi`'s `MyPlexJWTLogin` (cached VERBATIM reference,
 * `MyPlexJWTLogin._encodeClientJWT` ~:2172-2190), not invented.**
 * The claim set is `iss`/`aud`/`nonce`/`iat`, plus
 * `scope` (a comma-joined list, [DEFAULT_SCOPE] below — the
 * reference's own default `SCOPES` class constant, used verbatim since this
 * lane's own scope selection was never otherwise specified) and `exp`
 * (`iat` + 5 minutes, the reference's own literal `timedelta(minutes=5)`).
 * Sourced from the reference and not yet device-witnessed against a live Plex server.
 *
 * **No external JWT library — hand-rolled, by design.** This lane needs
 * exactly ONE fixed header/claims shape, signed with exactly ONE algorithm
 * (`EdDSA`/Ed25519) — pulling in a general-purpose JWT library (`jjwt`,
 * `nimbus-jose-jwt`) for a single fixed-shape compact serialization would be
 * new-dependency surface;
 * [org.json.JSONObject] (already a
 * whole-codebase dependency, used by every `PlexHttpChokePoint` call site)
 * is sufficient for two small, flat JSON objects.
 *
 * **No secrets.** Neither [header] nor [claims] carries secret material — the
 * private key never appears in the JWT itself (only [kid], a public
 * identifier). The assembled JWT string IS sent over the wire by design (it
 * IS the assertion), so it is deliberately excluded from this class's own
 * redaction obligations — [PlexHttpChokePoint]'s request/response logging
 * (via [com.voxmachinaaudio.player.network.security.RedactingHttpLogger])
 * is the enforcement point for keeping it out of logcat, same as every other
 * lane's bearer token.
 */
internal object PlexDeviceAssertionJwt {

    /** `alg` — the one signing algorithm this class ever emits, per JWS
     *  (RFC 7518 §3.1) naming Ed25519 `EdDSA`, never `Ed25519` or a
     *  BouncyCastle-internal name. */
    private const val ALG = "EdDSA"
    private const val TYP = "JWT"
    private const val AUD = "plex.tv"

    /** 5-minute assertion lifetime — `MyPlexJWTLogin._encodeClientJWT`'s own
     *  literal `timedelta(minutes=5)` (~:2180), sourced not invented. */
    private const val EXP_LIFETIME_SEC = 5 * 60L

    /** The reference's own default `MyPlexJWTLogin.SCOPES` class constant
     *  (~:2066), comma-joined exactly as `_encodeClientJWT` joins its own
     *  `self._scopes` (`','.join(self._scopes)`, ~:2176) — used verbatim as
     *  this lane's own default since no narrower scope selection was ever
     *  specified. A caller that wants a narrower scope
     *  set (the reference itself supports overriding `scopes=` at
     *  construction) can pass a different [scope] string without reshaping
     *  this function. */
    const val DEFAULT_SCOPE: String = "username,email,friendly_name,restricted,anonymous,joinedAt"

    /**
     * Builds and signs the assertion — every claim below is traced to
     * `MyPlexJWTLogin._encodeClientJWT`'s own `payload` dict (~:2174-2181):
     * `nonce` = the value [PlexAccountApiClient.fetchAuthNonce] returned
     * (Plex's own single-use challenge), `scope` = [scope] (comma-joined,
     * defaults to [DEFAULT_SCOPE]), `aud` = the fixed [AUD] literal, `iss` =
     * [clientIdentifier] (the SAME `X-Plex-Client-Identifier` value carried
     * on every request, [PlexClientIdentity.clientIdentifier]), `iat` =
     * [nowEpochSec] (the caller's own clock — kept as a parameter rather
     * than reading [System.currentTimeMillis] directly here, mirroring
     * [PlexCredentialProvider]'s own injectable-clock discipline, so a test
     * can pin a deterministic `iat`), `exp` = `iat + `[EXP_LIFETIME_SEC].
     * `kid` (header, not a claim) = [PlexEd25519KeyPair.kid] (identifies
     * WHICH registered JWK signed this assertion — Plex's own server-side
     * verification key lookup); `alg`/`typ` are PyJWT's own default JOSE
     * header fields for `jwt.encode(..., algorithm='EdDSA')`, not literal in
     * the reference's own `headers` dict (~:2182-2184, which carries only
     * `kid`) but standard PyJWT behavior this construction mirrors.
     */
    fun build(
        keyPair: PlexEd25519KeyPair,
        clientIdentifier: String,
        nonce: String,
        nowEpochSec: Long,
        scope: String = DEFAULT_SCOPE,
    ): String {
        val header = JSONObject()
            .put("alg", ALG)
            .put("typ", TYP)
            .put("kid", keyPair.kid)
        val claims = JSONObject()
            .put("nonce", nonce)
            .put("scope", scope)
            .put("aud", AUD)
            .put("iss", clientIdentifier)
            .put("iat", nowEpochSec)
            .put("exp", nowEpochSec + EXP_LIFETIME_SEC)
        val headerB64 = PlexEd25519.base64Url(header.toString().toByteArray(Charsets.UTF_8))
        val claimsB64 = PlexEd25519.base64Url(claims.toString().toByteArray(Charsets.UTF_8))
        val signingInput = "$headerB64.$claimsB64"
        val signature = PlexEd25519.sign(keyPair.privateKeySeed, signingInput.toByteArray(Charsets.UTF_8))
        val signatureB64 = PlexEd25519.base64Url(signature)
        return "$signingInput.$signatureB64"
    }
}
