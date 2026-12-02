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

package com.voxmachinaaudio.player.audio.scrobble.listenbrainz

import android.util.Log
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleTarget

/**
 * [ScrobbleTarget] implementation for ListenBrainz.
 *
 * Dispatches real-time "now playing" updates via [ListenBrainzApiClient].
 * Token is resolved lazily through the injected [tokenProvider] — if the
 * provider returns null (user not authenticated), the call is silently skipped.
 *
 * [enabledProvider] is read in
 * [isEnabled] for orchestrator pre-filtering, and as a short-circuit guard at the
 * top of [nowPlaying]. The provider lambda reads a @Volatile cache field on
 * PlaybackService — never DataStore directly.
 */
class ListenBrainzTarget(
    private val apiClient: ListenBrainzApiClient,
    private val tokenProvider: () -> String?,
    private val enabledProvider: () -> Boolean = { true },
) : ScrobbleTarget {

    override val serviceId: String = "listenbrainz"

    /** Returns the current enabled state from the injected provider. */
    override fun isEnabled(): Boolean = enabledProvider()

    override suspend fun nowPlaying(meta: ScrobbleMetadata) {
        if (!enabledProvider()) {
            return
        }
        val token = tokenProvider()
        if (token == null) {
            Log.d(TAG, "nowPlaying skipped — no ListenBrainz token configured")
            return
        }
        try {
            apiClient.submitNowPlaying(meta, token)
        } catch (e: Exception) {
            Log.w(TAG, "nowPlaying failed for '${meta.trackTitle}': ${e.message}")
        }
    }

    companion object {
        private const val TAG = "LBTarget"
    }
}
