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

/**
 * Track identity + last-known position carried on every [PlaySessionReporter]
 * call.
 *
 * [nativeSongId]/[sourceServerId] mirror the SAME lane-neutral fields
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata] already
 * carries — this is a distinct type, not a reuse of `ScrobbleMetadata`
 * itself (see [PlaySessionReporter] class KDoc "NOT a ScrobbleTarget"), but
 * the field *vocabulary* is deliberately identical so a caller building both
 * a `ScrobbleMetadata` and a [PlaySessionContext] for the same track reads
 * them as the same two identity coordinates twice, not two different
 * concepts.
 *
 * [positionMs] is nullable — unlike `ScrobbleMetadata`, which has no
 * position concept at all. [PlaySessionReporter.playing]/[PlaySessionReporter.progress]
 * callers always know a concrete position and pass it; only
 * [PlaySessionReporter.stopped] may legitimately pass `null` (an error
 * teardown that could not read back a final position) — see [PlaySessionReporter.stopped]'s
 * KDoc for the fallback this triggers. The CALLER owns position truth in all
 * cases: a [PlaySessionReporter] implementation never invents a position
 * from wall-clock elapsed time or any other derivation.
 */
data class PlaySessionContext(
    val nativeSongId: String,
    val sourceServerId: String,
    val positionMs: Long?,
)

/**
 * Lane-agnostic 3-state (Playing/Progress/Stopped) play-session timeline
 * reporter.
 * Reuse of
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleTarget] for this
 * shape does not fit: `ScrobbleTarget` is THRESHOLD-ONCE (one
 * `nowPlaying` call fired after a duration/percentage gate is crossed, then
 * silence until the next track); this interface is a CONTINUOUS 3-state
 * session timeline (a start event, a bounded-cadence heartbeat, and a
 * mandatory close event) with no threshold concept at all. The two
 * interfaces are SIBLINGS at the same architectural altitude — both are
 * per-server, both are consulted from the playback lifecycle, both are
 * fire-and-forget best-effort — but neither extends nor wraps the other,
 * and this interface is deliberately NOT named or shaped as a
 * `ScrobbleTarget` variant.
 *
 * **Implicit session, keyed by call sequence — not an explicit session
 * handle.** [playing] does not return a session token the caller must
 * thread through [progress]/[stopped]; all three methods take the same
 * [PlaySessionContext] shape. This is a deliberate design choice, not the
 * only one considered:
 * - An explicit-handle shape (`fun playing(context): SessionHandle`,
 *   `fun progress(handle, positionMs)`, `fun stopped(handle, positionMs)`)
 *   would let a caller track MULTIPLE concurrent sessions through one
 *   reporter instance and would make "which session is this progress tick
 *   for" a compile-time-checked question rather than an internal
 *   convention.
 * - Vox Machina's playback engine has exactly ONE active track session at a
 *   time (single-player architecture — see `Doctrine/architecture.md`); the
 *   dispatch site this interface is built for sits BESIDE
 *   [com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator]'s
 *   own hook in `PlaybackService`, whose own sibling interface
 *   ([com.voxmachinaaudio.player.audio.scrobble.ScrobbleEventListener])
 *   is itself implicit-session-shaped (`onTrackSessionStarted`/
 *   `onFramesDelivered`/`onTrackSessionEnded`, no handle threaded through).
 *   A [PlaySessionReporter] call site living beside that hook receives
 *   track-lifecycle callbacks in the SAME implicit shape the engine already
 *   emits; forcing an explicit handle back into a caller that has no handle
 *   to hold (the engine's own state machine already knows "which track is
 *   current" the same way [ScrobbleEventListener] does) would require
 *   the dispatch site to invent and store a handle purely to satisfy
 *   this interface, with no other consumer for it.
 * - Implicit-session correctness (a fresh [playing] call always starts a
 *   NEW session, discarding any prior one whether or not [stopped] was ever
 *   called for it — see [playing] KDoc) is exactly what the single-active-
 *   track invariant already guarantees is safe: there is never a second
 *   legitimate "current" session an implementation could confuse the first
 *   one with. A multi-lane deployment (several enrolled Jellyfin servers)
 *   is handled by REGISTERING SEVERAL [PlaySessionReporter] instances (one
 *   per server, each filtered by [isInterested]) — exactly
 *   [com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator]'s
 *   own per-target-instance model — not by one instance juggling multiple
 *   concurrent sessions.
 *
 * If a future lane or engine change ever needs true concurrent sessions
 * through a single reporter instance, that is a reshape of this interface
 * (an explicit handle), not a workaround bolted onto the implicit shape —
 * named here so a future reader does not mistake the omission for an
 * oversight.
 *
 * **Fire-and-forget, best-effort — NEVER blocks or throws into the
 * audio/playback path.** Every method on this interface is a plain
 * (non-`suspend`) function that MUST return to its caller without
 * performing I/O or blocking on I/O; an implementation hands off to its own
 * background [kotlinx.coroutines.CoroutineScope] immediately and performs
 * all network work there. No method may throw — a failure (network error,
 * auth rejection, malformed response) is caught and logged (never
 * logging credential material) entirely inside the implementation. A
 * caller on the playback/audio dispatch path may invoke any method here
 * with zero risk of a dropped audio frame or a propagated exception.
 *
 * **Graceful-teardown-only.** [stopped] is dispatched, with
 * a minted-once correlator and a last-known position, on EVERY GRACEFUL
 * teardown path a caller can observe (natural end, skip, error teardown,
 * service stop) — via whatever `NonCancellable`-guarded teardown idiom the
 * caller already uses for its other lifecycle hooks. Abrupt process death
 * (OOM kill, force-stop) is a NAMED RESIDUAL limitation: no Android hook
 * survives it, and there is NO orphan-catch-up machinery to detect
 * or repair a session left dangling by one. A future change may choose to
 * build that machinery; this interface does not pretend to solve it.
 *
 * **Registration is server-scoped, not built here.** [serverId] identifies
 * which enrolled server this instance reports to; [isInterested] is the
 * per-call filter a multi-reporter dispatch site (mirroring
 * [com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator.liveTargets])
 * uses to route a call to the right instance(s). Registering/unregistering
 * instances against that dispatch site is
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 * job — this interface and its implementations are DORMANT with
 * zero production callers until that wiring lands.
 */
interface PlaySessionReporter {

    /** The enrolled server this instance reports to. */
    val serverId: String

    /**
     * Returns true iff this instance should act on a call carrying
     * [context] — the per-call server-scoping gate a multi-reporter dispatch
     * site consults before invoking [playing]/[progress]/[stopped] on this
     * instance, mirroring [com.voxmachinaaudio.player.audio.scrobble.ScrobbleTarget.isInterested]'s
     * own per-call (not per-device-toggle) posture. Default compares
     * [PlaySessionContext.sourceServerId] against [serverId] — the scoping
     * check every implementation needs and none should have to re-derive.
     */
    fun isInterested(context: PlaySessionContext): Boolean = context.sourceServerId == serverId

    /**
     * Starts a NEW session for [context] — mints a fresh, implementation-
     * internal session correlator (e.g. a Jellyfin `PlaySessionId`) and
     * discards any prior session this instance was tracking, WHETHER OR NOT
     * [stopped] was ever called for it. A caller that fails to pair every
     * [playing] with an eventual [stopped] leaks nothing on this side (no
     * resource is held) but may leave a server-side session dangling until
     * that server's own timeout — this is the graceful-teardown-
     * only residual, not a bug in this method.
     */
    fun playing(context: PlaySessionContext)

    /**
     * Heartbeat for the CURRENTLY active session, if any. A call arriving
     * with no active session (none started, or the active one already
     * [stopped]) is a silent no-op — never an error, since a caller racing
     * teardown against its own next scheduled tick is the expected steady
     * state, not a bug to surface. Implementations MUST bound the outbound
     * call rate internally (target ~10s, never sent more often regardless
     * of how frequently a caller invokes this method) — a caller may call
     * this as often as convenient; the reporter, not the caller, owns
     * cadence.
     */
    fun progress(context: PlaySessionContext)

    /**
     * Ends the CURRENTLY active session, if any — idempotent: a call with
     * no active session (none started, or already stopped) is a silent
     * no-op. [PlaySessionContext.positionMs] is the caller's best-known
     * final position; when it is `null` (an error teardown that could not
     * read back a position) the implementation falls back to the LAST
     * position it actually observed from an earlier [playing]/[progress]
     * call for this same session — never a zero/null fallback while any
     * real position was ever observed. Only when this session NEVER
     * observed any position at all (every prior call also carried a `null`
     * [PlaySessionContext.positionMs]) does an implementation send a
     * literal `0`, and that path is a last resort, not the common case.
     */
    fun stopped(context: PlaySessionContext)
}
