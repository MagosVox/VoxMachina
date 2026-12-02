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

import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSession

/**
 * Hostname verifier for the TLS trust ladder.
 *
 * **Why this exists — [TlsTrustLadder] alone is not sufficient.** OkHttp's
 * TLS pipeline runs certificate-chain trust ([javax.net.ssl.X509TrustManager.checkServerTrusted],
 * what [TlsTrustLadder] answers) and hostname verification
 * ([HostnameVerifier.verify]) as two SEPARATE steps — the default
 * [HostnameVerifier] runs AFTER the handshake completes, checking the
 * negotiated session's peer certificate's Subject Alternative Names against
 * the requested hostname. A homelab self-signed certificate very often has
 * NO SAN entry for the hostname or raw IP a user actually enrolled with
 * (the dominant self-signed shape observed in the field) — [TlsTrustLadder]
 * accepting the CHAIN via a TOFU pin match (rung 2) does nothing to satisfy
 * this separate check, so an otherwise-correct TOFU accept would still fail
 * the overall connection with an untyped [javax.net.ssl.SSLPeerUnverifiedException]
 * the moment the pin matches but the SAN doesn't. This class is the
 * hostname-verification half of the SAME trust decision [TlsTrustLadder]
 * makes for the certificate-chain half.
 *
 * **The pin IS the identity, for a TOFU endpoint (RFC 7469 spirit).** Once a
 * caller has cryptographically proven "this handshake presents the exact
 * key pair I recorded on first contact" (a TOFU pin match), the hostname the
 * certificate CLAIMS to be for is no longer the thing establishing identity
 * — the pinned public key is. This mirrors HTTP Public Key Pinning's own
 * posture (RFC 7469): once a pin is established, the pin — not the CA
 * chain's naming — is the trust anchor. This verifier therefore accepts a
 * TOFU-pinned, SAN-mismatched endpoint exactly as [TlsTrustLadder] already
 * accepts its chain.
 *
 * **Scope — consulted only on delegate failure, same `(host, port)` key
 * [TlsTrustLadder] uses.** [delegate] is consulted FIRST and ALWAYS wins if
 * it succeeds; only then does this class consult [TlsTrustLadderRegistry]. A
 * host/port with no registry entry, or an entry with no recorded pin, is
 * refused exactly as the delegate alone would refuse it (`false`) — no
 * widening beyond what [TlsTrustLadder]'s own rung 2 already grants.
 *
 * **[delegate]'s default is [HttpsURLConnection.getDefaultHostnameVerifier],
 * NOT OkHttp's own `OkHostnameVerifier` — a reachability constraint, not a
 * preference.** OkHttp's verifier
 * (`okhttp3.internal.tls.OkHostnameVerifier`) sits under its `internal`
 * package and is unreachable from this module; the JDK/Android platform
 * default is the closest reachable stand-in. The two are behaviourally
 * equivalent for the RFC 2818 common case (exact/wildcard DNS-name SAN
 * match) but are INDEPENDENT implementations — wildcard-depth and
 * IP-literal-SAN edge cases are not proven byte-identical between them.
 * Public-CA hosts therefore see the JDK/Android default's own verdict, not
 * necessarily byte-identical to "OkHttp with no custom verifier installed";
 * this class does not claim more than that.
 *
 * **`getDefaultHostnameVerifier()` is a PROCESS-WIDE STATIC — a standing
 * constraint, not resolved by this class.** Any dependency that calls
 * `HttpsURLConnection.setDefaultHostnameVerifier(...)` before `httpClient`'s
 * first lazy access changes what "delegate succeeds" means for EVERY host
 * this verifier is consulted for, silently. No such caller exists in this
 * repo today; a future dependency
 * audit must re-check this constraint before trusting the "identical to the
 * platform default" framing above.
 *
 * No branch here logs anything; [verify]'s return value alone
 * (accept/refuse) is the only observable effect.
 *
 * @param delegate the platform's default [HostnameVerifier] — see
 *   [HttpsURLConnection.getDefaultHostnameVerifier] for the production
 *   binding and its own KDoc paragraph above. Test callers may inject a
 *   fixture delegate directly.
 */
internal class TofuHostnameVerifier(
    private val delegate: HostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier(),
) : HostnameVerifier {

    override fun verify(hostname: String, session: SSLSession): Boolean {
        if (delegate.verify(hostname, session)) return true
        val entry = TlsTrustLadderRegistry.lookup(hostname, session.peerPort) ?: return false
        val pin = entry.pinSpkiSha256 ?: return false
        val leaf = session.peerCertificates.firstOrNull() as? X509Certificate ?: return false
        return TlsFingerprint.spkiSha256(leaf) == pin
    }
}
