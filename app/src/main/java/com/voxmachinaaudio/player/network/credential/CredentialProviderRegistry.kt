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

package com.voxmachinaaudio.player.network.credential

import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide registry mapping stable serverId identity to the enrolled
 * [CredentialProvider] for that server.
 *
 * **Idiom:** mirrors [com.voxmachinaaudio.player.network.stream.StreamHandleRegistry]'s
 * shape — a bare [ConcurrentHashMap] behind register/lookup/unregister, no
 * synthetic handle, no bridge half. Unlike that registry, the key here is
 * NOT a minted opaque handle: it is the serverId (a pre-existing stable
 * non-secret identity — the enrolled server's own UUID), so [register] takes
 * the caller's serverId rather than minting one. **Static-call idiom** (an
 * `internal object`, not an injected instance) mirrors
 * [com.voxmachinaaudio.player.network.util.EgressPolicy] — the other
 * process-wide policy oracle [com.voxmachinaaudio.player.network.stream.NetworkInputStream]
 * already consults by direct static call with no DI plumbing threaded
 * through its constructor.
 *
 * Engine layers pass ONLY the serverId string across a boundary —
 * never a [CredentialProvider] reference. Provider objects live at the two
 * ends of this registry (the enroll/unenroll facade that [register]s and
 * [unregister]s them, and [com.voxmachinaaudio.player.network.stream.NetworkInputStream]'s
 * resolve-by-serverId reads) and never cross an engine layer in between.
 *
 * **Lifecycle:** enroll/unenroll-driven — the enroll facade calls [register] at enrollment
 * and [unregister] at unenrollment (and on credential edit). A miss behaves
 * identically to a `null` [CredentialProvider]: unauthenticated.
 *
 * **Thread safety:** [ConcurrentHashMap] provides thread-safe reads and
 * writes; no external synchronisation is required for the three operations.
 */
internal object CredentialProviderRegistry {

    private val map = ConcurrentHashMap<String, CredentialProvider>()

    /**
     * Register [provider] as the credential source for [serverId]. A second
     * [register] call for the same [serverId] replaces the prior entry
     * (credential-edit re-registration) — this is not an error.
     */
    fun register(serverId: String, provider: CredentialProvider) {
        map[serverId] = provider
    }

    /**
     * Look up the [CredentialProvider] registered for [serverId], or `null`
     * if [serverId] is `null`, unregistered, or never registered. A `null`
     * return is NOT distinguished from "unauthenticated by design" at any
     * call site — both resolve to today's unauthenticated behaviour.
     */
    fun lookup(serverId: String?): CredentialProvider? = serverId?.let { map[it] }

    /**
     * Remove the entry for [serverId]. No-op if [serverId] is `null` or not
     * present.
     */
    fun unregister(serverId: String?) {
        if (serverId != null) map.remove(serverId)
    }

    /** Current number of registered providers. Intended for tests only. */
    fun size(): Int = map.size

    /**
     * Test-only reset — clears every registration. Production has no caller:
     * the map's lifetime is the process's, and entries are removed
     * individually via [unregister].
     */
    @androidx.annotation.VisibleForTesting
    fun resetForTest() {
        map.clear()
    }
}
