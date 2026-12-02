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

package com.voxmachinaaudio.player.network.trust

import java.security.MessageDigest
import java.security.cert.X509Certificate

/**
 * Computes the SPKI-SHA256 fingerprint of a leaf certificate — the primitive
 * both halves of the trust ladder are built on: [TlsTrustLadder]
 * compares a live handshake's leaf against a recorded pin; the
 * enroll dialog uses the SAME computation to show a human-legible fingerprint
 * for explicit first-contact accept.
 *
 * **SPKI, not the whole DER certificate.** Hashing `certificate.publicKey.encoded`
 * (the X.509 SubjectPublicKeyInfo structure) rather than
 * `certificate.encoded` (the full certificate, signature included) means a
 * server that re-issues an otherwise-identical certificate with a new
 * `notBefore`/`notAfter` window but the SAME key pair — a routine renewal —
 * does not spuriously trip a pin mismatch. This is the standard
 * `pin-sha256` construction (RFC 7469 §2.4), the same one HTTP Public Key
 * Pinning and most TOFU implementations use.
 *
 * **Leaf only, never the chain ("leaf, not chain — the leaf IS the
 * chain for self-signed").** Callers pass `chain[0]` — the peer's own
 * certificate — never an intermediate or root. A self-signed certificate's
 * chain array has exactly one entry, so "leaf" and "the whole chain" are the
 * same certificate in the case this ladder exists for; the distinction only
 * matters once a future lane's TOFU target presents a longer chain, and
 * "leaf" is the unambiguous, forward-compatible answer.
 *
 * **Fingerprints are not credentials.** A SPKI-SHA256 hash is a
 * one-way digest of a PUBLIC key; it carries no secret material and is
 * routinely surfaced to end users (browser "certificate fingerprint" UIs,
 * SSH `known_hosts` host-key hashes) for exactly this kind of explicit-trust
 * decision. It may appear in logs, exception messages, and future enroll/
 * settings UI without violating the credential-secrecy discipline — that
 * invariant governs auth tokens/passwords/salts, not public-key digests.
 */
internal object TlsFingerprint {

    /**
     * Returns the leaf certificate's SPKI-SHA256 as uppercase colon-separated
     * hex (`AA:BB:CC:...`) — the conventional human-legible fingerprint
     * display form (browser certificate-detail panes; the SSH
     * `known_hosts`-style presentation). Callers that need a different
     * serialization (e.g. a compact form for the
     * [com.voxmachinaaudio.player.data.db.TlsPinEntity.spkiSha256]
     * column) may reformat this string; the underlying 32-byte digest is
     * what actually carries the trust decision, not this particular
     * rendering.
     *
     * **Manual cross-check (`openssl x509
     * -fingerprint` hashes the WHOLE DER certificate, signature included,
     * NOT the SPKI this method computes, and is the wrong command to verify
     * this value against.)** The correct command to reproduce this exact
     * digest against a PEM certificate file is:
     * `openssl x509 -pubkey -noout -in cert.pem | openssl pkey -pubin -outform der | openssl dgst -sha256`
     * — extract the SubjectPublicKeyInfo, re-DER-encode it, then hash that.
     */
    fun spkiSha256(certificate: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(certificate.publicKey.encoded)
        return digest.joinToString(":") { byte -> "%02X".format(byte) }
    }
}
