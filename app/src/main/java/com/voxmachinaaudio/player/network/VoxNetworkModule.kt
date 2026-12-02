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

package com.voxmachinaaudio.player.network

import android.content.Context
import com.voxmachinaaudio.player.BuildConfig
import com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade
import com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor
import com.voxmachinaaudio.player.network.trust.TlsTrustLadder
import com.voxmachinaaudio.player.network.trust.TofuHostnameVerifier
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * App-scoped singleton [OkHttpClient] for all Vox network operations.
 *
 * **Shared pool rationale:**
 * A single `ConnectionPool` is shared across all consumers (device
 * description fetcher, SOAP client, stream client). This
 * allows TLS session reuse and connection reuse across concurrent requests to
 * the same NAS host — a material latency saving on LAN-speed connections where
 * TCP handshake cost is non-trivial relative to DLNA request sizes.
 *
 * **Timeout defaults:**
 * - Connect: 5 s — LAN-oriented; fast hosts respond well within this window.
 * - Read: 10 s — covers larger DIDL-Lite Browse responses from busy servers.
 * - Write: 5 s — SOAP envelopes are small; 5 s is generous for LAN writes.
 *
 * **Derived clients:**
 * Use [descriptionClient] for device description fetching (5-second read timeout).
 * Do not construct ad-hoc derived clients at call sites.
 *
 * **Streaming client:**
 * [streamingClient] is the derived client for HTTP audio stream ingestion.
 * Uses a 30-second read timeout appropriate
 * for streaming bodies. Shares the parent's [ConnectionPool] for the two-connection
 * stream+download model.
 *
 * **User-Agent:**
 * All three clients inject `User-Agent: VoxMachinaSecundus/<versionName>` via a
 * shared interceptor. The header is injected at the base client level so all
 * derived clients inherit it automatically. UPnP device description, SOAP control,
 * and streaming requests all carry the same User-Agent string.
 *
 * **Logging:**
 * [RedactingHttpLogger] is added only when [BuildConfig.DEBUG] is true.
 * Release builds emit no HTTP logging at all.
 * It replaces the stock `HttpLoggingInterceptor(BASIC)`, which
 * logged full request URLs with no query-param redaction — a live hazard
 * once [com.voxmachinaaudio.player.network.credential.CredentialProvider.decorateUrl]
 * starts carrying Subsonic/OpenSubsonic auth as URL query
 * parameters. [RedactingHttpLogger] never logs header values (preserving
 * the pre-existing posture) and redacts the VALUE of any known
 * auth-carrying query parameter while preserving its NAME. See that
 * class's own KDoc for the full rationale and the redacted param set.
 */
internal object VoxNetworkModule {

    /**
     * Shared `User-Agent` header value injected into all OkHttp requests.
     *
     * Format: `VoxMachinaSecundus/<versionName>`. Visible in UPnP server access logs
     * and useful for server-side diagnostics. The version name is the Play Store
     * `versionName` string from [BuildConfig].
     */
    internal val USER_AGENT: String = "VoxMachinaSecundus/${BuildConfig.VERSION_NAME}"

    /**
     * Shared LAN-oriented [OkHttpClient] instance.
     *
     * **SSRF-guard invariant:** Every HTTP/HTTPS request issued by any client derived from this base
     * — including redirect-resolved hops — passes through
     * [com.voxmachinaaudio.player.network.util.EgressPolicy.isAdmitted] at the
     * network-interceptor layer via [SsrfGuardInterceptor]. This registration uses [OkHttpClient.Builder.addNetworkInterceptor]
     * so that OkHttp's `RetryAndFollowUpInterceptor` resolves redirects before the guard fires,
     * ensuring per-hop coverage on every 301/302/303/307/308 redirect class including HTTP↔HTTPS
     * cross-protocol redirects. All derived clients ([descriptionClient], [streamingClient]) and
     * direct users of this base ([com.voxmachinaaudio.player.network.content.ContentDirectoryClient])
     * inherit the guard automatically via [OkHttpClient.newBuilder].
     *
     * **Not LAN-only.**
     * [SsrfGuardInterceptor] now admits a request when EITHER (a1) the connected
     * address is private-space-routable (the original, unchanged LAN-trust
     * check) OR (a2) the request's URL authority matches an enrolled
     * native-tongue server's `hostAuthority` (plain HTTP restricted to a
     * private-space connected address; enrolled-remote implies HTTPS). Zero
     * servers enrolled ⇒ a2 always refuses ⇒ every derived client's admission
     * behaviour is byte-identical to the LAN-only posture. See
     * [com.voxmachinaaudio.player.network.util.EgressPolicy]'s own KDoc
     * for the full two-sub-mechanism design.
     *
     * **TLS trust ladder.** The base
     * client's [SSLSocketFactory][javax.net.ssl.SSLSocketFactory]/
     * [X509TrustManager][javax.net.ssl.X509TrustManager] pair is
     * [TlsTrustLadder.buildSslSocketFactory] — every TLS handshake any
     * derived client performs (including [descriptionClient]/
     * [streamingClient]/[downloadClient] and the Coil `artClient` built off
     * this ancestry in `VoxMachinaApplication`) now runs through the ladder rather
     * than the JDK/Android default `SSLSocketFactory`. The public-CA fast
     * path (rung 1: system trust validates → accept, exactly as with no
     * custom trust manager installed) is UNCHANGED for every host; TOFU
     * logic (rungs 2–4) is consulted ONLY for a host
     * [com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry]
     * has an entry for — empty (no production writer exists yet),
     * so every handshake on every host is byte-identical to today's
     * behaviour end to end. See [TlsTrustLadder]'s own KDoc for the
     * full four-rung account and the scope discipline.
     *
     * **TOFU hostname verifier.** [TlsTrustLadder]
     * alone answers the certificate-CHAIN trust question; OkHttp's separate,
     * post-handshake [HostnameVerifier][javax.net.ssl.HostnameVerifier] step
     * still runs against the default verifier unless overridden — and a
     * homelab self-signed certificate very often has no SAN entry for the
     * enrolled hostname at all, which would fail that separate step even
     * after a correct TOFU pin match. [TofuHostnameVerifier] is the
     * hostname-verification half of the same trust decision: it defers to
     * the platform default first (public-CA hosts see byte-identical
     * behaviour) and accepts a SAN mismatch ONLY for the same
     * `(host, port)` scope [TlsTrustLadder] already TOFU-accepted. See that
     * class's own KDoc for the full rationale.
     */
    val httpClient: OkHttpClient by lazy {
        val (tlsSocketFactory, tlsTrustManager) = TlsTrustLadder.buildSslSocketFactory()
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5L, TimeUnit.MINUTES))
            .connectTimeout(5L, TimeUnit.SECONDS)
            .readTimeout(10L, TimeUnit.SECONDS)
            .writeTimeout(5L, TimeUnit.SECONDS)
            .sslSocketFactory(tlsSocketFactory, tlsTrustManager)
            .hostnameVerifier(TofuHostnameVerifier())
            .addInterceptor { chain ->
                // Inject User-Agent into every request from this client and
                // all derived clients (descriptionClient, streamingClient).
                val request = chain.request().newBuilder()
                    .header("User-Agent", USER_AGENT)
                    .build()
                chain.proceed(request)
            }
            .addNetworkInterceptor(SsrfGuardInterceptor())
            .apply {
                if (BuildConfig.DEBUG) {
                    // Redacting variant — see class KDoc "Logging" above and
                    // RedactingHttpLogger's own KDoc. Inherited by every derived
                    // client (descriptionClient, streamingClient, downloadClient,
                    // and the Coil artClient built off descriptionClient ancestry
                    // in VoxMachinaApplication) via OkHttpClient.newBuilder().
                    addInterceptor(RedactingHttpLogger())
                }
            }
            .build()
    }

    /**
     * Derived client for UPnP device description fetching.
     *
     * Overrides the base [httpClient] read timeout from 10 s to 5 s — the 5-second
     * connect+read contract. Shares the parent's
     * [ConnectionPool] and [okhttp3.Dispatcher].
     *
     * **Redirect following:** Both HTTP and HTTPS redirects are explicitly enabled via
     * `followRedirects(true)` / `followSslRedirects(true)`. Redirect following is required
     * for servers that issue 302 on description URIs. Non-LAN redirect targets are refused
     * by the [SsrfGuardInterceptor] inherited from [httpClient] — Plex Cloud / CDN redirect
     * scenarios (e.g., `*.plex.direct`, `*.akamaized.net`) will fail with a non-2xx typed
     * error unless the redirect target is itself an ENROLLED host —
     * still declared as a known limitation for the common case: following redirects to an
     * un-enrolled public internet host is refused regardless of the originating URL).
     */
    val descriptionClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .readTimeout(5L, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /**
     * Derived client for HTTP audio stream ingestion.
     *
     * Overrides the base [httpClient] read timeout from 10 s to 30 s. Streaming
     * response bodies block the decoder thread for the duration of each [read] call;
     * a 30-second read timeout gives the decoder enough headroom to survive transient
     * network stalls without spurious timeout failures, while still bounding teardown
     * stall time on abandoned connections. Shares the parent's [ConnectionPool] and
     * [okhttp3.Dispatcher] — preserving the shared-pool architecture required for the
     * two-connection stream+download model.
     *
     * Redirect following is pinned explicitly (`followRedirects(true)`,
     * `followSslRedirects(true)`) because some NAS servers and media renderers issue
     * HTTP 302 redirects to internal transcoding URLs or CDN-cached URIs for large
     * audio files. Explicit pinning documents intent and guards against any future
     * OkHttp default change. Non-LAN redirect targets are refused by the
     * [SsrfGuardInterceptor] inherited from [httpClient] — redirect chains that
     * leave the private-space-or-enrolled admission set are
     * refused on the offending hop.
     */
    val streamingClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .readTimeout(30L, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /**
     * Derived client for parallel file download — the second connection in the
     * two-connection stream+download architecture.
     *
     * **Independent call:** Each download is an independent OkHttp [okhttp3.Call]
     * with its own [okhttp3.Call.cancel] teardown contract, fully independent of the
     * stream [Call] on [streamingClient]. The two connections run simultaneously during
     * active playback of a network track without interfering with each other.
     *
     * **Identity encoding on download:** [NetworkDownloadStream] sets
     * `Accept-Encoding: identity` on every request — initial GET and every
     * `Range: bytes=N-` resume. A misconfigured proxy injecting `Content-Encoding: gzip`
     * would silently corrupt cached audio bytes AND break `Content-Length` semantics for
     * resume. The same applies to [streamingClient].
     *
     * **SSRF-guard inheritance:** [SsrfGuardInterceptor] is automatically inherited from the
     * base [httpClient] via [OkHttpClient.newBuilder]. Every hop of every download
     * request — including redirect-resolved hops — passes through
     * [com.voxmachinaaudio.player.network.util.EgressPolicy.isAdmitted] at the
     * network-interceptor layer: (a1) the connected address is private-space-routable
     * (the original, unchanged LAN-trust check) OR (a2) the request's URL authority
     * matches an enrolled native-tongue server's `hostAuthority` (plain HTTP restricted
     * to a private-space connected address; enrolled-remote implies HTTPS). Zero servers
     * enrolled ⇒ a2 always refuses ⇒ [downloadClient]'s admission behaviour is
     * byte-identical to the LAN-only posture. No additional inline guard
     * is required on the download client itself (though [NetworkDownloadStream.open]
     * retains a defense-in-depth originating-URL check, mirroring the pattern in
     * [NetworkInputStream.open]).
     *
     * **Dispatcher `maxRequestsPerHost = 1`:** Downloads are sequential (one
     * active download at a time). Setting `maxRequestsPerHost = 1` on a dedicated
     * [okhttp3.Dispatcher] ensures the single-download invariant is enforced at the
     * HTTP-client layer even if a future caller issues concurrent requests by mistake.
     *
     * **Shared [okhttp3.ConnectionPool]:** The [ConnectionPool] is shared with [httpClient]
     * (and therefore [streamingClient]) to preserve TLS session reuse and TCP connection
     * reuse across concurrent requests to the same NAS host. This saves a non-trivial
     * LAN handshake cost when stream and download connect to the same server simultaneously.
     *
     * **Timeout rationale:** `readTimeout(15s)` bounds the wall-clock time the
     * download will wait for the next body bytes on a stalled connection — a genuinely-stalled
     * LAN connection will fire within 15 s regardless of file size. `callTimeout` is deliberately
     * omitted (defaults to 0 = no per-call wall-clock cap): large files on slow WiFi can
     * legitimately take many minutes to transfer, and a 60-second call timeout would abort those
     * downloads while bytes are still flowing. `readTimeout` alone is the correct stall detector:
     * it fires if no new bytes arrive within 15 s, not if the total download exceeds a budget.
     */
    val downloadClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .readTimeout(15L, TimeUnit.SECONDS)
            .dispatcher(
                okhttp3.Dispatcher().apply {
                    maxRequestsPerHost = 1
                },
            )
            .build()
    }

    /**
     * Derived client for the eager downloads-capability probe.
     *
     * **Timeout rationale.** A probe is not a play: [SubsonicLibrarySource]'s
     * `probeDownloadCapability` issues one header-only `download.view` open,
     * reads zero body bytes, and pays this cost at most once per server,
     * ever. The base [httpClient]'s `connectTimeout(5s)` is kept (a probe
     * needs the same LAN-connect headroom as any other open), but
     * `readTimeout` is overridden tighter than [streamingClient]'s 30 s
     * (sized for decoder-thread body reads) and [httpClient]'s own 10 s
     * default (sized for larger Browse responses) — leaving it optional
     * would trade a remembered failure for a remembered hang on the FIRST
     * browse of a newly-enrolled server.
     * Paired with a browse-scoped [com.voxmachinaaudio.player.network.stream.NetworkOpenGuard]
     * at the call site, the worst-case stall is both bounded AND
     * supersede-cancellable.
     */
    val probeClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .readTimeout(4L, TimeUnit.SECONDS)
            .build()
    }

    /**
     * THE single definition of the art-authenticated client wiring.
     * Built off the guarded
     * [descriptionClient] ancestry (so [SsrfGuardInterceptor] still fires per
     * hop) plus a registry-backed
     * [com.voxmachinaaudio.player.network.NetworkArtAuthInterceptor]
     * resolver ([ServerEnrollmentFacade.resolveArtProvider] — a fresh DAO read
     * on every request, never a cached provider instance). BOTH art paths call
     * here rather than re-declaring the wiring:
     * - the in-app Coil loader, [com.voxmachinaaudio.player.VoxMachinaApplication.newImageLoader];
     * - the notification / MediaSession art fetch,
     *   [com.voxmachinaaudio.player.service.PlaybackService] (`artAuthClient`).
     *
     * Zero enrolled credentialed servers ⇒ the resolver returns `null` for
     * every authority and this client is behaviourally identical to
     * [descriptionClient].
     *
     * **Plain factory, not a lazy val (init-order safe).** Each caller owns the
     * lifetime of the client it builds (Coil constructs its loader lazily;
     * `PlaybackService` holds its own `by lazy`). The captured [context] is
     * used ONLY inside the per-request resolver lambda — [ServerEnrollmentFacade.resolveArtProvider]
     * resolves [com.voxmachinaaudio.player.data.db.AppDatabase] lazily, per
     * call, so constructing the client eagerly constructs no database and the
     * factory carries no Application-init-order hazard.
     */
    fun buildArtAuthenticatedClient(context: Context): OkHttpClient =
        descriptionClient.newBuilder()
            .addInterceptor(
                NetworkArtAuthInterceptor(resolveProvider = { authority ->
                    ServerEnrollmentFacade.resolveArtProvider(context, authority)
                }),
            )
            .build()
}
