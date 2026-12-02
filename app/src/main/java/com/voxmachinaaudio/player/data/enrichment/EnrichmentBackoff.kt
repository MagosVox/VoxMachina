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

package com.voxmachinaaudio.player.data.enrichment

import kotlin.random.Random

/**
 * Self-widening retry-backoff core. An operational failure
 * (429/5xx/timeout/IO/RuntimeException) NEVER produces a terminal row. It
 * records one attempt + a self-widening backoff and stays eligible
 * for retry for as long as consent keeps the owning pass alive.
 *
 * **Side-effect-free, testable in isolation** — same pure-core split as
 * [EnrichmentFetchAdmission] / [EnrichmentFingerprintGate] /
 * [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor].
 *
 * [isEligibleForAttempt] is the ONLY gate here — the 503-style
 * SELF-WIDENING backoff: each successive attempt at the SAME stage waits
 * progressively longer before the next is tried (exponential doubling,
 * capped — see [nextBackoffMs]). This caps the INTERVAL only; there is no
 * attempt-count or wall-clock-age ceiling on the identification leg.
 *
 * **[MAX_ATTEMPTS] + [nextBackoffMs] serve a DIFFERENT,
 * non-identification consumer** — [com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]'s
 * own poll-quarantine/give-up bounds reuse these two
 * pure values verbatim; that bound is deliberately unchanged.
 */
object EnrichmentBackoff {

    /** Ceiling on attempts at a single [EnrichmentStage] — not
         *  consulted by the identification-leg retry loop itself (operational
         *  failures retry forever).
         *  Used ONLY by
         *  [com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]'s
         *  own poll-quarantine/give-up bound, which adapts
         *  this pure value to its own row-shaped projection rather than
         *  consulting [PendingEnrichmentEntity] directly. */
    const val MAX_ATTEMPTS: Int = 10

    /** Base interval for the first retry after an initial failure — doubled
         *  per subsequent attempt by [nextBackoffMs] (the "self-widening"
         *  posture). 30 seconds: short enough that a
         *  merely-transient blip (a single dropped packet) does not stall a
         *  worker pass noticeably, long enough that a genuinely struggling host
         *  is not hammered. */
    const val BASE_BACKOFF_MS: Long = 30_000L

    /** Widening is capped at this many doublings (2^6 = 64x [BASE_BACKOFF_MS]
         *  = ~32 minutes) — an unbounded exponential would eventually make
         *  [nextBackoffMs] itself the reason a row never gets another chance;
         *  capping keeps the interval bounded. */
    private const val MAX_WIDENING_DOUBLINGS: Int = 6

    /**
     * Self-widening backoff interval for the NEXT attempt, given [attemptCount]
     * prior attempts already recorded at the current stage. Exponential:
     * `BASE_BACKOFF_MS * 2^min(attemptCount, MAX_WIDENING_DOUBLINGS)`.
     */
    fun nextBackoffMs(attemptCount: Int): Long =
        BASE_BACKOFF_MS * (1L shl attemptCount.coerceAtLeast(0).coerceAtMost(MAX_WIDENING_DOUBLINGS))

    /**
         * **Server `Retry-After` threaded as a FLOOR.**
         * Same self-widening computation as
         * [nextBackoffMs]`(attemptCount)`, EXCEPT when [retryAfterMs] is
         * non-null and larger than the computed interval — the server's own
         * hint then wins, never the reverse (a server saying "wait less" than
         * our own conservative widening does NOT shrink the interval; this only
         * ever lengthens a wait, never shortens one). A `null` [retryAfterMs]
         * (no hint recorded, or the header was absent/unparseable —
         * [com.voxmachinaaudio.player.data.enrichment.network.RetryAfterParser]'s
         * own fail-closed posture) is behavior-identical to the
         * single-arg overload.
         */
    fun nextBackoffMs(attemptCount: Int, retryAfterMs: Long?): Long {
        val computed = nextBackoffMs(attemptCount)
        return if (retryAfterMs != null && retryAfterMs > computed) retryAfterMs else computed
    }

    /**
         * True when [row] may be attempted again RIGHT NOW at [nowMs] — either it
         * has never been attempted ([PendingEnrichmentEntity.lastAttemptAtMs] is
         * null), or the self-widening backoff interval since its last attempt
         * has elapsed. This is the ONLY gate on retry eligibility; there is no
         * separate attempt-ceiling gate a caller must also check.
         *
         * [retryAfterMs] optionally floors the interval per
         * [nextBackoffMs]`(attemptCount, retryAfterMs)`'s own KDoc. Defaults to
         * `null` (plain-exponential behavior) so every existing
         * call site is source- and behavior-compatible.
         */
    fun isEligibleForAttempt(row: PendingEnrichmentEntity, nowMs: Long, retryAfterMs: Long? = null): Boolean {
        val last = row.lastAttemptAtMs ?: return true
        return (nowMs - last) >= nextBackoffMs(row.attemptCount, retryAfterMs)
    }

    /**
         * **Fleet-desync jitter margin.**
         * A *proportional* fraction of the already-merged interval, not a fixed
         * floor — so the desync window scales with the 30s [BASE_BACKOFF_MS] at
         * low attempt counts and with the widened interval at high ones, exactly
         * as [EnrichmentHostRateLimiter.recordSuspension]'s own
         * `margin = maxOf(base, MIN_JITTER_MS)` scales with its `base`. 25% is
         * large enough that ~130 fleet installs computing
         * the identical deterministic deadline off a synchronized outage
         * genuinely spread their re-fire instants (a quarter of a 30s base is a
         * real 7.5s window, growing to ~8 minutes at the widening cap), small
         * enough that it never meaningfully delays a genuinely-due retry.
         */
    private const val JITTER_FRACTION: Double = 0.25

    /**
         * **Additive-only jitter on top of an ALREADY-MERGED interval.**
         * Mirrors [EnrichmentHostRateLimiter.recordSuspension]'s
         * own shape (`until = now + base + rng.nextLong(0, margin)`): the result
         * is always `>= mergedIntervalMs`, never below it. [mergedIntervalMs]
         * MUST already be the post-`Retry-After`-merge interval (i.e. the output
         * of [nextBackoffMs]`(attemptCount, retryAfterMs)`, not the bare
         * pre-merge exponential) — jittering the pre-merge value would let a
         * uniform server `Retry-After` hint win the `maxOf` merge and silently
         * discard the jitter, defeating the fleet-desync this exists to
         * provide. [rng] defaults to [Random.Default] in production; tests
         * inject a deterministic double (e.g. a zero-returning [Random]) to keep
         * asserting exact deadlines.
         *
         * This is deliberately a NEW function, not an overload of
         * [nextBackoffMs] itself — that pure value has a non-retry consumer
         * ([com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]'s
         * poll give-up bound, which reuses it verbatim) and several tests assert
         * deterministic `nextBackoffMs(n)` boundaries; injecting non-determinism
         * into the shared pure function would corrupt that bound and flake those tests.
         */
    fun jitteredBackoffMs(mergedIntervalMs: Long, rng: Random = Random.Default): Long {
        val margin = (mergedIntervalMs.toDouble() * JITTER_FRACTION).toLong().coerceAtLeast(1L)
        return mergedIntervalMs + rng.nextLong(0, margin)
    }

    /**
         * **Jittered eligibility — the identification-leg retry gate.**
         * Behavior-identical to [isEligibleForAttempt] except the merged
         * interval ([nextBackoffMs]`(attemptCount, retryAfterMs)`) is widened by
         * [jitteredBackoffMs] before the elapsed-time comparison, so rows whose
         * `attemptCount`/`lastAttemptAtMs` correlate across the fleet (a shared
         * outage window) no longer compute the identical deterministic deadline
         * and re-fire in lockstep. A separate function from [isEligibleForAttempt]
         * (never an overload) — the latter stays deterministic for its existing
         * callers/tests; production identification-leg call sites use this one.
         */
    fun isEligibleForAttemptJittered(
        row: PendingEnrichmentEntity,
        nowMs: Long,
        retryAfterMs: Long? = null,
        rng: Random = Random.Default,
    ): Boolean {
        val last = row.lastAttemptAtMs ?: return true
        val merged = nextBackoffMs(row.attemptCount, retryAfterMs)
        return (nowMs - last) >= jitteredBackoffMs(merged, rng)
    }
}
