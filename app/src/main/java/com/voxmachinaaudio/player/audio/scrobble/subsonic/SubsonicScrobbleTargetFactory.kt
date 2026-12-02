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

package com.voxmachinaaudio.player.audio.scrobble.subsonic

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import okhttp3.OkHttpClient

/**
 * Per-server registration surface for the Subsonic lane.
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]
 * — the enroll/unenroll facade this object was built for — calls [create]
 * (in `wireLiveSites` + the Subsonic startup orphan-sweep block) and
 * [destroy] (in `unwireLiveSites`/`editCredentials`). It is the "minimal
 * lawful extension": a single call the facade makes, rather than independent
 * registrations callable out of order.
 *
 * **What [create] wires, and what it deliberately does NOT wire.** It
 * [ScrobbleOrchestrator.registerTarget]s the built [SubsonicScrobbleTarget]
 * — but it does NOT touch
 * [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry].
 * That registry's registration is owned end-to-end by the SAME enrollment
 * facade ("store + keystore + registry" single facade) at a call site
 * outside `audio/scrobble/`'s surface — this factory takes an
 * already-constructed [SubsonicCredentialProvider] as a parameter rather
 * than reaching into that registry itself, keeping that registration the
 * facade's responsibility, not this class's assumption.
 * [credentialProvider]'s own [SubsonicCredentialProvider.hostAuthority]
 * field carries the host authority, so [create]/[destroy] wire exactly ONE
 * registration ([ScrobbleOrchestrator]), and enrollment wiring is
 * `CredentialProviderRegistry.register(serverId, credentialProvider)` +
 * `SubsonicScrobbleTargetFactory.create(serverId, credentialProvider,
 * orchestrator)` — two calls, both keyed off the same
 * already-hostAuthority-bearing provider, no ordering hazard.
 */
internal object SubsonicScrobbleTargetFactory {

    /**
     * Builds a [SubsonicScrobbleTarget] for [serverId] from [credentialProvider]
     * (whose [SubsonicCredentialProvider.hostAuthority] supplies the
     * [SubsonicApiClient] this target's `nowPlaying` calls through) and
     * registers the target on [orchestrator] for real-time nowPlaying
     * dispatch. Returns the built target so a caller can also hold a
     * reference (e.g. for later [destroy]).
     */
    fun create(
        serverId: String,
        credentialProvider: SubsonicCredentialProvider,
        orchestrator: ScrobbleOrchestrator,
        enabledProvider: () -> Boolean = { true },
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
    ): SubsonicScrobbleTarget {
        val apiClient = SubsonicApiClient(credentialProvider.hostAuthority, httpClient)
        val target = SubsonicScrobbleTarget(
            serverId = serverId,
            apiClient = apiClient,
            credentialProvider = credentialProvider,
            enabledProvider = enabledProvider,
        )
        orchestrator.registerTarget(target)
        return target
    }

    /**
     * Reverses [create]'s orchestrator wiring for [serverId] (unenrollment).
     * Does NOT touch [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry] —
     * see class KDoc; the caller unregisters that separately.
     */
    fun destroy(serverId: String, orchestrator: ScrobbleOrchestrator) {
        orchestrator.unregisterTarget(ScrobbleDispatchRegistry.SUBSONIC_PREFIX + serverId)
    }
}
