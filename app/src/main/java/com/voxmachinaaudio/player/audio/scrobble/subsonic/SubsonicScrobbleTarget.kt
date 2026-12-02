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

package com.voxmachinaaudio.player.audio.scrobble.subsonic

import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleTarget
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider

/**
 * [ScrobbleTarget] implementation for a single enrolled Subsonic/OpenSubsonic
 * server.
 *
 * **Real-time half only.** [nowPlaying] is this class's ENTIRE production
 * surface — it calls [SubsonicApiClient.scrobble] with `submission=false`,
 * mirroring [com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmTarget]/
 * [com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzTarget]'s
 * own now-playing-only [ScrobbleTarget] contract. The THRESHOLD submission
 * half (`submission=true`) is NOT this class's concern: [ScrobbleOrchestrator.dispatchThresholdReached]'s
 * existing generic insert loop already persists a [com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity]
 * per enabled+interested target (this target included) carrying
 * [ScrobbleMetadata.nativeSongId] — [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionPass.submitSubsonic]
 * is the batch-side producer of the `submission=true` call, wholly decoupled
 * from this class's lifetime (a batch row survives this target being
 * unregistered — see that function's own KDoc). Mirrors the
 * "nowPlaying realtime vs threshold batch" split for Last.fm/ListenBrainz
 * exactly, just with the DAO-insert half already generic rather than
 * target-specific.
 *
 * **[isInterested] — the null-`nativeSongId` shape.** `scrobble.view`
 * REQUIRES the Subsonic catalog song id ([ScrobbleMetadata.nativeSongId]).
 * [com.voxmachinaaudio.player.network.library.NetworkExtensions]'s
 * `scrobbleMetadataForTrack()` (the producer wire) populates
 * [ScrobbleMetadata.nativeSongId] for every track whose
 * [com.voxmachinaaudio.player.network.library.NetworkTrack.advertised] is
 * [com.voxmachinaaudio.player.network.library.Advertised.SourceFile] —
 * i.e. every track from a native-lane source (Subsonic included). The
 * `nativeSongId == null` case this method still gates on is therefore the
 * ORDINARY one for a mixed library: local-library and DLNA tracks (whose
 * `advertised` is never `SourceFile`) — those events reach this target
 * unconditionally (any registered target sees every session), and this
 * gate is what keeps them from being treated as Subsonic-submittable. A
 * native track whose id failed to propagate for some other reason (a future
 * defect at the mapping site) would present the same shape and is handled
 * identically — no distinction is made or attempted. Per [ScrobbleTarget.isInterested]'s
 * own contract, [ScrobbleOrchestrator] excludes this target from BOTH the
 * DAO insert and the [nowPlaying] call for that event — no orphan
 * `subsonic:<serverId>` row that can never submit is ever created. One WARN
 * log line marks the skip for diagnostics; this is expected, ordinary
 * behaviour for every non-native/DLNA/local track this listener plays (most
 * of them, for a mixed library), not a fault — so it logs at WARN, not ERROR,
 * and never throws.
 */
class SubsonicScrobbleTarget(
    private val serverId: String,
    private val apiClient: SubsonicApiClient,
    private val credentialProvider: SubsonicCredentialProvider,
    private val enabledProvider: () -> Boolean = { true },
) : ScrobbleTarget {

    override val serviceId: String = ScrobbleDispatchRegistry.SUBSONIC_PREFIX + serverId

    override fun isEnabled(): Boolean = enabledProvider()

    override fun isInterested(meta: ScrobbleMetadata): Boolean {
        if (meta.nativeSongId == null) {
            Log.w(TAG, "Not interested in '${meta.trackTitle}' — nativeSongId is null; scrobble.view cannot submit without a catalog song id")
            return false
        }
        // Cross-server isolation. With two enrolled Subsonic servers, every
        // registered target sees every session; an unscoped gate would let server
        // A's target scrobble server B's track (nativeSongId ids are per-server
        // catalog ids, not globally unique). meta.sourceServerId is
        // null-or-populated in lockstep with nativeSongId (same producer gate,
        // ScrobbleMetadata's own KDoc) — this branch is defensive against a future
        // non-null-sourceServerId producer that doesn't share that lockstep
        // guarantee.
        if (meta.sourceServerId != null && meta.sourceServerId != serverId) {
            Log.w(
                TAG,
                "Not interested in '${meta.trackTitle}' — sourceServerId=${meta.sourceServerId} " +
                    "does not match this target's server=$serverId",
            )
            return false
        }
        return true
    }

    override suspend fun nowPlaying(meta: ScrobbleMetadata) {
        if (!enabledProvider()) return
        // Defensive redundancy: isInterested() already gates a null nativeSongId
        // at the orchestrator's pre-filter, so this branch should be unreachable
        // in production — mirrors the belt-and-suspenders posture ScrobbleOrchestrator
        // itself uses for blank artist/title (fromSong/fromDidl already reject them,
        // onTrackSessionStarted re-checks anyway).
        val nativeSongId = meta.nativeSongId ?: return
        try {
            apiClient.scrobble(
                credential = credentialProvider,
                id = nativeSongId,
                timeMs = System.currentTimeMillis(),
                submission = false,
            )
        } catch (e: Exception) {
            VoxLog.e(TAG, "nowPlaying failed for $serviceId", e)
        }
    }

    private companion object {
        private const val TAG = "SubsonicScrobbleTarget"
    }
}
