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

package com.voxmachinaaudio.player.ui.screens.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity
import com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.ui.screens.ServersSectionSettings
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * SERVERS section host. Sibling to [SettingsScrobblingSection], same extraction shape (a bare
 * [com.voxmachinaaudio.player.ui.screens.settings.SectionHeader] +
 * the stateless presentational composable).
 */
@Composable
internal fun SettingsServersSection(
    servers: List<ServerEnrollmentEntity>,
    onAddServer: suspend (
        baseUrl: String,
        username: String,
        password: String,
        authSchemeOverride: SubsonicAuthScheme?,
        friendlyName: String,
        confirmedSpkiSha256: String?,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    onEditCredentials: suspend (
        serverId: String,
        username: String,
        password: String,
        authSchemeOverride: SubsonicAuthScheme?,
        confirmedSpkiSha256: String?,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    onUnenroll: (serverId: String) -> Unit,
    /** See [ServersSectionSettings]'s own param KDoc. */
    onLoadEditDefaults: suspend (serverId: String) -> Pair<String, SubsonicAuthScheme?>,
    // Jellyfin lane pass-through.
    onAddServerJellyfin: suspend (
        baseUrl: String,
        credentials: ServerEnrollmentFacade.JellyfinEnrollCredentials,
        friendlyName: String,
        confirmedSpkiSha256: String?,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    onEditCredentialsJellyfin: suspend (
        serverId: String,
        credentials: ServerEnrollmentFacade.JellyfinEnrollCredentials,
        confirmedSpkiSha256: String?,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    /** The settings-only rung-4 re-confirm
     *  round trip. See [ServersSectionSettings]'s own param KDoc. */
    onReConfirmPin: suspend (serverId: String) -> ServerEnrollmentFacade.ReConfirmOutcome,
    onConfirmReConfirmedPin: suspend (serverId: String, spkiSha256: String) -> Unit,
    /** Live [com.voxmachinaaudio.player.ui.screens.ServerRowStatus.TRUST_CHANGED]
     *  membership, collected from [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry.flagged]. */
    trustChangedServerIds: Set<String>,
    onQuickConnectInitiate: suspend (
        baseUrl: String,
    ) -> com.voxmachinaaudio.player.network.jellyfin.JellyfinQuickConnectInitiation?,
    onQuickConnectPoll: suspend (
        baseUrl: String,
        secret: String,
    ) -> com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.QuickConnectPollOutcome,
    onLoadEditDefaultsJellyfin: suspend (serverId: String) -> com.voxmachinaaudio.player.ui.screens.JellyfinEditDefaults,
    // Plex lane pass-through.
    onAddServerPlex: suspend (
        baseUrl: String,
        credentials: ServerEnrollmentFacade.PlexEnrollCredentials,
        friendlyName: String,
        fallbackAddresses: List<String>,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    onEditCredentialsPlex: suspend (
        serverId: String,
        credentials: ServerEnrollmentFacade.PlexEnrollCredentials,
        fallbackAddresses: List<String>,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    onPlexPinInitiate: suspend () -> com.voxmachinaaudio.player.ui.screens.PlexPinInitiation?,
    onPlexPinAwaitApproval: suspend (
        initiation: com.voxmachinaaudio.player.ui.screens.PlexPinInitiation,
    ) -> String?,
    onPlexDiscoverGdm: suspend () -> com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome<com.voxmachinaaudio.player.ui.screens.PlexAddressCandidate>,
    /** Jellyfin lane twin of [onPlexDiscoverGdm]. See
     *  [ServersSectionSettings]'s own param KDoc. */
    onJellyfinDiscover: suspend () -> com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome<com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryHint>,
    onPlexResourcesLookup: suspend (token: String) -> List<com.voxmachinaaudio.player.ui.screens.PlexAddressCandidate>,
) {
    val voxDims = LocalVoxDimensions.current

    SectionHeader("SERVERS")

    ServersSectionSettings(
        servers = servers,
        onAddServer = onAddServer,
        onEditCredentials = onEditCredentials,
        onAddServerJellyfin = onAddServerJellyfin,
        onEditCredentialsJellyfin = onEditCredentialsJellyfin,
        onQuickConnectInitiate = onQuickConnectInitiate,
        onQuickConnectPoll = onQuickConnectPoll,
        onUnenroll = onUnenroll,
        onLoadEditDefaults = onLoadEditDefaults,
        onLoadEditDefaultsJellyfin = onLoadEditDefaultsJellyfin,
        onAddServerPlex = onAddServerPlex,
        onEditCredentialsPlex = onEditCredentialsPlex,
        onPlexPinInitiate = onPlexPinInitiate,
        onPlexPinAwaitApproval = onPlexPinAwaitApproval,
        onPlexDiscoverGdm = onPlexDiscoverGdm,
        onJellyfinDiscover = onJellyfinDiscover,
        onPlexResourcesLookup = onPlexResourcesLookup,
        onReConfirmPin = onReConfirmPin,
        onConfirmReConfirmedPin = onConfirmReConfirmedPin,
        trustChangedServerIds = trustChangedServerIds,
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))
    HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
    Spacer(modifier = Modifier.height(voxDims.spacerMd))
}
