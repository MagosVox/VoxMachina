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
import com.voxmachinaaudio.player.network.util.EgressPolicy
import com.voxmachinaaudio.player.network.util.isRefusalOnlyClass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Enrollment-scoped TLS first-contact fingerprint capture (trust ladder rung 3). The glass-to-pin
 * seam: [TlsTrustLadder.PinRequiredException] dies
 * inside the OkHttp handshake callback with no path to the leaf certificate a
 * UI could ever show. This class performs an INDEPENDENT, short-lived
 * handshake outside the guarded client entirely, purely to answer two
 * questions: "would this endpoint's chain validate against the system trust
 * store on its own?" and, if not, "what is its leaf's SPKI-SHA256?"
 *
 * **SOLE LAWFUL CALLER: [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]**
 * (the `enroll` first-contact translation — both the Subsonic and Jellyfin
 * lane bodies it dispatches to — and `reConfirmPin`'s rung-4 re-confirm). No
 * other production caller may invoke this — see `TlsFirstContactInspectorSourceGrepTest` for the enforcement
 * grep. This is a deliberate widening of scope from the standing "never
 * accept an unpinned chain" discipline every other custom trust primitive in
 * this package upholds ([TlsTrustLadder], [TofuHostnameVerifier]) — the
 * widening is safe ONLY because (a) it is used exclusively at
 * enrollment/re-confirm time, an explicit user-initiated action, never on a
 * playback/browse hot path; (b) the accepted chain is NEVER trusted
 * for any data exchange — no HTTP request, no byte of application data, ever
 * rides either socket this class opens; both are closed the instant their
 * own handshake completes (or fails); and (c) the caller still requires an
 * explicit human accept of the resulting fingerprint before anything is
 * persisted (this class itself never writes [TlsTrustLadderRegistry]/
 * [com.voxmachinaaudio.player.data.db.TlsPinDao]).
 *
 * No branch here logs anything. [TlsFingerprint.spkiSha256]'s own
 * KDoc already establishes that an SPKI-SHA256 digest is not credential
 * material and may be surfaced.
 */
internal object TlsFirstContactInspector {

    /** Bounded per-socket connect timeout — [CONNECT_TIMEOUT_MS] applies to
     *  [Socket.connect]; the subsequent TLS handshake is separately bounded
     *  by [HANDSHAKE_TIMEOUT_MS] via [SSLSocket.setSoTimeout]. An overall
     *  [OVERALL_TIMEOUT_MS] wraps both phases together as a belt-and-braces
     *  ceiling — [inspect] never blocks the caller (the enroll dialog, or a
     *  settings re-confirm tap) past this window regardless of how the two
     *  phases individually behave. */
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val HANDSHAKE_TIMEOUT_MS = 5_000
    private const val OVERALL_TIMEOUT_MS = 15_000L

    /** [inspect]'s typed verdict. */
    sealed interface Result {
        /**
         * The system trust store validates this endpoint's CHAIN — no TOFU
         * pin is needed, [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]
         * should treat this exactly as an ordinary (non-first-contact)
         * outcome and NOT surface a fingerprint-accept prompt. Reached when
         * the negotiate ladder's own swallowed failure ("dies
         * untranslated" symptom — see [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
         * own KDoc for the traced shape) was, on independent re-probe, NOT
         * a chain-trust failure (a transient blip that cleared, or a non-TLS
         * failure this class's own phase-1 handshake happens not to
         * reproduce).
         *
         * **CHAIN TRUST ONLY — narrower than what the guarded client
         * validates.** [attemptHandshake] installs
         * a bare [X509TrustManager] with no
         * `SSLParameters.setEndpointIdentificationAlgorithm` and no
         * `HostnameVerifier`, so this verdict says nothing about whether the
         * certificate's identity MATCHES the host being probed. The real
         * guarded client ([com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient])
         * additionally runs [TofuHostnameVerifier] post-handshake — a
         * chain-trusted certificate presented for the WRONG hostname passes
         * this probe yet still fails the guarded client's own verification.
         * Named residual: that chain-trusted-but-hostname-mismatch endpoint
         * therefore collapses to the caller's generic ops-failure path
         * (`Exhausted`/`Unreachable` copy — the address could not be signed
         * into), never a false fingerprint-accept prompt and never a false
         * enrollment; the residual costs precision of the error message, not
         * safety. Adding hostname verification here would require a
         * dependency on `okhttp3.internal.*` hostname matching — refused;
         * this KDoc's named residual is the lawful shape.
         */
        data object SystemTrusted : Result

        /** System trust failed for this endpoint; [spkiSha256] is the live
         *  leaf's fingerprint, in [TlsFingerprint.spkiSha256]'s own display
         *  form, ready for the enroll/re-confirm UI to show for explicit
         *  accept. */
        data class SelfSigned(val spkiSha256: String) : Result

        /** Connect/handshake failed for a reason OTHER than an untrusted
         *  chain — timeout, connection refused, DNS failure, a non-TLS
         *  protocol mismatch, or the overall bounded window expiring. Never
         *  reclassified as [SelfSigned] — an ops failure must never be
         *  mistaken for "needs a TOFU accept". */
        data object OpsFailure : Result
    }

    /**
     * Performs the two-phase capture against [host]/[port] (bare host, live
     * peer port — the same `(host, port)` shape [TlsTrustLadderRegistry] and
     * [TlsTrustLadder] key on). Runs off the calling coroutine's own
     * dispatcher (blocking JSSE calls, moved to [Dispatchers.IO]); safe to
     * call from a Compose-driven `coroutineScope.launch` exactly as every
     * other facade suspend function in this call chain.
     */
    suspend fun inspect(host: String, port: Int): Result =
        withTimeoutOrNull(OVERALL_TIMEOUT_MS) {
            withContext(Dispatchers.IO) { inspectBlocking(host, port) }
        } ?: Result.OpsFailure

    /** Bounded cause-chain walk for a [CertificateException] — see
     *  [inspectBlocking]'s own call-site comment for why the immediate
     *  exception type is insufficient. Mirrors [TlsRefusalClassifier]'s own
     *  bounded-walk discipline (a separate, smaller helper rather than a
     *  shared one — this predicate's shape, "is any ancestor of this type",
     *  is simpler than that classifier's own typed-instance return). */
    private fun causeChainHasCertificateException(error: Throwable?): Boolean {
        var current = error
        var depth = 0
        while (current != null && depth < 12) {
            if (current is CertificateException) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun inspectBlocking(host: String, port: Int): Result {
        // Phase 1 — does the PLATFORM's own trust store already accept this
        // chain? (mirrors TlsTrustLadder rung 1's own delegate). A success
        // here means the caller's negotiate-ladder failure had some OTHER
        // cause than trust — never reclassify it as self-signed.
        val systemAttempt = runCatching { attemptHandshake(host, port, TlsTrustLadder.platformTrustManager()) }
        if (systemAttempt.isSuccess) return Result.SystemTrusted
        if (!causeChainHasCertificateException(systemAttempt.exceptionOrNull())) {
            // Connect refused/timeout/protocol failure at the system-trust
            // attempt itself — an ops failure, not a trust verdict. JSSE
            // wraps a trust-manager-thrown CertificateException in an
            // SSLHandshakeException (never rethrows it bare), so the
            // immediate exception type is never CertificateException itself
            // for a genuine trust failure — the cause chain must be walked
            // (same discipline TlsRefusalClassifier's own KDoc documents for
            // the identical JSSE wrapping behaviour).
            return Result.OpsFailure
        }

        // Phase 2 — a SEPARATE, freshly-connected socket, with a trust
        // manager that accepts (and records) the leaf WITHOUT trusting it
        // for any data exchange. Closed the instant the handshake completes
        // or fails; no HTTP request is ever issued over it.
        val capture = CapturingTrustManager()
        val capturedAttempt = runCatching { attemptHandshake(host, port, capture) }
        if (capturedAttempt.isFailure) return Result.OpsFailure
        val leaf = capture.leaf ?: return Result.OpsFailure
        return Result.SelfSigned(TlsFingerprint.spkiSha256(leaf))
    }

    /**
     * One short handshake against `(host, port)` using [trustManager] as the
     * SOLE trust manager, then closes the socket immediately — the whole
     * point of this function's existence is that nothing besides the
     * handshake itself ever happens on either socket [inspectBlocking]
     * opens.
     */
    /**
     * The raw first-contact socket's EgressPolicy
     * admission step, extracted
     * so it can be driven DIRECTLY against a non-loopback host
     * in test — every socket-dialing test reaches the inspector over
     * `127.0.0.1`, admitted at the a1 loopback shortcut BEFORE this a2/window/
     * port-elision logic is even consulted, so a regression here (a
     * reintroduced literal `":443"`, a scheme typo, or the gate removed) would
     * pass every green socket test. This function has no socket I/O of its own
     * and returns the SAME resolved [InetAddress] [attemptHandshake] then
     * dials, so a test can exercise the gate with no listener.
     *
     * This is the one raw java.net.Socket in the enrollment path — it rides
     * entirely outside OkHttp and therefore outside SsrfGuardInterceptor, so
     * without this check it is an unguarded SSRF mouth to a user-typed host. We
     * resolve the address ourselves and admit against THAT exact address (the
     * two-arg a2 path), then the caller dials the SAME resolved
     * [InetSocketAddress] we checked — never a re-resolved host string — so no
     * DNS-TOCTOU window opens between the admission decision and the connect.
     * This no-TOCTOU property is PER-leg, not per-[inspect]: [inspectBlocking]
     * calls [attemptHandshake] TWICE (phase-1 platform-trust, phase-2 capture),
     * and each leg runs its OWN [InetAddress.getByName] + gate ([EgressPolicy.isAdmitted]
     * + [com.voxmachinaaudio.player.network.util.isRefusalOnlyClass]) + dial,
     * so both legs are independently guarded before their own connect. The
     * cross-phase double-resolve remains; a reader must not over-read the
     * single-resolve property as spanning a whole [inspect] call — it holds
     * within each leg, which is where the dial actually happens.
     * The admission URL elides a default :443 via
     * [EgressPolicy.schemeDefaultPortElided] (which shares the default-port
     * rule via [EgressPolicy.defaultPortFor]) so its canonical authority
     * equals the enrolled/provisional-window key — a literal `:443` spelling
     * would canonicalize to a DIFFERENT authority and miss the match. A refusal
     * throws [EgressAdmissionRefusedException], which is NOT a
     * CertificateException, so [inspectBlocking]'s runCatching sites map it to
     * [Result.OpsFailure] (never reclassified as SelfSigned — a refused dial is
     * an ops failure, not a trust verdict). The legitimate self-signed remote
     * host is admitted because ServerEnrollmentFacade.maybeTlsFirstContact
     * opens a fresh per-authority
     * EgressPolicy.withProvisionalEnrollmentAdmission window around this
     * inspect() call, and reConfirmPin's enrolled row is admitted by the a2
     * oracle directly (no window).
     *
     * **Scoped
     * refusal-only-class defense-in-depth.** [EgressPolicy.isAdmitted]'s a2
     * HTTPS branch admits an ENROLLED host WITHOUT re-checking the connected
     * address's IP class (a deliberate, test-pinned contract — see that
     * method's own comment). Every OTHER caller of that branch routes its real
     * request through the guarded OkHttp client, whose
     * [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]
     * re-checks the connected address post-handshake. THIS raw
     * [java.net.Socket] has no such downstream re-check, so an enrolled host
     * that DNS-rebound to a refusal-only class (multicast / link-local /
     * any-local) would otherwise be dialed here. We therefore refuse those
     * classes structurally on the RESOLVED address via
     * [com.voxmachinaaudio.player.network.util.isRefusalOnlyClass] — the
     * single-owner predicate, not a fourth hand-rolled copy — even when
     * [EgressPolicy.isAdmitted] returned `true` via enrollment. Loopback
     * (127.0.0.1) is NOT a refusal-only class and stays permitted; a public
     * remote is not refused by THIS check (its admission is decided by
     * [EgressPolicy.isAdmitted] exactly as before). Scoped to this raw-socket
     * path ONLY — the OkHttp-backed callers' admissions are untouched.
     */
    @VisibleForTesting
    internal fun resolveAdmittedAddressOrThrow(host: String, port: Int): InetAddress {
        val resolved = InetAddress.getByName(host)
        val admissionUrl = EgressPolicy.schemeDefaultPortElided("https", host, port)
        if (!EgressPolicy.isAdmitted(admissionUrl, resolved)) {
            throw EgressAdmissionRefusedException(host, port)
        }
        // Raw-socket-scoped defense-in-depth:
        // refuse a refusal-only class even if enrollment admitted it, because
        // this path has no downstream SsrfGuardInterceptor re-check (see KDoc).
        if (isRefusalOnlyClass(resolved)) {
            throw EgressAdmissionRefusedException(host, port)
        }
        return resolved
    }

    /**
     * The production default connector — the SINGLE definition both the
     * [rawSocketConnector] initializer and [resetRawSocketConnectorForTest]
     * reference, so a test that resets the seam restores exactly the shipping
     * behaviour (single owner, no drift between the two). Opens a [Socket] and
     * connects it to the already-resolved peer within [CONNECT_TIMEOUT_MS],
     * closing it if the connect itself throws (preserving [attemptHandshake]'s
     * prior leak-safety). Declared before [rawSocketConnector] so the var's
     * initializer can reference it (object properties initialize in source order).
     */
    private val defaultRawSocketConnector: (InetAddress, Int) -> Socket = { address, connectPort ->
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(address, connectPort), CONNECT_TIMEOUT_MS)
            socket
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    /**
     * The raw-socket CONNECT step,
     * behind a seam so a test can WITNESS that a refused admission dials
     * nothing. The production default ([defaultRawSocketConnector]) opens a
     * [Socket] and connects it to the already-resolved peer within
     * [CONNECT_TIMEOUT_MS] (closing it if the connect itself throws, preserving
     * [attemptHandshake]'s prior leak-safety).
     *
     * Why a seam and not a timing assertion: every OTHER socket-dialing test
     * reaches the inspector over `127.0.0.1`, admitted at [EgressPolicy]'s a1
     * loopback shortcut BEFORE [resolveAdmittedAddressOrThrow]'s gate is
     * consulted — so stripping the gate call from [attemptHandshake] would leave
     * those tests green. A test that drives the REAL [inspect] path against a
     * non-loopback, unenrolled host installs a recording connector here: with
     * the gate present the connector is NEVER reached (the admission throws
     * first); were the gate stripped, [attemptHandshake] would reach this
     * connector, and the test's dial-count assertion goes RED. Behaviourally
     * equivalent to an inline `Socket().connect(...)` for production.
     * A test that overrides this seam restores it via
     * [resetRawSocketConnectorForTest] rather than hand-restoring.
     */
    @VisibleForTesting
    internal var rawSocketConnector: (InetAddress, Int) -> Socket = defaultRawSocketConnector

    /**
     * Test-only teardown for the [rawSocketConnector] seam — mirrors
     * [EgressPolicy.resetForTest]'s idiom for this process-wide `object`
     * singleton. A test that overrode the connector need not hand-restore it in
     * a `finally`; a central reset in `@After` restores the production default
     * ([defaultRawSocketConnector]) even when an assertion fails mid-test, so a
     * forgotten restore cannot leak the override across tests.
     */
    @VisibleForTesting
    internal fun resetRawSocketConnectorForTest() {
        rawSocketConnector = defaultRawSocketConnector
    }

    private fun attemptHandshake(host: String, port: Int, trustManager: X509TrustManager) {
        // Admit (and resolve) before dialing — see
        // [resolveAdmittedAddressOrThrow]'s own KDoc for the full SSRF/DNS-TOCTOU
        // rationale. We dial the SAME address it checked, never a re-resolved host.
        val resolved = resolveAdmittedAddressOrThrow(host, port)
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), null)
        val raw = rawSocketConnector(resolved, port)
        try {
            val ssl = sslContext.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            try {
                ssl.soTimeout = HANDSHAKE_TIMEOUT_MS
                ssl.startHandshake()
            } finally {
                // Handshake complete (or thrown) — close immediately. autoClose=true
                // above means this also closes `raw`; no app data is ever
                // written/read over either socket, success or failure.
                runCatching { ssl.close() }
            }
        } finally {
            if (!raw.isClosed) runCatching { raw.close() }
        }
    }

    /**
     * Accepts any chain (so the handshake can complete) and records the
     * leaf — never installed anywhere but a single [attemptHandshake] call's
     * throwaway [SSLContext], never on [com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient]
     * or any other shared client. This is the deliberate, narrowly-scoped
     * widening this class's own KDoc documents.
     */
    private class CapturingTrustManager : X509TrustManager {
        var leaf: X509Certificate? = null
            private set

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            leaf = chain?.firstOrNull()
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    /**
     * Thrown by [attemptHandshake] when [EgressPolicy]
     * refuses the raw first-contact socket before it can dial. Never surfaced
     * as a distinct verdict: [inspectBlocking]'s runCatching sites map it to
     * [Result.OpsFailure] exactly like any other pre-handshake failure, and
     * because it is NOT a [CertificateException] the phase-1 path's
     * [causeChainHasCertificateException] walk returns `false`, so the
     * classification is a clean ops failure rather than a spurious self-signed
     * verdict.
     *
     * `internal` + [VisibleForTesting] so [resolveAdmittedAddressOrThrow]'s
     * refuse-before-dial contract can be asserted by type in test;
     * never constructed or caught outside this class in
     * production.
     */
    @VisibleForTesting
    internal class EgressAdmissionRefusedException(host: String, port: Int) :
        java.io.IOException("first-contact socket refused by egress policy: $host:$port")

    /** Test-only accessor for [CONNECT_TIMEOUT_MS]/friends' magnitude —
     *  no test double is injected here (the class deliberately performs real
     *  socket I/O against a test's own MockWebServer/`HandshakeCertificates`
     *  fixture, per [TlsTrustLadder]'s own class KDoc rationale for using a
     *  portable [X509TrustManager] instead of a reflection-based Android-only
     *  extension — the same portability argument applies here). */
    @VisibleForTesting
    internal fun overallTimeoutMsForTest(): Long = OVERALL_TIMEOUT_MS
}
