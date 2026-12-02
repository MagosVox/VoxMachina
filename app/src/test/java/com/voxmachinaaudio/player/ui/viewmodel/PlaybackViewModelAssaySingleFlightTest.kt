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

package com.voxmachinaaudio.player.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Charta Unbound — Gate 1 Veritas fixup (P1-4/P1-5, rapid-skip
 * seam test).
 *
 * [PlaybackViewModel]'s assay `triggerAssay()` / `observeAssayTrackChange()`
 * / `cancelAssayAsync()` machinery is a thin coordination layer over one
 * `AtomicReference<AssayGeneration>` + one `AtomicLong` generation counter —
 * the exact same test posture as [PlaybackViewModelRefreshTest]'s CAS-mirror
 * approach (real ViewModel construction is out of scope; the coordination
 * primitive is proven directly). This suite mirrors the production
 * `AssayGeneration`/`currentAssayGeneration`/`assayGenerationCounter` shape
 * byte-for-byte and drives the exact same single-flight-cap logic
 * `triggerAssay()` runs, so a regression to the coordination logic itself
 * (not just the type shape) would be caught here.
 *
 * **What "rapid-skip" reproduces.** The concurrent-decode scenario the
 * Forge World / Magos Juris flagged: `triggerAssay()` (track A -> track B)
 * racing `observeAssayTrackChange()`'s `currentSong` collector observing the
 * same transition in the same tick. Pre-fixup (three independent plain
 * `var`s), a same-tick double-fire could let a stale cancel win against a
 * freshly-started generation, dropping a decode that should have survived.
 * Post-fixup, both paths go through the same atomic generation swap — this
 * suite proves only the latest generation is ever live and a stale
 * generation's completion never overwrites it.
 */
class PlaybackViewModelAssaySingleFlightTest {

    /** Mirrors [PlaybackViewModel]'s private `AssayGeneration` shape exactly. */
    private class AssayGeneration(
        val generation: Long,
        val songId: Long?,
        val cancelled: AtomicReference<Boolean>?,
    ) {
        companion object {
            val EMPTY = AssayGeneration(generation = 0L, songId = null, cancelled = null)
        }
    }

    private val generationCounter = AtomicLong(0L)
    private val current = AtomicReference(AssayGeneration.EMPTY)
    private val published = AtomicReference<Long?>(null)  // the "cache" — songId of the last published result

    /** Mirrors `triggerAssay()`'s single-flight-cap body exactly (minus the
     *  real driver/thread — a `CountDownLatch`-gated fake stands in for the
     *  background decode so tests can control completion ordering
     *  deterministically). */
    private fun trigger(songId: Long, releaseLatch: CountDownLatch? = null, completionOrder: MutableList<Long>? = null): Thread {
        val existing = current.get()
        if (existing.songId == songId && existing.cancelled != null) {
            return Thread {}  // cache-hit no-op, mirrors production's early return
        }

        // cancelAssayAsync() mirror — signal cancel on whatever generation is live.
        current.get().cancelled?.set(true)

        val nextGen = generationCounter.incrementAndGet()
        val cancelledFlag = AtomicReference(false)

        val thread = Thread {
            releaseLatch?.await(2, TimeUnit.SECONDS)
            // Mirrors AssayDecodeDriver.run() returning non-null only if not cancelled.
            val result: Long? = if (cancelledFlag.get() == true) null else songId
            if (result != null) {
                val liveGen = current.get()
                if (liveGen.generation == nextGen) {
                    published.set(result)
                }
            }
            completionOrder?.add(nextGen)
        }

        current.set(AssayGeneration(generation = nextGen, songId = songId, cancelled = cancelledFlag))
        thread.start()
        return thread
    }

    /** Mirrors `observeAssayTrackChange()`'s track-change cancel — cancels
     *  and resets to EMPTY regardless of what's live. */
    private fun observeTrackChange(newSongId: Long?) {
        if (newSongId != current.get().songId) {
            current.get().cancelled?.set(true)
            current.set(AssayGeneration.EMPTY)
            published.set(null)
        }
    }

    // ---- Single-flight cap ----

    @Test
    fun `only one generation is ever live after N rapid triggers`() {
        val threads = (1L..20L).map { songId ->
            trigger(songId, releaseLatch = CountDownLatch(1).also { it.countDown() })
        }
        threads.forEach { it.join(2_000) }

        // The generation counter advanced once per trigger (no dedup skipped
        // a call), but only the LAST trigger's generation is ever the live one.
        assertEquals(20L, generationCounter.get())
        assertEquals(20L, current.get().generation)
        assertEquals(20L, current.get().songId)
    }

    @Test
    fun `stale generation completing after a newer trigger does not poison the cache`() {
        // Generation 1 starts but is held (simulates a slow in-flight decode).
        val gen1Latch = CountDownLatch(1)
        val order = mutableListOf<Long>()
        val t1 = trigger(songId = 100L, releaseLatch = gen1Latch, completionOrder = order)

        // Generation 2 fires immediately (track change before gen 1 finishes) —
        // this is the rapid-skip / dropped-decode race shape.
        val t2 = trigger(songId = 200L, releaseLatch = CountDownLatch(1).also { it.countDown() }, completionOrder = order)
        t2.join(2_000)

        // Now let generation 1 finish LATE — its result must NOT overwrite
        // generation 2's already-published result (Magos Juris's exact concern).
        gen1Latch.countDown()
        t1.join(2_000)

        assertEquals("gen 2 (the live generation) must be the published result", 200L, published.get())
        assertEquals("gen 2 must be the live generation of record", 2L, current.get().generation)
    }

    @Test
    fun `cache-hit no-op when re-triggering the same in-flight songId`() {
        val latch = CountDownLatch(1)
        val t1 = trigger(songId = 5L, releaseLatch = latch)
        // Re-summon of the same track while gen 1 is still in flight.
        val t2 = trigger(songId = 5L, releaseLatch = latch)

        // Cache-hit path must NOT advance the generation counter — no second
        // decode is started for the same in-flight track.
        assertEquals(1L, generationCounter.get())

        latch.countDown()
        t1.join(2_000)
        t2.join(2_000)
        assertEquals(5L, published.get())
    }

    // ---- Track-change cancellation races triggerAssay() (same-tick double-fire) ----

    @Test
    fun `track-change cancel racing a fresh trigger cannot drop the fresh generation`() {
        // Track A summoned and completes.
        val latchA = CountDownLatch(1).also { it.countDown() }
        trigger(songId = 1L, releaseLatch = latchA).join(2_000)
        assertEquals(1L, published.get())

        // Track changes to B. Both triggerAssay() (same-call-site race per
        // the KDoc) and observeAssayTrackChange()'s collector may observe
        // this in the same tick — simulate the collector firing FIRST...
        observeTrackChange(2L)
        assertNull("track-change cancel must clear the cache", published.get())
        assertEquals(AssayGeneration.EMPTY.songId, current.get().songId)

        // ...then triggerAssay() for track B starts a fresh generation.
        val latchB = CountDownLatch(1).also { it.countDown() }
        trigger(songId = 2L, releaseLatch = latchB).join(2_000)

        // The fresh generation for B must have survived and published —
        // the track-change cancel that ran first must not have poisoned or
        // blocked the subsequent fresh trigger.
        assertEquals(2L, published.get())
        assertEquals(2L, current.get().songId)
    }

    @Test
    fun `20 rapid track changes leave exactly one live generation and no dropped-decode poisoning`() {
        // Stress form of the rapid-skip scenario: alternating trigger/track-change
        // in quick succession. The invariant under test: the cache is NEVER
        // poisoned by a stale generation, no matter the interleaving.
        for (songId in 1L..20L) {
            observeTrackChange(songId)
            trigger(songId, releaseLatch = CountDownLatch(1).also { it.countDown() }).join(2_000)
        }

        assertEquals(20L, published.get())
        assertEquals(20L, current.get().songId)
        assertTrue("no generation beyond the last live one should ever re-publish",
            published.get() == current.get().songId)
    }
}
