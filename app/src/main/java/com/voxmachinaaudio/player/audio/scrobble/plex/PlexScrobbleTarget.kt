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

package com.voxmachinaaudio.player.audio.scrobble.plex

import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleTarget
import com.voxmachinaaudio.player.network.plex.PlexApiClient
import com.voxmachinaaudio.player.network.plex.PlexCredentialProvider

/**
 * [ScrobbleTarget] implementation for a single enrolled Plex server. Mirrors
 * [com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTarget]'s
 * own real-time-half-only shape — [nowPlaying] is this class's ENTIRE
 * production surface.
 *
 * **Wire call — see
 * [com.voxmachinaaudio.player.network.plex.PlexTimelineReporter]'s own
 * class KDoc "Wire-call sharing" for the full account of why this class and
 * that one both ultimately call [PlexApiClient.reportTimeline].** This class
 * supplies `state = "playing"` and `time = 0` — mirroring
 * [SubsonicScrobbleTarget]'s own `submission = false` "now playing" ping
 * shape. [PlexApiClient.reportTimeline] takes no `partKey`; the `:/timeline`
 * `key` is `/library/metadata/{ratingKey}`, derived from the ratingKey —
 * this class's own `partKeyForNativeSongId` resolver is VESTIGIAL, see its
 * param KDoc below.
 *
 * **Threshold submission — NOT this class's concern.** Unlike
 * [SubsonicScrobbleTarget]'s own class KDoc (which names
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionPass.submitSubsonic]
 * as the batch-side producer for the `submission=true` half), no Plex
 * counterpart exists — see [ScrobbleDispatchRegistry.PLEX_PREFIX]'s own KDoc
 * for the full account.
 *
 * **[isInterested] — the null-`nativeSongId`/no-part-key shape.** Mirrors
 * [SubsonicScrobbleTarget.isInterested]'s own null-`nativeSongId` gate (the
 * native-lane provenance producer wire is already generic per
 * [com.voxmachinaaudio.player.network.library.NetworkExtensions]'s
 * `scrobbleMetadataForTrack` — see that function's own KDoc: it is gated on
 * `advertised is Advertised.SourceFile`, not a lane check, so it fires for
 * Plex tracks). Also mirrors [SubsonicScrobbleTarget]'s own cross-server
 * isolation guard ([ScrobbleMetadata.sourceServerId] scoping).
 */
/**
 * THIS CLASS STAYS DORMANT.
 * [com.voxmachinaaudio.player.network.plex.PlexTimelineReporter] (the
 * strict 3-state superset) is the sole live `:/timeline` wire —
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]
 * registers ONLY a
 * [com.voxmachinaaudio.player.network.plex.PlexTimelineReporter]
 * instance per enrolled server, never a [PlexScrobbleTarget]. No
 * [ScrobbleDispatchRegistry] factory is registered for `plex:`-prefixed keys
 * — [ScrobbleDispatchRegistry.PLEX_PREFIX] resolves
 * [ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler] for every
 * enrolled Plex server, asserted AND tested — this class remains a
 * zero-production-construction-site naming/registry groundwork artifact,
 * never activated.
 */
class PlexScrobbleTarget(
    private val serverId: String,
    private val apiClient: PlexApiClient,
    private val credentialProvider: PlexCredentialProvider,
    /**
     * This resolver is VESTIGIAL: [PlexScrobbleTarget] is DORMANT (zero
     * production callers, see class KDoc above), so `partKeyForNativeSongId`
     * feeds no live wire call. The Plex `:/timeline` wire value is `key =
     * /library/metadata/{ratingKey}`, not a Part key; [PlexTimelineReporter]
     * (the live wire owner) has no equivalent parameter. This parameter and its
     * `?: return` gate in [nowPlaying] below are left in place. Production
     * default `{ null }`.
     */
    private val partKeyForNativeSongId: (String) -> String? = { null },
    private val enabledProvider: () -> Boolean = { true },
) : ScrobbleTarget {

    override val serviceId: String = ScrobbleDispatchRegistry.PLEX_PREFIX + serverId

    override fun isEnabled(): Boolean = enabledProvider()

    override fun isInterested(meta: ScrobbleMetadata): Boolean {
        if (meta.nativeSongId == null) {
            Log.w(TAG, "Not interested in '${meta.trackTitle}' — nativeSongId is null; :/timeline cannot submit without a catalog ratingKey")
            return false
        }
        if (meta.sourceServerId != null && meta.sourceServerId != serverId) {
            Log.w(TAG, "Not interested in '${meta.trackTitle}' — sourceServerId=${meta.sourceServerId} does not match this target's server=$serverId")
            return false
        }
        return true
    }

    override suspend fun nowPlaying(meta: ScrobbleMetadata) {
        if (!enabledProvider()) return
        val ratingKey = meta.nativeSongId ?: return
        val partKey = partKeyForNativeSongId(ratingKey) ?: run {
            Log.w(TAG, "nowPlaying: no Part key resolvable for ratingKey=$ratingKey — skipping (server=$serverId)")
            return
        }
        // [PlexApiClient.reportTimeline] takes no `partKey` parameter (see that
        // method's own KDoc) — this class remains DORMANT; its own `partKey`
        // resolver/gate above is kept only enough to compile against the
        // [PlexApiClient.reportTimeline] signature.
        try {
            apiClient.reportTimeline(
                headers = credentialProvider.currentHeaders(),
                ratingKey = ratingKey,
                state = "playing",
                timeMs = 0L,
                durationMs = 0L,
            )
        } catch (e: Exception) {
            VoxLog.e(TAG, "nowPlaying failed for $serviceId", e)
        }
    }

    private companion object {
        private const val TAG = "PlexScrobbleTarget"
    }
}
