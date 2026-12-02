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

package com.voxmachinaaudio.player.audio.scrobble.plex

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.plex.PlexApiClient
import com.voxmachinaaudio.player.network.plex.PlexCredentialProvider
import okhttp3.OkHttpClient

/**
 * Per-server registration surface for the Plex lane. Mirrors
 * [com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTargetFactory]'s
 * own "minimal lawful extension" shape and "one call an enroll/unenroll
 * facade makes" posture EXACTLY.
 *
 * **DORMANT.** Nothing calls [create]/[destroy] in production.
 *
 * **What [create] wires — mirrors [SubsonicScrobbleTargetFactory]'s own
 * registry-merge posture.** [create] takes an already-constructed
 * [PlexCredentialProvider] as a parameter and registers ONLY the built
 * [PlexScrobbleTarget] on [ScrobbleOrchestrator] — it does NOT touch
 * [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry]
 * (that registration is owned end-to-end by the Plex enrollment facade,
 * mirroring the Subsonic sibling's own discipline). [PlexApiClient] is
 * constructed here from the caller-supplied [hostAuthority] — the RESOLVED
 * PMS server authority (the `/resources` outcome), never `plex.tv` (that
 * host belongs to
 * [com.voxmachinaaudio.player.network.plex.PlexAccountApiClient], a
 * wholly separate class this factory never touches).
 */
internal object PlexScrobbleTargetFactory {

    /**
     * Builds a [PlexScrobbleTarget] for [serverId] against the resolved
     * [hostAuthority] and registers it on [orchestrator]. Returns the built
     * target so a caller can also hold a reference (e.g. for later
     * [destroy]).
     */
    fun create(
        serverId: String,
        hostAuthority: String,
        credentialProvider: PlexCredentialProvider,
        orchestrator: ScrobbleOrchestrator,
        partKeyForNativeSongId: (String) -> String? = { null },
        enabledProvider: () -> Boolean = { true },
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
    ): PlexScrobbleTarget {
        val apiClient = PlexApiClient(hostAuthority, httpClient)
        val target = PlexScrobbleTarget(
            serverId = serverId,
            apiClient = apiClient,
            credentialProvider = credentialProvider,
            partKeyForNativeSongId = partKeyForNativeSongId,
            enabledProvider = enabledProvider,
        )
        orchestrator.registerTarget(target)
        return target
    }

    /** Reverses [create]'s orchestrator wiring for [serverId] (unenrollment). */
    fun destroy(serverId: String, orchestrator: ScrobbleOrchestrator) {
        orchestrator.unregisterTarget(ScrobbleDispatchRegistry.PLEX_PREFIX + serverId)
    }
}
