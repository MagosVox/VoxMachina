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

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * One Plex device Ed25519 keypair. The device
 * identity Plex's own JWT-rotation lifecycle is built around: the PUBLIC
 * half ([publicKeyBytes]) rides the `POST /api/v2/pins` body as a JWK
 * ([PlexAccountApiClient.createPin]); the PRIVATE half ([privateKeySeed])
 * signs every subsequent device-assertion JWT ([PlexDeviceAssertionJwt.build])
 * for the lifetime of this install's Plex enrollment.
 *
 * **[kid] — per `python-plexapi`'s
 * `MyPlexJWTLogin._keyID`, cached reference `myplex.py` ~:2140-2145: SHA-256
 * hex digest of `privateKeySeed + publicKeyBytes` concatenated, in that
 * order, RAW bytes (never base64-encoded before hashing).**
 * This follows the reference's exact construction so a real
 * Plex server's own thumbprint verification (the reference's `verifyJWT`
 * checks `decodedJWT['thumbprint'] == self._keyID`) has a chance of matching
 * this lane's own `kid` once device-proved. Deterministic either way (never
 * random) — see [PlexEd25519.sha256Hex] for the primitive.
 *
 * **No secrets in strings.** [toString] never surfaces [privateKeySeed].
 */
data class PlexEd25519KeyPair(val privateKeySeed: ByteArray, val publicKeyBytes: ByteArray) {
    val kid: String get() = PlexEd25519.sha256Hex(privateKeySeed + publicKeyBytes)

    override fun toString(): String = "PlexEd25519KeyPair(kid=$kid, publicKeyBytes=<${publicKeyBytes.size} bytes>, privateKeySeed=<redacted>)"

    override fun equals(other: Any?): Boolean =
        other is PlexEd25519KeyPair && privateKeySeed.contentEquals(other.privateKeySeed) && publicKeyBytes.contentEquals(other.publicKeyBytes)

    override fun hashCode(): Int = privateKeySeed.contentHashCode() * 31 + publicKeyBytes.contentHashCode()
}

/**
 * Ed25519 primitive operations for the Plex device-assertion lifecycle — the
 * ONE site this lane calls into BouncyCastle's low-level API
 * (`org.bouncycastle.crypto.params`/`org.bouncycastle.crypto.signers`, not
 * the JCA `Signature`/`KeyPairGenerator` provider-registration surface —
 * simpler for a single fixed algorithm, no provider-registration ordering
 * concerns on older API levels). [sign]/[verify] operate on raw byte
 * strings — this class knows nothing about JWT/JWS framing, that composition
 * lives in [PlexDeviceAssertionJwt].
 */
internal object PlexEd25519 {

    /** Fresh keypair — [random] is injectable so a test can supply a seeded
     *  [SecureRandom] for reproducible fixtures; production callers rely on
     *  the default (a genuinely fresh device identity per enrollment). */
    fun generate(random: SecureRandom = SecureRandom()): PlexEd25519KeyPair {
        val priv = Ed25519PrivateKeyParameters(random)
        val pub = priv.generatePublicKey()
        return PlexEd25519KeyPair(priv.encoded, pub.encoded)
    }

    /** Reconstructs a keypair from its persisted raw bytes (both halves —
     *  [com.voxmachinaaudio.player.network.credential.PlexDeviceKeyStore]'s
     *  own round-trip). The public key is not re-derived from the private
     *  key here even though Ed25519 makes that possible — both halves are
     *  stored explicitly so this function stays a pure decode, never a
     *  second key-derivation call site alongside [generate]. */
    fun fromRawBytes(privateKeySeed: ByteArray, publicKeyBytes: ByteArray): PlexEd25519KeyPair =
        PlexEd25519KeyPair(privateKeySeed, publicKeyBytes)

    /** Raw Ed25519 signature over [message] with [privateKeySeed] — the
     *  32-byte seed form ([Ed25519PrivateKeyParameters.getEncoded]), never a
     *  PKCS8-wrapped key. */
    fun sign(privateKeySeed: ByteArray, message: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(privateKeySeed, 0))
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    /** Verifies [signature] over [message] against [publicKeyBytes] — a
     *  test-only operation in this codebase today (no production caller
     *  verifies its OWN signature; Plex's server does that). Exists so a
     *  unit test can prove [sign]'s output is a genuine, verifiable Ed25519
     *  signature over the exact signing input, not merely "some bytes". */
    fun verify(publicKeyBytes: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(publicKeyBytes, 0))
        verifier.update(message, 0, message.size)
        return verifier.verifySignature(signature)
    }

    /** RFC 4648 §5 base64url, UNPADDED — the JWS/JWK encoding both
     *  [PlexDeviceAssertionJwt] and [PlexAccountApiClient.createPin]'s own
     *  JWK-`x` field require. */
    fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** Inverse of [base64Url]. */
    fun base64UrlDecode(value: String): ByteArray = Base64.getUrlDecoder().decode(value)

    /** Lowercase hex-encoded SHA-256 digest of [bytes] — [PlexEd25519KeyPair.kid]'s
     *  own primitive, sourced from `MyPlexJWTLogin._keyID`
     *  (`hashlib.sha256(...).hexdigest()`, Python's own lowercase-hex
     *  convention). */
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
