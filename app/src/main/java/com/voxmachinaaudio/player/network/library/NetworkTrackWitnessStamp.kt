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
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEvidence
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.data.db.WITNESS_STAMP_CHUNK
import kotlinx.coroutines.CancellationException

/**
 * The single stamp primitive every lane's browse path calls, a page in
 * transactions of at most [WITNESS_STAMP_CHUNK] stamps.
 *
 * **Why a shared extension, not per-lane duplication.** [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]
 * and [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]
 * both need the IDENTICAL sequence — compute the locator basename from
 * the locator path, upsert (tier recomputation itself lives in
 * [decideWitnessWrite], shared by [NetworkTrackWitnessDao.upsertWitness] and
 * [NetworkTrackWitnessDao.upsertWitnesses], see below) — and this is the one
 * site both lanes' own KDoc "sibling-parity audit" discipline expects to
 * find identical.
 *
 * **Browse-time, off the audio thread.** Callers invoke this from
 * inside their own `suspend` browse collection (the SAME coroutine context
 * already fetching the page over the network) — never from a playback/
 * prewarm/reconnect call site. This function itself performs no I/O beyond
 * the [NetworkTrackWitnessDao] writes.
 *
 * **Basename derivation ([witnessStampOf]).** The filename leaf of the locator path —
 * NAS-remount survivability prefers the basename over the full
 * path for matching, though both are stored. Splits on `/` only for a POSIX
 * path, and on both `\` and `/` for a Windows path (a drive letter followed by a separator, or a
 * `\\` UNC prefix); a bare filename with no separator is returned unchanged, and a path ending in
 * a separator yields no basename.
 *
 * **[WitnessTier] is not computed here.** Tier
 * recomputation happens in [decideWitnessWrite] (shared by
 * [NetworkTrackWitnessDao.upsertWitness] and
 * [NetworkTrackWitnessDao.upsertWitnesses]), over evidence merged with
 * whatever the row already held — see [NetworkTrackWitnessDao.upsertWitness]'s
 * own "evidence never degrades on absence" KDoc paragraph. A
 * caller-side [com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver.tierFor]
 * call at THIS site would duplicate that logic and, worse, would compute the
 * tier from fresh-observation-only evidence — exactly the silent-demotion
 * shape.
 *
 * **Exception isolation.** The witness store is a best-effort
 * observation, never the browse's own user-facing contract — a write
 * failure here (a SQLite exception, say) is caught and logged, never
 * propagated, so a witness-store fault can never fail an otherwise-healthy
 * browse (a failed chunk rolls back alone and the rest still write).
 * [CancellationException] is rethrown unconditionally (structured concurrency — a cancelled
 * coroutine must stay cancelled).
 */
internal suspend fun NetworkTrackWitnessDao.stampNetworkTracks(
    serverId: String,
    lane: ServerLane,
    stamps: List<NetworkTrackWitnessEvidence>,
    nowMs: Long,
) {
    // One transaction per chunk keeps the bound-variable count safe and stops a very large
    // listing from holding the writer for its whole length; a failed chunk rolls back alone.
    for (chunk in stamps.chunked(WITNESS_STAMP_CHUNK)) {
        try {
            upsertWitnesses(serverId = serverId, lane = lane, stamps = chunk, atMs = nowMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "stampNetworkTracks: witness store write failed for server=$serverId, browse unaffected", e)
        }
    }
}

/**
 * The leaf of a server catalog [path]; null for a null path or an empty leaf. A Windows path (a
 * drive-letter prefix such as `C:\`, or a UNC `\\` prefix) splits on both `\` and `/`; any other
 * path splits on `/` only, so a POSIX file name that contains `\` stays whole.
 */
internal fun serverPathBasename(path: String?): String? {
    if (path == null) return null
    val separators = if (isWindowsPath(path)) charArrayOf('\\', '/') else charArrayOf('/')
    return path.substring(path.lastIndexOfAny(separators) + 1).takeIf { it.isNotEmpty() }
}

/**
 * The directory names of a server catalog [path], root first, split as [serverPathBasename] splits
 * it; the leaf (the file) is not included, and empty segments are dropped.
 */
internal fun serverPathDirectories(path: String): List<String> {
    val separators = if (isWindowsPath(path)) charArrayOf('\\', '/') else charArrayOf('/')
    return path.split(*separators).dropLast(1).filter { it.isNotEmpty() }
}

private fun isWindowsPath(path: String): Boolean =
    path.startsWith("\\\\") || (path.length >= 3 && path[0].isLetter() && path[1] == ':' && (path[2] == '\\' || path[2] == '/'))

/**
 * Builds one track's stamp evidence; its locator basename is the leaf of
 * [locatorPath] (see [serverPathBasename]; an empty leaf becomes null).
 */
internal fun witnessStampOf(
    nativeId: String,
    artist: String?,
    album: String?,
    title: String?,
    trackNumber: Int?,
    durationSec: Int?,
    mbid: String?,
    locatorPath: String?,
): NetworkTrackWitnessEvidence = NetworkTrackWitnessEvidence(
    nativeId = nativeId,
    artist = artist,
    album = album,
    title = title,
    trackNumber = trackNumber,
    durationSec = durationSec,
    mbid = mbid,
    locatorPath = locatorPath,
    locatorBasename = serverPathBasename(locatorPath),
)

private const val TAG = "NetworkTrackWitnessStamp"
