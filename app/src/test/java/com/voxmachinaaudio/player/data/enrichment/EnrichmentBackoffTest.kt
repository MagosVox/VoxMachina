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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * [EnrichmentBackoff] — Rite of the Attested Identity, Gate 3 ("Network
 * drip"). `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G3,
 * §7 INV-8.
 */
class EnrichmentBackoffTest {

    private fun row(
        attemptCount: Int = 0,
        lastAttemptAtMs: Long? = null,
        createdAtMs: Long = 0L,
    ) = PendingEnrichmentEntity(
        songId = 1L,
        stage = EnrichmentStage.MBID,
        attemptCount = attemptCount,
        lastAttemptAtMs = lastAttemptAtMs,
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

    // -- Self-widening backoff interval ------------------------------------

    @Test
    fun `a never-attempted row is immediately eligible`() {
        assertTrue(EnrichmentBackoff.isEligibleForAttempt(row(lastAttemptAtMs = null), nowMs = 0L))
    }

    @Test
    fun `a row attempted just now is NOT eligible before its backoff interval elapses`() {
        val r = row(attemptCount = 0, lastAttemptAtMs = 1_000L)
        assertFalse(EnrichmentBackoff.isEligibleForAttempt(r, nowMs = 1_000L + EnrichmentBackoff.BASE_BACKOFF_MS - 1))
    }

    @Test
    fun `a row becomes eligible once its backoff interval has fully elapsed`() {
        val r = row(attemptCount = 0, lastAttemptAtMs = 1_000L)
        assertTrue(EnrichmentBackoff.isEligibleForAttempt(r, nowMs = 1_000L + EnrichmentBackoff.BASE_BACKOFF_MS))
    }

    @Test
    fun `the backoff interval widens with successive attempts — self-widening (503-style)`() {
        val interval0 = EnrichmentBackoff.nextBackoffMs(0)
        val interval1 = EnrichmentBackoff.nextBackoffMs(1)
        val interval2 = EnrichmentBackoff.nextBackoffMs(2)
        assertTrue(interval1 > interval0)
        assertTrue(interval2 > interval1)
        assertEquals(EnrichmentBackoff.BASE_BACKOFF_MS, interval0)
        assertEquals(EnrichmentBackoff.BASE_BACKOFF_MS * 2, interval1)
        assertEquals(EnrichmentBackoff.BASE_BACKOFF_MS * 4, interval2)
    }

    @Test
    fun `the widening interval is capped — never grows unbounded`() {
        val hugeAttemptCount = 1_000
        val cappedInterval = EnrichmentBackoff.nextBackoffMs(hugeAttemptCount)
        assertEquals(EnrichmentBackoff.nextBackoffMs(6), cappedInterval)
    }

    // -- Rite of the Unwearied Witness, Gate A — the INV-8 bounded ceiling
    // (hasReachedCeiling/MAX_AGE_MS) is RETIRED. isEligibleForAttempt is now
    // the ONLY gate on retry eligibility; a row is eligible again arbitrarily
    // far into the future, regardless of attemptCount or age, once its own
    // self-widening interval elapses (proven above: "the widening interval
    // is capped — never grows unbounded").

    // -- RB-B: Retry-After threaded as a FLOOR on the self-widening interval --

    @Test
    fun `a null retryAfterMs leaves nextBackoffMs unchanged from the plain overload`() {
        assertEquals(EnrichmentBackoff.nextBackoffMs(2), EnrichmentBackoff.nextBackoffMs(2, retryAfterMs = null))
    }

    @Test
    fun `a retryAfterMs SMALLER than the computed interval does NOT shrink it`() {
        val computed = EnrichmentBackoff.nextBackoffMs(0) // BASE_BACKOFF_MS
        val floored = EnrichmentBackoff.nextBackoffMs(0, retryAfterMs = 1L)
        assertEquals(computed, floored)
    }

    @Test
    fun `a retryAfterMs LARGER than the computed interval wins as the floor`() {
        val computed = EnrichmentBackoff.nextBackoffMs(0) // BASE_BACKOFF_MS
        val huge = computed * 10
        assertEquals(huge, EnrichmentBackoff.nextBackoffMs(0, retryAfterMs = huge))
    }

    @Test
    fun `isEligibleForAttempt honors a retryAfterMs floor — not yet eligible before it elapses`() {
        val r = row(attemptCount = 0, lastAttemptAtMs = 1_000L)
        val hugeRetryAfter = EnrichmentBackoff.BASE_BACKOFF_MS * 100
        assertFalse(
            EnrichmentBackoff.isEligibleForAttempt(
                r,
                nowMs = 1_000L + EnrichmentBackoff.BASE_BACKOFF_MS, // would be eligible WITHOUT the hint
                retryAfterMs = hugeRetryAfter,
            ),
        )
    }

    @Test
    fun `isEligibleForAttempt honors a retryAfterMs floor — eligible once it elapses`() {
        val r = row(attemptCount = 0, lastAttemptAtMs = 1_000L)
        val retryAfter = EnrichmentBackoff.BASE_BACKOFF_MS * 5
        assertTrue(
            EnrichmentBackoff.isEligibleForAttempt(r, nowMs = 1_000L + retryAfter, retryAfterMs = retryAfter),
        )
    }

    // -- Rite of the Unwearied Witness, Gate A — an operational failure now
    // retries indefinitely: an attempt count far past the old MAX_ATTEMPTS
    // ceiling remains eligible once its own (capped) backoff interval
    // elapses — there is no longer a second, independent gate to check.

    @Test
    fun `a row far past the old attempt-count ceiling still retries indefinitely once its capped interval elapses`() {
        val r = row(attemptCount = EnrichmentBackoff.MAX_ATTEMPTS * 100, lastAttemptAtMs = 1_000L)
        assertTrue(
            EnrichmentBackoff.isEligibleForAttempt(r, nowMs = 1_000L + EnrichmentBackoff.nextBackoffMs(r.attemptCount)),
        )
    }

    // -- Gate G1 (Rite of the Measured Draught) — fleet-desync jitter -------
    //
    // These tests prove [EnrichmentBackoff.jitteredBackoffMs] /
    // [EnrichmentBackoff.isEligibleForAttemptJittered] WITHOUT touching
    // [EnrichmentBackoff.nextBackoffMs] or [EnrichmentBackoff.isEligibleForAttempt]
    // — the two pure functions ContributionPass's own give-up bound (RO-INV-9/
    // RO-INV-10, Rite of the Unwearied Witness INV-15) and the tests above
    // depend on staying deterministic.

    /** Zero-returning [Random] double — every bit this RNG ever supplies is
     *  `0`, so `rng.nextLong(0, margin)` always resolves to `0` and
     *  [EnrichmentBackoff.jitteredBackoffMs] collapses back to its
     *  pre-jitter input. Mirrors [EnrichmentHostRateLimiterTest]'s own
     *  ZeroRandom, TD-1 precedent. */
    private object ZeroRandom : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    /** Max-returning [Random] double — every draw lands at the TOP of its
     *  `[0, margin)` range (as close to `margin` as a `Long` allows), so a
     *  test can assert the jitter never EXCEEDS its declared margin without
     *  depending on [Random.Default]'s actual distribution. */
    private object MaxRandom : Random() {
        override fun nextBits(bitCount: Int): Int = -1
    }

    @Test
    fun `jitteredBackoffMs is additive-only — the result is never below the merged interval`() {
        val merged = EnrichmentBackoff.nextBackoffMs(2) // an arbitrary merged interval
        // Sweep several distinct rng draws (not just the two extremes) —
        // additive-only must hold for every possible draw, not merely the
        // boundary cases.
        for (seed in 0 until 20) {
            val jittered = EnrichmentBackoff.jitteredBackoffMs(merged, Random(seed))
            assertTrue(
                "jitteredBackoffMs($merged) with seed=$seed must be >= the merged floor, was $jittered",
                jittered >= merged,
            )
        }
    }

    @Test
    fun `jitteredBackoffMs with a zero-returning rng collapses back to the merged interval — no phantom jitter`() {
        val merged = EnrichmentBackoff.nextBackoffMs(0)
        assertEquals(merged, EnrichmentBackoff.jitteredBackoffMs(merged, ZeroRandom))
    }

    @Test
    fun `jitteredBackoffMs never exceeds merged plus its own proportional margin`() {
        val merged = EnrichmentBackoff.nextBackoffMs(1) // BASE_BACKOFF_MS * 2
        val margin = (merged * 0.25).toLong() // the settled 25% fraction (this test's own oracle)
        val jittered = EnrichmentBackoff.jitteredBackoffMs(merged, MaxRandom)
        assertTrue(
            "MaxRandom's draw must land within [0, margin) — jittered=$jittered, merged=$merged, margin=$margin",
            jittered < merged + margin + 1, // +1 slack for integer rounding of the margin itself
        )
    }

    @Test
    fun `a uniform Retry-After does NOT swallow the jitter — the herd case`() {
        // The exact defect MD-G1-1 guards against: if jitter were applied to
        // the PRE-merge exponential rather than the post-merge interval, a
        // server Retry-After hint larger than the computed exponential would
        // win the maxOf merge and the jitter draw would vanish entirely —
        // every fleet install computing the identical retryAfterMs would
        // still re-fire in lockstep. Proven here: with a retryAfterMs LARGER
        // than the plain exponential, a non-zero-jitter rng still produces a
        // result strictly ABOVE the bare retryAfterMs floor.
        val attemptCount = 0
        val computed = EnrichmentBackoff.nextBackoffMs(attemptCount) // BASE_BACKOFF_MS
        val retryAfterMs = computed * 10 // the server's hint dominates the plain exponential
        val merged = EnrichmentBackoff.nextBackoffMs(attemptCount, retryAfterMs)
        org.junit.Assert.assertEquals("sanity: the server hint IS the merged floor here", retryAfterMs, merged)

        val jittered = EnrichmentBackoff.jitteredBackoffMs(merged, MaxRandom)
        assertTrue(
            "jitter applied on the MERGED interval must land strictly above the bare server hint " +
                "(a herd-desync signal), not collapse back to it",
            jittered > retryAfterMs,
        )
    }

    @Test
    fun `isEligibleForAttemptJittered is additive-only against isEligibleForAttempt — never eligible EARLIER`() {
        // For any fixed row/nowMs, the jittered gate must never admit a
        // retry that the plain deterministic gate would have refused, and a
        // ZeroRandom draw must agree with the plain gate exactly (the
        // jitter-collapses-to-zero case).
        val r = row(attemptCount = 1, lastAttemptAtMs = 1_000L)
        val plainThreshold = 1_000L + EnrichmentBackoff.nextBackoffMs(1)

        // Exactly at the plain threshold: the deterministic gate says
        // eligible, but a non-zero jitter draw (MaxRandom) must NOT be
        // eligible yet — additive-only, never earlier.
        assertTrue(EnrichmentBackoff.isEligibleForAttempt(r, nowMs = plainThreshold))
        assertFalse(
            EnrichmentBackoff.isEligibleForAttemptJittered(r, nowMs = plainThreshold, rng = MaxRandom),
        )

        // With ZeroRandom, the jittered gate collapses back to agreeing with
        // the plain deterministic gate exactly.
        assertTrue(
            EnrichmentBackoff.isEligibleForAttemptJittered(r, nowMs = plainThreshold, rng = ZeroRandom),
        )
    }

    @Test
    fun `the deterministic nextBackoffMs itself is UNCHANGED by Gate G1 — no accidental coupling`() {
        // Guards against the exact defect the campaign doc names as the
        // reason NOT to touch the shared pure function: ContributionPass's
        // own give-up bound (RO-INV-9/RO-INV-10, UW INV-15 "reused verbatim")
        // depends on these boundaries staying bit-for-bit deterministic.
        assertEquals(EnrichmentBackoff.BASE_BACKOFF_MS, EnrichmentBackoff.nextBackoffMs(0))
        assertEquals(EnrichmentBackoff.BASE_BACKOFF_MS * 2, EnrichmentBackoff.nextBackoffMs(1))
        assertEquals(EnrichmentBackoff.BASE_BACKOFF_MS * 4, EnrichmentBackoff.nextBackoffMs(2))
        assertEquals(EnrichmentBackoff.nextBackoffMs(6), EnrichmentBackoff.nextBackoffMs(1_000))
        // isEligibleForAttempt (the plain, non-jittered gate) is likewise
        // untouched — same exact boundary as the pre-G1 suite above.
        val r = row(attemptCount = 0, lastAttemptAtMs = 1_000L)
        assertFalse(EnrichmentBackoff.isEligibleForAttempt(r, nowMs = 1_000L + EnrichmentBackoff.BASE_BACKOFF_MS - 1))
        assertTrue(EnrichmentBackoff.isEligibleForAttempt(r, nowMs = 1_000L + EnrichmentBackoff.BASE_BACKOFF_MS))
    }
}

private fun assertEquals(expected: Long, actual: Long) = org.junit.Assert.assertEquals(expected, actual)
