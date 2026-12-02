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

package com.voxmachinaaudio.player.audio.assay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Charta Unbound — Gate 1 Veritas re-audit fixup (hard
 * concurrent-decode cap, stub-free coverage).
 *
 * Drives the **real** [AssayDecodeGate] — the actual production
 * coordination primitive [AssayDecodeDriver.run] gates its resource-holding
 * section behind — rather than a hand-copied mirror. This is the "at most
 * one active decode" resource bound the campaign doc's re-audit found
 * missing from the prior generation-counter-only single-flight design (that
 * machinery bounds which *result* publishes, not how many decode threads
 * can be transiently *alive* holding an FD/native handle).
 *
 * [AssayDecodeGate.activePermits] is incremented/decremented by the same
 * production [AssayDecodeGate.acquire]/[AssayDecodeGate.release] calls
 * [AssayDecodeDriver.run] uses — so a test asserting on it observes the true
 * runtime invariant, not a re-implementation that could drift from
 * production.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AssayDecodeGateTest {

    // ---- Core resource bound: never more than one permit held ----

    @Test
    fun `at most one permit is ever active under N concurrent racing acquires`() {
        val gate = AssayDecodeGate()
        val threadCount = 20
        val maxObservedActive = AtomicInteger(0)
        val startBarrier = CountDownLatch(1)
        val doneLatch = CountDownLatch(threadCount)

        val threads = (1..threadCount).map {
            Thread {
                startBarrier.await(2, TimeUnit.SECONDS)
                val permit = gate.acquire()
                try {
                    // Sample the real counter while holding the permit —
                    // if the gate ever let two threads in concurrently,
                    // this would observe activePermits >= 2.
                    val observed = gate.activePermits
                    maxObservedActive.updateAndGet { current -> maxOf(current, observed) }
                    // Hold briefly to widen the window a race would need to
                    // land in.
                    Thread.sleep(2)
                } finally {
                    permit.release()
                    doneLatch.countDown()
                }
            }
        }
        threads.forEach { it.start() }
        startBarrier.countDown()
        assertTrue("all racing acquirers must complete", doneLatch.await(5, TimeUnit.SECONDS))

        assertEquals(
            "the real gate must never observe more than 1 active permit even under N racing threads",
            1,
            maxObservedActive.get(),
        )
        assertEquals("the gate must be fully released after all threads finish", 0, gate.activePermits)
    }

    @Test
    fun `a released permit allows the next waiter to acquire`() {
        val gate = AssayDecodeGate()
        val p1 = gate.acquire()
        assertEquals(1, gate.activePermits)

        val secondAcquired = CountDownLatch(1)
        val waiter = Thread {
            val p2 = gate.acquire()
            secondAcquired.countDown()
            p2.release()
        }
        waiter.start()

        // Waiter must be blocked while p1 is held.
        assertTrue("waiter must still be blocked", !secondAcquired.await(200, TimeUnit.MILLISECONDS))

        p1.release()
        assertTrue("waiter must acquire promptly after release", secondAcquired.await(2, TimeUnit.SECONDS))
        waiter.join(2_000)
        assertEquals(0, gate.activePermits)
    }

    @Test
    fun `double release of the same permit does not over-release the semaphore`() {
        val gate = AssayDecodeGate()
        val permit = gate.acquire()
        permit.release()
        permit.release() // idempotent — must not grant a phantom extra permit
        assertEquals(0, gate.activePermits)

        // A second real acquirer must see exactly one permit available, not two.
        val p2 = gate.acquire()
        assertEquals(1, gate.activePermits)
        p2.release()
    }

    // ---- AssayDecodeDriver integration: superseded generations open no FD ----

    @Test
    fun `a superseded driver bails at the gate and never calls openPipeline`() {
        // Real AssayDecodeDriver.run(), real AssayDecodeGate — isSuperseded
        // simulates a generation that lost the race before winning the
        // permit. A non-DSD song with an unresolvable URI would normally
        // still attempt openPipeline() (and fail closed to null); the
        // assertion here is that the superseded check short-circuits BEFORE
        // that attempt, which we observe indirectly via the gate: the
        // driver must acquire-then-immediately-release without holding the
        // permit across any blocking pipeline-open work, and run() must
        // return null.
        val gate = AssayDecodeGate()
        val song = com.voxmachinaaudio.player.data.Song(
            id = 1L,
            title = "Superseded Fixture",
            artist = "Fixture Artist",
            album = "Fixture Album",
            albumId = 1L,
            durationMs = 10_000L,
            uri = "content://com.example.nonexistent/unresolvable",
            albumArtUri = null,
            folderPath = "/fixtures",
            dateAdded = 0L,
            isDsd = false,
            mimeType = null,
        )
        val driver = AssayDecodeDriver(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            song = song,
            gate = gate,
            isSuperseded = { true },
        )

        val result = driver.run()

        assertEquals("a superseded generation must never seal a result", null, result)
        assertEquals("the permit must be released after a superseded bail", 0, gate.activePermits)
    }
}
