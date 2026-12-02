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

package com.voxmachinaaudio.player.network.library

import android.util.Log
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerLane
import kotlinx.coroutines.CancellationException

/**
 * The single stamp primitive both native lanes' `toNetworkTrack` mapping
 * sites call.
 *
 * **Why a shared extension, not per-lane duplication.** [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]
 * and [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]
 * both need the IDENTICAL sequence — compute [locatorBasename] from
 * [locatorPath], upsert (tier recomputation itself now lives inside
 * [NetworkTrackWitnessDao.upsertWitness], see below) — and this is the one
 * site both lanes' own KDoc "sibling-parity audit" discipline expects to
 * find identical.
 *
 * **Browse-time, off the audio thread.** Callers invoke this from
 * inside their own `suspend` browse collection (the SAME coroutine context
 * already fetching the page over the network) — never from a playback/
 * prewarm/reconnect call site. This function itself performs no I/O beyond
 * the one [NetworkTrackWitnessDao] write.
 *
 * **[locatorBasename] derivation.** The filename leaf of [locatorPath] —
 * NAS-remount survivability prefers the basename over the full
 * path for matching, though both are stored. Splits on `/` only (server
 * catalog paths from both lanes are POSIX-shaped; a bare filename with no
 * separator round-trips unchanged via `substringAfterLast`).
 *
 * **[WitnessTier] is not computed here.** Tier
 * recomputation now happens INSIDE [NetworkTrackWitnessDao.upsertWitness]
 * itself, over evidence merged with whatever the row already held — see that
 * method's own "evidence never degrades on absence" KDoc paragraph. A
 * caller-side [com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver.tierFor]
 * call at THIS site would duplicate that logic and, worse, would compute the
 * tier from fresh-observation-only evidence — exactly the silent-demotion
 * shape.
 *
 * **Exception isolation.** The witness store is a best-effort
 * observation, never the browse's own user-facing contract — a write
 * failure here (a SQLite exception, say) is caught and logged, never
 * propagated, so a witness-store fault can never fail an otherwise-healthy
 * browse. [CancellationException] is rethrown unconditionally (structured
 * concurrency — a cancelled coroutine must stay cancelled).
 */
internal suspend fun NetworkTrackWitnessDao.stampNetworkTrack(
    serverId: String,
    lane: ServerLane,
    nativeId: String,
    artist: String?,
    album: String?,
    title: String?,
    trackNumber: Int?,
    durationSec: Int?,
    mbid: String?,
    locatorPath: String?,
    nowMs: Long,
) {
    val locatorBasename = locatorPath?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
    try {
        upsertWitness(
            serverId = serverId,
            lane = lane,
            nativeId = nativeId,
            artist = artist,
            album = album,
            title = title,
            trackNumber = trackNumber,
            durationSec = durationSec,
            mbid = mbid,
            locatorPath = locatorPath,
            locatorBasename = locatorBasename,
            atMs = nowMs,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "stampNetworkTrack: witness store write failed for server=$serverId, browse unaffected", e)
    }
}

private const val TAG = "NetworkTrackWitnessStamp"
