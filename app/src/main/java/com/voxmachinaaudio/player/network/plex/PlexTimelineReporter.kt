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

import android.util.Log
import com.voxmachinaaudio.player.audio.report.PlaySessionContext
import com.voxmachinaaudio.player.audio.report.PlaySessionReporter
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [PlaySessionReporter] for the Plex lane. Mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporter]'s
 * own synchronous-session-capture, single-mutex, bounded-cadence,
 * fire-and-forget shape EXACTLY — the only
 * substantive delta is the wire call itself: Plex's own `GET :/timeline`
 * ([PlexApiClient.reportTimeline]) is a single three-state endpoint
 * (`playing`/`paused`/`stopped`) rather than Jellyfin's three distinct
 * `/Sessions/Playing...` routes, and Plex carries no server-minted
 * `playSessionId` correlator to thread through (Plex identifies a "session"
 * implicitly by `ratingKey`+`X-Plex-Client-Identifier`, not a token this
 * client must mint or persist) — this class therefore holds no session-id
 * field at all, only the currently-tracked [PlaySessionContext]'s own
 * `nativeSongId`/positional state.
 *
 * **Wire-call sharing with [com.voxmachinaaudio.player.audio.scrobble.plex.PlexScrobbleTarget].**
 * Real Plex has only ONE playback-state mechanism (`:/timeline`), so wiring both this
 * class and [com.voxmachinaaudio.player.audio.scrobble.plex.PlexScrobbleTarget] live would
 * issue a DUPLICATE `state=playing` `:/timeline` POST for the SAME playback event: not a
 * correctness bug (the endpoint is idempotent) but wasted traffic and a needless
 * doubling of this lane's egress footprint.
 *
 * **THIS CLASS is the live
 * `:/timeline` wire.** [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 * Plex-lane `wireLiveSitesPlex` registers exactly ONE [PlaySessionReporter]
 * instance per enrolled Plex server — this reporter, the strict 3-state
 * superset ([com.voxmachinaaudio.player.audio.scrobble.ScrobbleTarget]'s
 * `nowPlaying`-only single state is a proper subset of what this class
 * already reports). [com.voxmachinaaudio.player.audio.scrobble.plex.PlexScrobbleTarget]
 * stays DORMANT — no production construction site, no
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry]
 * factory registration for `plex:`-prefixed keys — see that class's own
 * mirrored KDoc paragraph for the same rule stated from its side.
 *
 * **Dormant until enrollment.** Zero production callers before a
 * Plex server is enrolled; [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 * enroll/ensureWired paths are the first live callers.
 */
class PlexTimelineReporter(
    private val client: PlexApiClient,
    override val serverId: String,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val progressCadenceMs: Long = DEFAULT_PROGRESS_CADENCE_MS,
    /** See [com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporter]'s
     *  own KDoc — identical firing contract, one layer
     *  over [PlexCredentialProvider.hasPositivelyRejected]. */
    private val onPositiveCredentialRejection: suspend (String) -> Unit = {},
) : PlaySessionReporter {

    companion object {
        const val DEFAULT_PROGRESS_CADENCE_MS: Long = 10_000L
        private const val TAG = "PlexTimelineReporter"
    }

    private data class SessionState(
        val nativeSongId: String,
        var lastKnownPositionMs: Long?,
        var lastProgressSentAtMs: Long,
        val durationMs: Long,
    )

    private var current: SessionState? = null
    private val sessionLock = Any()
    private val mutex = Mutex()

    override fun playing(context: PlaySessionContext) {
        val session = SessionState(
            nativeSongId = context.nativeSongId,
            lastKnownPositionMs = context.positionMs,
            lastProgressSentAtMs = clock(),
            durationMs = 0L,
        )
        synchronized(sessionLock) { current = session }
        scope.launch(ioDispatcher) {
            mutex.withLock {
                sendReport("playing", session) { headers ->
                    client.reportTimeline(headers, session.nativeSongId, "playing", context.positionMs ?: 0L, session.durationMs)
                }
            }
        }
    }

    override fun progress(context: PlaySessionContext) {
        val session = synchronized(sessionLock) { current } ?: return
        scope.launch(ioDispatcher) {
            mutex.withLock {
                if (context.positionMs != null) session.lastKnownPositionMs = context.positionMs
                val now = clock()
                if (now - session.lastProgressSentAtMs < progressCadenceMs) return@withLock
                session.lastProgressSentAtMs = now
                sendReport("playing", session) { headers ->
                    client.reportTimeline(headers, session.nativeSongId, "playing", session.lastKnownPositionMs ?: 0L, session.durationMs)
                }
            }
        }
    }

    override fun stopped(context: PlaySessionContext) {
        val session = synchronized(sessionLock) { current } ?: return
        scope.launch(ioDispatcher) {
            mutex.withLock {
                if (context.positionMs != null) session.lastKnownPositionMs = context.positionMs
                synchronized(sessionLock) { if (current === session) current = null }
                val finalPositionMs = session.lastKnownPositionMs ?: 0L
                sendReport("stopped", session) { headers ->
                    client.reportTimeline(headers, session.nativeSongId, "stopped", finalPositionMs, session.durationMs)
                }
            }
        }
    }

    private suspend fun sendReport(
        callName: String,
        session: SessionState,
        call: suspend (headers: Map<String, String>) -> Unit,
    ) {
        val credential = CredentialProviderRegistry.lookup(serverId) as? PlexCredentialProvider
        if (credential == null) {
            // A registry
            // miss on an ENROLLED server is a diagnosable gap (credential
            // lost/cleared outside the unenroll path) — log it, distinct
            // from the ordinary "no active session" no-op paths above,
            // which never reach this method at all.
            Log.w(TAG, "timeline $callName skipped (server=$serverId, item=${session.nativeSongId}): no PlexCredentialProvider registered")
            return
        }
        runCatching { call(credential.currentHeaders()) }
            .onFailure { e ->
                if (e is PlexApiException.AuthRejected) {
                    credential.onAuthRejected()
                    if (credential.hasPositivelyRejected()) {
                        runCatching { onPositiveCredentialRejection(serverId) }
                    }
                }
                logFailure(callName, session.nativeSongId, e)
            }
    }

    private fun logFailure(callName: String, nativeSongId: String, e: Throwable) {
        val detail = if (e is PlexApiException.MalformedEnvelope) "malformed response body" else e.message
        Log.w(TAG, "timeline $callName failed (server=$serverId, item=$nativeSongId): $detail")
    }
}
