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

package com.voxmachinaaudio.player.audio.scrobble.lastfm

import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleTarget

/**
 * [ScrobbleTarget] implementation for Last.fm.
 * Pure Kotlin interior — the [sessionKeyProvider] lambda bridges to wherever
 * the session key is stored (Keystore, DataStore, etc.).
 *
 * [enabledProvider] is read in
 * [isEnabled] for orchestrator pre-filtering, and as a short-circuit guard at the
 * top of [nowPlaying]. The provider lambda reads a @Volatile cache field on
 * PlaybackService — never DataStore directly.
 */
class LastFmTarget(
    private val apiClient: LastFmApiClient,
    private val sessionKeyProvider: () -> String?,
    private val enabledProvider: () -> Boolean = { true },
) : ScrobbleTarget {

    override val serviceId: String = "lastfm"

    companion object {
        private const val TAG = "LastFmTarget"
    }

    /** Returns the current enabled state from the injected provider. */
    override fun isEnabled(): Boolean = enabledProvider()

    override suspend fun nowPlaying(meta: ScrobbleMetadata) {
        if (!enabledProvider()) {
            return
        }
        val sessionKey = sessionKeyProvider()
        if (sessionKey == null) {
            Log.w(TAG, "nowPlaying skipped — no session key")
            return
        }
        try {
            apiClient.updateNowPlaying(meta, sessionKey)
        } catch (e: Exception) {
            VoxLog.e(TAG, "nowPlaying failed: ${e.message}", e)
        }
    }
}
