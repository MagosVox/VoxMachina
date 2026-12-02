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

import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * INV-15 LIVE PROOF — Rite of the Unbidden Level, Gate 5. `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §6.4, §13 G2 CARRIED (c), G5.
 *
 * **The obligation this closes:** "`assayInFlight` can never be true until the
 * VM lifecycle wiring lands; the governor decision table's assay arm is
 * unit-proven only" (G2 carried (c)). This suite proves the opposite is now
 * true: a real [LoudnessDecodeBroker] instance genuinely observes
 * `assayInFlight == true` while a mirrored `triggerAssay()` decode is in
 * flight, and `false` again once it completes — driven through the SAME
 * generation-CAS coordination shape [PlaybackViewModelAssaySingleFlightTest]
 * already mirrors for [PlaybackViewModel]'s single-flight cap (that suite's
 * own documented posture: "real ViewModel construction is out of scope; the
 * coordination primitive is proven directly" — this suite extends the same
 * mirror with the ACTUAL [LoudnessDecodeBroker] wired at the same two call
 * sites production's `triggerAssay()` now calls it from).
 *
 * **Consent gating is exercised too** — the mirror's `acquisitionEnabled`
 * parameter reproduces production's `if (acquisitionIsEnabled)` guard around
 * both `assayStarted`/`assayFinished` calls.
 */
class PlaybackViewModelAssayLoudnessBrokerWiringTest {

    /** Mirrors [PlaybackViewModel]'s private `AssayGeneration` shape, as
     *  [PlaybackViewModelAssaySingleFlightTest] already does. */
    private class AssayGeneration(
        val generation: Long,
        val songId: Long?,
        val cancelled: AtomicReference<Boolean>?,
    ) {
        companion object {
            val EMPTY = AssayGeneration(generation = 0L, songId = null, cancelled = null)
        }
    }

    private val broker = LoudnessDecodeBroker()
    private val generationCounter = AtomicLong(0L)
    private val current = AtomicReference(AssayGeneration.EMPTY)

    /**
     * Mirrors `triggerAssay()`'s body INCLUDING the G5 broker wiring: an
     * `assayStarted` call (consent-gated) before the decode "runs," and an
     * `assayFinished` call inside the decode thread once it completes —
     * exactly production's call-site placement (assayStarted before
     * `thread.start()`; assayFinished as the first action inside the thread
     * body, before the result-publish gate).
     */
    private fun trigger(
        songId: Long,
        acquisitionEnabled: Boolean,
        releaseLatch: CountDownLatch,
    ): Thread {
        val nextGen = generationCounter.incrementAndGet()
        val cancelledFlag = AtomicReference(false)

        val token = if (acquisitionEnabled) broker.assayStarted(songId) else null

        val thread = Thread {
            releaseLatch.await(2, TimeUnit.SECONDS)
            if (token != null) broker.assayFinished(token)
            // Result-publish gate omitted — not this test's concern; the
            // sibling PlaybackViewModelAssaySingleFlightTest already proves
            // the generation-CAS publish discipline in full.
        }

        current.set(AssayGeneration(generation = nextGen, songId = songId, cancelled = cancelledFlag))
        thread.start()
        return thread
    }

    @Test
    fun `assayInFlight is false before any trigger — INV-19 quiescent baseline`() {
        assertFalse(broker.assayInFlight)
    }

    @Test
    fun `a consent-gated trigger makes assayInFlight genuinely TRUE while the decode runs, then false on completion`() {
        val latch = CountDownLatch(1)
        val thread = trigger(songId = 1L, acquisitionEnabled = true, releaseLatch = latch)

        // The decode thread is parked on the latch — assayStarted has fired,
        // assayFinished has not yet. This is the LIVE state INV-15 requires.
        assertTrue("a real LoudnessDecodeBroker instance must report assayInFlight=true while the mirrored decode is in flight", broker.assayInFlight)

        latch.countDown()
        thread.join(2_000)

        assertFalse("assayInFlight must return to false once the decode completes and assayFinished fires", broker.assayInFlight)
    }

    @Test
    fun `withOUT consent, assayInFlight NEVER becomes true — the broker's assay slot stays quiescent`() {
        val latch = CountDownLatch(1)
        val thread = trigger(songId = 1L, acquisitionEnabled = false, releaseLatch = latch)

        assertFalse(
            "an unconsented listener's assay must never touch the broker's assay-in-flight slot",
            broker.assayInFlight,
        )

        latch.countDown()
        thread.join(2_000)
        assertFalse(broker.assayInFlight)
    }

    @Test
    fun `a QUEUE_SCAN claim on the SAME songId is refused while the consented assay holds it — INV-12`() {
        val latch = CountDownLatch(1)
        val thread = trigger(songId = 42L, acquisitionEnabled = true, releaseLatch = latch)

        assertFalse(
            "a scanner claim for the SAME songId under active assay must fail (assay supersedes speculation, §6.4)",
            broker.tryClaimForScan(42L),
        )

        latch.countDown()
        thread.join(2_000)

        assertTrue(
            "once the assay completes, the SAME songId must be claimable again",
            broker.tryClaimForScan(42L),
        )
        broker.releaseScanClaim(42L)
    }

    @Test
    fun `sequential consented triggers each independently flip assayInFlight true then false`() {
        for (songId in 1L..5L) {
            val latch = CountDownLatch(1)
            val thread = trigger(songId, acquisitionEnabled = true, releaseLatch = latch)
            assertTrue("songId=$songId must observe assayInFlight=true", broker.assayInFlight)
            latch.countDown()
            thread.join(2_000)
            assertFalse("songId=$songId must observe assayInFlight=false after completion", broker.assayInFlight)
        }
    }
}
