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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Header-grammar exact-composition pin — Native Tongues G2 Gate B, R-G2-1.
 * [JellyfinAuthHeader.build] is the SOLE composition site; this test
 * asserts the exact string shape, including the token-less pre-auth form.
 */
class JellyfinAuthHeaderTest {

    private val identity = JellyfinDeviceIdentity(
        deviceModel = "Pixel 8",
        deviceId = "d290f1ee-6c54-4b01-90e6-d701748f0851",
        versionName = "2.1.0",
    )

    @Test
    fun `authenticated form carries all five fields in order`() {
        val header = JellyfinAuthHeader.build(identity, token = "abc123")
        assertEquals(
            "MediaBrowser Client=\"VoxMachina\", Device=\"Pixel 8\", " +
                "DeviceId=\"d290f1ee-6c54-4b01-90e6-d701748f0851\", Version=\"2.1.0\", Token=\"abc123\"",
            header,
        )
    }

    @Test
    fun `pre-auth form (null token) omits the Token field entirely`() {
        val header = JellyfinAuthHeader.build(identity, token = null)
        assertEquals(
            "MediaBrowser Client=\"VoxMachina\", Device=\"Pixel 8\", " +
                "DeviceId=\"d290f1ee-6c54-4b01-90e6-d701748f0851\", Version=\"2.1.0\"",
            header,
        )
        assertEquals(-1, header.indexOf("Token"))
    }

    @Test
    fun `blank token is treated identically to null token (still omitted)`() {
        val header = JellyfinAuthHeader.build(identity, token = "")
        assertEquals(-1, header.indexOf("Token"))
    }

    @Test
    fun `default token param omits Token field`() {
        val header = JellyfinAuthHeader.build(identity)
        assertEquals(-1, header.indexOf("Token"))
    }

    @Test
    fun `Client literal is fixed to VoxMachina`() {
        assertEquals("VoxMachina", JellyfinAuthHeader.CLIENT_LITERAL)
    }

    // =========================================================================
    // Rite of the Cleared Dockets, G1, N-JEL — deviceModel percent-encoding
    // (I1), retrued against a faithful port of Jellyfin's own server-side
    // `AuthorizationContext.GetParts`
    // =========================================================================

    /**
     * TA1 (what tested): Builds a header for a plain `"Pixel 8"` model; asserts
     *   the composed header string and, separately, that a port of Jellyfin's
     *   own `GetParts` parser round-trips `Device` back to exactly `"Pixel 8"`
     *   (embedded space intact).
     *
     * TA2 (user-observable): An ordinary Android device's model name (the
     *   overwhelming majority of real `Build.MODEL` values, which routinely
     *   contain a space) reaches the Jellyfin server byte-identical — no
     *   truncation, no mangled device identification on the server's own
     *   "connected devices" admin page.
     *
     * TA3 (semantics): Preserves N-JEL's percent-encoding cure — an ordinary
     *   printable-ASCII model, including a space, is never percent-encoded;
     *   only the bytes [percentEncodeDeviceModel]'s own KDoc enumerates are.
     */
    @Test
    fun `a plain model, including its embedded space, is byte-unchanged`() {
        val header = JellyfinAuthHeader.build(identity, token = "abc123")
        assertEquals(
            "MediaBrowser Client=\"VoxMachina\", Device=\"Pixel 8\", " +
                "DeviceId=\"d290f1ee-6c54-4b01-90e6-d701748f0851\", Version=\"2.1.0\", Token=\"abc123\"",
            header,
        )
        // The embedded space in "Pixel 8" survives untouched (not percent-
        // encoded, not dropped) — round-trips through the server's own parser
        // to the exact original string.
        assertEquals("Pixel 8", parseMediaBrowserHeader(header)["Device"])
    }

    /**
     * TA1 (what tested): Builds a header for a hostile model containing `"`,
     *   `\`, `,`, `+`, `%`, and a CR byte; asserts every field
     *   (`Client`/`Device`/`DeviceId`/`Version`/`Token`) still parses via the
     *   `GetParts` port, and `Device` equals the ORIGINAL hostile string
     *   exactly.
     *
     * TA2 (user-observable): A device whose OEM-sourced model string happens
     *   to contain punctuation that could otherwise corrupt the
     *   `Authorization` header (a `"` or `,` mid-field-split) still
     *   authenticates against the Jellyfin server correctly, with its real
     *   model name preserved for the server's own device list — never a
     *   truncated field list that drops `DeviceId`/`Version`/`Token` and
     *   breaks sign-in.
     *
     * TA3 (semantics): Preserves N-JEL's percent-encoding cure over the
     *   struck RFC 7230 quoted-string escape — verified against a faithful
     *   port of Jellyfin server's own `AuthorizationContext.GetParts`
     *   (`Noosphericus`-ruled, campaign §2 S1/§4 I1).
     */
    @Test
    fun `a model carrying quote, backslash, comma, plus and CR round-trips to the exact original string`() {
        val hostile = "Weird\"Phone\\Model,With+Plus%And\rCtl"
        val header = JellyfinAuthHeader.build(
            JellyfinDeviceIdentity(
                deviceModel = hostile,
                deviceId = "d290f1ee-6c54-4b01-90e6-d701748f0851",
                versionName = "2.1.0",
            ),
            token = "abc123",
        )

        val fields = parseMediaBrowserHeader(header)
        assertEquals("VoxMachina", fields["Client"])
        // Percent-encoding round-trips every byte exactly through the
        // server's own quote-toggle split + Trim('"') + UrlDecode — nothing
        // is dropped, nothing is corrupted, unlike the struck RFC 7230
        // quoted-string escape (which dropped the comma/CR outright and left
        // an inert backslash the server's parser never unescapes).
        assertEquals(hostile, fields["Device"])
        assertEquals("d290f1ee-6c54-4b01-90e6-d701748f0851", fields["DeviceId"])
        assertEquals("2.1.0", fields["Version"])
        assertEquals("abc123", fields["Token"])
    }

    /**
     * TA1 (what tested): Builds a header for the non-ASCII model
     *   `"Téléphone"`; asserts `Device` round-trips back to exactly the
     *   original string through the `GetParts` port.
     *
     * TA2 (user-observable): A device whose model string carries accented or
     *   non-Latin characters (a real OEM localization case) authenticates
     *   against the Jellyfin server with its real name intact — never
     *   mojibake, never a dropped/garbled multi-byte character.
     *
     * TA3 (semantics): Preserves N-JEL's percent-encoding cure — every
     *   non-ASCII byte is encoded byte-for-byte over the UTF-8 encoding of
     *   the raw model, so a multi-byte codepoint round-trips whole.
     */
    @Test
    fun `a non-ASCII model round-trips through percent-encoding to the exact original string`() {
        val hostile = "Téléphone"
        val header = JellyfinAuthHeader.build(
            JellyfinDeviceIdentity(
                deviceModel = hostile,
                deviceId = "id",
                versionName = "1.0",
            ),
            token = "tok",
        )
        val fields = parseMediaBrowserHeader(header)
        assertEquals(hostile, fields["Device"])
    }

    /**
     * TA1 (what tested): Builds a header for a model containing `,`, `"`,
     *   `\`, CR, LF, and TAB; asserts the `GetParts` port parses EXACTLY five
     *   fields (not more, not fewer — a fractured field list would parse as
     *   six-plus or drop trailing fields) and `Device` equals the original
     *   hostile string.
     *
     * TA2 (user-observable): The single most adversarial OEM model string
     *   this cure defends against never fractures the header into extra or
     *   missing fields — sign-in for that device works identically to any
     *   other device's.
     *
     * TA3 (semantics): Preserves N-JEL's core guarantee — because no encoded
     *   value can ever contain a literal `"`, `,`, or `+`, the server's own
     *   quote-toggle field split is never mis-split by a percent-encoded
     *   `Device` field, regardless of how hostile the raw model is.
     */
    @Test
    fun `percent-encoding never lets a hostile model fracture the field list -- exactly five fields parse`() {
        val hostile = "A,B\"C\\D\rE\nF\tG"
        val header = JellyfinAuthHeader.build(
            JellyfinDeviceIdentity(
                deviceModel = hostile,
                deviceId = "id",
                versionName = "1.0",
            ),
            token = "tok",
        )
        val fields = parseMediaBrowserHeader(header)
        assertEquals(5, fields.size)
        assertEquals(hostile, fields["Device"])
    }

    /**
     * A faithful Kotlin port of Jellyfin's own server-side
     * `AuthorizationContext.GetParts` (`Authorization: MediaBrowser ...`
     * header parser) — NOT an RFC 7230 quoted-string parser (the server's
     * parser is not one: it has no backslash-escape handling at all).
     * `GetParts` toggles an in-quotes flag on every `"`, splits the field
     * list on `,` only while that flag is false, then the caller
     * `Trim('"')`s each `key="value"` pair's value and applies
     * `WebUtility.UrlDecode` — this port matches that exactly:
     * [java.net.URLDecoder.decode] with UTF-8 is the JVM equivalent
     * (decodes `%XX` and turns a literal `+` into a space, same as
     * `WebUtility.UrlDecode`).
     */
    private fun parseMediaBrowserHeader(header: String): Map<String, String> {
        val body = header.removePrefix("MediaBrowser ")
        val parts = mutableListOf<String>()
        var inQuotes = false
        var start = 0
        for (i in body.indices) {
            when (body[i]) {
                '"' -> inQuotes = !inQuotes
                ',' -> if (!inQuotes) {
                    parts.add(body.substring(start, i).trim())
                    start = i + 1
                }
            }
        }
        parts.add(body.substring(start).trim())

        return parts.filter { it.isNotEmpty() }.associate { raw ->
            val eq = raw.indexOf('=')
            val key = raw.substring(0, eq)
            val value = raw.substring(eq + 1).trim('"')
            key to java.net.URLDecoder.decode(value, "UTF-8")
        }
    }
}
