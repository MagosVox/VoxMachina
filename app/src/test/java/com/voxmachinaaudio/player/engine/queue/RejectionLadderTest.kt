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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Walked Seam, Gate 3, cure-wave-2 (P0) — the path-level proof
 * Logis rated P0 for its absence. Pins [RejectionLadder]'s counter/window
 * logic by driving [RejectionLadder.recordRejection] through SEQUENCES of
 * classified causes, not a hand-fed boolean.
 *
 * The desync defect this holder replaces is documented once, at
 * [RejectionLadder]'s own class KDoc — see there for the full story
 * (cure-wave-3, Reductor P2: trimmed here to a pointer, not restated).
 */
class RejectionLadderTest {

    private val threshold = 3

    private val authReason = ProbeFailureReason.NetworkAuthRejected(
        cause = NetworkInputStream.StreamAuthRejectedException(
            "Authentication rejected at open after one refresh and retry (HTTP 401)",
        ),
    )

    private val secondAuthReason = ProbeFailureReason.NetworkAuthRequired(realm = "media")

    private val nonAuthReason = ProbeFailureReason.LocalCodecError("unsupported format")

    @Test
    fun `trips exactly at threshold, not before and not after`() {
        val ladder = RejectionLadder(threshold)

        assertNull(ladder.recordRejection(authReason))
        assertNull(ladder.recordRejection(authReason))
        val verdict = ladder.recordRejection(authReason)

        assertNotNull("the third consecutive rejection must trip the ladder", verdict)
    }

    @Test
    fun `allAuth is true only when the last threshold-many causes are all auth facts`() {
        val ladder = RejectionLadder(threshold)

        ladder.recordRejection(authReason)
        ladder.recordRejection(authReason)
        val verdict = ladder.recordRejection(secondAuthReason)

        assertNotNull(verdict)
        assertTrue("a run of three auth-fact causes must verdict allAuth = true", verdict!!.allAuth)
        assertEquals(secondAuthReason, verdict.freshestReason)
    }

    @Test
    fun `a non-auth or null cause anywhere in the window forces allAuth false`() {
        // non-auth in the middle
        val ladderMiddle = RejectionLadder(threshold)
        ladderMiddle.recordRejection(authReason)
        ladderMiddle.recordRejection(nonAuthReason)
        val verdictMiddle = ladderMiddle.recordRejection(authReason)
        assertNotNull(verdictMiddle)
        assertFalse(
            "a non-auth cause anywhere in the window must force allAuth false",
            verdictMiddle!!.allAuth,
        )

        // null in the middle (a site with no typed reason in hand)
        val ladderNull = RejectionLadder(threshold)
        ladderNull.recordRejection(authReason)
        ladderNull.recordRejection(null)
        val verdictNull = ladderNull.recordRejection(authReason)
        assertNotNull(verdictNull)
        assertFalse(
            "a null cause anywhere in the window must force allAuth false (safe-direction)",
            verdictNull!!.allAuth,
        )

        // non-auth as the freshest (the one that trips)
        val ladderFreshest = RejectionLadder(threshold)
        ladderFreshest.recordRejection(authReason)
        ladderFreshest.recordRejection(authReason)
        val verdictFreshest = ladderFreshest.recordRejection(nonAuthReason)
        assertNotNull(verdictFreshest)
        assertFalse(verdictFreshest!!.allAuth)
    }

    @Test
    fun `reset clears count AND window together -- a post-reset auth run does not inherit stale window state`() {
        val ladder = RejectionLadder(threshold)

        // Two non-auth rejections accumulate...
        ladder.recordRejection(nonAuthReason)
        ladder.recordRejection(nonAuthReason)
        // ...then a success resets the ladder before it trips.
        ladder.reset()

        // A fresh run of auth rejections must trip on its OWN third push, with a
        // window holding only the fresh auth causes — no residue from the
        // pre-reset non-auth pushes.
        assertNull(ladder.recordRejection(authReason))
        assertNull(ladder.recordRejection(authReason))
        val verdict = ladder.recordRejection(authReason)

        assertNotNull("the ladder must trip on the third push after reset, not earlier or later", verdict)
        assertTrue(
            "the post-reset window must hold only the fresh auth causes, not the pre-reset non-auth ones",
            verdict!!.allAuth,
        )
    }

    @Test
    fun `Logis counterexample -- auth, auth, success-reset, non-auth, auth, auth -- trip verdict is NOT all-auth`() {
        val ladder = RejectionLadder(threshold)

        // Two consecutive auth rejections accumulate (below threshold — no trip).
        assertNull(ladder.recordRejection(authReason))
        assertNull(ladder.recordRejection(authReason))

        // A success resets the ladder — this is the site the pre-cure desync bug
        // forgot to mirror on the parallel `consecutiveAuthRejections` counter.
        ladder.reset()

        // A non-auth rejection, then two more auth rejections. The window at trip
        // time is [non-auth, auth, auth] — NOT three auth facts, even though the
        // freshest two pushes are auth. The pre-cure desync would have reported
        // this as all-auth (the auth counter, uncoupled from reset, could still
        // read >= threshold from the FIRST two auth pushes above).
        assertNull(ladder.recordRejection(nonAuthReason))
        assertNull(ladder.recordRejection(authReason))
        val verdict = ladder.recordRejection(authReason)

        assertNotNull("three consecutive pushes since the reset must trip the ladder", verdict)
        assertFalse(
            "the window contains a non-auth cause (pushed after the reset) — the " +
                "verdict must NOT be all-auth, even though the run ends on two auth pushes",
            verdict!!.allAuth,
        )
    }

    @Test
    fun `below-threshold calls return null and do not mutate count across an intervening reset`() {
        val ladder = RejectionLadder(threshold)

        assertNull(ladder.recordRejection(authReason))
        ladder.reset()
        assertNull(ladder.recordRejection(authReason))
        assertNull(ladder.recordRejection(authReason))
        // Only two pushes since the reset — must not trip yet.
        val verdict = ladder.recordRejection(authReason)
        assertNotNull(verdict)
    }

    // =========================================================================
    // Concurrency — Rite of the Walked Seam, Gate 3, cure-wave-3 (P1, Logis).
    // The race the `synchronized` cure closes: `count++` and `window[...] = `
    // are each individually non-atomic, and the pair together is a compound
    // mutation. See [RejectionLadder.lock]'s own KDoc for the full production
    // shape (executeQueueStartTrack's concurrent job generations) this stress
    // test stands in for.
    // =========================================================================

    @Test
    fun `concurrent recordRejection calls are atomic -- exactly one trip fires, and the window is not corrupted`() {
        val concurrency = 200
        val ladder = RejectionLadder(concurrency)
        val startLatch = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(32)
        try {
            val futures = (1..concurrency).map {
                executor.submit(
                    java.util.concurrent.Callable {
                        startLatch.await()
                        ladder.recordRejection(authReason)
                    },
                )
            }
            startLatch.countDown()
            val verdicts = futures.map { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }

            val trips = verdicts.filterNotNull()
            assertEquals(
                "exactly one of $concurrency concurrent pushes to a threshold-$concurrency " +
                    "ladder must observe the trip -- a lost-update race on the compound " +
                    "count+window mutation would either trip zero times (a lost increment " +
                    "never reaches threshold, this test would time out instead) or more than " +
                    "once (two threads both observing count >= threshold)",
                1,
                trips.size,
            )
            assertTrue(
                "every one of the $concurrency pushes carried the SAME auth reason -- if the " +
                    "window were corrupted by a torn compound mutation (two threads writing " +
                    "the SAME ring index, or count advancing past a slot no push ever wrote), " +
                    "some slot would read null or a stale value, forcing allAuth false",
                trips.single().allAuth,
            )
        } finally {
            executor.shutdown()
        }
    }
}
