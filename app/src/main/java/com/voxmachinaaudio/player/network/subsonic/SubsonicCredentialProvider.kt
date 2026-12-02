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

import com.voxmachinaaudio.player.network.credential.CredentialProvider
import com.voxmachinaaudio.player.network.credential.RefreshOutcome
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * [CredentialProvider] for the Subsonic/OpenSubsonic lane — the sole override of
 * [CredentialProvider.decorateUrl] (Subsonic/OpenSubsonic auth is
 * query-carried, `currentHeaders()` alone cannot carry it).
 *
 * **Two auth surfaces, one param-minting core.** [decorateUrl] is invoked
 * ONLY at the three sanctioned sites (`NetworkInputStream.buildOpenRequest`/
 * `buildRangeRequest`, `NetworkArtAuthInterceptor`'s request-time decoration
 * — outside this package's surface, wired elsewhere) — the
 * [com.voxmachinaaudio.player.network.credential.CredentialProviderDecorateUrlGrepTest]
 * source pin enforces that `decorateUrl` is called NOWHERE else in the
 * codebase. [SubsonicApiClient]'s own authenticated JSON calls (`ping`,
 * `getArtists`, `scrobble`, ...) are therefore a structurally DIFFERENT call
 * path — they consult [authQueryParams] directly, never `decorateUrl`, so
 * adding this class does not add a fourth site to that pin. Both surfaces
 * share the identical scheme-specific param-minting logic in
 * [authQueryParams]; [decorateUrl] is a thin wrapper appending its output to
 * an already-`v=`/`c=`-bearing base URL.
 *
 * **Fresh-per-invocation.** [SubsonicAuthScheme.TokenSalt]
 * mints a new cryptographically-random salt on EVERY call to
 * [authQueryParams] — never cached, never reused across two invocations for
 * the same [secret]. Two calls one millisecond apart yield two different
 * `s=`/`t=` pairs, each independently valid (the server only ever verifies
 * `t=` against the `s=` sent alongside it in the SAME request).
 *
 * **Redaction.** [toString] is redacted — mirrors
 * [com.voxmachinaaudio.player.network.credential.NetworkCredential]'s
 * own redaction discipline. Neither [username] nor [scheme] is secret;
 * [secret] never appears in any [toString], log line, or exception message
 * produced by this class.
 *
 * **[hostAuthority] — single source of truth.**
 * Carries the same canonical
 * [com.voxmachinaaudio.player.network.util.EgressPolicy.authorityOf]-shaped
 * value [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]'s
 * own `hostAuthority` constructor parameter documents — the enrollment
 * facade supplies both from the same enrolled-row read. Its presence here
 * means a caller that already holds this provider (via the single
 * [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry]) needs no
 * second per-serverId lookup to build a
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient] for
 * it — see [com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry],
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionPass.submitSubsonic],
 * and [com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTargetFactory],
 * all of which use this single field. Not consulted by [authQueryParams] or
 * [decorateUrl] themselves — those remain URL-free of any host, per
 * [SubsonicApiClient]'s own "URL builders are credential-free by
 * construction" discipline; this field exists purely as the one place a
 * caller holding only a [com.voxmachinaaudio.player.network.credential.CredentialProvider]
 * reference (downcast to this concrete type) can still recover the host it
 * needs to build a client.
 */
class SubsonicCredentialProvider(
    private val username: String,
    private val secret: String,
    private val scheme: SubsonicAuthScheme,
    val hostAuthority: String,
) : CredentialProvider {

    /** Subsonic/OpenSubsonic auth is query-only — no header carries it. */
    override fun currentHeaders(): Map<String, String> = emptyMap()

    /**
     * Subsonic has no stored refresh token (unlike Plex's JWT) — the
     * single permitted retry (per [CredentialProvider.onAuthRejected]'s own
     * KDoc) proceeds with the SAME [authQueryParams] shape, freshly minted.
     * Ladder renegotiation on a genuine positive rejection is [SubsonicAuthNegotiator]'s
     * concern, not this stream-retry hook's.
     */
    override fun onAuthRejected(): RefreshOutcome = RefreshOutcome.NotRefreshable

    /**
     * Appends ONLY [authQueryParams] to [baseUrl] — the three sanctioned
     * call sites hand this a credential-free base URL that already carries
     * `v=`/`c=` (built by [SubsonicApiClient.buildStreamUrl]/[SubsonicApiClient.buildDownloadUrl]/
     * [SubsonicApiClient.buildCoverArtUrl], or the analogous cover-art
     * builder the art interceptor resolves through) — this override
     * never re-adds `v=`/`c=` a second time.
     */
    override fun decorateUrl(baseUrl: String): String {
        val auth = authQueryParams()
        if (auth.isEmpty()) return baseUrl
        val separator = if ("?" in baseUrl) "&" else "?"
        return baseUrl + separator + encodeQuery(auth)
    }

    /**
     * Mints the scheme-specific auth query parameters for the NEXT outbound
     * request, fresh every call — the single source of truth [decorateUrl]
     * wraps and [SubsonicApiClient]'s own authenticated calls consult
     * directly (class KDoc "Two auth surfaces, one param-minting core").
     */
    fun authQueryParams(): Map<String, String> = when (scheme) {
        SubsonicAuthScheme.ApiKey -> mapOf("apiKey" to secret)
        SubsonicAuthScheme.TokenSalt -> {
            val salt = freshSalt()
            mapOf("u" to username, "t" to md5Hex(secret + salt), "s" to salt)
        }
        SubsonicAuthScheme.LegacyPassword -> mapOf("u" to username, "p" to "enc:${hexEncode(secret)}")
    }

    override fun toString(): String =
        "SubsonicCredentialProvider(username=$username, scheme=$scheme, hostAuthority=$hostAuthority, secret=<redacted>)"

    /** URL-safe, >= 8-char (class contract) fresh salt — 9 random bytes
     *  Base64url-encoded (12 chars, no padding). */
    private fun freshSalt(): String {
        val bytes = ByteArray(9)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Subsonic legacy `p=enc:<hex>` — hex encoding of the raw password
     *  bytes, NOT a cipher (the `enc:` prefix names the encoding, not
     *  encryption — Subsonic API spec wording, preserved here verbatim so a
     *  future reader does not mistake this for a security control). */
    private fun hexEncode(input: String): String =
        input.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

    private fun encodeQuery(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
}
