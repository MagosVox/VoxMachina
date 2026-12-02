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
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One row per enrolled native-tongue server (Subsonic/Jellyfin/Plex) — the
 * user-managed counterpart to [com.voxmachinaaudio.player.network.discovery.DiscoveredDevice]'s
 * SSDP-discovered DLNA servers.
 *
 * **Lifetime contract — user-managed only.** A row here is NEVER
 * removed by any `expiresAt`-shaped mechanism and NEVER removed by a
 * reconcile-on-absence sweep — both are the SSDP/DLNA discovery lifecycle's
 * own machinery ([com.voxmachinaaudio.player.network.discovery.NetworkDiscoveryManager],
 * [com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator]),
 * which is an entirely separate, non-Room, in-memory subsystem this table
 * shares no code path with. By construction, nothing that prunes a stale
 * SSDP-discovered device can reach this table at all. [ServerEnrollmentDao]
 * exposes exactly one deletion primitive — [ServerEnrollmentDao.unenroll] —
 * for the explicit, user-initiated "remove this server" action;
 * no age/last-seen/absence-driven delete
 * query exists on this DAO by construction (see that interface's own KDoc).
 *
 * **`serverId` is the stable key**, not a Room autogenerate surrogate — every
 * sibling table ([ServerEndpointDossierEntity], the
 * per-server credential keystore rows) joins against it, and
 * [NetworkCredentialKeystore][com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystore]
 * keys its encrypted rows by this same string outside Room entirely. Its
 * value is opaque to this table, which is agnostic to how the caller mints
 * the id; enrolling with an existing `serverId` lands on the SAME row via
 * [ServerEnrollmentDao.enroll]'s `REPLACE` conflict strategy.
 *
 * **`hostAuthority` is the egress read-key (charter §XI).**
 * [com.voxmachinaaudio.player.network] EgressPolicy's enrolled
 * admission sub-mechanism
 * reads THIS column directly — never a cached/derived copy — to authorize a
 * request against an enrolled host. Scheme+host+port authority string (e.g.
 * `https://music.example.com:4040`), no path/query. Any change to a
 * server's URL (an admin moves the box, DDNS re-resolves under a new
 * scheme, etc.) must go through [ServerEnrollmentDao.updateHostAuthority] —
 * a dedicated, narrowly-scoped write so the egress-authorizing column is
 * never silently stale relative to whatever the rest of the row says.
 *
 * **MUST be [com.voxmachinaaudio.player.network.util.EgressPolicy]-canonical.**
 * Every write to this column MUST store the output of
 * [com.voxmachinaaudio.player.network.util.EgressPolicy.authorityOf] —
 * lower-cased scheme and host, explicit port always rendered when the source
 * URL specified one (never elided even when it equals the scheme's default
 * port), never rendered when the source URL specified none. [EgressPolicy] is
 * the single owner of this canonical form — see that function's own KDoc for
 * the full normalization contract. A row written outside that contract (mixed
 * case, or a differently-elided port) will silently fail to match an
 * otherwise-identical request URL at admission time.
 *
 * **Dual-mouth servers.** A single physical
 * box exposing both a Subsonic API and a Jellyfin API enrolls as TWO rows —
 * one per [lane] — sharing the same [hostAuthority]. No coalescence
 * heuristic is built; [hostAuthority] is therefore deliberately NOT unique
 * (indexed, not uniquely indexed) — see the `@Entity` block below.
 *
 * **[needsCredentials] / [credentialRejected].
 * Added by `MIGRATION_35_36`.** Both are store-backed (not in-memory) so
 * either state survives a process restart.
 * - [needsCredentials]: the startup orphan sweep's sub-case (c) — an
 *   enrolled row whose [com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystore]
 *   entry is MISSING (never a whole-row unenroll) flips this `true`.
 *   Cleared the moment [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.editCredentials]
 *   succeeds for this `serverId`.
 * - [credentialRejected]: the POSITIVE-REJECTION path — set only after
 *   an attested Subsonic `error.code=40` survives one ladder renegotiation
 *   attempt (never on an ops failure — timeout/5xx/unreachable). Cleared on
 *   the next successful `editCredentials`.
 *
 * **[serverFingerprint] — corroborated reattachment. Added by
 * `MIGRATION_37_38`.** A corroborating SERVER-MINTED identity — Jellyfin
 * `/System/Info/Public` `Id` (already fetched as corroboration-only per
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinSystemInfoPublic.serverId]'s
 * own KDoc) or Plex's `machineIdentifier`. **The Subsonic lane writes
 * `null` by construction:** the
 * Subsonic REST API mints no server-issued identifier, and an
 * address-derived proxy (such as `hostAuthority|apiVersion`) must never
 * stand in for one, since it would let a different server at a vacated
 * address corroborate as the same one. **Reattachment mechanics:** see
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 * own `attemptReattachment`/`unenroll` KDoc. Every lane still mints a fresh
 * `serverId = UUID.randomUUID()` unconditionally at enroll (this column
 * plays no part in `serverId` MINTING), but on a Jellyfin or Plex enroll's success
 * this column is read against every [AbandonedServerIdentityEntity] (this
 * package) dead-letter row sharing the new row's `(lane, serverFingerprint)`
 * (`AbandonedServerIdentityDao.byFingerprintAndLane` — `hostAuthority` plays
 * no part in this read; it remains this entity's own egress key, a
 * separate concern); an exact, unambiguous
 * (exactly-one-candidate) non-null corroboration re-keys the abandoned
 * `serverId`'s `network_track_witness` rows onto the new one
 * (drop-not-misattribute at the server grain — any ambiguity or mismatch
 * mints a fresh identity, never guesses). Null for a row means "no
 * server-minted identity": every Subsonic row, a legacy enrollment
 * predating reattachment, or a GUID lane whose negotiation genuinely yielded none; null
 * is never treated as a wildcard match on either side of the comparison.
 */
@Entity(
    tableName = "enrolled_server",
    indices = [Index(value = ["hostAuthority"])],
)
data class ServerEnrollmentEntity(
    @PrimaryKey val serverId: String,
    val lane: ServerLane,
    val hostAuthority: String,
    val friendlyName: String,
    /** Wall-clock instant this server was first enrolled (epoch ms) — the
     *  same "grant instant" role [LibraryRootEntity.grantedAt] plays for SAF
     *  tree grants. */
    val createdAt: Long,
    /** Startup orphan-sweep sub-case (c) — see class KDoc. Never removes the
     *  row; only signals "re-enter credentials" to a UI consumer. */
    val needsCredentials: Boolean = false,
    /** Positive-rejection re-prompt state — see class KDoc. */
    val credentialRejected: Boolean = false,
    /** See class KDoc "[serverFingerprint]" paragraph. */
    val serverFingerprint: String? = null,
)
