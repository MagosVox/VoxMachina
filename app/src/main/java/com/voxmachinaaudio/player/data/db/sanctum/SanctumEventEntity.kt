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

package com.voxmachinaaudio.player.data.db.sanctum

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

/**
 * Event-log spine row.
 *
 * One row per meaningful observation drawn from already-published engine
 * truth (`PlaybackDiagnostics`, `trackTransitions`, `sessionCompleted`,
 * `sessionPaused`) or from direct UI/library call sites (ui_gesture rows,
 * library_scan_* rows).
 *
 * **Schema invariants (load-bearing):**
 *  - `endTs >= startTs` for every row; point events set `endTs == startTs`.
 *  - `axis` is drawn from a closed vocabulary (including `laurel_conferred`,
 *    `dac_laurel_conferred`, and the four segregated wayward conferral axes
 *    `heretical_laurel_conferred`, `penitent_laurel_conferred`,
 *    `heretical_route_laurel_conferred`, `penitent_route_laurel_conferred`).
 *    [SanctumEventDao] exposes the per-axis query surface but does not
 *    itself maintain the vocabulary index. New axes must be added to this vocabulary
 *    deliberately, never ad hoc.
 *  - `value` vocabulary is axis-dependent and verbatim from the source
 *    publisher (no `else -> "Other"` collapse).
 *  - `intValue` carries four lawful semantics today, each scoped to a
 *    distinct axis: `library_scan_*` basis points, `fault` id watermark,
 *    `session` attribute bitmask (bit 0 = BP_PURE, bit 1 = CONVOLVER_ACTIVE),
 *    `augury_unlock` precision flag (bit 0 = 1 → precise event-time write;
 *    bit 0 = 0 → install-time approximate fixup row). All other axes emit
 *    `intValue = null`. A future fifth semantic requires an explicit
 *    amendment and a named bit-constant declaration mirroring the BP_PURE_BIT /
 *    CONVOLVER_BIT / AUGURY_UNLOCK_PRECISE_BIT pattern.
 *  - `localHour` is computed at row-emission time from `startTs` (the rare
 *    interval that spans an hour boundary is attributed to the start hour).
 *  - Identity columns (`songId`, `albumId`, `artistId`, `deviceKey`) are
 *    denormalized; null for axes where they do not apply.
 *  - Display columns (`albumDisplayName`, `albumDisplayArtist`) are
 *    forward-denormalized from the live album identity at session-open time.
 *    They exist so the Refrain survives a
 *    future album-identity re-key: `albumId` is frozen at write time and orphans
 *    when the discriminator cascade re-splits an edition into a new `albumId`,
 *    but the denormalized display string persists. Null for axes where they do not
 *    apply, and null on every row written before the column existed — those
 *    rows degrade to a live-join fallback and, failing that, null-drop (absent), NEVER
 *    misattribution to the wrong album.
 *    Staleness caveat: the string reflects the album identity AT WRITE TIME; a
 *    later retag does not update prior rows. This is the identical
 *    denormalization-staleness tradeoff documented on
 *    [com.voxmachinaaudio.player.share.SanctumArchive.SongWitnessRow]'s
 *    `title`/`artist` fields (captured at last-witness, not live-joined).
 */
@Entity(
    tableName = "sanctum_events",
    indices = [
        Index(name = "idx_axis_value", value = ["axis", "value"]),
        Index(name = "idx_dayKey", value = ["dayKey"]),
        Index(name = "idx_deviceKey", value = ["deviceKey"]),
        Index(name = "idx_songId", value = ["songId"]),
        Index(name = "idx_session_start_ts", value = ["axis", "startTs"]),
        Index(name = "idx_songFingerprint", value = ["songFingerprint"]),
    ],
)
@Serializable
data class SanctumEventEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val startTs: Long,
    val endTs: Long,
    val dayKey: String,
    val axis: String,
    val value: String,
    val intValue: Long? = null,
    val songId: Long? = null,
    val albumId: Long? = null,
    val artistId: String? = null,
    val deviceKey: String? = null,
    val localHour: Int,
    /**
         * Forward-denormalized album display name (the album title) captured from the
         * live album identity at session-open.
         * `= null`-defaulted — matching the `albumId`/`artistId`/`deviceKey` nullable
         * pattern above. The default is load-bearing: it keeps `sanctum_events` archive
         * export/import a lossless direct-entity pass-through (the archive serializes the
         * entity directly, not via a lossy DTO), and it lets `ignoreUnknownKeys` decode
         * pre-bump archives that lack this key. Null on every row written before the
         * column existed.
         */
    val albumDisplayName: String? = null,
    /**
     * Forward-denormalized album display artist captured alongside
     * [albumDisplayName] at session-open. The Refrain album line renders
     * `"$albumDisplayName — $albumDisplayArtist"`, mirroring the live-join form
     * `"${song.album} — ${song.artist}"` it replaces; both parts are therefore
     * stamped. Same `= null`-default rationale as [albumDisplayName].
     */
    val albumDisplayArtist: String? = null,
    /**
         * Stable-anchor stamp for the song axis.
         * Captured at track-start from the live [SongEntity][com.voxmachinaaudio.player.data.db.SongEntity]
         * via the SAME text fingerprint primitive
         * [com.voxmachinaaudio.player.data.dedup.fingerprintOf] that keys `logical_song`
         * (`"title|artist|durationBucket30ms"`, `Fingerprinter.kt:55-64`) — NOT the
         * display stamp ([albumDisplayName]/[albumDisplayArtist] are album-identity strings; this is
         * a song-identity key).
         *
         * **Purpose — survive a future `songId` re-key.** `songId` is a MediaStore `_ID` or
         * filesystem synthetic id: an archive restore onto a new device, an in-place
         * MediaStore re-index, or a file move all reassign it, stranding historical rows on
         * the old id. [songFingerprint] is durable across those events (it is a deterministic
         * function of stable tag/duration fields, not of any device-assigned id), so a
         * read-time resolver can walk `songFingerprint → logical_song → membership →
         * current songId` to recover the Refrain. See
         * `Doctrine/architecture.md` §"Sanctum Identity Persistence — Stable-Anchor
         * Recovery" for the two-halves pattern this stamp implements (write-time stamp +
         * read-time live-anchor remap).
         *
         * **Non-unique by design.** `logical_song.fingerprint` is intentionally not unique
         * (a listener-initiated split can produce two groups sharing one fingerprint,
         * [LogicalSongEntity][com.voxmachinaaudio.player.data.db.LogicalSongEntity]
         * KDoc) — the read-side resolver drops (never re-merges) a fingerprint that matches
         * more than one current `logical_song` row.
         *
         * **Forward-only, additive-nullable** — matching [albumDisplayName]. Null on every
         * row written before the column existed; null on axes where song identity does
         * not apply. No backfill; historical loss on this column is accepted.
         */
    val songFingerprint: String? = null,
)
