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

package com.voxmachinaaudio.player.data.enrichment.network

import com.voxmachinaaudio.player.BuildConfig
import okhttp3.Interceptor
import okhttp3.Response

/**
 * MusicBrainz-compliant `User-Agent` header (`Doctrine/bounded_egress_paths.md` Path III).
 *
 * MusicBrainz's API usage guidelines require a `User-Agent` identifying the
 * application, its version, and a contact URL — distinct from
 * [com.voxmachinaaudio.player.audio.scrobble.UserAgentInterceptor]'s
 * plainer `VoxMachina/<version> Android/<release>` form (that interceptor
 * targets Last.fm/ListenBrainz, which impose no such contact-URL
 * requirement). A separate interceptor from that Last.fm/ListenBrainz one,
 * so a future change to either service's own UA convention cannot silently
 * drift the other.
 *
 * **Also attached to [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient]**
 * — AcoustID imposes no
 * MusicBrainz-style contact-URL requirement of its own, but there is no
 * reason for it to see a bare OkHttp-default UA when the other two
 * hosts (MusicBrainz itself, and Cover Art Archive — the same MetaBrainz
 * infrastructure family) already see a descriptive one; reused as-is rather
 * than duplicating an equivalent string under a second class name.
 *
 * The contact URL below points at the
 * project's public site (`voxmachina.audio`) rather than a dedicated
 * `/contact` page, which does not exist today. This satisfies MusicBrainz's
 * stated requirement (a reachable URL identifying the application/maintainer)
 * without inventing a page.
 */
class MusicBrainzUserAgentInterceptor : Interceptor {

    private val userAgent: String = "VoxMachina/${BuildConfig.VERSION_NAME} ( https://voxmachina.audio )"

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request().newBuilder()
            .header("User-Agent", userAgent)
            .build()
        return chain.proceed(request)
    }
}
