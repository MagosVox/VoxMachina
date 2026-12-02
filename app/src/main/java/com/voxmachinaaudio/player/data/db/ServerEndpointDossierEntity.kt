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

package com.voxmachinaaudio.player.data.db

import androidx.room.Entity

/**
 * One row per `(serverId, endpointClass)` pair — persists
 * `NetworkInputStream`'s HTTP `Range`-support edge-detection ACROSS sessions
 * so a re-open of the same endpoint class does not re-probe from a cold
 * unknown state every time.
 *
 * **Keyed `(serverId, endpointClass)`, not `serverId` alone (Range truth
 * differs per endpoint and per Jellyfin version).** A single server can
 * expose several distinct streaming/art endpoint shapes whose Range support
 * is independently attested — e.g. Subsonic's `stream` vs `download`
 * endpoints, or Jellyfin's `/Audio/{id}/stream` vs `/Items/{id}/Images/Primary`
 * — so one server-wide verdict would be a lie for whichever endpoint class
 * was never actually probed. **`endpointClass` is an open String, not a
 * closed enum** — the concrete endpoint-class vocabulary is minted per lane
 * by each lane's own implementation; an enum authored up front would have to
 * guess names for endpoints not yet implemented.
 *
 * **`rangeSupported` is a nullable [Boolean] ("Boolean-or-unknown"), not a
 * 3-value enum.** This mirrors the project's existing idiom for a
 * genuinely-3-state column ([LibraryRootEntity.volumeUuid]'s own "first-class
 * null" discipline) rather than introducing a new enum whose third value
 * would just be a synonym for `null`. `null` = never witnessed;
 * `true`/`false` = the verdict [attestationSource] backs.
 *
 * **No row exists until the first witness.** There is no "unknown, pre-
 * created" row — [ServerEndpointDossierDao.recordWitness] is an upsert that
 * both creates the row on first witness and updates it (incrementing
 * [witnessCount]) on every subsequent one; a caller with no witness yet
 * simply gets `null` back from [ServerEndpointDossierDao.byKey].
 *
 * **[negotiatedScheme] (added by `MIGRATION_35_36`).**
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator]'s
 * own KDoc promises the negotiated-scheme dossier write remembers BOTH which
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme] worked
 * and which protocol version the server answers to; the scheme cannot be
 * recovered from [com.voxmachinaaudio.player.network.credential.NetworkCredential]'s
 * `kind` alone, since [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme.TokenSalt]
 * and [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme.LegacyPassword]
 * both need the identical `UsernamePassword` shape. Written ONLY for the
 * `(serverId, "subsonic-auth")` row — the
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.ENDPOINT_CLASS_AUTH]
 * `endpointClass` — by [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 * `onNegotiated` binding, which ALSO reuses [serverVersionOrBuild] on that
 * same row to carry [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.NegotiatedAuth.apiVersion]
 * (a deliberate, documented reuse — the negotiated `v=` this server actually
 * answers to, not server-self-reported telemetry — scoped to this one
 * `endpointClass` row and never read as such by any Range-support consumer).
 * `null` for every OTHER `endpointClass` (Range-support witnesses never write
 * this column).
 *
 * **[rangeSupported] is REPURPOSED on one row.**
 * For the `(serverId, "`[com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD]`")`
 * row, this column carries a `download.view` DOWNLOADS-ENABLED verdict,
 * NOT HTTP Range support (no schema bump; a boolean-or-unknown verdict
 * following the `rangeSupported` column precedent) — `null` = never
 * witnessed a typed downloads-disabled failure (primary `download.view`
 * fetch stays live); `false` = a witnessed typed downloads-disabled failure
 * (`SubsonicDownloadWitnessSink` in `network.subsonic`) — callers fall back
 * to `stream.view?format=raw` for subsequent tracks on this server. This
 * column is NEVER written `true` by that sink (there is no
 * positive-confirmation path — the verdict starts unknown with the primary
 * unchanged, which the row's ABSENCE satisfies, not an explicit `true`).
 * This mirrors [negotiatedScheme]'s own precedent: a single generic column,
 * its concrete meaning scoped entirely by which `endpointClass` row it
 * belongs to.
 */
@Entity(
    tableName = "server_endpoint_dossier",
    primaryKeys = ["serverId", "endpointClass"],
)
data class ServerEndpointDossierEntity(
    val serverId: String,
    /** Denormalized off [ServerEnrollmentEntity.lane] at witness time —
     *  saves a join for the common "which lane's quirk is this" read, and
     *  survives a (hypothetical) re-enrollment under a
     *  different `serverId` without silently mixing lanes. */
    val lane: ServerLane,
    val endpointClass: String,
    /** The server's self-reported version/build string at the moment of the
     *  most recent witness (Subsonic `version`, Jellyfin `ServerVersion`,
     *  Plex `X-Plex-Version`, etc. — lane-specific extraction). Null if the
     *  endpoint's witness never carried one, or if it was never captured by
     *  the probing caller. */
    val serverVersionOrBuild: String? = null,
    /** `null` = never witnessed; `true`/`false` = the [attestationSource]
     *  verdict for this endpoint class as of [lastAttestedAtMs]. */
    val rangeSupported: Boolean? = null,
    val attestationSource: AttestationSource,
    /** Wall-clock instant of the MOST RECENT witness (epoch ms) — refreshed
     *  on every [ServerEndpointDossierDao.recordWitness] call, not just the
     *  first. */
    val lastAttestedAtMs: Long,
    /** Lifetime witness count for this `(serverId, endpointClass)` pair.
     *  Starts at 1 on first witness (the row is born already-witnessed-once,
     *  not witnessed-zero-times) and increments by 1 on every subsequent
     *  [ServerEndpointDossierDao.recordWitness] call. */
    val witnessCount: Int,
    /** `null` unless this is the `(serverId, "subsonic-auth")` row — see
     *  class KDoc "[negotiatedScheme]". */
    val negotiatedScheme: String? = null,
)
