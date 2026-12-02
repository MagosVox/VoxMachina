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

import com.voxmachinaaudio.player.network.credential.CredentialProvider
import com.voxmachinaaudio.player.network.util.EgressPolicy
import okhttp3.Interceptor
import okhttp3.Response
import java.net.URL

/**
 * OkHttp APPLICATION interceptor carrying native-tongue authentication onto
 * Coil album-art requests.
 *
 * **Why Coil needs its own carriage mechanism.** Coil art requests never
 * touch [com.voxmachinaaudio.player.network.stream.NetworkInputStream]
 * — they resolve through [com.voxmachinaaudio.player.VoxMachinaApplication]'s
 * independent `artClient`. [CredentialProvider.decorateUrl] is
 * called at exactly three sanctioned sites: `buildOpenRequest`/
 * `buildRangeRequest`'s `Request.Builder().url(...)` materialization, and
 * THIS interceptor — the third and final site.
 *
 * **Cache-key analysis.**
 * The `artUri` model string handed to Coil stays
 * credential-free; Coil's memory/disk cache keys derive from the model URL
 * BEFORE any OkHttp interceptor runs. Rewriting the request URL here — at
 * REQUEST TIME, inside the OkHttp call, strictly downstream of cache-key
 * derivation — means:
 *  - cache keys never carry a minted salt (no perpetual fresh-salt cache
 *    miss on every art load);
 *  - no credential material is ever written to the Coil disk cache, because
 *    the disk cache stores against the pre-decoration model URL, not the
 *    decorated [okhttp3.Request] this interceptor builds.
 * The rewritten [okhttp3.Request] this interceptor emits is never read back
 * by Coil's cache layer — it exists only for the lifetime of the OkHttp
 * call.
 *
 * **Pass-through discipline.** [resolveProvider] returning `null`
 * for a request's authority — true for every non-enrolled host, and for
 * every host at all while zero servers are enrolled — leaves the request
 * byte-identical: this interceptor does not even reconstruct a new
 * [okhttp3.Request] on that path. Non-HTTP(S) schemes (`content://`,
 * `file://`) are passed through unconditionally; OkHttp does not route
 * those through interceptors, but the scheme check documents the
 * intent explicitly, mirroring [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]'s
 * own defensive scheme check.
 *
 * **Redaction.** Requests this interceptor decorates flow onward
 * through the SAME `artClient` — which, by ancestry off
 * [VoxNetworkModule.descriptionClient], carries [RedactingHttpLogger]. No
 * separate redaction wiring is needed here.
 *
 * **`decorateUrl` — third sanctioned call site.**
 * [CredentialProvider.decorateUrl] is
 * called here at REQUEST TIME with the request's own URL string as
 * [CredentialProvider.decorateUrl]'s `baseUrl` argument, on EVERY call —
 * fresh per invocation, mirroring [CredentialProvider.currentHeaders]'s
 * never-cached contract. The return value is passed inline into
 * [okhttp3.Request.Builder.url] and never stored — this interceptor holds
 * no field across calls. No production resolver ever
 * returns non-null (the registry is not yet threaded to this
 * interceptor's construction site), so the decoration branch is wired but
 * dormant until the enrollment facade supplies a live resolver — same
 * pass-through posture as above, now on the real code path rather than a stub.
 */
internal class NetworkArtAuthInterceptor(
    private val resolveProvider: (authority: String) -> CredentialProvider? = { null },
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val scheme = request.url.scheme
        if (scheme != "http" && scheme != "https") {
            return chain.proceed(request)
        }

        val authority = try {
            EgressPolicy.authorityOf(URL(request.url.toString()))
        } catch (_: Exception) {
            return chain.proceed(request)
        }

        val provider = resolveProvider(authority) ?: return chain.proceed(request)

        val originalUrl = request.url.toString()
        val decoratedUrl = provider.decorateUrl(originalUrl)
        val decoratedRequest = if (decoratedUrl == originalUrl) {
            request
        } else {
            request.newBuilder().url(decoratedUrl).build()
        }
        return chain.proceed(decoratedRequest)
    }
}
