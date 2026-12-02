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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Returned Level, L1 / I2: the publisher's carried (songId, resolution) pair, which every async normalisation seed
 * reads, by behaviour on the REAL [TemperedPublisher].
 *
 * TA1:
 * - the pair is written at every join, cold start and reset site, and read back ONLY for the song it names;
 * - a join that throws leaves credit 0 for that song, never an earlier resolution of it;
 * - a stacked A to B to C: a stale seed for B reads nothing once C has joined;
 * - a reset site re-writes the pair for the PUBLISHED song (so a late-row reset credits the playing track only).
 * TA2: a track never takes the level cost another track earned; an async seed that lands late finds nothing, not a stale credit.
 * TA3: lock L1 ("never a re-read of the publisher or the row"), invariant I2.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TemperedCarrierTest {

    private val scheduler = TestScope()
    private val io = StandardTestDispatcher(scheduler.testScheduler)
    private var current: Long? = A
    private var slider = 10
    private val rows = mutableMapOf<Long, TemperedRowRead?>(B to TemperedRowRead(TemperedPublisherTest.SCANNED), C to TemperedRowRead(TemperedPublisherTest.SCANNED))

    private fun publisher(sliderRead: () -> Int = { slider }) = TemperedPublisher(
        scope = scheduler, currentTrackId = { current }, slider = sliderRead, policy = { FidelityPolicy.SOURCE_MATCHING },
        io = io, coldReadTimeoutMs = 50L,
    ).also { p -> p.rowResolver = { songId -> rows[songId] } }

    private fun settle() = scheduler.testScheduler.advanceUntilIdle()

    @Test
    fun `nothing is carried before any write`() {
        val p = publisher()
        assertNull(p.carriedResolution(A))
        assertNull(p.carriedResolution(0L))
    }

    @Test
    fun `a join carries its resolution for its own song only`() {
        val p = publisher()
        p.prefetchForSwap(B) { true }
        settle()
        current = B
        val joined = p.publishAtJoin(B)
        assertTrue("the scanned row resolves to a running stage: $joined", joined is TemperedResolution.Tempered)
        assertEquals(joined, p.carriedResolution(B))
        assertNull("another song reads nothing", p.carriedResolution(A))
        assertNull(p.carriedResolution(C))
    }

    @Test
    fun `an identity join carries the identity, not nothing and not an earlier row`() {
        val p = publisher()
        current = B
        val joined = p.publishAtJoin(B)                      // not prefetched: NOT_MEASURED identity
        assertTrue(joined is TemperedResolution.Identity)
        assertEquals(joined, p.carriedResolution(B))
    }

    @Test
    fun `a cold start carries its resolution`() {
        val p = TemperedPublisher(
            scope = scheduler, currentTrackId = { current }, slider = { slider }, policy = { FidelityPolicy.SOURCE_MATCHING },
            io = kotlinx.coroutines.Dispatchers.Unconfined, coldReadTimeoutMs = 50L,
        ).also { it.rowResolver = { songId -> rows[songId] } }
        current = B
        val started = p.coldStart(B)
        assertTrue(started is TemperedResolution.Tempered)
        assertEquals(started, p.carriedResolution(B))
        assertNull(p.carriedResolution(C))
    }

    @Test
    fun `a join that throws leaves credit 0 for that song, never an earlier resolution of it`() {
        var failSlider = false
        val p = publisher { if (failSlider) error("the stage's slider read failed") else slider }
        p.prefetchForSwap(B) { true }
        settle()
        current = B
        val first = p.publishAtJoin(B)
        assertEquals(first, p.carriedResolution(B))

        failSlider = true
        var threw = false
        try {
            p.publishAtJoin(B)
        } catch (e: IllegalStateException) {
            threw = true
        }
        assertTrue("the join threw", threw)
        assertNull("the failed join clears the pair: credit 0, not the first join's resolution", p.carriedResolution(B))
    }

    @Test
    fun `stacked A to B to C - a stale seed for B reads nothing once C has joined`() {
        val p = publisher()
        p.prefetchForSwap(B) { true }
        settle()
        current = B
        val atB = p.publishAtJoin(B)
        assertEquals(atB, p.carriedResolution(B))              // B's async seed would land here: credited

        p.prefetchForSwap(C) { true }
        settle()
        current = C
        val atC = p.publishAtJoin(C)                           // C joins before B's backstop landed
        assertNull("B's late seed finds nothing: no stale credit onto the track that is now playing", p.carriedResolution(B))
        assertEquals(atC, p.carriedResolution(C))
    }

    @Test
    fun `a reset site re-writes the pair for the published song, and a late row credits the playing track only`() {
        val p = publisher()
        p.prefetchForSwap(B) { true }
        current = B
        val unmeasured = p.publishAtJoin(B)                    // row not landed: identity
        assertTrue(unmeasured is TemperedResolution.Identity)
        settle()                                               // lands into the pending slot, not the stage
        assertEquals("still identity until a reset site", unmeasured, p.carriedResolution(B))
        val reset = p.atReset()
        assertTrue(reset is TemperedResolution.Tempered)
        assertEquals(reset, p.carriedResolution(B))
        assertNull(p.carriedResolution(A))
        assertNull(p.carriedResolution(C))
    }

    @Test
    fun `a withdrawn stage carries the withdrawal`() {
        val p = publisher()
        p.prefetchForSwap(B) { true }
        settle()
        current = B
        p.publishAtJoin(B)
        val withdrawn = p.stageUnavailable()
        assertTrue(withdrawn is TemperedResolution.Identity)
        assertEquals("a stage that failed to build earns no credit", withdrawn, p.carriedResolution(B))
        assertEquals(0f, temperedCreditDb(p.carriedResolution(B)), 0f)
    }

    private companion object {
        const val A = 1L
        const val B = 2L
        const val C = 3L
    }
}
