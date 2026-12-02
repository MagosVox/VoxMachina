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

package com.voxmachinaaudio.player.audio.report

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleEventListener
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import java.time.Instant

/**
 * [ScrobbleEventListener] decorator that ALSO dispatches [PlaySessionReporter]
 * calls.
 * Installed at
 * [com.voxmachinaaudio.player.service.PlaybackService]'s existing
 * `engine.scrobbleListener` assignment site IN PLACE of the raw
 * `ScrobbleOrchestrator` reference — i.e. this class is the ONE
 * `ScrobbleEventListener` the engine ever holds; it forwards every call to
 * [inner] (the real `ScrobbleOrchestrator`) UNCHANGED, so scrobble behavior
 * is byte-identical, and layers the [PlaySessionReporter] 3-state timeline
 * on top of the SAME lifecycle hook — never a second listener slot, since
 * [com.voxmachinaaudio.player.engine.PlaybackEngine.scrobbleListener] is
 * a single `@Volatile var`, not a list.
 *
 * **Why a decorator, not a merge into `ScrobbleOrchestrator` itself.**
 * [PlaySessionReporter] class KDoc: "deliberately NOT named or shaped as a
 * `ScrobbleTarget` variant" — the two mechanisms are architectural siblings,
 * not one class wearing two hats. Composing them at the DISPATCH SITE (this
 * class) rather than inside `ScrobbleOrchestrator` keeps that separation
 * intact while still landing both at the existing playback-lifecycle
 * dispatch site beside `ScrobbleOrchestrator`'s own hook.
 *
 * **Position truth — built at the dispatch site.**
 * [ScrobbleEventListener.onTrackSessionEnded] carries no position
 * (`ScrobbleOrchestrator`'s own tracker is private and threshold-shaped, not
 * a position accumulator); this class tracks [lastObservedPositionMs] itself,
 * updated by [onPositionTick] — a plain, non-blocking method
 * [com.voxmachinaaudio.player.service.PlaybackService] calls from ITS
 * OWN existing `mediaSyncState` collector (`selectedPolicy.flatMapLatest {
 * ... }.collect { state -> ... }`), the exact StateFlow already driving the
 * MediaSession/seekbar position truth (`state.positionMs`) — no new timer
 * is created; this class merely rides that already-ticking cadence and lets
 * each [PlaySessionReporter] implementation self-bound its own outbound
 * cadence (see [PlaySessionReporter.progress] KDoc "the reporter, not the
 * caller, owns cadence").
 *
 * **Session identity — captured at [onTrackSessionStarted], cleared at
 * [onTrackSessionEnded].** [currentContext] mirrors
 * [ScrobbleOrchestrator]'s own `tracker` field discipline: a fresh
 * [onTrackSessionStarted] always installs a NEW context (a session that was
 * never [onTrackSessionEnded] is superseded, never leaked — matches
 * [PlaySessionReporter.playing] KDoc's own "discards any prior session ...
 * WHETHER OR NOT `stopped` was ever called for it"). Only tracks carrying
 * BOTH [ScrobbleMetadata.nativeSongId] and [ScrobbleMetadata.sourceServerId]
 * (native-lane tracks) ever produce a [PlaySessionContext] — a DLNA/
 * file-picker track (both fields `null`) never reaches
 * [PlaySessionReporterRegistry] at all, so a zero-reporter-registered
 * install pays exactly one extra null-check per track boundary.
 *
 * **Thread safety.** [onTrackSessionStarted]/[onTrackSessionEnded]/
 * [onFramesDelivered]/[onSeek] are called from the engine's internal threads
 * (this class's own delegation is otherwise a straight passthrough to
 * [inner], preserving that interface's own "zero-allocation hot path"
 * contract for [onFramesDelivered]/[onSeek] — no new work is added to
 * those two methods). [onPositionTick] is called from
 * [com.voxmachinaaudio.player.service.PlaybackService]'s own
 * `serviceScope` collector, a DIFFERENT thread than the engine's session
 * threads. [currentContext]/[lastObservedPositionMs] are `@Volatile` —
 * mirrors [com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator]'s
 * own `tracker` field discipline (single-producer-at-a-time in practice:
 * the single-active-track invariant [PlaySessionReporter] class KDoc already
 * leans on means [onTrackSessionStarted]/[onTrackSessionEnded] and
 * [onPositionTick] never race for the SAME session in a way a plain
 * `@Volatile` read/write can observe incoherently — a write is always a
 * whole-reference swap, never a partial mutation).
 */
class PlaySessionDispatchListener(
    private val inner: ScrobbleEventListener,
    /** Injectable for tests — production default is the real registry. */
    private val registry: PlaySessionReporterRegistry = PlaySessionReporterRegistry,
) : ScrobbleEventListener {

    @Volatile
    private var currentContext: PlaySessionContext? = null

    @Volatile
    private var lastObservedPositionMs: Long = 0L

    override fun onTrackSessionStarted(meta: ScrobbleMetadata?, startedAt: Instant) {
        inner.onTrackSessionStarted(meta, startedAt)

        val nativeSongId = meta?.nativeSongId
        val sourceServerId = meta?.sourceServerId
        if (nativeSongId == null || sourceServerId == null) {
            // Non-native-lane track (DLNA, file-picker) or a native track
            // whose advertised truth never populated these fields — no
            // PlaySessionReporter ever fires for it. See class KDoc.
            currentContext = null
            return
        }
        val context = PlaySessionContext(
            nativeSongId = nativeSongId,
            sourceServerId = sourceServerId,
            positionMs = 0L,
        )
        currentContext = context
        lastObservedPositionMs = 0L
        registry.dispatchPlaying(context)
    }

    override fun onTrackSessionEnded() {
        // Capture-then-clear, mirroring JellyfinPlaySessionReporter's own
        // identity-guarded discipline at this class's own altitude: read
        // once, dispatch off the captured value, never re-read currentContext
        // after this point for this call.
        val context = currentContext
        currentContext = null
        inner.onTrackSessionEnded()
        if (context != null) {
            registry.dispatchStopped(context.copy(positionMs = lastObservedPositionMs))
        }
    }

    override fun onFramesDelivered(elapsedMs: Long) {
        // Zero-allocation passthrough — see class KDoc. No PlaySessionReporter
        // work happens on this hot-path call; see onPositionTick instead.
        inner.onFramesDelivered(elapsedMs)
    }

    override fun onSeek() {
        inner.onSeek()
    }

    /**
     * Called from [com.voxmachinaaudio.player.service.PlaybackService]'s
     * existing `mediaSyncState` collector on every emission — see class KDoc
     * "Position truth". Records [lastObservedPositionMs] and dispatches
     * [PlaySessionReporterRegistry.dispatchProgress] when a native-lane
     * session is active. A no-op when no session is active — mirrors
     * [PlaySessionReporter.progress] KDoc's own "no active session" no-op
     * posture, just one layer up.
     *
     * **Track-identity correlation.** The
     * collector's emissions and the engine's session start/end calls arrive
     * on DIFFERENT threads, so a NEXT track's near-zero tick can race ahead
     * of the outgoing track's [onTrackSessionEnded] — contaminating
     * `stopped()` with exactly the corrosive near-zero position that
     * jellyfin#14351 forbids (the server would mark the whole track played
     * at position ~0). [trackUri] is the collector's own
     * `state.lastKnownTrackUri` — the active track's playback URI, which
     * for every native-lane track embeds the catalog song id (Jellyfin:
     * `/Audio/{itemId}/stream` path segment; Subsonic: `stream.view?id=`
     * query param). A tick is accepted for the active session ONLY when
     * that URI still references [PlaySessionContext.nativeSongId] — a
     * POSITIVE identity mismatch (another track's tick, early or stale) is
     * dropped entirely: neither recorded nor dispatched as progress. A
     * `null` [trackUri] carries no identity evidence and is accepted
     * (refuse only on positive mismatch — never starve a lane whose state
     * has not yet surfaced a URI). Declared residual: a back-to-back replay
     * of the SAME track (repeat-one) has an identical URI on both sides of
     * the boundary, so this correlation cannot distinguish its ticks.
     */
    fun onPositionTick(positionMs: Long, trackUri: String? = null) {
        val context = currentContext ?: return
        if (trackUri != null && !uriReferencesSongId(trackUri, context.nativeSongId)) return
        lastObservedPositionMs = positionMs
        registry.dispatchProgress(context.copy(positionMs = positionMs))
    }

    companion object {
        /**
         * Exact-token identity check — does [uri] reference [songId] as a
         * whole path segment or a whole query-parameter value (raw or
         * URL-decoded)? Deliberately NOT a substring `contains` — Subsonic
         * catalog ids can be short numerics (`id=123` must never match a
         * URI carrying `id=1234`). Pure and internal for direct testing.
         */
        internal fun uriReferencesSongId(uri: String, songId: String): Boolean {
            val queryStart = uri.indexOf('?')
            val pathPart = if (queryStart >= 0) uri.substring(0, queryStart) else uri
            val queryPart = if (queryStart >= 0) uri.substring(queryStart + 1) else ""

            if (pathPart.split('/').any { it == songId || decodeOrSelf(it) == songId }) return true
            return queryPart.split('&').any { param ->
                val eq = param.indexOf('=')
                if (eq < 0) return@any false
                val value = param.substring(eq + 1)
                value == songId || decodeOrSelf(value) == songId
            }
        }

        private fun decodeOrSelf(value: String): String = try {
            java.net.URLDecoder.decode(value, "UTF-8")
        } catch (_: Exception) {
            value
        }
    }
}
