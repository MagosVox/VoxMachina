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

package com.voxmachinaaudio.player.data.enrichment.network

import android.os.SystemClock
import com.voxmachinaaudio.player.data.enrichment.EnrichmentPassTiming
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * Per-host rate limiter for the network drip;
 * `Doctrine/bounded_egress_paths.md` Path III "Rate-limiting discipline".
 *
 * **A SINGLE process-wide serialization primitive per host — a top-level
 * Kotlin `object`, not a per-worker/per-client instance.** This is the
 * required shape: one monotonic-clock gate per host that ALL
 * concurrently-admitted workers funnel through. Because Kotlin `object`
 * declarations are process-singleton by construction, EVERY
 * [AcoustIdApiClient] / [MusicBrainzApiClient] / [CoverArtArchiveClient]
 * instance — however many [EnrichmentFetchWorker] passes or concurrent
 * coroutines construct one — funnels through the SAME [Mutex] per [Host].
 * An album-cluster fan-out (many songs, many coroutines) therefore cannot
 * self-inflict a 503 storm: only one request per host is ever in flight
 * at a time, spaced by [Host.minIntervalMs].
 *
 * **Mechanism.** [withHostThrottle] acquires the host's [Mutex] (queuing any
 * concurrent caller), computes how long remains until [Host.minIntervalMs]
 * has elapsed since the LAST request to that host completed, [delay]s that
 * remainder if positive, then runs [block] (the actual HTTP call) while
 * still holding the lock, and only releases the lock — recording "now" as
 * the new last-request instant — after [block] returns or throws. This is
 * why concurrency cannot defeat the budget: a second caller cannot even
 * BEGIN its own wait-then-call sequence until the first caller's HTTP
 * round-trip has fully completed, so the wall-clock spacing between two
 * requests to the same host is never less than [Host.minIntervalMs] MINUS
 * the (deliberately unaccounted-for) request duration — i.e. never faster,
 * only ever slower under real network latency.
 *
 * **Not a request-URL check, a request-COUNT-and-spacing gate.** This
 * primitive says nothing about WHICH host a request targets (that is the
 * client's own base-URL discipline, the declared host surface); it
 * only ensures that whatever requests each client sends to a given [Host]
 * are serialized and spaced. MusicBrainz's own documented courtesy limit is
 * roughly one request per second — [Host.MUSICBRAINZ]'s 1000ms interval
 * matches that strict min-interval (not bucket) requirement.
 *
 * **Accepted TOCTOU — not fixed, by design.** [withHostThrottle] releases [host]'s
 * [Mutex] the instant [block] returns/throws (its own `finally`); the
 * CALLER then separately inspects the response and, for a rate-limited
 * reading, calls [recordSuspension] afterward — a window exists between the
 * lock release and that [recordSuspension] call during which a second,
 * concurrently-queued request for the SAME host could acquire the mutex and
 * fire before the suspension is recorded. Inherent check-then-act race from
 * separating "did this response fail" into a second call rather than a
 * single lock-held critical section; bounded to at most one extra request
 * slipping through per suspension event. Not worth widening the mutex hold
 * to response-parsing/classification for that bound — accepted as-is.
 */
object EnrichmentHostRateLimiter {

    /** One of the egress-surface hosts named by `bounded_egress_paths.md`
         *  Path III. [minIntervalMs] is the MINIMUM spacing this primitive
         *  enforces between two requests to that host, regardless of how many
         *  callers are concurrently admitted — measured against
         *  [withHostThrottle]'s own **monotonic** clock
         *  ([SystemClock.elapsedRealtime], not wall-clock; see that method's own
         *  KDoc for why this class deliberately does not use
         *  [System.currentTimeMillis] here).
         *
         *  [minIntervalMs] is a FLOOR, not the whole spacing story
         *  — [withHostThrottle] actually enforces `effectiveIntervalMs(...)`,
         *  which is `>= minIntervalMs` always and strictly greater than it once
         *  [recordSuspension] has recorded an AIMD widen for that host that has
         *  not yet fully decayed away. See [IntervalState] and
         *  `effectiveIntervalMs`'s own KDoc. */
    enum class Host(val minIntervalMs: Long) {
        /** AcoustID's documented guideline is roughly 3 requests/second for a
         *  registered application key — ~334ms spacing. */
        ACOUSTID(334L),

        /** MusicBrainz's documented courtesy limit is ~1 request/second — a
                 *  STRICT min-interval, not a token bucket. */
        MUSICBRAINZ(1_000L),

        /** Cover Art Archive is fronted by the same infrastructure family as
         *  MusicBrainz (the MetaBrainz project) — the same 1 req/s courtesy
         *  spacing is applied conservatively, independent of MusicBrainz's
         *  own budget (a separate [Host] entry, hence a separate [Mutex] —
         *  fetching art for one release does not consume the MusicBrainz
         *  lookup budget for the next). */
        COVER_ART_ARCHIVE(1_000L),

        /**
                 * `Doctrine/bounded_egress_paths.md` Path V. Discogs'
                 * documented budget is 60 requests/minute (authenticated) as a
                 * MOVING-AVERAGE window (reset after any 60s idle gap) — modeled
                 * here, like [MUSICBRAINZ]/[COVER_ART_ARCHIVE], as a conservative
                 * STRICT min-interval rather than a token bucket. 1010ms (not the
                 * naive 1000ms = 60/min) is a deliberate window-edge
                 * margin (an empirically-safe subset of the moving
                 * average, not "provably") — a strict 1000ms spacing risks landing
                 * exactly on Discogs' own 61st-request boundary; the extra 10ms is a
                 * cheap hedge against that unconfirmed edge, at negligible throughput
                 * cost.
                 */
        DISCOGS(1_010L),
    }

    // One Mutex per Host, lazily created — ConcurrentHashMap.getOrPut-style
    // access below is safe under concurrent first-touch (computeIfAbsent is
    // atomic; the created Mutex is small and side-effect-free to construct
    // twice in the vanishingly unlikely race, but computeIfAbsent avoids even
    // that).
    private val mutexes = ConcurrentHashMap<Host, Mutex>()
    private val lastRequestCompletedAtMs = ConcurrentHashMap<Host, Long>()

    // Host-level Retry-After / 503 suspension. ABSOLUTE monotonic instant (this
        // object's own [Host]-keyed clock domain — see [withHostThrottle]'s own
        // default-clock KDoc below) before which NO request to that [Host] may be
        // ADMITTED at all, regardless of the ordinary [Host.minIntervalMs]
        // spacing above. [lastRequestCompletedAtMs] governs steady-state courtesy
        // pacing between successive requests; this map governs a HARD stop the
        // server itself asked for on a 429/503 — a materially different
        // directive from a per-songId retry hint (see
        // [EnrichmentRetryAfterHints]'s own KDoc), which alone would let the pass
        // keep hammering the SAME host once per minInterval from every OTHER
        // row's own retry clock during a whole-host outage.
    private val suspendedUntilMs = ConcurrentHashMap<Host, Long>()

    /**
         * Fallback suspension duration for a rate-limited response that carries
         * NO `Retry-After` header of its own. Deliberately not
         * `host.minIntervalMs` — the host's ORDINARY steady-state spacing
         * (334ms-1000ms across the hosts), which is not meaningfully
         * different from "no suspension at all" against the ~1 req/s cadence
         * [withHostThrottle] already enforces unconditionally. A headerless
         * distress signal (the server chose not to, or could not, name a
         * duration) still deserves a genuine courtesy margin beyond ordinary
         * pacing — 30 seconds, a conservative, fixed middle ground: long enough
         * to matter against a real transient overload, short enough that a
         * one-off headerless 503 does not stall this host's whole pipeline for
         * minutes on a guess. Chosen over a `minIntervalMs`-multiple (which
         * would still be sub-second for every host here) because a multiple of
         * an already-tiny interval stays tiny.
         *
         * Also the `base` a headerless suspension jitters against — see
         * [recordSuspension]'s own KDoc for the jitter shape; this constant only
         * gains an additive jitter margin on top.
         */
    private const val HEADERLESS_SUSPENSION_MS = 30_000L

    // Thundering-herd desync. Absolute floor on the jitter WINDOW — several
        // × the largest courtesy interval (1000ms), so even a tiny real
        // Retry-After still desyncs the fleet across a meaningful window.
        // Set-and-forget: a principled floor, not a tuning dial.
    private const val MIN_JITTER_MS = 5_000L

    // 24h ceiling — overflow guard (see recordSuspension's own KDoc for the
    // bound this establishes together with MIN_JITTER_MS) + no real host
    // asks longer than this.
    private const val MAX_SUSPENSION_MS = 86_400_000L

    /**
         * **Adaptive per-host pacing interval — AIMD.** One
         * atomic per-host record — [intervalMs] (the current WIDENED interval,
         * `>= host.minIntervalMs`, that enum value acting as a FLOOR
         * rather than the whole story) paired with
         * [lastWidenAtMs] (the [clock] instant of the MOST RECENT widen, the
         * anchor [effectiveIntervalMs] decays away from). Both fields live in
         * ONE value updated by a SINGLE [ConcurrentHashMap.compute] call
         * ([recordSuspension]'s own widen site) precisely so a concurrent widen
         * can never observe/write [intervalMs] and [lastWidenAtMs] as two
         * separate operations — a two-write version would let a second,
         * concurrently-racing widen land its own `intervalMs` write between this
         * widen's two writes and regress `lastWidenAtMs` behind `intervalMs`
         * (decay computed from a stale anchor while the value it decays FROM is
         * already the new, larger one) — a genuine correctness bug, not merely
         * an aesthetic one.
         */
    data class IntervalState(val intervalMs: Long, val lastWidenAtMs: Long)

    // Sibling to [lastRequestCompletedAtMs]/[suspendedUntilMs] above — same
        // process-lifetime-only tier (NEVER persisted; a process
        // restart re-derives from [Host.minIntervalMs] and re-converges on the
        // first live 429, exactly like every other map on this object already
        // does across a restart).
    private val currentInterval = ConcurrentHashMap<Host, IntervalState>()

    /** AIMD multiplicative-widen factor — reuses the doubling shape
         *  already established by this codebase's own `nextBackoffMs` precedent
         *  (exponential backoff), applied here to steady-state PACING rather
         *  than to a single retry deadline. */
    private const val GATE_G_WIDEN_FACTOR = 2L

    /**
         * AIMD ceiling — uniform across all four [Host] entries.
         *
         * **Load-bearing cross-pass constraint — deliberately far below
         * [EnrichmentPassTiming.BATCH_WALL_CLOCK_BUDGET_MS] (~8 minutes
         * of wall-clock budget per pass tick), NOT anywhere near the ~32-minute
         * ceiling [EnrichmentFetchPass]'s own `nextBackoffMs` uses for the
         * per-row RETRY deadline.** A widened-host ceiling parked up near that
         * 32-minute figure would let a host that has widened once make ZERO
         * progress within an entire 8-minute pass tick — every row targeting it
         * would sit idle for the whole tick, none even attempted. At 60s a
         * fully-widened host still completes roughly 8 requests within one
         * 8-minute pass (non-zero, honest progress) while still pacing at
         * roughly one request per minute — a genuine slowdown, not a stall.
         * The `require` below pins this relationship so a future edit cannot
         * independently raise [GATE_G_CEILING_MS] past the pass budget without
         * this file itself refusing to load.
         */
    private const val GATE_G_CEILING_MS = 60_000L

    /**
         * AIMD decay half-life — the time constant [effectiveIntervalMs]
         * decays a widened [IntervalState.intervalMs] toward [Host.minIntervalMs]
         * over. **Minutes-scale (2 minutes), deliberately NOT seconds-scale.** A
         * seconds-scale half-life would let a host widened in response to a
         * GENUINE server-side 429/503 relax most of the way back to floor cadence
         * during an entirely ordinary [ScanGovernor] thermal/battery halt or
         * watermark-wait gap — neither of which is server recovery — so the very
         * next resumed burst would re-fire at close to floor cadence and
         * reproduce a bounded mini-herd against a host that never actually
         * recovered. A minutes-scale half-life instead keeps the device
         * comfortably in the below-the-ceiling "still respecting the last
         * distress signal" arm across ordinary governor pause/resume cycles,
         * while still fully relaxing to floor within a handful of half-lives
         * (~10-12 minutes) once a host genuinely has recovered and simply gone
         * quiet for a while.
         *
         * `internal`, not `private` — [effectiveIntervalMs] (the pure
         * decay function) is deliberately TOP-LEVEL rather than an object member
         * so it stays trivially unit-testable in isolation from this object's
         * [Mutex]/coroutine machinery, so it reads this single source of truth
         * directly rather than carrying its own duplicate copy that could drift.
         */
    internal const val GATE_G_DECAY_HALF_LIFE_MS = 120_000L

    init {
        require(GATE_G_CEILING_MS < EnrichmentPassTiming.BATCH_WALL_CLOCK_BUDGET_MS) {
            "The per-host pacing ceiling ($GATE_G_CEILING_MS ms) must stay well below " +
                "EnrichmentPassTiming.BATCH_WALL_CLOCK_BUDGET_MS " +
                "(${EnrichmentPassTiming.BATCH_WALL_CLOCK_BUDGET_MS} ms) — a ceiling parked at or " +
                "above the pass budget would let a widened host make ZERO progress within a whole " +
                "pass tick; see GATE_G_CEILING_MS's own KDoc."
        }
    }

    private fun mutexFor(host: Host): Mutex = mutexes.computeIfAbsent(host) { Mutex() }

    /**
         * Run [block] (an outbound HTTP call to [host]) inside this process's
         * single serialization gate for [host]. Suspends the caller until (a)
         * the gate's [Mutex] is free AND (b) at least [Host.minIntervalMs] has
         * elapsed since the previous request to [host] completed.
         *
         * **Does NOT itself consult [isSuspended]** — a host-level Retry-After
         * suspension is a "do not even attempt" directive
         * ([EnrichmentFetchPass] checks [isSuspended] BEFORE calling into a
         * client at all, per-row, so a suspended host never reaches this method
         * in the first place). This
         * method stays a pure spacing/serialization primitive.
         *
         * **Second caller:**
         * [com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionClient.submit]
         * checks [isSuspended] the same way, independently, before dispatching a
         * submit batch — sharing [Host.ACOUSTID]'s suspension state (not just its
         * throttle mutex) with [EnrichmentFetchPass]'s own lookup path.
         *
         * [clock] is injectable purely so the rate-limiter concurrency test can
         * drive a deterministic virtual clock rather than sleeping real
         * wall-time; production callers accept the default — **monotonic**
         * ([SystemClock.elapsedRealtime]; this class is
         * process-lifetime-only state, never persisted, so elapsedRealtime's
         * "resets on reboot" property is harmless here). A wall-clock default
         * ([System.currentTimeMillis]) would be wrong for a "monotonic-clock
         * gate": a backward wall-clock jump (NTP correction, manual clock set)
         * could stall every host's throttle indefinitely (`remaining` computed
         * arbitrarily large). [suspendedUntilMs] shares this SAME clock domain
         * (both [recordSuspension] and [isSuspended] default to the identical
         * [SystemClock.elapsedRealtime] source) — never mixed with a wall-clock
         * reading.
         */
    suspend fun <T> withHostThrottle(
        host: Host,
        clock: () -> Long = SystemClock::elapsedRealtime,
        block: suspend () -> T,
    ): T {
        val mutex = mutexFor(host)
        return mutex.withLock {
            val last = lastRequestCompletedAtMs[host]
            if (last != null) {
                val now = clock()
                val elapsed = now - last
                // The spacing
                                // floor is not the bare host.minIntervalMs constant —
                                // [effectiveIntervalMs] decays any AIMD widen recorded by
                                // [recordSuspension] back toward that floor as a function of
                                // how long it has been since the last widen. A host with no
                                // recorded widen (currentInterval[host] == null) reads back
                                // exactly host.minIntervalMs. Computed-and-DISCARDED here every call: this is a
                                // pure read, never a write-back, so there is no read/write
                                // race to guard against and cache hits (which never reach
                                // this method at all) cannot perturb it.
                val effectiveInterval = effectiveIntervalMs(currentInterval[host], host.minIntervalMs, now)
                val remaining = effectiveInterval - elapsed
                if (remaining > 0) delay(remaining)
            }
            try {
                block()
            } finally {
                lastRequestCompletedAtMs[host] = clock()
            }
        }
    }

    /**
         * **Host-level Retry-After / 503 suspension — record side.** Called by a
         * network client's caller ([EnrichmentFetchPass]) the instant ANY
         * response leg for [host] classifies as rate-limited (a 429/503, or an
         * equivalent host-wide throttle reading) — regardless of which row's
         * request triggered it.
         *
         * **Base — clamped.**
         * `base` is the server's own numeric `Retry-After` when one was
         * parseable and non-negative; a `null`/negative reading falls back to
         * [HEADERLESS_SUSPENSION_MS] (~30s — that constant's own KDoc); a
         * reading exceeding [MAX_SUSPENSION_MS] (24h — no real host asks longer)
         * is clamped down to it. With [RetryAfterParser.parseMillis]'s own
         * overflow guard, `retryAfterMs` reaching here is always `null` or
         * a genuine non-negative ms count, but the `< 0` clamp arm is
         * belt-and-suspenders defense-in-depth for any non-parser caller.
         *
         * **Jitter — full additive jitter, floored.** `~130` installs
         * share one AcoustID key; a synchronized upstream 429/503 would
         * otherwise make every device compute the identical deterministic
         * deadline and re-fire in lockstep — a self-inflicted thundering herd.
         * `margin = maxOf(base, MIN_JITTER_MS)` and the actual deadline draws
         * `[clock]() + base + rng.nextLong(0, margin)` — additive ONLY, so the
         * result is always `>= clock() + base` (the server's own floor is never
         * narrowed) while spreading re-fire instants across up to
         * `margin` extra milliseconds. [MIN_JITTER_MS] floors the window so
         * even a legitimate `Retry-After: 0` (`base == 0`) still yields
         * `margin == MIN_JITTER_MS` — a small but real desync window, not a
         * no-op (correct: the server waived the wait, but the fleet still
         * benefits from not re-firing in lockstep). [rng] is injected exactly
         * like [clock] above (test-only determinism — production accepts the
         * default [Random.Default]).
         *
         * **Widens the deadline, never narrows it.** A second, weaker
         * suspension recorded while a stronger one from an earlier response is
         * still in effect (e.g. row A's 503 already suspended the host for two
         * minutes; row B's own 503 a moment later carries no `Retry-After` and
         * would only ask for [HEADERLESS_SUSPENSION_MS]) must not SHORTEN the
         * already-recorded deadline — the strictest directive in effect always
         * wins, mirroring [EnrichmentFetchPass.processArtStage]'s own
         * MAX-across-candidates precedent for the row-level hint. The jitter
         * draw is folded into `until` BEFORE this `merge`/`maxOf`, so widening
         * still holds under jitter.
         */
    fun recordSuspension(
        host: Host,
        retryAfterMs: Long?,
        clock: () -> Long = SystemClock::elapsedRealtime,
        rng: Random = Random.Default,
    ) {
        val now = clock()
        val base = when {
            retryAfterMs == null || retryAfterMs < 0 -> HEADERLESS_SUSPENSION_MS
            retryAfterMs > MAX_SUSPENSION_MS -> MAX_SUSPENSION_MS
            else -> retryAfterMs
        }
        val margin = maxOf(base, MIN_JITTER_MS)
        val until = now + base + rng.nextLong(0, margin)
        suspendedUntilMs.merge(host, until) { existing, new -> maxOf(existing, new) }

        // AIMD widen,
                // piggybacked onto this already-centralized distress funnel; every
                // existing 429/503 call site already reaches this method (directly
                // or via [recordSuspensionAndFail]), so NO caller anywhere needs a
                // new touch. `now` is the SAME [clock] reading already taken above
                // for `until` — a single instant governs both the hard suspension
                // deadline and this widen's own anchor.
                //
                // The class-level KDoc's own "Accepted
                // TOCTOU" note (~:70-81 -- the window between withHostThrottle's
                // lock release and the caller's later recordSuspension call) also
                // brackets this widen, not just the hard suspendedUntilMs
                // deadline above -- a second, concurrently-queued request for the
                // SAME host could still slip through at the STALE (pre-widen)
                // cadence during that same window. This is the SAME bound already
                // accepted, not a wider one: the widen and the hard suspension are
                // both written from the SAME recordSuspension call at the SAME
                // `now` reading, so at most one extra request can slip through per
                // suspension event, exactly as the class-level KDoc already
                // documents.
        widenInterval(host, now)
    }

    /**
         * **AIMD widen — shared body.**
         * The `currentInterval.compute` body [recordSuspension]
         * runs, kept in a shared private so [recordTransientDistress]
         * can reuse the IDENTICAL widen without duplicating the
         * compounding logic. [recordSuspension]'s own external behavior
         * (hard suspension AND widen, both from the same [now]) goes through
         * this method.
         *
         * MUST be `compute`, NOT `merge`/`maxOf`: `compute`'s lambda reads the
         * CURRENT LIVE state `s` and multiplies IT — `s.intervalMs *
         * GATE_G_WIDEN_FACTOR` — so successive widens genuinely compound (floor
         * -> 2x -> 4x -> 8x, clamped at the ceiling). A `merge`/`maxOf`
         * transliteration would instead combine the OLD stored value against a
         * FRESH, always-identically-computed candidate (e.g.
         * `host.minIntervalMs * GATE_G_WIDEN_FACTOR`, a CONSTANT independent of
         * prior state) — the stored value would stop growing after the very
         * first widen, silently reproducing a stuck-row-style
         * defect, just one layer down (a
         * permanently-tiny widened interval instead of a permanently-tiny
         * unwidened one).
         */
    private fun widenInterval(host: Host, now: Long) {
        currentInterval.compute(host) { _, s ->
            // This compounds off the last
                        // RECORDED IntervalState.intervalMs -- the raw stored widen --
                        // NOT the currently-EFFECTIVE decayed pacing effectiveIntervalMs
                        // would report right now. A host that widened and then
                        // partially decayed will, on a fresh 429, snap back toward the
                        // ceiling from its last recorded (undecayed) value rather than
                        // doubling from its decayed-lower effective value. This is
                        // DIRECTIONALLY SAFE -- it only ever over-widens relative to a
                        // decay-aware compounding scheme, never under-widens, i.e.
                        // strictly more courteous to the host, never less -- and is the
                        // specified formula (`s.intervalMs x FACTOR` exactly).
                        // Documented here so a future
                        // reader does not assume this compounds off the decayed
                        // effective value instead.
            val priorIntervalMs = s?.intervalMs ?: host.minIntervalMs
            IntervalState(
                intervalMs = minOf(GATE_G_CEILING_MS, priorIntervalMs * GATE_G_WIDEN_FACTOR),
                lastWidenAtMs = now,
            )
        }
    }

    /**
         * **Non-429 transient host backpressure.** Widens [host]'s steady-state pacing interval via the
         * SAME [widenInterval] the 429/503 leg uses ([recordSuspension]),
         * for a non-429 transient failure — a 5xx that is not itself 503, a
         * request timeout, an [java.io.IOException], or an unclassified
         * [RuntimeException] surfacing from a client call. Deliberately does
         * **NOT** touch [suspendedUntilMs] — a non-429 transient is a softer
         * distress signal than a server-issued 429/503 and must not hard-block
         * admission to [host]; it only nudges the steady-state pacing the same
         * way an AIMD widen already does. This is
         * a SLOWDOWN, never a terminal — the row itself is untouched by this
         * call and remains free to retry on its own existing schedule.
         *
         * **No counter, by design.** This method carries no consecutive-failure
         * state of its own — every call independently widens off whatever
         * [currentInterval] currently holds (the same `compute`-based
         * compounding [widenInterval] already documents), and
         * [effectiveIntervalMs] already decays that widen back toward
         * [Host.minIntervalMs] over [GATE_G_DECAY_HALF_LIFE_MS] once distress
         * calls stop arriving. A "streak" is therefore emergent, not tracked: a
         * one-off blip widens once (one ×2, decaying back to floor within a
         * couple of minutes), while a genuinely sustained run of transient
         * failures compounds toward [GATE_G_CEILING_MS] exactly like a sustained
         * run of 429s would — roughly 7-8 consecutive calls at floor-interval
         * spacing to reach the ceiling from [Host.minIntervalMs]. No
         * `recordSuccess` hook exists or is added — that symmetric-counter shape
         * is the seam the `compute`-based design avoids
         * (see [widenInterval]'s own KDoc); recovery is entirely
         * time-decay-driven, matching every other AIMD state in this object.
         *
         * Shares the SAME accepted TOCTOU bound the class-level KDoc already
         * documents (~:70-81) — the caller inspects the response AFTER
         * [withHostThrottle] has released [host]'s [Mutex], so a second,
         * concurrently-queued request can slip through at the stale (pre-widen)
         * cadence during that window; not a wider bound than the one already
         * accepted for [recordSuspension].
         */
    fun recordTransientDistress(host: Host, clock: () -> Long = SystemClock::elapsedRealtime) {
        val now = clock()
        widenInterval(host, now)
    }

    /**
         * **Host-level Retry-After / 503 suspension — check side.** `true` when
         * [host] is currently under a [recordSuspension]-set deadline that has
         * not yet elapsed. Callers ([EnrichmentFetchPass], per-row, before
         * dispatching to any client — AND
         * [com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionClient.submit],
         * once per batch, before dispatching a submit request) must treat a
         * `true` reading as "do not fire this request at all" — never block/delay
         * waiting for the deadline (that would tie up a worker coroutine for up
         * to the server's own Retry-After duration, which can be minutes); the
         * row is simply left at its current stage for the next pass, same
         * idempotent-on-resume shape every other transient outcome in this
         * pipeline already uses.
         */
    fun isSuspended(host: Host, clock: () -> Long = SystemClock::elapsedRealtime): Boolean {
        val until = suspendedUntilMs[host] ?: return false
        return clock() < until
    }

    /**
         * **The countdown read side.** Reads the SAME [suspendedUntilMs] map
         * [isSuspended] itself consults — a pure, non-mutating accessor, never a
         * second derivation. Returns `0` when [host] is not currently suspended
         * (mirrors [isSuspended]'s own `false` case exactly — the two methods
         * agree by construction: `isSuspended(host) == (remainingSuspensionMs(host) > 0)`
         * for any shared [clock] reading), otherwise the whole-millisecond
         * remainder until [suspendedUntilMs]'s recorded deadline, floored at `0`
         * (never negative — a deadline that has just elapsed reads `0`, not a
         * small negative straddle from the two calls' clock reads landing a
         * hair apart).
         *
         * **Purity note.** This method itself performs one
         * live read of process-wide mutable state (the [suspendedUntilMs] map)
         * plus one [clock] call — it is NOT a "side-effect-free pure function"
         * (that applies to the STATUS *derivation*,
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus]'s
         * own `fromInputs`, which takes this method's ALREADY-READ `Long` result
         * as a plain parameter). This accessor is the impure read boundary a
         * poll loop calls once per tick, same posture as [isSuspended] itself.
         */
    fun remainingSuspensionMs(host: Host, clock: () -> Long = SystemClock::elapsedRealtime): Long {
        val until = suspendedUntilMs[host] ?: return 0L
        return (until - clock()).coerceAtLeast(0L)
    }

    /**
         * **The DERIVED AIMD-paced-without-hard-suspension read side.**
         * Answers "how far above [Host.minIntervalMs] is
         * [host]'s CURRENT effective pacing interval widened, right now" — `0`
         * when [host] has never widened (or has fully decayed back to floor).
         *
         * **Deliberately a DERIVED value, never the raw [IntervalState]**
         * (not the raw `IntervalState`; do not reuse `currentIntervalForTest`).
         * [currentIntervalForTest] stays
         * `internal`/test-only — this is the first PUBLIC, production-safe read
         * of the AIMD widen state, and it reads through [effectiveIntervalMs]
         * (the SAME pure decay function [withHostThrottle] itself consults for
         * real pacing), so the value reported here is byte-identical in kind to
         * what the live throttle is actually enforcing at [clock]'s instant —
         * never a stale undecayed snapshot.
         *
         * `effectiveIntervalMs(...) - host.minIntervalMs`, coerced to `>= 0` —
         * a never-widened host's `effectiveIntervalMs` reads back exactly
         * `host.minIntervalMs` (that function's own KDoc), so the subtraction is
         * `0` by construction in the common case; the `coerceAtLeast(0L)` is
         * belt-and-suspenders against a decay rounding edge, never a load-bearing
         * clamp.
         */
    fun pacingWidenMs(host: Host, clock: () -> Long = SystemClock::elapsedRealtime): Long {
        val now = clock()
        val effective = effectiveIntervalMs(currentInterval[host], host.minIntervalMs, now)
        return (effective - host.minIntervalMs).coerceAtLeast(0L)
    }

    /**
         * Shared body behind every network client's own `recordSuspensionAndFail`.
         * [com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient]
         * and [com.voxmachinaaudio.player.data.enrichment.network.DiscogsImageFetcher]
         * share the single `recordSuspension(host,
         * RetryAfterParser.parseMillis(retryAfterHeader))` sequence on a 429/503
         * download-leg response. Parses [retryAfterHeader] (or falls back to
         * [recordSuspension]'s own headerless margin) and records the
         * suspension for [host] — the recording side-effect is identical for
         * every caller; the return shape differs by design.
         *
         * Returns the PARSED `retryAfterMs` — never a bare `null`/fail sentinel
         * — precisely so each caller can build its OWN failure representation
         * around it: [CoverArtArchiveClient]'s own thin wrapper needs that
         * value to populate `ArtDownloadResult.RateLimited(retryAfterMs)`
         * (the download leg's caller can fold the value
         * into a fetch-time row hint), while [DiscogsImageFetcher]'s own thin
         * wrapper only needs `null` (its `ByteArray?` contract) — placement
         * precedent: the already-shared top-level [RetryAfterParser].
         */
    fun recordSuspensionAndFail(host: Host, retryAfterHeader: String?): Long? {
        val retryAfterMs = RetryAfterParser.parseMillis(retryAfterHeader)
        recordSuspension(host, retryAfterMs)
        return retryAfterMs
    }

    /** Test-only teardown — clears all recorded last-request instants AND
     *  host-level suspensions so successive test classes do not inherit
     *  real-time spacing/suspension state from a prior test's live
     *  [withHostThrottle]/[recordSuspension] calls (the [Mutex]es themselves
     *  are safe to leave — they carry no state once unlocked). */
    fun resetForTest() {
        lastRequestCompletedAtMs.clear()
        suspendedUntilMs.clear()
        currentInterval.clear()
    }

    /** Test-only read accessor for [currentInterval] — the widen
         *  tests need to observe the RAW stored [IntervalState] (not the decayed
         *  `effectiveIntervalMs` reading) to assert the widen itself compounds
         *  multiplicatively across successive [recordSuspension] calls, which
         *  [effectiveIntervalMs] alone (a pure function over an already-known
         *  state) cannot exercise. */
    internal fun currentIntervalForTest(host: Host): IntervalState? = currentInterval[host]
}

/**
 * **Pure decay function.** Extracted
 * to top level, mirroring this codebase's own `shouldRun`/
 * `shouldFireGivenThrottle`-style pure-extraction idiom, so the AIMD decay
 * shape is unit-testable in isolation from [EnrichmentHostRateLimiter]'s own
 * [Mutex]/coroutine machinery.
 *
 * Returns the EFFECTIVE steady-state spacing [EnrichmentHostRateLimiter.withHostThrottle]
 * should enforce right now for a host whose most recent AIMD record is
 * [state] (`null` when no widen has EVER been recorded for that host —
 * returns [floorMs] unchanged, exactly [EnrichmentHostRateLimiter.Host.minIntervalMs],
 * no NPE).
 *
 * A non-null [state] decays gently-exponentially from [IntervalState.intervalMs]
 * toward [floorMs] as a function of elapsed time since [IntervalState.lastWidenAtMs] —
 * halving the REMAINING gap above the floor every [EnrichmentHostRateLimiter.GATE_G_DECAY_HALF_LIFE_MS]
 * (`~2 minutes` — see that constant's own KDoc for why minutes-scale, not
 * seconds-scale). This is a PURE function: the caller ([withHostThrottle])
 * discards the result every read rather than writing it back, so there is no
 * write-back/read race to reason about — repeated reads at the same [nowMs]
 * always agree, and no read can itself perturb a later read.
 *
 * Guards a backward-clock reading (`nowMs < state.lastWidenAtMs` — a clock
 * quirk, never expected under this class's own monotonic
 * [SystemClock.elapsedRealtime] default, but a defensive floor all the same)
 * by treating elapsed time as `0`, which correctly returns the full
 * un-decayed [IntervalState.intervalMs] rather than a nonsensical
 * negative-exponent blowup.
 */
internal fun effectiveIntervalMs(
    state: EnrichmentHostRateLimiter.IntervalState?,
    floorMs: Long,
    nowMs: Long,
): Long {
    if (state == null) return floorMs
    val elapsedMs = (nowMs - state.lastWidenAtMs).coerceAtLeast(0L)
    val halfLives = elapsedMs.toDouble() / EnrichmentHostRateLimiter.GATE_G_DECAY_HALF_LIFE_MS
    val decayedGap = (state.intervalMs - floorMs) * 0.5.pow(halfLives)
    val decayed = floorMs + decayedGap
    return decayed.roundToLong().coerceAtLeast(floorMs)
}
