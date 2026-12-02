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

package com.voxmachinaaudio.player.network.jellyfin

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
import java.util.UUID

/**
 * [PlaySessionReporter] for the Jellyfin lane, a sibling stack that does not reuse
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleTarget]
 * (see [PlaySessionReporter] class KDoc). It is registered and
 * unregistered by [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]:
 * registered when a Jellyfin server is enrolled (and again at startup, when enrolled
 * servers are rehydrated), unregistered when the server is removed.
 *
 * **Credential resolution mirrors [JellyfinLibrarySource]'s own "resolve
 * fresh, per call, via [CredentialProviderRegistry]" discipline** — this
 * class holds no [JellyfinCredentialProvider] reference of its own, only
 * [serverId]; a registry miss (server unenrolled between the caller's
 * dispatch decision and this instance's own background coroutine running)
 * is a silent no-op, never a thrown exception (this class's whole contract:
 * see [PlaySessionReporter] class KDoc "fire-and-forget, best-effort").
 *
 * **Session identity captured SYNCHRONOUSLY at call time ([current] session race).**
 * [playing]/[progress]/[stopped] each
 * resolve WHICH [SessionState] they operate on synchronously, on the
 * calling (playback-lifecycle) thread, under [sessionLock] — before ANY
 * [kotlinx.coroutines.launch] happens. [playing] mints a fresh [SessionState]
 * and installs it as [current] synchronously (cheap: object construction
 * plus a field write, no I/O), superseding whatever session was
 * previously current (the "repeated playing() without
 * stopped() = new session" rule), settled BEFORE the async report
 * fires rather than racily inside it. [progress]/[stopped] read [current]
 * synchronously once and capture it into a local `session` — the
 * coroutine each of them then launches operates ONLY on that captured
 * reference and NEVER re-reads [current] again. This is what makes the
 * class race-safe: `stopped(A)` then `playing(B)`, launched back-to-back,
 * can no longer interleave so that `stopped(A)`'s coroutine (running
 * second, after [current] has already moved to B) clobbers B's session —
 * `stopped(A)`'s coroutine holds A's own captured reference throughout,
 * and its own [current]-clearing step (see [stopped]) is identity-guarded
 * against exactly that reference, so it can only ever clear [current] if
 * [current] STILL points at the session it captured.
 *
 * **[mutex] serializes the background coroutines' own report bodies**
 * (cadence-check-and-send for [progress], the network calls themselves) —
 * a plain `kotlinx.coroutines.sync.Mutex`, not per-key like
 * [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock]'s
 * `ConcurrentHashMap<String, Mutex>` idiom, because in practice this
 * instance drives at most one active session's traffic at a time; global
 * serialization is a conservative, sufficient bound, not a per-session
 * optimization this class needs. [playing]/[progress]/[stopped] each hand
 * off to [scope] via [kotlinx.coroutines.launch] BEFORE acquiring
 * [mutex] — the `Mutex` therefore never blocks the calling thread.
 *
 * **Cadence bound (target ~10s, [PlaySessionReporter.progress] KDoc) is
 * enforced HERE**, not in [JellyfinApiClient.reportProgress] — a
 * [progressCadenceMs]-gated compare-and-send inside the [mutex]-held block,
 * per session (a fresh [playing] resets the clock). A caller may invoke
 * [progress] as often as it likes; every call still updates
 * [SessionState.lastKnownPositionMs] (cheap, local — [stopped]'s fallback
 * depends on this staying current even on a dropped-cadence tick) but only
 * sends the HTTP request when the cadence has actually elapsed.
 *
 * **401 handling.** A caught [JellyfinApiException.AuthRejected] on
 * any of the three report calls triggers exactly ONE
 * [com.voxmachinaaudio.player.network.credential.CredentialProvider.onAuthRejected]
 * consult (letting a [JellyfinCredentialProvider.Password]-shaped provider
 * attempt its own one-shot silent re-auth for FUTURE calls) — this call
 * itself is never retried and never surfaces to any UI ([PlaySessionReporter]
 * class KDoc: a reporter never triggers UI). No credential material, and no
 * raw exception message from a non-[JellyfinApiException.MalformedEnvelope]
 * failure that might echo request/response content, reaches [Log] — see
 * [logFailure].
 *
 * **Positive-rejection parity.**
 * This class is the Jellyfin analog of the
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionPass]
 * code-40 second consumer: [JellyfinLibrarySource] is the browse-side positive-
 * rejection consumer, this reporter is the OTHER live surface a Jellyfin
 * credential's terminal rejection can only ever be observed from (a track
 * that streams and reports fine forever, on a server an operator never
 * browses again, would otherwise never re-check its own credential). After
 * the single [CredentialProvider.onAuthRejected] consult above, if
 * [JellyfinCredentialProvider.hasPositivelyRejected] is now `true` (either
 * this very call latched it, or a PRIOR call already had — the check is
 * idempotent, mirrors [JellyfinLibrarySource]'s own `isAuthRequired &&
 * credential.hasPositivelyRejected()` guard exactly), [onPositiveCredentialRejection]
 * fires — never on a bare [JellyfinApiException.AuthRejected] that the
 * provider's own state machine judged renewable or merely transient
 * (an ops failure, or a routine weekly-TTL 401 that silently
 * renewed, is never a credential verdict).
 */
class JellyfinPlaySessionReporter(
    private val client: JellyfinApiClient,
    override val serverId: String,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Injectable for testing — production default is the real wall clock. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** See class KDoc "Cadence bound". Injectable so
     *  [com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporterTest]
     *  can pin the bound against a small value rather than waiting out the
     *  real 10s in a unit test. */
    private val progressCadenceMs: Long = DEFAULT_PROGRESS_CADENCE_MS,
    /** See class KDoc "Positive-rejection parity" and [JellyfinLibrarySource]'s own
     *  constructor parameter of the same name — identical firing contract,
     *  one layer over. `{}` default (dormant, tests) never diverges from
     *  production wiring by omission — see
     *  [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
     *  three [JellyfinPlaySessionReporter] construction sites. */
    private val onPositiveCredentialRejection: suspend (String) -> Unit = {},
) : PlaySessionReporter {

    companion object {
        /** See `progressCadenceMs` constructor parameter KDoc above. Target
         * cadence: 10 seconds. */
        const val DEFAULT_PROGRESS_CADENCE_MS: Long = 10_000L

        private const val TAG = "JellyfinPlaySessionReporter"
    }

    /** This instance's one currently-tracked session, or `null` between
     *  [stopped] (or before the first [playing]) and the next [playing].
     *  Guarded by [sessionLock] — see class KDoc "Session identity captured
     *  SYNCHRONOUSLY at call time". */
    private var current: SessionState? = null

    /** Guards synchronous reads/writes of [current] — a plain intrinsic
     *  lock, not [mutex]: this lock is held only for a field read or a
     *  cheap object-construct-and-write, never across a `suspend` call or
     *  network I/O, so a JVM monitor is the correct (and simplest) tool. */
    private val sessionLock = Any()

    private val mutex = Mutex()

    private data class SessionState(
        val playSessionId: String,
        val itemId: String,
        var lastKnownPositionMs: Long?,
        var lastProgressSentAtMs: Long,
    )

    override fun playing(context: PlaySessionContext) {
        // Synchronous mint-and-install (class KDoc) — settles session
        // identity BEFORE any coroutine is launched, so a racing
        // progress()/stopped() call issued right after this one
        // synchronously observes the NEW session, never the old one.
        val session = SessionState(
            playSessionId = UUID.randomUUID().toString(),
            itemId = context.nativeSongId,
            lastKnownPositionMs = context.positionMs,
            lastProgressSentAtMs = clock(),
        )
        synchronized(sessionLock) { current = session }
        scope.launch(ioDispatcher) {
            mutex.withLock {
                sendReport("playing", session) { headers ->
                    client.reportPlaying(
                        headers = headers,
                        itemId = session.itemId,
                        playSessionId = session.playSessionId,
                        positionMs = context.positionMs ?: 0L,
                    )
                }
            }
        }
    }

    override fun progress(context: PlaySessionContext) {
        // Synchronous capture (class KDoc) — the launched coroutine below
        // operates on THIS reference only, never re-reading current.
        val session = synchronized(sessionLock) { current } ?: return
        scope.launch(ioDispatcher) {
            mutex.withLock {
                if (context.positionMs != null) session.lastKnownPositionMs = context.positionMs
                val now = clock()
                if (now - session.lastProgressSentAtMs < progressCadenceMs) return@withLock
                session.lastProgressSentAtMs = now
                sendReport("progress", session) { headers ->
                    client.reportProgress(
                        headers = headers,
                        itemId = session.itemId,
                        playSessionId = session.playSessionId,
                        positionMs = session.lastKnownPositionMs ?: 0L,
                    )
                }
            }
        }
    }

    override fun stopped(context: PlaySessionContext) {
        // Synchronous capture (class KDoc) — same discipline as progress().
        val session = synchronized(sessionLock) { current } ?: return
        scope.launch(ioDispatcher) {
            mutex.withLock {
                if (context.positionMs != null) session.lastKnownPositionMs = context.positionMs
                // Identity-guarded clear (class KDoc): only clear
                // current if it STILL points at the session THIS call
                // captured — a playing() that raced ahead and installed a
                // NEW session must survive untouched. Cleared BEFORE the
                // network call so a concurrent second stopped()/progress()
                // observes no active session even while this call's own
                // HTTP request is still in flight.
                synchronized(sessionLock) { if (current === session) current = null }
                val finalPositionMs = session.lastKnownPositionMs ?: 0L
                sendReport("stopped", session) { headers ->
                    client.reportStopped(
                        headers = headers,
                        itemId = session.itemId,
                        playSessionId = session.playSessionId,
                        positionMs = finalPositionMs,
                    )
                }
            }
        }
    }

    /**
     * Shared best-effort dispatch core for all three report calls — resolves
     * [serverId]'s current [JellyfinCredentialProvider] fresh
     * ([JellyfinLibrarySource]'s own discipline), issues [call], and swallows
     * every failure into [logFailure]. A registry miss is a silent no-op
     * (same posture as [JellyfinLibrarySource.browseTracks]'s own miss
     * branch, minus the [BrowsePageResult.Error] emission this class has no
     * caller-facing channel to emit through).
     */
    private suspend fun sendReport(
        callName: String,
        session: SessionState,
        call: suspend (headers: Map<String, String>) -> Unit,
    ) {
        val credential = CredentialProviderRegistry.lookup(serverId) as? JellyfinCredentialProvider
        if (credential == null) {
            // A registry
            // miss on an ENROLLED server is a diagnosable gap (credential
            // lost/cleared outside the unenroll path), not the ordinary
            // "no active session" no-op the calling [playing]/[progress]/
            // [stopped] methods already return from early — mirrors
            // [com.voxmachinaaudio.player.network.plex.PlexTimelineReporter.sendReport]'s
            // own twin.
            Log.w(TAG, "play-session $callName skipped (server=$serverId, item=${session.itemId}): no JellyfinCredentialProvider registered")
            return
        }
        runCatching { call(credential.currentHeaders()) }
            .onFailure { e ->
                if (e is JellyfinApiException.AuthRejected) {
                    credential.onAuthRejected()
                    // Positive-rejection parity (class KDoc): fires only once the
                    // provider's own state machine has judged this rejection
                    // TERMINAL, never on a bare AuthRejected the renewal
                    // machine may yet recover from on a later call.
                    if (credential.hasPositivelyRejected()) {
                        runCatching { onPositiveCredentialRejection(serverId) }
                    }
                }
                logFailure(callName, session.itemId, e)
            }
    }

    /** Log hygiene; see class KDoc. Never logs [Throwable.message] for a
     *  [JellyfinApiException.MalformedEnvelope] (may echo response-body
     *  content, same discipline as [JellyfinLibrarySource.mapFailureToBrowsePageResult]'s
     *  own log line) and never logs any header/credential material (this
     *  class never holds any to begin with — only [Map] instances it never
     *  logs). */
    private fun logFailure(callName: String, itemId: String, e: Throwable) {
        val detail = if (e is JellyfinApiException.MalformedEnvelope) "malformed response body" else e.message
        Log.w(TAG, "play-session $callName failed (server=$serverId, item=$itemId): $detail")
    }
}
