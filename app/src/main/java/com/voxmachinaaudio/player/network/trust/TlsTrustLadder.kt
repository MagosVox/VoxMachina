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

import androidx.annotation.VisibleForTesting
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * Per-host TLS trust ladder.
 * This is the FIRST custom [javax.net.ssl.TrustManager] anywhere in the Engine.
 *
 * **The four rungs:**
 * 1. System trust chain validates (public CA, incl. routine Let's Encrypt
 *    rotation) → accept silently, no pin recorded.
 * 2. System trust fails AND a TOFU pin exists for this `(host, port)`
 *    endpoint matching the leaf SPKI-SHA256 → accept.
 * 3. No pin (first contact) → typed refusal ([PinRequiredException]) — the
 *    enroll-dialog explicit-accept UI that turns this into a persisted pin
 *    lives elsewhere; this class only ever refuses or accepts, never
 *    prompts.
 * 4. Pin mismatch (cert changed) → typed refusal ([PinMismatchException]),
 *    NEVER a prompt — re-confirm lives in settings/enroll UI only.
 *
 * **Scope — enrolled-ENDPOINT-scoped, `(host, port)`.** Rungs 2–4 are consulted ONLY for a `(host, port)` pair
 * [TlsTrustLadderRegistry] has an entry for (an enrolled server, or — a
 * future wiring, not built yet — a host inside
 * [com.voxmachinaaudio.player.network.util.EgressPolicy]'s provisional-
 * enrollment window). **Port is part of the scope key, not just the host**
 * — a host-only key silently
 * collapsed two DISTINCT enrolled endpoints on the same box at different
 * ports (Subsonic `:4533` + Jellyfin `:8096`, the field-representative
 * homelab shape) into one, judging the second endpoint's handshake against
 * the FIRST endpoint's pin; see [TlsTrustLadderRegistry]'s own KDoc for the
 * full account. Any endpoint that fails system trust and is NOT in scope —
 * including a self-signed DLNA renderer, a non-enrolled Subsonic box, or any
 * `(host, port)` this registry has never heard of — rethrows the ORIGINAL
 * system-trust failure UNCHANGED: no typed refusal, no pin logic,
 * byte-identical to today's behaviour. With zero enrollments
 * [TlsTrustLadderRegistry] is always empty, so EVERY handshake on this
 * client either succeeds via rung 1 or fails via the SAME
 * [CertificateException] it would have thrown with no custom trust manager
 * installed at all.
 *
 * **`X509ExtendedTrustManager`, not the Android `X509TrustManagerExtensions`
 * reflection technique.** The
 * alternative is Android's `X509TrustManagerExtensions.checkServerTrusted(chain,
 * authType, host)` — a method OkHttp's Android platform code locates via
 * reflection on a custom trust manager, ANDROID-DEVICE-ONLY. This class uses
 * the standard JSSE `X509ExtendedTrustManager` (Java 7 / API 24+; this
 * project's `minSdk` is 29, comfortably above the floor) instead, because:
 * (a) it is portable — the JDK's own `SSLContext`/`SSLEngine` implementation
 * dispatches host-aware `checkServerTrusted(chain, authType, socket|engine)`
 * for ANY registered `X509ExtendedTrustManager`, on the plain JVM exactly as
 * on Android/Conscrypt, which is what lets the MockWebServer +
 * `okhttp-tls` `HandshakeCertificates` tests exercise the REAL host-aware
 * dispatch path in a plain JUnit test — the reflection-based Android-only
 * extension would never fire in that environment at all; (b) it is the
 * doctrinally simpler, standard mechanism, not a platform-specific
 * workaround this project would otherwise carry two trust-manager code
 * paths (Android reflection + a JVM-test-only fallback) to exercise the same
 * logic.
 *
 * No override here logs anything. The two typed refusal
 * exceptions carry ONLY the bare host string, port, and `serverId` — never a
 * certificate subject, issuer DN, or any other field of [chain](
 * "never log certificate subjects alongside anything
 * credential-bearing; fingerprints are not secrets and may surface" — this
 * class does not even carry the fingerprint into its own exception message,
 * a stricter posture than the minimum credential-secrecy rule requires, since the fingerprint
 * is more useful surfaced by a future UI reading [TlsTrustLadderRegistry]/
 * [com.voxmachinaaudio.player.data.db.TlsPinDao] directly than baked
 * into a log-reachable exception message).
 *
 * @param delegate the platform's default [X509TrustManager] (rung 1's system
 *   trust chain) — see [platformTrustManager] for the production binding.
 *   Test callers inject a fixture delegate directly (e.g. an
 *   `okhttp3.tls.HandshakeCertificates` client trust manager that trusts
 *   only a specific test certificate) without needing the real platform CA
 *   store.
 */
internal class TlsTrustLadder(
    private val delegate: X509TrustManager,
) : X509ExtendedTrustManager() {

    // -- Client-cert methods: no custom logic. mTLS (client certificates) is
    // out of scope for every lane — plain
    // delegation preserves whatever the platform/delegate would have done
    // with no wrapper installed at all.

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        delegate.checkClientTrusted(chain, authType)
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        delegate.checkClientTrusted(chain, authType)
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
        delegate.checkClientTrusted(chain, authType)
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers

    /**
     * The no-host fallback form. Defensive only — every registered
     * [X509ExtendedTrustManager] on this project's floor (plain JVM 7+ and
     * Android API 24+ alike) is dispatched via the socket/engine overrides
     * below, which DO carry a host; this override should never be reached in
     * practice. Rung 1 ONLY (no host means no way to consult
     * [TlsTrustLadderRegistry] — a `null` host is scope-out by construction,
     * same as [checkServerTrustedForHost]'s own null-host guard).
     */
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        checkServerTrustedForHost(chain, authType, host = null, port = null)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        checkServerTrustedForHost(chain, authType, peerHostOf(socket), peerPortOf(socket))
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
        checkServerTrustedForHost(chain, authType, engine?.peerHost, engine?.peerPort)
    }

    private fun peerHostOf(socket: Socket?): String? =
        (socket as? SSLSocket)?.handshakeSession?.peerHost ?: socket?.inetAddress?.hostName

    /** [java.net.Socket.getPort] — the connected peer port, always a concrete
     *  number once a socket is connected (alongside
     *  [peerHostOf] — see [TlsTrustLadderRegistry]'s own KDoc for why port is
     *  part of the scope key). */
    private fun peerPortOf(socket: Socket?): Int? = socket?.port?.takeIf { it > 0 }

    /**
     * The ladder itself, host/port as plain nullable primitives — factored
     * out of the three JSSE override shapes above so it is directly
     * unit-testable without constructing a real [Socket]/[SSLEngine].
     */
    @VisibleForTesting
    internal fun checkServerTrustedForHost(
        chain: Array<out X509Certificate>?,
        authType: String?,
        host: String?,
        port: Int?,
    ) {
        try {
            // Rung 1: system trust chain validates → accept silently, no
            // pin recorded, no scope lookup performed at all (a mismatched
            // or absent pin for this endpoint is irrelevant when the CHAIN
            // itself is already trusted — rung 1 is unconditional).
            delegate.checkServerTrusted(chain, authType)
            return
        } catch (systemTrustFailure: CertificateException) {
            if (chain.isNullOrEmpty() || host.isNullOrBlank() || port == null) throw systemTrustFailure
            val entry = TlsTrustLadderRegistry.lookup(host, port) ?: throw systemTrustFailure
            val leafSpki = TlsFingerprint.spkiSha256(chain[0])
            when (val pin = entry.pinSpkiSha256) {
                null -> throw PinRequiredException(host, port, entry.serverId)
                leafSpki -> return // rung 2: accept
                else -> throw PinMismatchException(host, port, entry.serverId)
            }
        }
    }

    /**
     * Rung 3 — no TOFU pin recorded yet for this enrolled host. Thrown on
     * FIRST CONTACT with a self-signed (or otherwise system-trust-failing)
     * enrolled host; the enroll dialog's explicit-accept catcher is the ONLY
     * lawful path that turns this into a prompt +
     * [TlsTrustLadderRegistry.recordOrConfirmPin] call (this class
     * itself never prompts).
     *
     * **Reachable only fail-closed.**
     * [TlsTrustLadderRegistry.registerEnrollment] is called UNCONDITIONALLY
     * for every Subsonic/Jellyfin enroll, but the pin WRITE
     * ([TlsTrustLadderRegistry.recordOrConfirmPin]) fires only when the caller
     * confirmed a self-signed fingerprint. A public-CA-enrolled host therefore
     * carries a `null`-pinned [TlsTrustLadderRegistry.Entry]: it passes rung 1
     * at enroll and on every normal handshake (the ladder is never consulted
     * past rung 1), but if its chain LATER fails system trust (expiry,
     * revocation, CA distrust, on-path interception) rung 1 throws, the
     * null-pin entry is found, and this exception fires. That is the correct
     * outcome — a public-CA host with a broken chain MUST be refused — and it
     * fails CLOSED: [PinRequiredException] extends [CertificateException], so
     * the handshake is rejected, never a retry loop or a silent accept. (The
     * refusal is classified generically rather than as a distinct trust fact
     * — a public-CA host has no pin to "re-confirm".) A
     * self-signed enrolled host always records its pin at enroll, so it
     * reaches rung 2 (accept) or rung 4 (mismatch), not rung 3. Plex is NEVER
     * registered with this registry at all (excluded from cold-start
     * rehydrate; the canonical per-address-shape rationale is the
     * Plex-exclusion comment at
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.runStartupOrphanSweep]'s
     * rehydrate call site), so its handshakes never reach rungs 2-4.
     * [TlsRefusalClassifier] has no `pinRequired()` classifier: this rung is reachable, but
     * no live caller classifies it and the [CertificateException] nature
     * already makes it a fail-closed refusal; a future caller wanting a
     * bespoke trust-fact message would restore a classifier.
     */
    class PinRequiredException(host: String, port: Int, val serverId: String) :
        CertificateException("No TOFU pin recorded yet for enrolled endpoint (host=$host, port=$port, serverId=$serverId)")

    /**
     * Rung 4 — the recorded TOFU pin no longer matches this handshake's leaf
     * certificate (the server's key material changed — a Docker container
     * recreate without a persistent cert volume, a genuine key rotation, or
     * — the case this pin exists to catch — a spoofed/rebound connection).
     * NEVER a prompt — re-confirm lives in settings/enroll UI only,
     * reached by explicit user action, not by this exception's propagation
     * path.
     */
    class PinMismatchException(host: String, port: Int, val serverId: String) :
        CertificateException("TLS certificate no longer matches the recorded TOFU pin (host=$host, port=$port, serverId=$serverId)")

    companion object {

        /**
         * Resolves the platform's default [X509TrustManager] — rung 1's
         * "system trust chain" (public CA store, incl. routine Let's Encrypt
         * rotation), the SAME trust manager OkHttp would use if no custom
         * [javax.net.ssl.SSLSocketFactory] were ever installed. Production
         * binding for [delegate]; test callers construct [TlsTrustLadder]
         * directly with a fixture delegate instead of calling this.
         */
        internal fun platformTrustManager(): X509TrustManager {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
        }

        /**
         * Builds the `(SSLSocketFactory, X509TrustManager)` pair
         * [com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient]
         * installs via `OkHttpClient.Builder.sslSocketFactory(SSLSocketFactory,
         * X509TrustManager)` — the ONE wiring site the guarded client uses
         *. [SSLContext] is
         * initialized with [platformTrustManager]'s output wrapped in a
         * [TlsTrustLadder] as the sole trust manager, so every TLS handshake
         * any client derived from `httpClient` performs is dispatched
         * through the ladder — the public-CA fast path (rung 1) is
         * UNCHANGED for every host, enrolled or not.
         */
        fun buildSslSocketFactory(): Pair<SSLSocketFactory, X509TrustManager> {
            val ladder = TlsTrustLadder(platformTrustManager())
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf(ladder), null)
            return sslContext.socketFactory to ladder
        }
    }
}
