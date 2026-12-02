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

import com.voxmachinaaudio.player.network.credential.RefreshOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [SubsonicCredentialProvider] — per-scheme param shape,
 * fresh-salt-per-invocation, [SubsonicCredentialProvider.decorateUrl]
 * separator/append discipline, and NT-I2 redaction. Native Tongues G1 Gate
 * B.
 */
class SubsonicCredentialProviderTest {

    // ---- authQueryParams per scheme ---------------------------------------

    @Test
    fun `TokenSalt authQueryParams carries u, salted md5 t, and s`() {
        val provider = SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040")
        val params = provider.authQueryParams()

        assertEquals("archmagos", params["u"])
        assertTrue(params.containsKey("t"))
        assertTrue(params.containsKey("s"))
        assertTrue("salt must be at least 8 chars", params.getValue("s").length >= 8)
        assertEquals(32, params.getValue("t").length) // md5 hex digest length
        assertFalse(params.containsKey("apiKey"))
        assertFalse(params.containsKey("p"))
    }

    @Test
    fun `ApiKey authQueryParams carries apiKey and never u`() {
        val provider = SubsonicCredentialProvider("ignored-username", "key-123", SubsonicAuthScheme.ApiKey, "https://nas.local:4040")
        val params = provider.authQueryParams()

        assertEquals("key-123", params["apiKey"])
        assertFalse("apiKey scheme must never send u -- error 43 class avoided by construction", params.containsKey("u"))
        assertFalse(params.containsKey("t"))
        assertFalse(params.containsKey("s"))
        assertFalse(params.containsKey("p"))
    }

    @Test
    fun `LegacyPassword authQueryParams carries u and hex-encoded enc-prefixed p`() {
        val provider = SubsonicCredentialProvider("archmagos", "pa#!w0rd", SubsonicAuthScheme.LegacyPassword, "https://nas.local:4040")
        val params = provider.authQueryParams()

        assertEquals("archmagos", params["u"])
        val p = params.getValue("p")
        assertTrue(p.startsWith("enc:"))
        val hex = p.removePrefix("enc:")
        assertEquals(hexEncode("pa#!w0rd"), hex)
        assertFalse(params.containsKey("apiKey"))
        assertFalse(params.containsKey("t"))
        assertFalse(params.containsKey("s"))
    }

    // ---- fresh salt per invocation -----------------------------------------

    @Test
    fun `TokenSalt mints a fresh salt on every authQueryParams call and both are independently valid`() {
        val provider = SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040")

        val first = provider.authQueryParams()
        val second = provider.authQueryParams()

        assertNotEquals("two calls must mint two different salts", first.getValue("s"), second.getValue("s"))
        assertNotEquals("t= differs alongside a differing salt", first.getValue("t"), second.getValue("t"))

        // Each (t, s) pair is independently valid: t = md5(password + s), verified
        // against ITS OWN salt, never the other call's.
        assertEquals(md5Hex("secret" + first.getValue("s")), first.getValue("t"))
        assertEquals(md5Hex("secret" + second.getValue("s")), second.getValue("t"))
    }

    @Test
    fun `decorateUrl mints a fresh salt on every call too (not just authQueryParams)`() {
        val provider = SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040")

        val firstUrl = provider.decorateUrl("https://nas.local/rest/ping.view?f=json")
        val secondUrl = provider.decorateUrl("https://nas.local/rest/ping.view?f=json")

        assertNotEquals(firstUrl, secondUrl)
    }

    // ---- decorateUrl separator + append discipline -------------------------

    @Test
    fun `decorateUrl appends with ampersand when baseUrl already has a query string`() {
        val provider = SubsonicCredentialProvider("archmagos", "key", SubsonicAuthScheme.ApiKey, "https://nas.local:4040")
        val decorated = provider.decorateUrl("https://nas.local/rest/stream.view?id=1&format=raw")

        assertTrue(decorated.startsWith("https://nas.local/rest/stream.view?id=1&format=raw&"))
        assertTrue(decorated.contains("apiKey=key"))
    }

    @Test
    fun `decorateUrl appends with question mark when baseUrl has no query string`() {
        val provider = SubsonicCredentialProvider("archmagos", "key", SubsonicAuthScheme.ApiKey, "https://nas.local:4040")
        val decorated = provider.decorateUrl("https://nas.local/rest/stream.view")

        assertTrue(decorated.startsWith("https://nas.local/rest/stream.view?"))
        assertTrue(decorated.contains("apiKey=key"))
    }

    @Test
    fun `decorateUrl never adds v or c a second time`() {
        val provider = SubsonicCredentialProvider("archmagos", "key", SubsonicAuthScheme.ApiKey, "https://nas.local:4040")
        val base = "https://nas.local/rest/stream.view?id=1&format=raw&v=1.16.1&c=VoxMachina"
        val decorated = provider.decorateUrl(base)

        assertEquals(1, Regex("v=1\\.16\\.1").findAll(decorated).count())
        assertEquals(1, Regex("c=VoxMachina").findAll(decorated).count())
    }

    // ---- currentHeaders / onAuthRejected -----------------------------------

    @Test
    fun `currentHeaders is empty -- Subsonic auth is query-only`() {
        val provider = SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040")
        assertTrue(provider.currentHeaders().isEmpty())
    }

    @Test
    fun `onAuthRejected returns NotRefreshable -- no stored token to refresh`() {
        val provider = SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040")
        assertEquals(RefreshOutcome.NotRefreshable, provider.onAuthRejected())
    }

    // ---- hostAuthority (Gate B cure P1, Reductor registry-merge) -------------

    @Test
    fun `hostAuthority is exposed as constructed -- single source of truth for the retired sibling registry`() {
        val provider = SubsonicCredentialProvider(
            "archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040",
        )
        assertEquals("https://nas.local:4040", provider.hostAuthority)
    }

    // ---- NT-I2 redaction -----------------------------------------------------

    @Test
    fun `toString never includes the secret`() {
        val provider = SubsonicCredentialProvider("archmagos", "super-secret-password", SubsonicAuthScheme.LegacyPassword, "https://nas.local:4040")
        val str = provider.toString()

        assertFalse(str.contains("super-secret-password"))
        assertTrue(str.contains("archmagos")) // username is not secret
        assertTrue(str.contains("redacted"))
    }

    @Test
    fun `toString never includes an api key`() {
        val provider = SubsonicCredentialProvider("ignored", "AKIA-not-a-real-key", SubsonicAuthScheme.ApiKey, "https://nas.local:4040")
        assertFalse(provider.toString().contains("AKIA-not-a-real-key"))
    }

    // ---- helpers --------------------------------------------------------------

    private fun md5Hex(input: String): String {
        val digest = java.security.MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun hexEncode(input: String): String =
        input.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
}
