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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [PlexDeviceAssertionJwt] — GT-D4 (Regent-ruled 2026-08-31,
 * option (a)) item 5: "nonce→assertion→token rotation happy path (assert
 * the assertion JWT's header/claims decode correctly and the signature
 * verifies with the test keypair's public key)".
 */
class PlexDeviceAssertionJwtTest {

    private val keyPair = PlexEd25519.generate()

    @Test
    fun `build produces a three-part compact JWS`() {
        val jwt = PlexDeviceAssertionJwt.build(keyPair, "client-abc", "nonce-123", 1_700_000_000L)
        assertEquals(3, jwt.split(".").size)
    }

    @Test
    fun `header decodes to EdDSA, JWT, and this keypair's own kid`() {
        val jwt = PlexDeviceAssertionJwt.build(keyPair, "client-abc", "nonce-123", 1_700_000_000L)
        val header = JSONObject(String(PlexEd25519.base64UrlDecode(jwt.split(".")[0]), Charsets.UTF_8))
        assertEquals("EdDSA", header.getString("alg"))
        assertEquals("JWT", header.getString("typ"))
        assertEquals(keyPair.kid, header.getString("kid"))
    }

    @Test
    fun `claims decode to iss, aud, nonce, and iat exactly as supplied`() {
        val jwt = PlexDeviceAssertionJwt.build(keyPair, "client-abc", "nonce-123", 1_700_000_000L)
        val claims = JSONObject(String(PlexEd25519.base64UrlDecode(jwt.split(".")[1]), Charsets.UTF_8))
        assertEquals("client-abc", claims.getString("iss"))
        assertEquals("plex.tv", claims.getString("aud"))
        assertEquals("nonce-123", claims.getString("nonce"))
        assertEquals(1_700_000_000L, claims.getLong("iat"))
    }

    @Test
    fun `claims carry scope (default) and exp = iat plus 5 minutes (W-B11 cure, MyPlexJWTLogin _encodeClientJWT)`() {
        val jwt = PlexDeviceAssertionJwt.build(keyPair, "client-abc", "nonce-123", 1_700_000_000L)
        val claims = JSONObject(String(PlexEd25519.base64UrlDecode(jwt.split(".")[1]), Charsets.UTF_8))
        assertEquals(PlexDeviceAssertionJwt.DEFAULT_SCOPE, claims.getString("scope"))
        assertEquals(1_700_000_000L + 5 * 60L, claims.getLong("exp"))
    }

    @Test
    fun `a caller-supplied scope overrides DEFAULT_SCOPE`() {
        val jwt = PlexDeviceAssertionJwt.build(keyPair, "client-abc", "nonce-123", 1_700_000_000L, scope = "username")
        val claims = JSONObject(String(PlexEd25519.base64UrlDecode(jwt.split(".")[1]), Charsets.UTF_8))
        assertEquals("username", claims.getString("scope"))
    }

    @Test
    fun `the signature verifies against this keypair's own public key`() {
        val jwt = PlexDeviceAssertionJwt.build(keyPair, "client-abc", "nonce-123", 1_700_000_000L)
        val parts = jwt.split(".")
        val signingInput = "${parts[0]}.${parts[1]}"
        val signature = PlexEd25519.base64UrlDecode(parts[2])

        val verified = PlexEd25519.verify(keyPair.publicKeyBytes, signingInput.toByteArray(Charsets.UTF_8), signature)

        assertTrue("a genuine signature over the exact signing input must verify", verified)
    }

    @Test
    fun `the signature does NOT verify against a different keypair's public key`() {
        val jwt = PlexDeviceAssertionJwt.build(keyPair, "client-abc", "nonce-123", 1_700_000_000L)
        val parts = jwt.split(".")
        val signingInput = "${parts[0]}.${parts[1]}"
        val signature = PlexEd25519.base64UrlDecode(parts[2])
        val otherKeyPair = PlexEd25519.generate()

        val verified = PlexEd25519.verify(otherKeyPair.publicKeyBytes, signingInput.toByteArray(Charsets.UTF_8), signature)

        assertFalse("a signature must never verify against an unrelated public key", verified)
    }

    @Test
    fun `the signature does NOT verify if the claims were tampered with after signing`() {
        val jwt = PlexDeviceAssertionJwt.build(keyPair, "client-abc", "nonce-123", 1_700_000_000L)
        val parts = jwt.split(".")
        val tamperedClaims = PlexEd25519.base64Url("""{"iss":"attacker","aud":"plex.tv","nonce":"nonce-123","iat":1700000000}""".toByteArray(Charsets.UTF_8))
        val tamperedSigningInput = "${parts[0]}.$tamperedClaims"
        val signature = PlexEd25519.base64UrlDecode(parts[2])

        val verified = PlexEd25519.verify(keyPair.publicKeyBytes, tamperedSigningInput.toByteArray(Charsets.UTF_8), signature)

        assertFalse("a signature computed over the ORIGINAL claims must not verify a tampered signing input", verified)
    }
}
