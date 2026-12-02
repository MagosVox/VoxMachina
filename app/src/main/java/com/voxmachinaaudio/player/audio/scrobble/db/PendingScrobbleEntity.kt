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

package com.voxmachinaaudio.player.audio.scrobble.db

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata

/**
 * Offline scrobble queue entry. Persisted to Room until successfully submitted
 * to the target service (Last.fm or ListenBrainz), or until dead-lettered
 * (see [deadLetteredAtMs]).
 *
 * [serviceId] identifies the target service ("lastfm"/"listenbrainz" exact,
 * or "subsonic:&lt;serverId&gt;" prefix-form for the native lane — see
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry]).
 * [retryCount] tracks WorkManager retry attempts; not used for backoff logic
 * (WorkManager owns backoff) but surfaced for diagnostics.
 */
@Entity(tableName = "pending_scrobbles")
data class PendingScrobbleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val serviceId: String,
    val artist: String,
    val trackTitle: String,
    val album: String?,
    val albumArtist: String?,
    val durationMs: Long,
    val trackNumber: Int?,
    val mbid: String?,
    /** Wall-clock time (epoch ms) when the scrobble threshold was reached. */
    val timestampMs: Long,
    val retryCount: Int = 0,
    /**
     * Catalog song id from a native-lane source (Subsonic `id`) —
     * required payload for `scrobble.view`. Null for local/DLNA rows.
     * Mirrors [ScrobbleMetadata.nativeSongId]; Last.fm/ListenBrainz
     * submission code never reads this column.
     */
    val nativeSongId: String? = null,
    /**
     * Wall-clock time (epoch ms) this row was dead-lettered by
     * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionWorker]
     * — an unresolved [serviceId] (unknown, or a recognized `subsonic:`
     * prefix with no live handler). A dead-lettered row is excluded from
     * [com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDao.getAll]
     * (never resubmitted) but is NEVER deleted (never silently vanished) —
     * see [com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDao.getDeadLettered]
     * for visibility. Null for a row still eligible for submission.
     */
    val deadLetteredAtMs: Long? = null,
    /**
     * Mirrors [ScrobbleMetadata.sourceServerId] — the native-lane server this
     * row's track came from.
     * Not consumed by [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionPass.submitSubsonic]
     * itself (that method already routes strictly by `serviceId`'s own
     * `subsonic:&lt;serverId&gt;` prefix); this column exists so a row's
     * origin survives round-trip for the same cross-server-isolation reason
     * [nativeSongId] does — diagnostic/defensive parity, not a second routing
     * key.
     */
    val sourceServerId: String? = null,
) {
    companion object {
        fun fromMetadata(
            meta: ScrobbleMetadata,
            serviceId: String,
            timestampMs: Long,
        ): PendingScrobbleEntity = PendingScrobbleEntity(
            serviceId = serviceId,
            artist = meta.artist,
            trackTitle = meta.trackTitle,
            album = meta.album,
            albumArtist = meta.albumArtist,
            durationMs = meta.durationMs,
            trackNumber = meta.trackNumber,
            mbid = meta.mbid,
            timestampMs = timestampMs,
            nativeSongId = meta.nativeSongId,
            sourceServerId = meta.sourceServerId,
        )
    }
}
