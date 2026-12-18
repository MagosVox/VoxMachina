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
 * One row per witnessed network-track identity — the **three-witness identity
 * store**. SCHEMA v38 (`MIGRATION_37_38`) creates this table.
 *
 * **Why this table exists.** A network track's identity is bound
 * today to the server-issued id ([nativeId]) — a Subsonic songId or Jellyfin
 * ItemId, both documented-churny across a server rescan, retag, path move, or
 * ID-quake (Navidrome 0.55 precedent). This row durably records the OTHER two
 * witnesses (metadata shadow tuple + MBID, and locator) alongside the
 * volatile [nativeId], so [com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver]
 * can re-derive identity after a churn event rather than dangling.
 *
 * **Lineage.** Shape mirrors
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity]'s own
 * witness-columns + [orphanedSinceMs] grace-clock idiom, with three named
 * deltas: (1) the volatile id here is SERVER-issued, not a local scan
 * generation — the trigger for re-resolution is server-observed absence, not
 * a `.drop(1)` StateFlow; (2) three network witness TIERS ([WitnessTier])
 * replace [EnrichmentEntity]'s five audio-property anchor columns; (3) this
 * is a genuinely new store — no existing table to bolt onto.
 *
 * **[nativeId] — SESSION CACHE KEY ONLY, never identity.** No code
 * path may treat this column as durable truth; it exists purely so a live
 * browse/playback session can look a row up cheaply by the id the server
 * handed back THIS session. Cross-session/cross-churn identity is always
 * mediated by the resolver cascade over [mbid] / the shadow tuple / the
 * locator — never by comparing [nativeId] values across two different server
 * observations.
 *
 * **Metadata shadow tuple (witness 2).**
 * [artist]/[album]/[title]/
 * [trackNumber]/[durationSec] — the server's own catalog claim for this
 * track at the moment of the most recent witness. [mbid], when served, is
 * the STRONGEST witness: it survives even a full server
 * rebuild, originating outside the server entirely. A null [mbid] on a row
 * stamped before the wire carried it is the honest absence of evidence, not
 * a bug.
 *
 * **Locator (witness 3).** [locatorPath] (full server-relative path,
 * when the directory response carries one) and [locatorBasename] (the
 * filename leaf alone) — basename is preferred over the full path for
 * matching (NAS-remount survivability) even though both are stored.
 * **Credential-free.** Neither column may ever carry query-
 * string auth material — the directory-listing path/filename fields this
 * column is sourced from carry none by construction (Subsonic `Child.path` /
 * Jellyfin `MediaSources[].Path` are catalog paths, not stream URLs), but a
 * caller populating this column MUST NOT substitute a decorated stream URI.
 *
 * **[witnessTier].** [WitnessTier.MBID_ANCHORED] >
 * [WitnessTier.SERVER_METADATA] > [WitnessTier.LOCATOR_ONLY] — see that
 * enum's own KDoc. Assigned at stamp time from
 * [com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver.tierFor],
 * itself computed over evidence MERGED with whatever the row already held
 * (see [NetworkTrackWitnessDao.upsertWitness]'s own KDoc on evidence never
 * degrading on absence) — a re-browse that
 * momentarily omits a field never demotes the row, since the merge never
 * loses evidence the row already earned. Cross-row promotion on a resolver
 * match (a different `nativeId` re-anchored onto this row) is a distinct,
 * not-yet-built write path via
 * [com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver.healedTier].
 *
 * **[orphanedSinceMs] (grace clock).** Mirrors
 * [EnrichmentEntity.orphanedSinceMs] exactly — null while the row is
 * observed live (a browse-time stamp of the SAME `(serverId, nativeId)` pair
 * clears it), set only by a completed re-resolution pass that failed to
 * re-anchor this row (not yet written by anything).
 * **No eviction path exists on this DAO** (contrast [EnrichmentAnchorReconciler]'s
 * grace-window delete) — "no destructive prune" is absolute here, not
 * time-bounded; [ghost] is the only lawful degradation.
 *
 * **[ghost] — explicit discriminant, never inferred.**
 * Mirrors
 * [com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry]'s
 * sealed `Resolved`/`Ghost` idiom, reused verbatim in law: a row
 * the re-resolution sweep could not re-anchor after its grace window is
 * marked [ghost] `true`, never silently dropped from query results. `false`
 * for every row today — [ghost] has no writer yet; the re-resolution
 * sweep will be its first live producer.
 *
 * **[lastWitnessedAtMs].** Wall-clock instant of the most recent browse-time
 * witness (epoch ms) — refreshed on every [NetworkTrackWitnessDao.upsertWitness]
 * call that reaches a write, mirrors [ServerEndpointDossierEntity.lastAttestedAtMs]'s
 * own "refreshed on every witness, not just the first" discipline — except
 * when the idempotent-write elision skips a byte-identical no-op on a
 * live, non-ghosted row; see [NetworkTrackWitnessDao.upsertWitness] KDoc.
 *
 * **Uniqueness.** `(serverId, nativeId)` is unique (this table's own
 * "session cache key" grain) — [NetworkTrackWitnessDao.upsertWitness] is an
 * update-else-insert keyed on that pair ([NetworkTrackWitnessDao.upsertWitnesses]
 * applies the same rule a page at a time), same read-then-write `@Transaction`
 * idiom as [TlsPinDao.recordOrConfirmPin]/[ServerEndpointDossierDao.recordWitness]
 * (composite-conflict-target `ON CONFLICT` parses on a real device but not
 * this project's Robolectric JVM test double — those DAOs' own KDoc
 * documents the full account of why this project never uses the
 * single-statement upsert form).
 */
@Entity(
    tableName = "network_track_witness",
    indices = [
        Index(value = ["serverId", "nativeId"], unique = true),
        Index(value = ["serverId", "mbid"]),
        Index(value = ["serverId", "locatorBasename"]),
    ],
)
data class NetworkTrackWitnessEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0L,
    val serverId: String,
    val lane: ServerLane,

    /** Session cache key ONLY — see class KDoc "[nativeId]" paragraph. */
    val nativeId: String,

    val artist: String?,
    val album: String?,
    val title: String?,
    val trackNumber: Int?,
    val durationSec: Int?,

    /** MusicBrainz recording id, when served — see class KDoc "Metadata
     *  shadow tuple" paragraph. */
    val mbid: String?,

    val locatorPath: String?,
    val locatorBasename: String?,

    /** Witness tier — see class KDoc "[witnessTier]" paragraph. */
    val witnessTier: WitnessTier,

    /** Grace clock — see class KDoc "[orphanedSinceMs]" paragraph. Null
     *  for every row (no writer yet). */
    val orphanedSinceMs: Long? = null,

    /** Explicit ghost discriminant — see class KDoc "[ghost]"
     *  paragraph. `false` for every row (no writer yet). */
    val ghost: Boolean = false,

    /** See class KDoc "[lastWitnessedAtMs]" paragraph. */
    val lastWitnessedAtMs: Long,
)
