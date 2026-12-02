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

import com.voxmachinaaudio.player.network.VoxNetworkModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Thin HTTP client for the `plex.tv` ACCOUNT service (PIN link flow and `/api/v2/resources`
 * account→server resolution). Distinct from [PlexApiClient]
 * (the resolved PMS server client) — see
 * [PlexHttpChokePoint]'s own class KDoc "why one choke point shared by two
 * host-scoped classes" for the full rationale.
 *
 * **[PLEX_TV_AUTHORITY] — pinned as a NAMED literal.** Every plain-`plex.tv`
 * URL this class builds ([getResources], [getUser]) literal-string-prefixes
 * this exact constant — the same BINDING OBLIGATION discipline
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]'s own
 * KDoc documents, specialized here to a FIXED host rather than a
 * caller-supplied one (this class has no `hostAuthority` constructor
 * parameter at all). **Not the only host**: [createPin]
 * and [pollPinOnce] prefix [CLIENTS_PLEX_TV_AUTHORITY] instead
 * (see that constant's own KDoc paragraph).
 * Also
 * the literal [com.voxmachinaaudio.player.network.util.EgressPolicy.isPlexRendezvousHost]
 * exact-matches — every request this class issues is, by
 * construction, an (a3)-admissible URL.
 *
 * **[CLIENTS_PLEX_TV_AUTHORITY] — a SECOND, distinct plex.tv-family host, LIVE-CALLED by [createPin],
 * [pollPinOnce], [fetchAuthNonce], and [rotateToken].** The real Plex PIN
 * link + JWT rotation lifecycle (device-keypair model:
 * `POST clients.plex.tv/api/v2/pins` → `GET clients.plex.tv/api/v2/pins/{id}`
 * → `GET clients.plex.tv/api/v2/auth/nonce` → sign a device-assertion JWT
 * with the persisted private key ([PlexEd25519]/[PlexDeviceAssertionJwt]) →
 * `POST clients.plex.tv/api/v2/auth/token`) speaks to `clients.plex.tv`,
 * NOT `plex.tv`, for ALL FOUR of these calls, per
 * `pkkid/python-plexapi`'s
 * `MyPlexJWTLogin` reference implementation (`PINS = 'https://clients.plex.tv/api/v2/pins'`,
 * cached reference `myplex.py`~:2063).
 * [com.voxmachinaaudio.player.network.util.EgressPolicy.isPlexRendezvousHost]
 * admits this exact literal as a third, named a3 host shape —
 * verified by reading that function directly, not assumed.
 *
 * **Dependency.** Ed25519 keypair generation/signing needs
 * `org.bouncycastle:bcprov-jdk18on` — unavailable via `java.security`/
 * Conscrypt below API 33, and this app's `minSdk` is 29. See
 * `gradle/libs.versions.toml`'s `bouncycastle` version block and
 * `app/build.gradle.kts`'s own comment for the full rationale.
 *
 * **Live.** The enroll UI is the caller:
 * [com.voxmachinaaudio.player.MainActivity]'s `onPlexPinInitiate`/
 * `onPlexPinAwaitApproval` construct this class and drive [createPin]/
 * [pollPinOnce]/[fetchAuthNonce]/[rotateToken] on the Add Server → Plex path
 * (`ServersSectionSettings.beginPlexPin`).
 */
class PlexAccountApiClient(
    private val client: OkHttpClient = VoxNetworkModule.httpClient,
) {

    companion object {
        /** THE plex.tv account-service host literal every LIVE call in this
         *  class prefixes — see class KDoc. */
        const val PLEX_TV_AUTHORITY: String = "https://plex.tv"

        /** The distinct `clients.plex.tv` host the real JWT-rotation call
         *  (`/api/v2/auth/nonce`, `/api/v2/auth/token`) speaks to — named,
         *  live-called by the PIN and rotation methods (see class
         *  KDoc "[CLIENTS_PLEX_TV_AUTHORITY]" paragraph for why). Kept as a
         *  distinct constant from [PLEX_TV_AUTHORITY] rather than derived
         *  from it — the two hosts are NOT guaranteed to share a prefix
         *  relationship Plex commits to, so this class never string-manipulates
         *  one into the other. */
        const val CLIENTS_PLEX_TV_AUTHORITY: String = "https://clients.plex.tv"

        /** Default single-retry backoff for a 429 on [getResources] when no
         *  `Retry-After` value is available to this call site (see
         *  [retryAfterMillisFrom]'s own KDoc for why that is always the case
         *  today). */
        const val DEFAULT_RESOURCES_BACKOFF_MS: Long = 2_000L

        /** JSON request-body media type — [createPin]/[rotateToken],
         *  the two POST calls this class sends a JSON (rather
         *  than empty/form) body for. */
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    /**
     * `POST /api/v2/pins` — mints a fresh PIN this install polls against
     * until the user approves it (in a browser, against
     * `https://plex.tv/link` presenting [PlexPin.code]). Headers carry
     * [identity]'s X-Plex-* client-identity set
     * ([PlexIdentityHeaders.build]) — `X-Plex-Client-Identifier` is what
     * later ties the eventual token to THIS install; UNAUTHENTICATED (no
     * `X-Plex-Token` — none exists yet, this call is what mints one).
     *
     * **JSON body.** Flat, `jwk`-ONLY — NO `strong` key at all —
     * traced to `MyPlexJWTLogin._getCode`'s own non-oauth branch (cached
     * reference `myplex.py` ~:2417-2420: `{'jwk': self._publicJWK._jwk_data}`):
     * ```json
     * {
     *   "jwk": { "kty": "OKP", "crv": "Ed25519", "x": "<base64url pubkey>", "use": "sig", "alg": "EdDSA", "kid": "<kid>" }
     * }
     * ```
     * The JWK itself carries `"use":"sig"`/`"alg":"EdDSA"` —
     * traced to `MyPlexJWTLogin._publicJWK` (~:2160-2170), which emits both
     * fields alongside `kty`/`crv`/`x`/`kid`.
     *
     * **Why `jwk` only.** `MyPlexJWTLogin.pin`
     * (~:2313-2320) raises `BadRequest('Cannot use PIN for Plex OAuth
     * login')` whenever `oauth=True` — the reference structurally FORBIDS
     * the 4-char-PIN-at-`plex.tv/link` flow
     * from ever being an OAuth PIN. This method is therefore, BY
     * DEFINITION, always on the non-oauth path — `_getCode`'s non-oauth
     * branch (~:2417-2420, `jwk` only) is the only branch that could ever
     * apply here, not a coin-flip between two live options. `strong` is
     * removed entirely, not merely defaulted false. Shapes still await
     * live-server device-proof on the exit bench.
     * [keyPair] is the caller's OWN freshly-[PlexEd25519.generate]d keypair
     * for this PIN-flow attempt — this method neither generates nor persists
     * it (single-responsibility: this class issues HTTP calls, it does not
     * own key lifecycle); the caller (the enroll flow,
     * not this method) is responsible for holding [keyPair] on the in-flight flow object
     * until enrollment completes, then persisting its private half via
     * [com.voxmachinaaudio.player.network.credential.PlexDeviceKeyStore.store].
     * An omitted-JWK PIN would still succeed against `clients.plex.tv`
     * (yielding a legacy opaque token, [PlexCredentialShape.Opaque]) — this
     * method's own contract is simply "send the JWK", not "guarantee the
     * server honors it"; [PlexTokenShape.of]'s own shape-discrimination at
     * poll time is what actually confirms which kind of token came back.
     *
     * **Egress (see [SsrfGuardInterceptor]'s own (a3)
     * KDoc note).** A caller issuing this call BEFORE any Plex server
     * is enrolled relies on [com.voxmachinaaudio.player.network.util.EgressPolicy.withProvisionalEnrollmentAdmission]
     * exactly as Subsonic/Jellyfin's own enroll ladders do (see
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
     * `enroll` overloads) — opening the window is the CALLER's job,
     * not this method's; this class performs no admission-window management
     * of its own, mirroring how [PlexApiClient]/[com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]
     * neither open nor know about that window.
     */
    suspend fun createPin(identity: PlexClientIdentity, keyPair: PlexEd25519KeyPair): PlexPin = withContext(Dispatchers.IO) {
        val jwk = JSONObject()
            .put("kty", "OKP")
            .put("crv", "Ed25519")
            .put("x", PlexEd25519.base64Url(keyPair.publicKeyBytes))
            .put("use", "sig")
            .put("alg", "EdDSA")
            .put("kid", keyPair.kid)
        val bodyJson = JSONObject()
            .put("jwk", jwk)
        val request = Request.Builder()
            .url("$CLIENTS_PLEX_TV_AUTHORITY/api/v2/pins")
            .apply { PlexIdentityHeaders.build(identity).forEach { (k, v) -> header(k, v) } }
            .header("Accept", "application/json")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = PlexHttpChokePoint.executeAndReadBody(client, request)
        val obj = PlexHttpChokePoint.parseJsonObject(body)
        val id = if (obj.has("id")) obj.optLong("id") else
            throw PlexApiException.MalformedEnvelope("pin-create response missing id")
        // Uses optStringOrNull so a JSON-null `code`
        // (`{"code": null}`) THROWS MalformedEnvelope rather than handing the
        // listener the literal string "null" as a non-functional activation code.
        val code = PlexHttpChokePoint.optStringOrNull(obj, "code")
            ?: throw PlexApiException.MalformedEnvelope("pin-create response missing code")
        PlexPin(id = id, code = code)
    }

    /**
     * ONE `GET /api/v2/pins/{id}` poll — mirrors
     * [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient.quickConnectConnect]'s
     * own "the caller owns the bounded polling loop; this method issues
     * exactly one HTTP call" discipline ("do NOT build an unbounded
     * internal loop" ported to this lane — Last.fm Connect's own
     * request-token→browser-approve→poll shape,
     * [com.voxmachinaaudio.player.ui.screens.ScrobblingSectionSettings]'s
     * worked precedent). [PlexPinPoll.authToken] is `null` while the pin
     * still awaits approval — an expected, non-error steady state; a caller
     * loop terminates on either a non-null token or its OWN elapsed-time/pin
     * TTL bound (this method carries no TTL awareness of its own — Plex's
     * documented PIN lifetime is out of this class's scope, a UI
     * concern).
     *
     * **`deviceJWT` query parameter.**
     * Traced to
     * `MyPlexJWTLogin._checkLogin` (cached reference `myplex.py` ~:2431-2450):
     * `GET {PINS}/{id}?deviceJWT=<signed client JWT>`. [deviceJwt] is the
     * caller's already-signed [PlexDeviceAssertionJwt.build] output —
     * REDACTED by [com.voxmachinaaudio.player.network.RedactingHttpLogger]
     * (`"deviceJWT"` added to `AUTH_PARAM_NAMES`) since it now
     * rides the URL.
     *
     * **Built once, not per-poll.** This method does not fetch a nonce or sign itself. The reference does NOT do
     * that: `MyPlexJWTLogin.run()` (~:2347-2371) calls `_getCode()` then
     * builds `self._clientJWT = self._encodeClientJWT()` exactly ONCE,
     * BEFORE polling starts; `_pollLogin`'s repeated `_checkLogin()` calls
     * (~:2452-2470, on a 1-second cadence) all reuse that SAME JWT — it is
     * never rebuilt per individual poll. This method therefore accepts
     * [deviceJwt] as a pre-built parameter (the caller signs once, polls
     * many times), matching the reference's verified sequencing.
     */
    suspend fun pollPinOnce(identity: PlexClientIdentity, pinId: Long, deviceJwt: String): PlexPinPoll = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$CLIENTS_PLEX_TV_AUTHORITY/api/v2/pins/$pinId?deviceJWT=${URLEncoder.encode(deviceJwt, "UTF-8")}")
            .apply { PlexIdentityHeaders.build(identity).forEach { (k, v) -> header(k, v) } }
            .header("Accept", "application/json")
            .get()
            .build()
        val body = PlexHttpChokePoint.executeAndReadBody(client, request)
        val obj = PlexHttpChokePoint.parseJsonObject(body)
        // Lenient: an ABSENT or JSON-NULL authToken reads as "not yet
        // approved", never a MalformedEnvelope refusal — the mirror of
        // JellyfinApiClient.quickConnectConnect's boolean `optBoolean(..,false)`
        // lenience for the structurally identical poll shape.
        //
        // The pending steady-state Plex answers is
        // `{"authToken": null}` — the field PRESENT with a JSON-null value,
        // not absent. A bare optString would coerce that to the literal string
        // "null" (JSONObject.NULL.toString()), non-empty, read as APPROVED with
        // a bogus token on the very first poll. optStringOrNull folds absent,
        // JSON-null, and empty alike to null — only a real, non-empty token
        // reads as approved.
        PlexPinPoll(authToken = PlexHttpChokePoint.optStringOrNull(obj, "authToken"))
    }

    /**
     * `GET /api/v2/user` — Plex's documented token-authenticated "who am I"
     * call. **Not [PlexCredentialProvider]'s renewal primitive:**
     * [PlexCredentialProvider.defaultReAuthenticate] now
     * performs a genuine token-ROTATION via [fetchAuthNonce]/[rotateToken],
     * not a re-validation probe against this endpoint. This method remains
     * for a future "display account email" surface (return value
     * parsed into a typed shape, no second call site needed once that UI
     * exists) — dormant today, no production caller.
     */
    suspend fun getUser(identity: PlexClientIdentity, token: String): PlexAccountUser = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(endpoint("/api/v2/user"))
            .apply { PlexIdentityHeaders.build(identity).forEach { (k, v) -> header(k, v) } }
            .header("Accept", "application/json")
            .header("X-Plex-Token", token)
            .get()
            .build()
        val obj = PlexHttpChokePoint.parseJsonObject(PlexHttpChokePoint.executeAndReadBody(client, request))
        PlexAccountUser(
            username = obj.optString("username").takeIf { it.isNotEmpty() },
            email = obj.optString("email").takeIf { it.isNotEmpty() },
        )
    }

    /**
     * `GET clients.plex.tv/api/v2/auth/nonce` — the first leg of the real
     * rotation call [PlexCredentialProvider.defaultReAuthenticate] drives.
     * UNAUTHENTICATED (no `X-Plex-Token` — a nonce is a public, single-use
     * challenge, not a credential-gated read); [identity]'s X-Plex-* headers
     * still ride, same as every other call this class issues. Plex's own
     * nonce is documented (see
     * [PlexAccountApiClient]'s own `CLIENTS_PLEX_TV_AUTHORITY` KDoc) as
     * single-use and short-lived (~5 minutes) — this method carries no TTL
     * awareness of its own, mirroring [pollPinOnce]'s identical posture: the
     * caller ([PlexCredentialProvider.defaultReAuthenticate]) is expected to
     * consume the nonce immediately (sign + POST in the same renewal
     * attempt), never cache it across calls.
     */
    suspend fun fetchAuthNonce(identity: PlexClientIdentity): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$CLIENTS_PLEX_TV_AUTHORITY/api/v2/auth/nonce")
            .apply { PlexIdentityHeaders.build(identity).forEach { (k, v) -> header(k, v) } }
            .header("Accept", "application/json")
            .get()
            .build()
        val obj = PlexHttpChokePoint.parseJsonObject(PlexHttpChokePoint.executeAndReadBody(client, request))
        // Uses optStringOrNull so a JSON-null `nonce`
        // throws rather than signing the device assertion over the literal
        // string "null" (a syntactically valid but semantically bogus nonce).
        PlexHttpChokePoint.optStringOrNull(obj, "nonce")
            ?: throw PlexApiException.MalformedEnvelope("auth/nonce response missing nonce")
    }

    /**
     * `POST clients.plex.tv/api/v2/auth/token` — the second leg. [assertionJwt]
     * is [PlexDeviceAssertionJwt.build]'s own signed, compact-serialized
     * output — this method treats it as an opaque string, no JWT-shape
     * knowledge lives here (single-responsibility split from
     * [PlexDeviceAssertionJwt], mirroring [createPin]'s own "issues HTTP
     * calls, does not own key/JWT construction" posture). A non-2xx response
     * throws [PlexApiException] via [PlexHttpChokePoint] exactly like every
     * other call in this class — [PlexApiException.AuthRejected] on the
     * assertion itself being rejected (a genuinely dead/revoked device
     * registration) is what lets [PlexCredentialProvider.onAuthRejected]'s
     * own `stillLive` fork distinguish "rotation positively rejected" from
     * "rotation call ops-failed" (transient), same three-way split
     * [defaultReAuthenticate]'s own KDoc documents.
     *
     * **Body/response keys.**
     * Traced to `MyPlexJWTLogin._exchangePlexJWT`
     * (cached reference `myplex.py` ~:2245-2250): request body
     * `{"jwt": <signed client JWT>}` (not `"assertion"`); response key
     * `data['auth_token']` (not `"token"`).
     */
    suspend fun rotateToken(identity: PlexClientIdentity, assertionJwt: String): String = withContext(Dispatchers.IO) {
        val bodyJson = JSONObject().put("jwt", assertionJwt)
        val request = Request.Builder()
            .url("$CLIENTS_PLEX_TV_AUTHORITY/api/v2/auth/token")
            .apply { PlexIdentityHeaders.build(identity).forEach { (k, v) -> header(k, v) } }
            .header("Accept", "application/json")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val obj = PlexHttpChokePoint.parseJsonObject(PlexHttpChokePoint.executeAndReadBody(client, request))
        // Uses optStringOrNull so a JSON-null `auth_token`
        // throws rather than OVERWRITING the account's live stored credential
        // with the literal string "null" — a rotation that returns null must
        // fail loudly, never silently destroy a working session.
        PlexHttpChokePoint.optStringOrNull(obj, "auth_token")
            ?: throw PlexApiException.MalformedEnvelope("auth/token response missing auth_token")
    }

    /**
     * `GET /api/v2/resources?includeHttps=1&includeIPv6=1` — resolves the
     * connection candidates for every Plex Media Server this account can
     * see. Deliberately omits `includeRelay` (defaults to Plex's own
     * server-side default, whatever that is) — the actual exclusion
     * happens HERE, at the parser, defensively: every connection entry with
     * `relay=true` is dropped BEFORE it is ever wrapped in a [PlexConnection],
     * regardless of what the request parameter did or did not ask for
     * (belt-and-suspenders — a server-side default drift or a future
     * accidental `includeRelay=1` addition can never leak a relay URI past
     * this method).
     *
     * **Caching.**
     * This method itself performs no caching; it is a single, honest HTTP
     * call every time it is invoked. The ONE-CALL-PER-ENROLL-FLOW discipline
     * is the CALLER's responsibility (the enroll facade calling this
     * once and holding the result for the duration of one enroll attempt) —
     * mirrors [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient.probeEmptyQuerySearchCapability]'s
     * own "per-server, run once at enrollment; the caller persists the
     * verdict" split (this method makes no dossier write of its own either).
     *
     * **Backoff.**
     * A single [PlexApiException.OpsFailure]
     * with `httpCode == 429` triggers exactly ONE retry after
     * [Retry-After] seconds (parsed from [retryAfterSeconds], defaulting to
     * [DEFAULT_RESOURCES_BACKOFF_MS] when the header is absent or
     * unparseable) — mirrors the bounded-single-retry posture
     * [com.voxmachinaaudio.player.network.credential.CredentialProvider.onAuthRejected]'s
     * own KDoc names for its sibling seam ("AT MOST ONCE... no 4-attempt
     * backoff burn"), adapted here to a rate-limit response rather than an
     * auth rejection. A SECOND 429 (the retry itself rate-limited again) is
     * NOT retried a second time — propagates as
     * [PlexApiException.OpsFailure] to the caller, which
     * is
     * distinguished from a genuine zero-servers verdict: an exception here
     * is a FAILURE to resolve, never silently coerced to
     * [emptyList].
     *
     * **Empty result.** A 2xx response whose
     * `MediaServer`/resource array is empty, OR whose every resource's
     * connection list is empty after relay exclusion, returns [emptyList] — a
     * typed, honest "this account has no reachable server," never a thrown
     * exception (an exception here would misrepresent a successful, empty
     * lookup as a failure).
     */
    suspend fun getResources(identity: PlexClientIdentity, token: String): List<PlexResource> =
        withContext(Dispatchers.IO) {
            val body = try {
                fetchResourcesOnce(identity, token)
            } catch (e: PlexApiException.OpsFailure) {
                if (e.httpCode != 429) throw e
                delay(retryAfterMillisFrom(e) ?: DEFAULT_RESOURCES_BACKOFF_MS)
                fetchResourcesOnce(identity, token)
            }
            val array = try {
                org.json.JSONArray(body)
            } catch (parseError: org.json.JSONException) {
                throw PlexApiException.MalformedEnvelope("resources response is not a JSON array: ${parseError.message}")
            }
            (0 until array.length()).mapNotNull { i -> array.optJSONObject(i)?.let(::parseResource) }
        }

    private suspend fun fetchResourcesOnce(identity: PlexClientIdentity, token: String): String {
        val request = Request.Builder()
            .url(endpoint("/api/v2/resources", mapOf("includeHttps" to "1", "includeIPv6" to "1")))
            .apply { PlexIdentityHeaders.build(identity).forEach { (k, v) -> header(k, v) } }
            .header("Accept", "application/json")
            .header("X-Plex-Token", token)
            .get()
            .build()
        return PlexHttpChokePoint.executeAndReadBody(client, request)
    }

    /** Drops every `relay=true` connection candidate — see [getResources]'s
     *  own KDoc "the actual exclusion happens HERE". Note: `optBoolean("relay",
     *  false)` admits a connection row that OMITS the `relay` key entirely (defaults
     *  it to non-relay) — a documented epistemic bound, not an oversight: real Plex
     *  `/resources` responses observed so far always send `relay` explicitly
     *  on every connection entry, so this default is never actually exercised in
     *  practice, but a future server that omitted it would silently admit that row. */
    private fun parseResource(obj: org.json.JSONObject): PlexResource? {
        // Uses optStringOrNull so a JSON-null
        // `clientIdentifier`/`uri` reads as absent (skip the entry), not as the
        // literal string "null" admitted as a bogus server/connection identity.
        // `name` is converted alongside for in-body consistency (a display
        // label, not a control-flow gate — its JSON-null now falls back to
        // `clientIdentifier` rather than rendering the literal "null").
        val clientIdentifier = PlexHttpChokePoint.optStringOrNull(obj, "clientIdentifier") ?: return null
        val name = PlexHttpChokePoint.optStringOrNull(obj, "name") ?: clientIdentifier
        val owned = obj.optBoolean("owned", false)
        val connectionsArray = obj.optJSONArray("connections") ?: org.json.JSONArray()
        val connections = (0 until connectionsArray.length()).mapNotNull { i ->
            val c = connectionsArray.optJSONObject(i) ?: return@mapNotNull null
            if (c.optBoolean("relay", false)) return@mapNotNull null // relay exclusion, never deprioritization
            val uri = PlexHttpChokePoint.optStringOrNull(c, "uri") ?: return@mapNotNull null
            PlexConnection(
                uri = uri,
                address = c.optString("address"),
                port = c.optInt("port", 0),
                local = c.optBoolean("local", false),
                https = c.optBoolean("https", false),
            )
        }
        return PlexResource(clientIdentifier = clientIdentifier, name = name, owned = owned, connections = connections)
    }

    /**
     * Retry delay for a 429.
     * [PlexApiException.OpsFailure.retryAfterMs] is
     * threaded from the response header at [PlexHttpChokePoint.executeAndReadBody]
     * itself; this method is a thin, named accessor so [getResources]'s own
     * call site reads as "consult the header value, else the default" rather
     * than reaching into [PlexApiException.OpsFailure] directly. Returns
     * `null` (falling back to [DEFAULT_RESOURCES_BACKOFF_MS]) whenever the
     * header was absent, unparseable, or non-positive — see
     * [PlexHttpChokePoint.parseRetryAfterMs]'s own KDoc for the exact parse
     * contract (seconds-delta form only, no HTTP-date support — a named
     * non-goal).
     */
    private fun retryAfterMillisFrom(e: PlexApiException.OpsFailure): Long? = e.retryAfterMs

    private fun endpoint(path: String, params: Map<String, String> = emptyMap()): String {
        if (params.isEmpty()) return "$PLEX_TV_AUTHORITY$path"
        val query = params.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        return "$PLEX_TV_AUTHORITY$path?$query"
    }
}
