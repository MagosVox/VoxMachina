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
 * The four identity fields carried on every `Authorization: MediaBrowser ...`
 * header this lane sends.
 *
 * Injectable rather than read from [android.os.Build]/[com.voxmachinaaudio.player.BuildConfig]
 * directly inside the header-composition site, so [JellyfinAuthHeader.build]
 * is exercisable off-device by a plain JUnit test with fixed, known values
 * (mirrors the house idiom of injecting a `nowMs: () -> Long` clock rather
 * than reading [System.currentTimeMillis] inline — see
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 * own constructor-default clock params). Production callers construct this
 * from `Build.MODEL`, [com.voxmachinaaudio.player.data.preferences.DeviceIdStore.deviceId],
 * and `BuildConfig.VERSION_NAME`.
 */
data class JellyfinDeviceIdentity(
    val deviceModel: String,
    val deviceId: String,
    val versionName: String,
)

/**
 * THE single composition site for the Jellyfin `Authorization: MediaBrowser
 * ...` header. Every caller in this package
 * (pre-auth calls in [JellyfinApiClient], authenticated calls via
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProvider.currentHeaders])
 * builds its header through [build], never by string-concatenating the
 * grammar inline a second time — a future reader auditing the header
 * grammar (or a future redaction/logging obligation) has exactly one call
 * site to inspect.
 *
 * **Fixed grammar :**
 * `MediaBrowser Client="VoxMachina", Device="<model>", DeviceId="<id>",
 * Version="<version>"[, Token="<token>"]` — the `Token` field is present
 * ONLY when [token] is non-null and non-blank; pre-auth calls
 * (`AuthenticateByName` itself, every Quick Connect endpoint) omit the
 * field ENTIRELY rather than sending an empty `Token=""`, per Jellyfin's
 * documented requirement that the identity fields be present with no
 * dangling empty token claim. [CLIENT_LITERAL] is fixed once—
 * never derived from [android.content.pm.PackageInfo] or any other
 * runtime source.
 */
object JellyfinAuthHeader {

    /** The `Client=` literal — fixed once, no
     *  embedded spaces (wire-visible fingerprint on every Jellyfin server
     *  this lane ever talks to). */
    const val CLIENT_LITERAL: String = "VoxMachina"

    /**
     * Builds the `Authorization` header VALUE (not the header name) for
     * [identity], with [token] appended per the class KDoc's presence rule.
     * Field values are wrapped in double quotes verbatim, EXCEPT
     * [JellyfinDeviceIdentity.deviceModel] — the sole OEM-sourced
     * (`Build.MODEL`) field of this header — which is run through
     * [percentEncodeDeviceModel] first (
     * the server has NO backslash-escape handling, so an RFC
     * 7230 quoted-string escape is inert against it — see
     * [percentEncodeDeviceModel]'s own KDoc). [JellyfinDeviceIdentity.deviceId]
     * (a mint-once app UUID) and [JellyfinDeviceIdentity.versionName] (from
     * [com.voxmachinaaudio.player.BuildConfig]) are neither attacker- nor
     * OEM-controlled and are interpolated verbatim, matching the same house
     * posture [com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider]
     * takes with its own query-param values.
     */
    fun build(identity: JellyfinDeviceIdentity, token: String? = null): String {
        val base = "MediaBrowser Client=\"$CLIENT_LITERAL\", Device=\"${percentEncodeDeviceModel(identity.deviceModel)}\", " +
            "DeviceId=\"${identity.deviceId}\", Version=\"${identity.versionName}\""
        return if (token.isNullOrBlank()) base else "$base, Token=\"$token\""
    }

    /**
     * Percent-encodes [raw] for safe interpolation into the `MediaBrowser`
     * header's `Device="..."` field
     * (verified against Jellyfin's own server source, `AuthorizationContext.GetParts`).
     *
     * **Why an RFC 7230 quoted-string escape is the wrong grammar here.**
     * `GetParts` parses the header char-by-char: on each `"` or `,` it does
     * `escaped = (!escaped) == (token == '"')`, splits the field list on `,`
     * only while not inside that toggle, then `Trim('"')`s each value and
     * applies `WebUtility.UrlDecode` to it. There is NO backslash handling —
     * a `\"` this class might emit is read as an inert literal `\` followed
     * by a real quote-toggle, which still mis-splits the field list and
     * drops every field after a hostile [Build.MODEL]. `WebUtility.UrlDecode`
     * decodes `%XX` sequences and turns a literal `+` into a space.
     *
     * **The cure.** Every byte that could disturb `GetParts`' own toggle/split
     * (`"`, `,`), the escape character `\` (dropped rather than trusted,
     * since the server never interprets it), `%` (the percent-encoding
     * escape character itself), `+` (would decode to a space `WebUtility.UrlDecode`
     * never should have introduced), every CTL byte (< 0x20 or `0x7F` — an
     * HTTP header/request-splitting vector regardless of quoting), and every
     * non-ASCII byte (> `0x7E`, encoded byte-for-byte over the UTF-8
     * encoding of [raw] so a multi-byte codepoint round-trips whole) is
     * replaced with its `%XX` (uppercase hex) percent-encoding. Every other
     * printable ASCII byte — INCLUDING a plain space, e.g. `Pixel 8 Pro` —
     * passes through byte-identical, so an ordinary model is unchanged on
     * the wire. Because no encoded value can ever contain a literal `"`, a
     * literal `,`, or a literal `+`, `GetParts`' own `Trim('"')` is a no-op on
     * it and `WebUtility.UrlDecode` round-trips every `%XX` back to [raw]
     * exactly — the field list is never mis-split and the model string
     * never arrives corrupted.
     *
     * Modelled on [com.voxmachinaaudio.player.network.content.ContentDirectoryClient]'s
     * own `escapeXml` — a named escape declared immediately beside its single
     * composition site ([build]).
     */
    private fun percentEncodeDeviceModel(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (b in raw.toByteArray(Charsets.UTF_8)) {
            val unsigned = b.toInt() and 0xFF
            val mustEncode = unsigned < 0x20 || unsigned == 0x7F || unsigned > 0x7E ||
                unsigned.toChar().let { it == '%' || it == '"' || it == '\\' || it == ',' || it == '+' }
            if (mustEncode) {
                sb.append('%')
                sb.append(String.format("%02X", unsigned))
            } else {
                sb.append(unsigned.toChar())
            }
        }
        return sb.toString()
    }
}
