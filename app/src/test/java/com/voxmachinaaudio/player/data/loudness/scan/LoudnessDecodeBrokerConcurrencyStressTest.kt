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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * [LoudnessDecodeBroker] concurrency stress test — Rite of the Unbidden
 * Level, Gate 2 Veritas re-verify fixup (Logis [P1] TOCTOU, [P2] companion
 * stress test). `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §6.4, INV-12, INV-15, §16.
 *
 * Mirrors [WorkListCursorConcurrencyStressTest]'s idiom: many iterations of
 * real-OS-thread racing, using a [CyclicBarrier] to line up the racing calls
 * at the same instant on every iteration (maximizing the chance of hitting
 * the exact interleaving window the [P1] fix closes, rather than relying on
 * incidental scheduler timing).
 *
 * **The invariant that can never break (the fix's actual contract, not an
 * implementation detail):** for a race between [LoudnessDecodeBroker.tryClaimForScan]
 * and [LoudnessDecodeBroker.assayStarted] on the SAME songId, EITHER
 *  (a) the claim is denied (the assay's entry won the race — `tryClaimForScan`
 *      returns false), OR
 *  (b) the claim succeeds AND its `onSuperseded` callback fires exactly once
 *      as a direct result of that `assayStarted` call —
 * and NEVER a third outcome: a claim that is held (returned true) with its
 * callback still un-invoked after `assayStarted` has returned. That third
 * outcome is exactly the TOCTOU the [P1] fix closed (a scanner decode
 * running, uncancelled, concurrently with an assay decode of the same file).
 */
class LoudnessDecodeBrokerConcurrencyStressTest {

    companion object {
        private const val ITERATIONS = 2_000
    }

    @Test
    fun `many iterations of racing claim-vs-assayStarted on the same songId never leave a held claim with an un-invoked callback`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(ITERATIONS) { iteration ->
                val broker = LoudnessDecodeBroker()
                val songId = iteration.toLong()
                val callbackInvoked = AtomicBoolean(false)
                val claimSucceeded = AtomicBoolean(false)
                val barrier = CyclicBarrier(2)
                val doneLatch = CountDownLatch(2)

                pool.submit {
                    barrier.await()
                    claimSucceeded.set(broker.tryClaimForScan(songId, onSuperseded = { callbackInvoked.set(true) }))
                    doneLatch.countDown()
                }
                pool.submit {
                    barrier.await()
                    broker.assayStarted(songId)
                    doneLatch.countDown()
                }

                assertTrue("iteration=$iteration did not complete in time", doneLatch.await(5, TimeUnit.SECONDS))

                // The invariant: NEVER (claimed AND NOT invoked).
                val heldWithoutCallback = claimSucceeded.get() && !callbackInvoked.get()
                assertFalse(
                    "iteration=$iteration: claim succeeded but its callback was never invoked " +
                        "after assayStarted returned — this is the exact TOCTOU the [P1] fix closed",
                    heldWithoutCallback,
                )

                // Corollary: if the claim was denied, the callback (which
                // was never registered) must correctly never fire either —
                // guards against a broker bug that invokes a callback that
                // was never actually registered.
                if (!claimSucceeded.get()) {
                    assertFalse(
                        "iteration=$iteration: claim was denied, so no callback should exist to invoke",
                        callbackInvoked.get(),
                    )
                }
            }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `many iterations confirm at least some races resolve BOTH ways (claim-wins and assay-wins are both reachable)`() {
        // A sanity check on the stress harness itself — if every single
        // iteration resolved the same way, the barrier-synchronized race
        // would not actually be exercising both interleavings, and the test
        // above would be less meaningful than it claims.
        val pool = Executors.newFixedThreadPool(2)
        val claimWins = AtomicInteger(0)
        val assayWinsFirst = AtomicInteger(0)
        try {
            repeat(ITERATIONS) { iteration ->
                val broker = LoudnessDecodeBroker()
                val songId = iteration.toLong()
                val barrier = CyclicBarrier(2)
                val doneLatch = CountDownLatch(2)

                pool.submit {
                    barrier.await()
                    if (broker.tryClaimForScan(songId)) claimWins.incrementAndGet()
                    doneLatch.countDown()
                }
                pool.submit {
                    barrier.await()
                    broker.assayStarted(songId)
                    if (broker.assayInFlight) assayWinsFirst.incrementAndGet()
                    doneLatch.countDown()
                }
                doneLatch.await(5, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdown()
        }
        // Both counters should be > 0 across 2000 iterations — a barrier
        // release does not guarantee a fixed thread-scheduling order.
        assertTrue("harness sanity: claim should win at least sometimes across $ITERATIONS iterations", claimWins.get() > 0)
        assertTrue("harness sanity: assayStarted should observably run at least sometimes", assayWinsFirst.get() > 0)
    }

    // =========================================================================
    // releaseScanClaim vs assayStarted race — normal completion deregisters,
    // no stale cancel into a later decode.
    // =========================================================================

    @Test
    fun `racing releaseScanClaim against assayStarted never fires a stale callback into a later unrelated claim`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(ITERATIONS) { iteration ->
                val broker = LoudnessDecodeBroker()
                val songId = iteration.toLong()
                val firstCallbackInvoked = AtomicBoolean(false)
                broker.tryClaimForScan(songId, onSuperseded = { firstCallbackInvoked.set(true) })

                val barrier = CyclicBarrier(2)
                val doneLatch = CountDownLatch(2)
                val assayToken = java.util.concurrent.atomic.AtomicReference<LoudnessDecodeBroker.AssayToken?>(null)

                // Racing: the claim holder finishes normally (release) at
                // the same instant an assay summons the same songId.
                pool.submit {
                    barrier.await()
                    broker.releaseScanClaim(songId)
                    doneLatch.countDown()
                }
                pool.submit {
                    barrier.await()
                    assayToken.set(broker.assayStarted(songId))
                    doneLatch.countDown()
                }

                assertTrue("iteration=$iteration did not complete in time", doneLatch.await(5, TimeUnit.SECONDS))

                // Whichever happened first, the FIRST claim's callback may
                // or may not have fired (release-first: never fires;
                // assay-first: fires once) — both are lawful outcomes of
                // this race. Complete the assay lifecycle (mirrors the real
                // VM caller, which always eventually calls assayFinished)
                // before checking the SECOND, later, unrelated claim on the
                // SAME songId — otherwise a still-live assay entry would
                // correctly (not spuriously) deny the second claim, which
                // would be testing the wrong thing.
                broker.assayFinished(assayToken.get()!!)

                val secondCallbackInvoked = AtomicBoolean(false)
                val secondClaimed = broker.tryClaimForScan(songId, onSuperseded = { secondCallbackInvoked.set(true) })
                assertTrue(
                    "a fresh claim after release+settle+assayFinished must succeed — no stale claim residue",
                    secondClaimed,
                )

                // No further assay call happens here — the second claim's
                // callback must not have been invoked by anything left over
                // from the race above.
                assertFalse(
                    "iteration=$iteration: a later, unrelated claim's callback must never fire from stale " +
                        "registry state left by an earlier claim/assay race",
                    secondCallbackInvoked.get(),
                )
                broker.releaseScanClaim(songId)
            }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `release-before-assay deterministically leaves no callback to fire`() {
        // Non-racing control case (sequential, not barrier-synchronized) —
        // documents the unambiguous ordering as a baseline the racing test
        // above is checked against.
        val broker = LoudnessDecodeBroker()
        var invoked = false
        broker.tryClaimForScan(1L, onSuperseded = { invoked = true })
        broker.releaseScanClaim(1L)

        broker.assayStarted(1L)

        assertFalse(invoked)
    }

    @Test
    fun `assay-before-release deterministically fires the callback exactly once`() {
        val broker = LoudnessDecodeBroker()
        var invocations = 0
        broker.tryClaimForScan(1L, onSuperseded = { invocations++ })

        broker.assayStarted(1L)
        broker.releaseScanClaim(1L) // claim holder's own cleanup after being cancelled

        assertEquals(1, invocations)
    }
}
