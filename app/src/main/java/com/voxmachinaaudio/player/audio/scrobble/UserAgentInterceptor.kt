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

package com.voxmachinaaudio.player.audio.scrobble

import android.os.Build
import com.voxmachinaaudio.player.BuildConfig
import okhttp3.Interceptor
import okhttp3.Response

/**
 * OkHttp [Interceptor] that injects a consistent User-Agent header into every outbound
 * scrobble HTTP request.
 *
 * Format: `VoxMachina/<versionName> Android/<release>`
 *
 * Applied to both [LastFmApiClient] and [ListenBrainzApiClient] via
 * `OkHttpClient.Builder().addInterceptor(UserAgentInterceptor()).build()`.
 */
class UserAgentInterceptor : Interceptor {

    private val userAgent: String =
        "VoxMachina/${BuildConfig.VERSION_NAME} Android/${Build.VERSION.RELEASE}"

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request().newBuilder()
            .header("User-Agent", userAgent)
            .build()
        return chain.proceed(request)
    }
}
