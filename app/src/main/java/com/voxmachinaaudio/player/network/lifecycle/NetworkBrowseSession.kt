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

package com.voxmachinaaudio.player.network.lifecycle

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * Refcounted session controller for SSDP/DLNA network discovery.
 *
 * **Why sessions.** Listening is intentional: the receive loop runs and the multicast lock is
 * held ONLY while at least one UI consumer holds a browse session.
 *
 * **Two-tier lifecycle.** A
 * "browse session" and "SSDP discovery" are not the same span. This
 * class tracks TWO independent consumer counts:
 * - the SESSION tier ([sessionActive], driven by every [acquire]/[release] —
 *   generic browse-session bookkeeping: today, starting [NetworkSourceCoordinator]
 *   and forcing [com.voxmachinaaudio.player.network.stream.StreamHandleRegistry]
 *   lazy-init via [onSessionStart]/[onSessionStop]). Any browse-capable
 *   consumer — DLNA, and the native lanes (Subsonic/Jellyfin/Plex)
 *   — belongs to this tier.
 * - the DISCOVERY tier ([discoveryActive], driven only by consumers that pass
 *   `needsDiscovery = true` to [acquire]/[release] — SSDP receive loop +
 *   WiFi multicast lock, via [onDiscoveryStart]/[onDiscoveryStop]). Discovery
 *   is a SUB-lifecycle of the session: a discovery-needing consumer always
 *   also counts toward the session tier, both counts moving together in a
 *   SINGLE atomic update ([counts], an [AtomicReference] over the immutable
 *   [Counts] pair — never two independent [java.util.concurrent.atomic.AtomicInteger]
 *   writes), so [discoveryActive] can only be true while [sessionActive] is
 *   true — actually by construction, not merely by convention: no reader,
 *   including the worker, can ever observe a torn intermediate where one
 *   count reflects the new [acquire]/[release] and the other still reflects
 *   the old one. The worker always starts the session before starting
 *   discovery and always stops discovery before stopping the session.
 *
 * Of the three production consumers, TWO pass an EXPLICIT
 * `needsDiscovery` keyed on the browsed/played source's lane — the
 * ContentDirectoryBrowse route (via `needsDiscoveryForBrowseSource`) and
 * [NetworkPlaybackSessionGuard] (via `needsDiscoveryForPlayingServer`)
 * (`lane == null` / `is NetworkLibrarySource` ⇒ DLNA ⇒ discovery needed;
 * Subsonic/Jellyfin/Plex ⇒ native ⇒ discovery NOT needed).
 * The THIRD consumer, the Streaming sub-tab in
 * `LibraryScreen.kt`, is NOT lane-keyed: it is the multi-lane DLNA discovery
 * surface and by design always passes a hardcoded `needsDiscovery = true`,
 * unconditionally holding both tiers regardless of which lane's sources are
 * shown. A lane-keyed DLNA browse or DLNA playback (or the Streaming sub-tab)
 * holds BOTH tiers as in the DLNA-only
 * universe; a PURELY native browse or native playback through one of
 * the two lane-keyed consumers holds the session tier ALONE via
 * `acquire(needsDiscovery = false)` — [sessionActive] true, generic bookkeeping
 * running — WITHOUT ever starting the SSDP loop or acquiring the multicast lock,
 * so enrolled browse neither holds the
 * multicast lock for nothing nor under-declares FGS dataSync.
 * [ForegroundServiceTypePolicy] mirrors [discoveryActive] (not [sessionActive])
 * for its dataSync predicate — SSDP discovery + ContentDirectory browse traffic
 * is the genuine network-transfer work that declaration exists to cover; a
 * native lane's own transfer work drives dataSync through the [transferActive]
 * tier, not through this class's discovery tier.
 *
 * **Third tier: transfer work.**
 * [transferActive] tracks a THIRD, INDEPENDENT count ([acquireTransfer]/
 * [releaseTransfer], or the exception-safe [withTransferWork] wrapper) for
 * single-request-scoped native-lane network I/O:
 * `SubsonicLibrarySource.browseTracks` page fetches and enrollment-time
 * probes (auth ladder, search3 capability probe). Unlike the discovery tier,
 * transfer is NOT a sub-lifecycle of the session tier: a transfer consumer
 * does NOT also increment [sessionActive]'s count, and nothing here requires
 * a session to be held while transfer work is in flight (an enrollment probe
 * can fire before any browse session exists). It shares the SAME
 * [AtomicReference]-backed [Counts] / edge-triggered-worker machinery as the
 * other two tiers — never a fresh ad-hoc `MutableStateFlow` — purely to reuse
 * the twice-hardened compound-atomicity discipline this class already
 * carries; [onTransferStart]/[onTransferStop] default to no-ops because
 * (unlike discovery's multicast lock) there is no OS resource to acquire —
 * [transferActive] exists solely to feed
 * [ForegroundServiceTypePolicy.computeTypes]'s fourth boolean.
 * **This tier is LIVE in production** — the native lanes
 * ([com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource],
 * [com.voxmachinaaudio.player.network.plex.PlexLibrarySource],
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource])
 * wrap their page fetches and enrollment/capability probes in [withTransferWork]
 * with a non-null `browseSession` threaded through
 * [com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator], so
 * [transferActive] rises whenever an enrolled native server has a browse request
 * in flight. A DLNA-only universe with no enrolled native server never exercises
 * it, so DLNA stays byte-identical.
 *
 * **Consumers.** The canonical acquirers are the Library Streaming sub-tab
 * (acquires while the sub-tab is selected and the screen is started, via a
 * `LifecycleStartEffect` in `LibraryScreen`), the
 * ContentDirectoryBrowse route (acquires while composed and the screen is
 * started, in `MainActivity`; both release in `onStopOrDispose`, when the app
 * stops or the screen leaves), and `PlaybackService` via
 * [NetworkPlaybackSessionGuard] (acquires for the span of any network-sourced
 * engine session, so server-departure detection stays live during playback)
 * The manual rescan button lives inside the Streaming
 * sub-tab and therefore always operates within an active session. The
 * AdvancedDiagnostics SSDP section is an OBSERVER, not a consumer — it reads
 * `scanStatus` passively and never acquires.
 *
 * **Refcount semantics.** [acquire] increments the consumer count (and the
 * discovery sub-count when `needsDiscovery`); [release] mirrors the decrement,
 * clamped independently at zero per tier — an unbalanced release is logged,
 * never propagated as a negative count. Transitions are edge-triggered: the
 * session starts once on its 0→1 edge and stops once on its 1→0 edge;
 * discovery starts once on ITS 0→1 edge (nested inside an already-started
 * session) and stops once on its 1→0 edge (before the session itself may
 * stop). N concurrent consumers of either tier share one start/stop pair for
 * that tier.
 *
 * **Serialisation.** [acquire]/[release] are non-suspending and callable from
 * the main thread (Compose `DisposableEffect` bodies). They mutate the atomic
 * counts synchronously and nudge a single worker coroutine through a conflated
 * wake channel. The worker owns ALL calls to [onSessionStart]/[onSessionStop]/
 * [onDiscoveryStart]/[onDiscoveryStop] and reconciles actual state to desired
 * state (`count > 0` per tier) in a loop — so start/stop never overlap, never
 * run out of order relative to the counts (session always brackets discovery),
 * and a rapid acquire→release that settles before the worker wakes results in
 * NO churn at all. Across a consumer handoff (release + acquire) a
 * zero-window stop is possible but always self-heals — see the navigation
 * churn note below. Because [onSessionStop]/[onDiscoveryStop] suspend until
 * their own teardown completes (production: `NetworkDiscoveryManager.stopAndJoin`
 * for discovery), a restart never begins while the previous teardown is still
 * running.
 *
 * **Navigation churn note.** Navigating from the Streaming sub-tab into the
 * ContentDirectoryBrowse route briefly interleaves the outgoing consumer's
 * release with the incoming consumer's acquire. When the acquire lands first
 * (or both land before the worker wakes) the count never observably reaches
 * zero and the loop is untouched; in the rare interleaving where the worker
 * observes the zero window, discovery stops and immediately restarts — a
 * zero-window stop that always self-heals, at the cost of one socket cycle.
 *
 * **Process death.** Android killing the process releases the socket and the
 * multicast lock at the OS level; no session state survives. On next process
 * start no session is held until a UI consumer acquires one.
 *
 * @param scope Owner of the worker coroutine — the application-scoped
 *   `NetworkApplicationModule.appScope` in production.
 * @param onSessionStart Invoked by the worker on the session tier's 0→1
 *   consumer edge. Production: start [NetworkSourceCoordinator] + force
 *   `StreamHandleRegistry` lazy-init — bookkeeping that does NOT require the
 *   SSDP loop to be running.
 * @param onSessionStop Invoked by the worker on the session tier's 1→0
 *   consumer edge (after discovery has already stopped, if it was running).
 *   MUST suspend until any teardown it performs is complete.
 * @param onDiscoveryStart Invoked by the worker on the discovery tier's 0→1
 *   consumer edge (only ever reached while the session tier is already
 *   running). Production: `NetworkDiscoveryManager.start()` — acquires the
 *   WiFi multicast lock and starts the SSDP receive loop. Defaults to a no-op
 *   for callers with no discovery-needing consumers.
 * @param onDiscoveryStop Invoked by the worker on the discovery tier's 1→0
 *   consumer edge, always before a subsequent session-tier stop. MUST suspend
 *   until teardown is complete. Production: `NetworkDiscoveryManager.stopAndJoin`.
 *   Defaults to a no-op.
 * @param isDiscoveryRunning Consult-not-throw-through read,
 *   REQUIRED (no default:
 *   this class is deliberately decoupled from `NetworkDiscoveryManager`, so no
 *   assumption about what "running" means may be baked in here). The worker
 *   reads this at each wake IN PLACE of a locally latched memory of whether
 *   [onDiscoveryStart] was last called without throwing — a discovery start
 *   can die silently, asynchronously, inside its OWN coroutine, well after
 *   [onDiscoveryStart] itself already returned normally (production:
 *   `NetworkDiscoveryManager.start()` never throws — a multicast-lock failure
 *   is caught and surfaced on `scanStatus` instead), so a latched flag can
 *   never learn of that death and a later Scan tap finds nothing to retry.
 *   Production wires `{ discoveryManager.isRunning }`. The session and
 *   transfer tiers keep their locally latched flags — this consult applies to
 *   the discovery tier alone (its own start/stop callback CAN fail silently
 *   in a way the other two tiers' cannot).
 * @param onTransferStart Invoked by the worker on the transfer tier's 0→1
 *   consumer edge — independent of the session/discovery edges (see "Third
 *   tier" above). Defaults to a no-op: unlike discovery's multicast lock there
 *   is no OS resource to acquire for the transfer tier, only [transferActive]
 *   to publish (the tier itself is LIVE in production — see [transferActive]).
 * @param onTransferStop Invoked by the worker on the transfer tier's 1→0
 *   consumer edge. MUST suspend until any teardown it performs is complete.
 *   Defaults to a no-op.
 */
public class NetworkBrowseSession(
    scope: CoroutineScope,
    private val onSessionStart: suspend () -> Unit,
    private val onSessionStop: suspend () -> Unit,
    private val onDiscoveryStart: suspend () -> Unit = {},
    private val onDiscoveryStop: suspend () -> Unit = {},
    private val isDiscoveryRunning: () -> Boolean,
    private val onTransferStart: suspend () -> Unit = {},
    private val onTransferStop: suspend () -> Unit = {},
) {

    /**
     * Compound consumer-count TRIPLE — [session] is the SESSION tier's live
     * count, [discovery] is the DISCOVERY sub-tier's live count, [transfer]
     * is the TRANSFER tier's live count.
     * `discovery` is always `<= session` (every discovery-tier
     * increment here is paired with a session-tier increment in the same
     * [acquire] call). `transfer` carries NO such relationship to the other
     * two — it is an independent count (see the class KDoc's "Third tier"
     * section).
     */
    private data class Counts(val session: Int, val discovery: Int, val transfer: Int)

    /**
     * All three consumer counts, updated together as ONE atomic value via
     * [AtomicReference.updateAndGet] (see [Counts]). Keeping [session] and [discovery]
     * in separate `AtomicInteger`s would mean two non-atomic writes per [acquire]/[release]
     * call; the worker (running on a different, IO-dispatched thread) could
     * read the pair mid-update and observe a torn intermediate — e.g.
     * `session` already decremented to 0 while `discovery` still read 1 —
     * settling into `sessionActive=false` with `discoveryActive=true`,
     * violating this class's own invariant. Collapsing all counts into a
     * single [Counts] behind one [AtomicReference] makes every reader that
     * takes ONE [counts].get() — notably the worker's per-wake read of all
     * wanted states — see one atomically-published, internally consistent
     * triple; there is no intermediate state to observe within that single
     * snapshot. This guarantee does NOT extend across separate [counts].get()
     * calls: [consumerCountForTest], [discoveryConsumerCountForTest], and
     * [transferConsumerCountForTest] each take their own independent
     * snapshot, so a caller invoking more than one during live
     * [acquire]/[release]/[acquireTransfer]/[releaseTransfer] mutation could
     * observe values from two different [Counts] instances — see the note on
     * those accessors below; [countsForTest] is the sanctioned joint read.
     */
    private val counts = AtomicReference(Counts(session = 0, discovery = 0, transfer = 0))

    /**
     * Conflated wake signal — the worker re-reads all counts (and, for
     * discovery, consults [isDiscoveryRunning] fresh), so one pending signal
     * suffices. Named distinctly
     * so the name is not overloaded with the public [wake] function below,
     * which is the same nudge exposed for a caller with no count to change.
     */
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    private val _sessionActive = MutableStateFlow(false)
    private val _discoveryActive = MutableStateFlow(false)
    private val _transferActive = MutableStateFlow(false)

    /**
     * True while the session tier is running (post-[onSessionStart],
     * pre-[onSessionStop]) — i.e. at least one consumer holds a browse
     * session, regardless of whether any of them need SSDP discovery.
     * Diagnostic/test surface.
     */
    public val sessionActive: StateFlow<Boolean> = _sessionActive.asStateFlow()

    /**
     * True while the discovery tier is running (post-[onDiscoveryStart],
     * pre-[onDiscoveryStop]) — the SSDP receive loop is live and the WiFi
     * multicast lock is held. Only ever true while [sessionActive] is also
     * true. [ForegroundServiceTypePolicy]'s dataSync predicate mirrors this
     * flow, not [sessionActive] — SSDP + ContentDirectory browse traffic is
     * the genuine network-transfer work the declaration covers.
     */
    public val discoveryActive: StateFlow<Boolean> = _discoveryActive.asStateFlow()

    /**
     * True while the transfer tier is running (post-[onTransferStart],
     * pre-[onTransferStop]) — at least one [acquireTransfer]/[withTransferWork]
     * consumer has single-request-scoped native-lane network I/O in flight.
     * Independent of
     * [sessionActive]/[discoveryActive] — see the class KDoc's "Third tier"
     * section. [ForegroundServiceTypePolicy]'s dataSync predicate ORs this
     * flow in as its fourth boolean. **This flow is
     * LIVE in production** — the native lanes' [withTransferWork]-wrapped page
     * fetches and enrollment/capability probes drive it whenever an enrolled
     * native server (Subsonic/Jellyfin/Plex) has a browse request in flight.
     */
    public val transferActive: StateFlow<Boolean> = _transferActive.asStateFlow()

    /**
     * Single worker owning every start/stop transition for all three tiers.
     * Reconciles running state to `count > 0` per tier until stable after
     * each wake signal. Ordering is enforced by construction: a session start
     * is always applied before a discovery start, a discovery stop is always
     * applied before a session stop, and the transfer tier — independent of
     * the other two — is checked between the starts and the stops (the loop
     * below checks in that priority order every pass; since transfer has no
     * ordering dependency on session/discovery, its exact slot in the
     * priority list is a don't-care for correctness, chosen only to keep
     * starts-then-stops symmetry readable).
     */
    private val worker: Job = scope.launch {
        var sessionRunning = false
        var transferRunning = false
        for (unused in wakeSignal) {
            // ONE discovery start
            // per WAKE. Reset fresh at the top of every outer [wakeSignal]
            // iteration — a retry needs a NEW trigger (a count edge, or a Scan
            // tap's [wake]); a single wake is entitled to exactly one discovery
            // start attempt, never more. Without this bound, a discovery start
            // whose launched coroutine dies fast enough (its lock-acquire catch
            // nulling [NetworkDiscoveryManager]'s own job) to beat the worker's
            // OWN very next pass through the inner `while (true)` — no second
            // wake, no user action, ordinary multi-core scheduling — reopens the
            // `wantedDiscovery && !discoveryRunning` branch inside the SAME wake
            // and calls [onDiscoveryStart] again, and again, with no delay and
            // no ceiling. Deliberately NOT a delay or backoff: the bound here is
            // the TRIGGER (one attempt per wake), not time — a fresh wake still
            // retries immediately, exactly as [wake]'s KDoc promises.
            //
            // pre-existing real-thread [startedThisWake] MUST
            // be cleared once the STOP arm has actually run, or a same-wake
            // acquire-then-release churn (a consumer that acquires and
            // releases before the worker's next pass reads [counts] — the
            // real-thread hammering test's own shape) livelocks the worker.
            // Walk: pass 1 starts discovery, [startedThisWake] becomes `true`;
            // the consumer releases before pass 2; pass 2 reads
            // `wantedDiscovery=false`, `discoveryRunning = false ||
            // startedThisWake = true` — unstable — matches the STOP arm,
            // calls [onDiscoveryStop] (a no-op on a not-yet-genuinely-running
            // manager); pass 3 reads the SAME thing, since nothing cleared the
            // latch — the STOP arm matches FOREVER, the `when` never reaches
            // `!wantedSession && sessionRunning`, and `sessionActive` never
            // settles false. Cured:
            //  [startedThisWake] is cleared to `false`
            // immediately after [onDiscoveryStop] returns (see that arm,
            // below) — a same-wake release settles cleanly on its own
            // stop pass instead of latching the stop arm open.
            var startedThisWake = false
            while (true) {
                val snapshot = counts.get()
                val wantedSession = snapshot.session > 0
                val wantedDiscovery = snapshot.discovery > 0
                val wantedTransfer = snapshot.transfer > 0
                // The discovery tier's
                // running state is CONSULTED fresh from [isDiscoveryRunning] on
                // every pass, never latched in a local var the way the session
                // and transfer tiers are — see [isDiscoveryRunning]'s own KDoc
                // for why a latched flag misses a silent, asynchronous discovery
                // death. Read once per pass, ahead of both the stability check
                // and the transition `when`, so a wake arriving after a lock
                // failure (a Scan tap's [wake]) sees the manager's true state.
                // OR'd against [startedThisWake] — this wake has
                // already spent its one discovery-start attempt, so a fast async
                // death observed on a LATER pass of this SAME wake must not
                // re-enter the start arm; the NEXT wake re-consults fresh.
                // [startedThisWake] is cleared by the STOP arm once it actually
                // runs — never left standing after a same-wake
                // release, or this OR would latch the stop arm open forever.
                val discoveryRunning = isDiscoveryRunning() || startedThisWake
                if (wantedSession == sessionRunning &&
                    wantedDiscovery == discoveryRunning &&
                    wantedTransfer == transferRunning
                ) {
                    break
                }

                // Both tiers: the start/stop callbacks reach the socket layer — an
                // uncaught throw here would KILL this worker for the process
                // lifetime, leaving discovery permanently dead and indistinguishable
                // from idle. Contain per transition: a failed START leaves the tier's
                // running flag false (the next wake retries); a failed STOP still
                // marks the tier's running flag false (teardown callbacks are
                // close-tolerant and the next START re-runs setup).
                // CancellationException propagates — teardown stays cooperative.
                when {
                    wantedSession && !sessionRunning -> {
                        try {
                            onSessionStart()
                            sessionRunning = true
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.e(TAG, "Browse-session start failed; will retry on next wake", t)
                            sessionRunning = false
                            break
                        }
                    }
                    wantedDiscovery && !discoveryRunning -> {
                        try {
                            onDiscoveryStart()
                            // This wake's ONE discovery-start attempt is
                            // spent — [isDiscoveryRunning] is still re-consulted
                            // fresh at the top of the NEXT pass (and again just
                            // below, for the publish line), but a fast async
                            // death observed on a LATER pass of THIS SAME wake
                            // must not re-enter this arm; [startedThisWake]
                            // stands in for a true consult until the next wake.
                            startedThisWake = true
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.e(TAG, "Discovery start failed; will retry on next wake", t)
                            break
                        }
                    }
                    wantedTransfer && !transferRunning -> {
                        try {
                            onTransferStart()
                            transferRunning = true
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.e(TAG, "Transfer start failed; will retry on next wake", t)
                            transferRunning = false
                            break
                        }
                    }
                    !wantedTransfer && transferRunning -> {
                        try {
                            onTransferStop()
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.e(TAG, "Transfer stop failed; state forced to stopped", t)
                        }
                        transferRunning = false
                    }
                    !wantedDiscovery && discoveryRunning -> {
                        try {
                            onDiscoveryStop()
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.e(TAG, "Discovery stop failed; state forced to stopped", t)
                        }
                        // MUST clear here, unconditionally (both
                        // the success and the caught-throwable paths above)  —
                        // otherwise a same-wake acquire-then-release churn
                        // leaves [startedThisWake] permanently true, this arm
                        // matches every subsequent pass of the SAME wake
                        // forever, and the worker never reaches the
                        // session-stop branch below — see the outer [for]
                        // body's own comment for the full walk.
                        startedThisWake = false
                    }
                    !wantedSession && sessionRunning -> {
                        try {
                            onSessionStop()
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.e(TAG, "Browse-session stop failed; state forced to stopped", t)
                        }
                        sessionRunning = false
                    }
                }
                _sessionActive.value = sessionRunning
                // Re-consulted, not the [discoveryRunning] val captured at the top
                // of this pass — a transition just above (start or stop) may have
                // changed the manager's true state since that read.
                _discoveryActive.value = isDiscoveryRunning()
                _transferActive.value = transferRunning
            }
        }
    }

    /**
     * Registers a UI consumer. The first consumer (session tier's 0→1 edge)
     * causes the worker to start the session. Non-suspending; safe from the
     * main thread. Every [acquire] MUST be paired with exactly one [release]
     * called with the SAME [needsDiscovery] value.
     *
     * @param needsDiscovery When true (default — preserves DLNA behaviour),
     *   this consumer also counts toward the discovery tier: the first
     *   discovery-needing consumer (discovery tier's 0→1 edge) causes the
     *   worker to start SSDP discovery. When false, this consumer holds a
     *   browse session without requesting the SSDP loop or the multicast
     *   lock — exercised in production by native-lane (Subsonic/Jellyfin/Plex)
     *   browse and playback.
     */
    public fun acquire(needsDiscovery: Boolean = true) {
        val updated = counts.updateAndGet { current ->
            current.copy(
                session = current.session + 1,
                discovery = if (needsDiscovery) current.discovery + 1 else current.discovery,
            )
        }
        Log.d(TAG, "NetworkBrowseSession: acquire(needsDiscovery=$needsDiscovery) — consumers=${updated.session}")
        wakeSignal.trySend(Unit)
    }

    /**
     * Nudges the worker to re-reconcile without changing any consumer count.
     * The Scan
     * button's retry-tap path calls this when
     * `!NetworkDiscoveryManager.isRunning` — a discovery-needing consumer is
     * still held (the count never dropped), but the discovery ATTEMPT itself
     * died silently (a multicast-lock failure), so the worker's usual trigger
     * (a count edge) never fires on its own. This function is that missing
     * trigger: it sends the same conflated signal [acquire]/[release] do,
     * without touching [counts], so the worker's next pass re-reads
     * `wantedDiscovery && !isDiscoveryRunning()`, finds it true again, and
     * calls [onDiscoveryStart] a second time — retrying the lock. A wake while
     * discovery is genuinely running is a safe no-op: the worker's stability
     * check (`wantedDiscovery == discoveryRunning`) breaks the loop
     * immediately, matching [NetworkDiscoveryManager.start]'s own
     * `discoveryJob?.isActive == true` idempotency guard as the second line of
     * defence against a double start. Non-suspending; safe from the main
     * thread, exactly like [acquire]/[release].
     */
    public fun wake() {
        wakeSignal.trySend(Unit)
    }

    /**
     * Deregisters a UI consumer. The last release of the session tier (1→0
     * edge) causes the worker to stop the session; the last release of the
     * discovery tier (1→0 edge, always reconciled before a session-tier stop)
     * releases the multicast lock and stops SSDP. An unbalanced release on
     * either tier (count already zero) is clamped and logged independently —
     * never a negative count, never a spurious stop.
     *
     * @param needsDiscovery MUST match the value passed to the paired
     *   [acquire] call — see that parameter's doc.
     */
    public fun release(needsDiscovery: Boolean = true) {
        // Clamped independently per tier, but resolved in ONE atomic update —
        // see the [counts] KDoc — so the session-tier clamp decision and the
        // discovery-tier clamp decision are always made against the SAME
        // snapshot, never a torn read across two separate compareAndSet
        // loops. An unbalanced
        // session-tier release returns early WITHOUT touching the discovery
        // count or waking the worker (an unbalanced release is a caller bug,
        // never a signal the worker should act on).
        var sessionUnbalanced = false
        var discoveryUnbalanced = false
        val updated = counts.updateAndGet { current ->
            if (current.session == 0) {
                sessionUnbalanced = true
                discoveryUnbalanced = false
                current
            } else {
                sessionUnbalanced = false
                val newDiscovery = if (needsDiscovery) {
                    if (current.discovery > 0) {
                        discoveryUnbalanced = false
                        current.discovery - 1
                    } else {
                        discoveryUnbalanced = true
                        0
                    }
                } else {
                    discoveryUnbalanced = false
                    current.discovery
                }
                current.copy(session = current.session - 1, discovery = newDiscovery)
            }
        }
        if (sessionUnbalanced) {
            Log.w(TAG, "NetworkBrowseSession: unbalanced release ignored (consumers=0)")
            return
        }
        if (discoveryUnbalanced) {
            Log.w(TAG, "NetworkBrowseSession: unbalanced discovery release ignored (discoveryConsumers=0)")
        }
        Log.d(TAG, "NetworkBrowseSession: release(needsDiscovery=$needsDiscovery) — consumers=${updated.session}")
        wakeSignal.trySend(Unit)
    }

    /**
     * Registers a transfer-tier consumer
     * for single-request-scoped native-lane network I/O. Independent of
     * [acquire]'s session/discovery tiers: does NOT increment [sessionActive]'s
     * count. The first transfer consumer (transfer tier's 0→1 edge) causes the
     * worker to flip [transferActive] true. Non-suspending; safe from any
     * thread. Every [acquireTransfer] MUST be paired with exactly one
     * [releaseTransfer] — prefer [withTransferWork], which pairs them for you
     * around a suspending block with `finally`-guaranteed release.
     */
    public fun acquireTransfer() {
        val updated = counts.updateAndGet { current -> current.copy(transfer = current.transfer + 1) }
        Log.d(TAG, "NetworkBrowseSession: acquireTransfer() — transferConsumers=${updated.transfer}")
        wakeSignal.trySend(Unit)
    }

    /**
     * Deregisters a transfer-tier consumer. The last release (1→0 edge)
     * causes the worker to flip [transferActive] false. An unbalanced release
     * (count already zero) is clamped and logged — never a negative count,
     * never a spurious stop. See [acquireTransfer].
     */
    public fun releaseTransfer() {
        var transferUnbalanced = false
        val updated = counts.updateAndGet { current ->
            if (current.transfer == 0) {
                transferUnbalanced = true
                current
            } else {
                transferUnbalanced = false
                current.copy(transfer = current.transfer - 1)
            }
        }
        if (transferUnbalanced) {
            Log.w(TAG, "NetworkBrowseSession: unbalanced transfer release ignored (transferConsumers=0)")
            return
        }
        Log.d(TAG, "NetworkBrowseSession: releaseTransfer() — transferConsumers=${updated.transfer}")
        wakeSignal.trySend(Unit)
    }

    /**
     * Exception-safe convenience wrapper around [acquireTransfer]/
     * [releaseTransfer] for wrapping a single unit of native-lane network I/O
     * — the shape the native lanes' `browseTracks` page
     * fetches and enrollment/capability probes use. [releaseTransfer] runs
     * in `finally`, so a thrown exception or coroutine cancellation still
     * releases the transfer-tier hold; a cancellation is rethrown after
     * release, never swallowed.
     */
    public suspend fun <T> withTransferWork(block: suspend () -> T): T {
        acquireTransfer()
        try {
            return block()
        } finally {
            releaseTransfer()
        }
    }

    /**
     * Current session-tier consumer count — test/diagnostic visibility only.
     * Takes its own independent [counts] snapshot; NOT jointly atomic with
     * [discoveryConsumerCountForTest]/[transferConsumerCountForTest] — do not
     * treat a pair of calls as one consistent read under concurrent
     * [acquire]/[release]/[acquireTransfer]/[releaseTransfer] mutation.
     * Current call sites all read under quiescent conditions, so this is safe
     * today. A caller that needs multiple counts read from the SAME snapshot
     * under concurrent mutation — e.g. to assert `discovery <= session` while
     * mutation is live — MUST use [countsForTest] instead.
     */
    internal fun consumerCountForTest(): Int = counts.get().session

    /**
     * Current discovery-tier consumer count — test/diagnostic visibility only.
     * Takes its own independent [counts] snapshot; NOT jointly atomic with
     * [consumerCountForTest]/[transferConsumerCountForTest] — see that
     * accessor's note. Use [countsForTest] for a joint read.
     */
    internal fun discoveryConsumerCountForTest(): Int = counts.get().discovery

    /**
     * Current transfer-tier consumer count — test/diagnostic visibility only.
     * Takes its own independent [counts] snapshot; NOT jointly atomic with
     * [consumerCountForTest]/[discoveryConsumerCountForTest] — see
     * [consumerCountForTest]'s note. Use [countsForTest] for a joint read.
     */
    internal fun transferConsumerCountForTest(): Int = counts.get().transfer

    /**
     * All three consumer counts read from ONE [counts] snapshot —
     * test/diagnostic visibility only. This IS the sanctioned joint read:
     * unlike calling [consumerCountForTest]/[discoveryConsumerCountForTest]/
     * [transferConsumerCountForTest] separately (independent snapshots, not
     * jointly atomic — see those accessors' notes), the triple returned here
     * (`session` first, `discovery` second, `transfer` third) is guaranteed
     * to come from the SAME [Counts] instance, making `discovery <= session`
     * a safe assertion under concurrent mutation — the exact invariant the
     * compound-counter cure (this class's KDoc, "Two-tier lifecycle") made
     * structurally true, including for the transfer tier.
     * Returns `Triple<Int, Int, Int>`
     * rather than the private [Counts] type, which cannot be exposed past
     * this class's own visibility.
     */
    internal fun countsForTest(): Triple<Int, Int, Int> =
        counts.get().let { Triple(it.session, it.discovery, it.transfer) }

    private companion object {
        private const val TAG = "NetworkBrowseSession"
    }
}
