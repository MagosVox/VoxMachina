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

package com.voxmachinaaudio.player.network.security

import com.voxmachinaaudio.player.network.util.EgressPolicy
import okhttp3.Interceptor
import okhttp3.Response
import java.net.ProtocolException

/**
 * OkHttp network interceptor that enforces the SSRF invariant across every HTTP hop
 * on all [okhttp3.OkHttpClient] instances derived from
 * [com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient].
 *
 * **Invariant:** Every HTTP/HTTPS request issued by any `OkHttpClient` derived from
 * `VoxNetworkModule.httpClient` — including redirect-resolved hops — passes through
 * [EgressPolicy.isAdmitted] at the network-interceptor layer before any HTTP request bytes are
 * exchanged with a target neither private-space-routable nor enrolled. A TCP three-way
 * handshake to a refused host may complete before refusal (OkHttp `addNetworkInterceptor`
 * fires after `ConnectInterceptor`); the guard ensures no application-layer data is
 * transmitted to or received from a refused host.
 *
 * **Redirect hops (WL-10):** all network entry points (description fetch, SOAP control, stream URI open)
 * must pass through the LAN-routability check before any I/O is issued. Inline call-site
 * guards cover only the originating request URL; this interceptor, registered as
 * `addNetworkInterceptor` on the base client, covers redirect targets too. OkHttp's
 * `RetryAndFollowUpInterceptor` resolves redirects before network interceptors fire, so this
 * interceptor executes on every resolved hop, not just the originating URL.
 *
 * **Admission** is
 * [EgressPolicy]'s two-sub-mechanism check — (a1) the private-space
 * connected-address test, OR (a2) a URL-authority match against an
 * enrolled server's `hostAuthority` (plain HTTP restricted to a private-space
 * connected address). Zero servers enrolled ⇒ a2 always returns `false`.
 *
 * **(a3) Plex cloud-rendezvous carve.**
 * [EgressPolicy.isAdmitted] has a THIRD sub-mechanism admitting exactly
 * `plex.tv` and `*.plex.direct` under narrow, named conditions (see that
 * object's own "(a3) Plex cloud-rendezvous admission" KDoc paragraph). This
 * class needs no code change to carry that exception — it treats
 * [EgressPolicy.isAdmitted] as "the ONLY canonical SSRF/egress surface"
 * (this KDoc's own line, below), so a3's narrowing lands entirely inside
 * that single owner. Zero Plex enrollments and no in-flight Plex enroll/PIN
 * flow ⇒ a3 is inert ⇒ this interceptor's admission decision is unchanged
 * for every host outside the (a3) family.
 *
 * **This is the ONLY canonical SSRF/egress surface** for `OkHttpClient`s derived from
 * `VoxNetworkModule.httpClient`. Inline [EgressPolicy.isAdmitted] calls at
 * originating-request call sites (`NetworkInputStream.open`, `DeviceDescriptionFetcher.fetch`,
 * `PlaybackService.fetchArtBytesOverHttp`) are retained as defense-in-depth, not as the
 * primary guard.
 *
 * **Refusal mechanism.**
 * Non-LAN requests are refused by THROWING [SyntheticSsrfRefusalException],
 * a typed [ProtocolException] subclass — never by fabricating a synthetic [Response]. A synthetic-response
 * shape (a manufactured 403 [Response] carrying an in-process request TAG,
 * [NetworkInputStream][com.voxmachinaaudio.player.network.stream.NetworkInputStream]'s
 * call sites reading it back via `response.request.tag(...)`) is DEAD IN PRODUCTION: this
 * interceptor is a NETWORK interceptor, and OkHttp's `BridgeInterceptor` — an APPLICATION
 * interceptor that unconditionally sits ABOVE every network interceptor in the chain —
 * rebuilds every response with `.request(networkRequest)`, its OWN request object, before the
 * response is ever seen by [NetworkInputStream]'s classifier
 * (`okhttp3.internal.http.BridgeInterceptor.intercept`, `.newBuilder().request(networkRequest)`).
 * `RetryAndFollowUpInterceptor` performs the identical `.request(request)` overwrite a second
 * time on the way back up. Both overwrites strip the tagged copy this interceptor built solely
 * for its own synthetic response — the lookup returns `null` on every real call path, so a
 * synthetic egress-guard refusal is silently reported as a genuine server auth rejection (the
 * exact FALSE auth fact `NetworkInputStream`'s own auth-retry-exclusion KDoc existed to
 * prevent). See [SyntheticSsrfRefusalException]'s own KDoc for why a THROWN typed exception —
 * verified retry-safe against OkHttp 5.3.0's `RetryAndFollowUpInterceptor` — closes this
 * without reintroducing a second forgeable carrier.
 *
 * **Non-HTTP URIs** (`content://`, `file://`, etc.) are passed through unmodified — OkHttp
 * does not route those schemes through network interceptors, but the `scheme` check here
 * provides an explicit safety margin in case of any future routing change.
 */
internal class SsrfGuardInterceptor : Interceptor {

    /**
     * Thrown in place of proceeding when [EgressPolicy.isAdmitted] refuses the connected
     * hop. A [ProtocolException]
     * subclass, not a plain [java.io.IOException]: OkHttp 5.3.0's
     * `okhttp3.internal.http.RetryAndFollowUpInterceptor.isRecoverable` treats
     * `ProtocolException` as terminal FIRST, before any other classification
     * (`if (e is ProtocolException) { return false }`) — the exact idiom OkHttp's OWN
     * `RetryAndFollowUpInterceptor` uses for its own non-retryable failures
     * (`ProtocolException("Too many follow-up requests: ...")`,
     * `ProtocolException("Received HTTP_PROXY_AUTH (407) code while not using proxy")`).
     * A plain [java.io.IOException] thrown here would instead fall to `isRecoverable`'s
     * final `return true` — RECOVERABLE — and `RetryAndFollowUpInterceptor.recover` would
     * retry against the call's NEXT route (if `RealCall.retryAfterFailure()` reports one)
     * before giving up: a bounded but real retry-storm risk for a multi-address DNS
     * answer, re-dialing a refused host once per resolved address rather than refusing on
     * first contact. `ProtocolException` closes that off structurally: `recover()` returns
     * `false` immediately, `RetryAndFollowUpInterceptor` rethrows this exception unmodified
     * on the FIRST refused hop, and it propagates through `BridgeInterceptor`/
     * `RetryAndFollowUpInterceptor`'s own `.request(...)` rebuilds untouched — `Exception.withSuppressed`
     * (OkHttp's own rethrow path) `addSuppressed`s onto the SAME instance and returns it,
     * never wrapping it in a different type, so `is SyntheticSsrfRefusalException` at every
     * catch site downstream sees this exact type, no bounded cause-chain walk required
     * (verified against the vendored `okhttp-android:5.3.0` sources — no wrap between this
     * throw and `Call.execute()`'s caller).
     */
    internal class SyntheticSsrfRefusalException(message: String) : ProtocolException(message)

    companion object {
        /** Refusal message carried by [SyntheticSsrfRefusalException] when a non-LAN host is refused. */
        const val REFUSAL_MESSAGE = "Blocked by Vox SSRF guard — host not LAN-routable"
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val scheme = request.url.scheme
        if (scheme == "http" || scheme == "https") {
            // (DNS TOCTOU): prefer the address OkHttp actually CONNECTED to
            // (chain.connection is non-null in a network interceptor once the
            // route is established). Re-resolving the hostname here would ask
            // DNS a second time — a hostile resolver can answer this check with
            // a LAN A-record while OkHttp connected elsewhere. Fall back to the
            // URL resolve only when no connection address is available
            // (fail-closed either way).
            val connectedAddress = chain.connection()?.route()?.socketAddress?.address
            val admitted = if (connectedAddress != null) {
                EgressPolicy.isAdmitted(request.url.toString(), connectedAddress)
            } else {
                EgressPolicy.isAdmitted(request.url.toString())
            }
            if (!admitted) {
                // Refuse — host outside trusted LAN address space (WL-10).
                // THROW, never
                // fabricate a Response — see SyntheticSsrfRefusalException's own KDoc
                // for why a thrown, typed ProtocolException is both the only carrier
                // that survives BridgeInterceptor/RetryAndFollowUpInterceptor's
                // `.request(...)` rebuilds and retry-safe against OkHttp 5.3.0.
                throw SyntheticSsrfRefusalException(REFUSAL_MESSAGE)
            }
        }
        return chain.proceed(request)
    }
}
