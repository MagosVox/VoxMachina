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

import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.plex.PlexCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider

/**
 * Registry-lookup dispatch for [ScrobbleSubmissionWorker]. Exact match for
 * the two live handlers; prefix recognition for the native lane's
 * `subsonic:<serverId>` naming convention.
 *
 * [Resolution.RecognizedNoHandler] and [Resolution.Unrecognized] are
 * DELIBERATELY the same shape (both carry only [serviceId] plus their own
 * identifying detail) and are handled identically by
 * [ScrobbleSubmissionWorker] — the SAME typed dead-letter path, never the
 * silent-accumulate else. Posture is [ScrobbleOrchestrator]'s
 * isolated-per-target dispatch, explicitly NOT `DeviceQuirkRegistry`'s
 * default-and-proceed.
 *
 * A `subsonic:<serverId>` row resolves [Resolution.Handled] iff
 * [CredentialProviderRegistry] holds a [SubsonicCredentialProvider] for
 * [serverId] — [ScrobbleSubmissionPass.submitSubsonic] needs only that
 * lookup to build a
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient] call,
 * since [SubsonicCredentialProvider.hostAuthority] carries the host
 * authority alongside the credential itself. A row whose server has no
 * provider resolves [Resolution.RecognizedNoHandler].
 */
internal object ScrobbleDispatchRegistry {

    /** ServiceIds handled directly by [ScrobbleSubmissionWorker] today. */
    val exactHandlers: Set<String> = setOf("lastfm", "listenbrainz")

    /** `subsonic:<serverId>` naming convention — public (not `private`) so
     *  [ScrobbleSubmissionPass] and [com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTarget]
     *  build/parse the SAME literal rather than each hand-rolling their own
     *  copy of `"subsonic:"`. */
    const val SUBSONIC_PREFIX = "subsonic:"

    /**
     * `plex:<serverId>` naming convention. Mirrors [SUBSONIC_PREFIX]'s own shape
     * and rationale;
     * [com.voxmachinaaudio.player.audio.scrobble.plex.PlexScrobbleTarget]
     * builds/parses this SAME literal.
     *
     * Plex's wire protocol has no submission=true/false split at all (see
     * [com.voxmachinaaudio.player.network.plex.PlexTimelineReporter]'s class
     * KDoc "Wire-call sharing" note), and no batch-submission counterpart to
     * [ScrobbleSubmissionPass.submitSubsonic] exists to route to — so a
     * `plex:<serverId>` row resolves [Resolution.RecognizedNoHandler] for EVERY
     * real row.
     *
     * [ScrobbleSubmissionPass]'s own `resolveScrobbleRegistryMiss` is the
     * standing dispatch-layer handler for [Resolution.RecognizedNoHandler] rows
     * from EVERY prefix this registry recognizes — [SUBSONIC_PREFIX] and
     * [PLEX_PREFIX] alike — not a per-prefix helper each new lane must grow its
     * own copy of.
     */
    const val PLEX_PREFIX = "plex:"

    sealed class Resolution {
        /**
         * [serviceId] is one of [exactHandlers], or a `subsonic:<serverId>` row with
         * a full submission route available — a live submit path exists.
         */
        data class Handled(val serviceId: String) : Resolution()

        /**
         * [serviceId] carries the recognized `subsonic:<serverId>` prefix
         * but resolves to no live handler — [CredentialProviderRegistry]
         * holds no [SubsonicCredentialProvider] entry for [serverId].
         * [credentialFound] records whether [CredentialProviderRegistry]
         * held ANY [com.voxmachinaaudio.player.network.credential.CredentialProvider]
         * entry for [serverId] at resolution time (diagnostic only — a
         * present-but-wrong-type entry, e.g. a different lane's provider
         * registered under the same serverId by mistake, is distinguished
         * from a wholly-missing entry here even though both resolve
         * [RecognizedNoHandler]).
         */
        data class RecognizedNoHandler(
            val serviceId: String,
            val serverId: String,
            val credentialFound: Boolean,
        ) : Resolution()

        /** [serviceId] matches neither an exact handler nor a recognized prefix. */
        data class Unrecognized(val serviceId: String) : Resolution()
    }

    fun resolve(serviceId: String): Resolution = when {
        serviceId in exactHandlers -> Resolution.Handled(serviceId)
        serviceId.startsWith(SUBSONIC_PREFIX) -> {
            val serverId = serviceId.removePrefix(SUBSONIC_PREFIX)
            val credential = CredentialProviderRegistry.lookup(serverId)
            if (credential is SubsonicCredentialProvider) {
                Resolution.Handled(serviceId)
            } else {
                Resolution.RecognizedNoHandler(serviceId, serverId, credentialFound = credential != null)
            }
        }
        serviceId.startsWith(PLEX_PREFIX) -> {
            // ALWAYS RecognizedNoHandler this gate, regardless of credential
            // presence — see PLEX_PREFIX's own KDoc "threshold/batch half not
            // built this gate": no submitPlex batch route exists to hand
            // Resolution.Handled off to yet, byte-identical whether or not
            // a PlexCredentialProvider happens to be registered.
            val serverId = serviceId.removePrefix(PLEX_PREFIX)
            val credential = CredentialProviderRegistry.lookup(serverId)
            Resolution.RecognizedNoHandler(serviceId, serverId, credentialFound = credential is PlexCredentialProvider)
        }
        else -> Resolution.Unrecognized(serviceId)
    }
}
