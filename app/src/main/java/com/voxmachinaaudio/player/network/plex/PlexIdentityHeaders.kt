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

package com.voxmachinaaudio.player.network.plex

/**
 * The client-identity fields carried on every X-Plex-* header set this lane
 * sends.
 * Mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinDeviceIdentity]'s
 * own construction: injectable rather than read from [android.os.Build]/
 * [com.voxmachinaaudio.player.BuildConfig] directly inside the
 * header-composition site, so [PlexIdentityHeaders.build] is exercisable off-
 * device by a plain JUnit test with fixed, known values.
 *
 * **[clientIdentifier] MUST be the install's stable
 * [com.voxmachinaaudio.player.data.preferences.DeviceIdStore.deviceId] —
 * REUSE, never a second mint-once mechanism.** Plex's `X-Plex-Client-
 * Identifier` plays the identical structural role
 * [com.voxmachinaaudio.player.data.preferences.DeviceIdStore]'s own KDoc
 * documents for Jellyfin's `DeviceId`: a value that must be stable across
 * requests/sessions/launches for the SAME install (Plex ties PIN-flow
 * approval and JWT issuance to this identifier) and must NEVER be re-minted
 * while the install persists. `DeviceIdStore` already owns exactly that
 * guarantee for this codebase — construction sites read
 * `DeviceIdStore.deviceId()` and pass it here as `clientIdentifier`; this
 * module mints nothing of its own.
 */
data class PlexClientIdentity(
    val clientIdentifier: String,
    val deviceName: String,
    val platformVersion: String,
    val versionName: String,
)

/**
 * THE single composition site for the X-Plex-* client-identity header set —
 * every caller in the `network.plex` package builds this set through [build],
 * never by constructing the map inline a second time (same discipline
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthHeader]'s own
 * KDoc states for its single composition site).
 *
 * **Credential-free by construction.** This object never
 * accepts, stores, or emits `X-Plex-Token` — Plex's bearer credential is
 * supplied by [com.voxmachinaaudio.player.network.credential.CredentialProvider]'s
 * `currentHeaders()` hook, separately, per-request, the same way every
 * other lane's credential header is layered on top of this lane's identity
 * headers rather than folded into them. [PlexClientIdentityHeadersSourceGrepTest]
 * pins that this file contains no `X-Plex-Token` literal.
 */
object PlexIdentityHeaders {

    /** `X-Plex-Product` literal — fixed NOW, never derived from
     *  [android.content.pm.PackageInfo] or any other runtime source (same
     *  posture [com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthHeader.CLIENT_LITERAL]
     *  takes for its own client-name literal). */
    const val PRODUCT_LITERAL: String = "Vox Machina"

    /** `X-Plex-Platform` / `X-Plex-Device` literal — this codebase ships
     *  Android only. */
    const val PLATFORM_LITERAL: String = "Android"

    /**
     * Builds the standard X-Plex-* client-identity header set for
     * [identity]. Field-to-header mapping is fixed, per the class KDoc:
     * - `X-Plex-Product` → [PRODUCT_LITERAL]
     * - `X-Plex-Version` → [PlexClientIdentity.versionName]
     * - `X-Plex-Client-Identifier` → [PlexClientIdentity.clientIdentifier]
     * - `X-Plex-Platform` → [PLATFORM_LITERAL]
     * - `X-Plex-Platform-Version` → [PlexClientIdentity.platformVersion]
     * - `X-Plex-Device` → [PLATFORM_LITERAL]
     * - `X-Plex-Device-Name` → [PlexClientIdentity.deviceName]
     *
     * Order matches the field order above — [LinkedHashMap] preserves
     * insertion order, useful for a stable, reproducible header ordering in
     * logcat/wire captures without changing wire semantics (HTTP header
     * order carries no meaning).
     */
    fun build(identity: PlexClientIdentity): Map<String, String> = linkedMapOf(
        "X-Plex-Product" to PRODUCT_LITERAL,
        "X-Plex-Version" to identity.versionName,
        "X-Plex-Client-Identifier" to identity.clientIdentifier,
        "X-Plex-Platform" to PLATFORM_LITERAL,
        "X-Plex-Platform-Version" to identity.platformVersion,
        "X-Plex-Device" to PLATFORM_LITERAL,
        "X-Plex-Device-Name" to identity.deviceName,
    )
}
