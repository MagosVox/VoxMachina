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

import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedRow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * The Tempered Foundation's publication (G2a; execution doc §5.3a): a real scanned row reaches the join as a
 * non-identity resolution (Scrutator P1-1), and every route lands where §5.3a says.
 *
 * TA1:
 * - the swap PREPARE carries a scanned row to the join;
 * - a slider release before the join takes effect there;
 * - a row landing after its join waits for the next reset site;
 * - a cancelled swap's row is dropped;
 * - the cold start's bounded read, in time and timed out;
 * - a superseded cold start's late row is discarded;
 * - a same-track relaunch keeps its held row;
 * - refusals, unwired reads, failed and throwing reads, and songId 0.
 *
 * TA2: what the engine publishes is the pure resolver's answer for the playing track's own row, at the live slider and
 * policy. A late row never changes the stage except at a reset site.
 *
 * TA3: exact identity reasons and exact equality with [TemperedResolution.resolve] on the same row.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TemperedPublisherTest {

    private val scheduler = TestScope()
    private val io = StandardTestDispatcher(scheduler.testScheduler)
    private var current: Long? = A
    private var slider = 10
    private var policy = FidelityPolicy.SOURCE_MATCHING
    private val rows = mutableMapOf<Long, TemperedRowRead?>(B to TemperedRowRead(SCANNED), C to TemperedRowRead(SCANNED))
    private val reads = mutableListOf<Long>()

    private fun publisher(dispatcher: CoroutineDispatcher = io, timeoutMs: Long = 50L) = TemperedPublisher(
        scope = scheduler,
        currentTrackId = { current },
        slider = { slider },
        policy = { policy },
        io = dispatcher,
        coldReadTimeoutMs = timeoutMs,
    ).also { p -> p.rowResolver = { songId -> reads += songId; rows[songId] } }

    private fun settle() = scheduler.testScheduler.advanceUntilIdle()

    private fun expected(row: TemperedRow?) = TemperedResolution.resolve(row, slider, policy, TemperedPublisher.TIERS)

    private fun reasonOf(r: TemperedResolution) = (r as TemperedResolution.Identity).reason

    @Test
    fun `a scanned row prepared at the swap reaches the join as a tempered resolution`() {
        val p = publisher()
        p.prefetchForSwap(B) { true }
        settle() // lands while A still plays: kept for the join
        current = B // the commit moves the pointer
        val joined = p.publishAtJoin(B)
        assertTrue("the scanned row is tempered: $joined", joined is TemperedResolution.Tempered)
        assertEquals(expected(SCANNED), joined)
        assertTrue((joined as TemperedResolution.Tempered).reachesTarget)
        assertEquals(B, p.publishedSongId())
        // Shown only when B is heard.
        assertNull(p.displayed)
        p.onBoundaryReached(joined)
        assertEquals(joined, p.displayed)
    }

    @Test
    fun `the T14 cut publishes and shows at once`() {
        val p = publisher()
        p.prefetchForSwap(B) { true }
        settle()
        current = B
        val cut = p.publishAtJoin(B).also { p.onBoundaryReached(it) } // the bridge's T14 site calls the pair at once
        assertEquals(expected(SCANNED), cut)
        assertEquals(cut, p.displayed)
    }

    @Test
    fun `a same-track relaunch keeps its held row with no read and no wait`() {
        val p = publisher(timeoutMs = 60_000L) // a wait would hang the test
        p.prefetchForSwap(B) { true }
        settle()
        current = B
        p.publishAtJoin(B)
        reads.clear()
        assertEquals(expected(SCANNED), p.coldStart(B)) // a restart at position, a rate step-down, a regime rebuild
        assertTrue("no read for a held row", reads.isEmpty())
    }

    @Test
    fun `a cold start whose read throws starts at identity and does not throw`() {
        val p = publisher(dispatcher = Dispatchers.Unconfined)
        p.rowResolver = { error("a resolver that throws") }
        current = B
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(p.coldStart(B)))
    }

    @Test
    fun `a slider release before the join takes effect at the join`() {
        slider = 0
        val p = publisher()
        p.prefetchForSwap(B) { true }
        settle()
        slider = 5 // released while B is staged
        current = B
        assertEquals(expected(SCANNED), p.publishAtJoin(B))
        assertTrue(p.atReset() is TemperedResolution.Tempered)
    }

    @Test
    fun `a row that lands after its join waits for the next reset site`() {
        val p = publisher()
        p.prefetchForSwap(B) { true }
        current = B
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(p.publishAtJoin(B))) // not landed: identity
        settle() // lands into the pending slot, never into the playing stage
        assertEquals(B, p.publishedSongId())
        val reset = p.atReset()
        assertEquals(expected(SCANNED), reset)
        assertEquals(reset, p.displayed)
    }

    @Test
    fun `a cancelled swap's row is dropped`() {
        val p = publisher()
        p.prefetchForSwap(B) { false } // cancelled; B never became current
        settle()
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(p.publishAtJoin(B)))
    }

    @Test
    fun `the same song again keeps its held row`() {
        val p = publisher()
        p.prefetchForSwap(B) { true }
        settle()
        current = B
        p.publishAtJoin(B)
        assertEquals(expected(SCANNED), p.publishAtJoin(B)) // repeat-one: no new prepare landed
    }

    @Test
    fun `the cold start waits for its read when it can temper`() {
        val p = publisher(dispatcher = Dispatchers.Unconfined)
        current = B
        assertEquals(expected(SCANNED), p.coldStart(B))
        assertEquals(listOf(B), reads)
    }

    /**
     * TA1: a cold start handed the session's rate resolves, and every reset after it, with the PAIR's `D` (file rate 48 kHz at a 48 kHz
     *   session: `D = 0`, exactly), not the worst case over session rates the rate-less resolutions use: the bound is strictly smaller
     *   (the row's synthesis acts, so `D·P_full` is in `B`), and equals the resolver's own answer for that pair.
     * TA2: a stage at the file's own rate is not charged the headroom a rate change would cost.
     * TA3: exact equality with `TemperedResolution.resolve(.., sessionRateHz = 48_000)`; strict inequality against the worst-case form.
     */
    @Test
    fun `a cold start with a session rate resolves with the pair D, not the worst case`() {
        val p = publisher(dispatcher = Dispatchers.Unconfined)
        current = B
        val worst = expected(SCANNED) as TemperedResolution.Tempered
        assertNotNull("the row's synthesis acts, so the rate term is in B", worst.synthesisCornerHz)
        val cold = p.coldStart(B, sessionRateHz = 48_000)
        assertEquals(TemperedResolution.resolve(SCANNED, slider, policy, TemperedPublisher.TIERS, sessionRateHz = 48_000), cold)
        assertTrue("same-rate D = 0: the bound ${(cold as TemperedResolution.Tempered).boundLinear} is under the worst case's ${worst.boundLinear}", cold.boundLinear < worst.boundLinear)
        assertEquals("a later reset keeps the session's rate", cold, p.atReset())
    }

    @Test
    fun `a timed-out cold start starts at identity and is tempered at its next reset`() {
        val p = publisher(timeoutMs = 20L)
        current = B
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(p.coldStart(B))) // io never ran: timed out
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(p.atReset())) // nothing landed yet
        settle()
        assertEquals(expected(SCANNED), p.atReset())
    }

    @Test
    fun `a superseded cold start's late row is discarded`() {
        val p = publisher(timeoutMs = 10L)
        current = B
        p.coldStart(B)
        rows[C] = TemperedRowRead(null)
        current = C
        p.coldStart(C)
        current = null // a queue-absent flow: only the generation guard can refuse B's row
        settle() // B's late row lands after C's cold start
        assertEquals(C, p.publishedSongId())
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(p.atReset())) // C has no row; B's never applies
    }

    @Test
    fun `at slider zero the cold start does not wait, and a later release tempers at the reset`() {
        slider = 0
        val p = publisher(timeoutMs = 60_000L) // a wait would hang the test
        current = B
        assertEquals(IdentityReason.SLIDER_AT_ZERO, reasonOf(p.coldStart(B)))
        settle()
        slider = 10
        assertEquals(expected(SCANNED), p.atReset())
    }

    @Test
    fun `a refusing policy is identity and does not wait`() {
        policy = FidelityPolicy.BIT_PERFECT
        val p = publisher(timeoutMs = 60_000L)
        current = B
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(p.coldStart(B)))
        settle()
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(p.atReset()))
    }

    @Test
    fun `unwired, failed and row-less reads are identity`() {
        val unwired = publisher().also { it.rowResolver = null }
        unwired.prefetchForSwap(B) { true }
        settle()
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(unwired.publishAtJoin(B)))

        rows[B] = null // the read threw
        val failed = publisher()
        failed.prefetchForSwap(B) { true }
        settle()
        current = B
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(failed.publishAtJoin(B)))

        val p = publisher()
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(p.publishAtJoin(0L)))
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(p.coldStart(0L)))
        assertTrue(0L !in reads)
    }

    /** A row whose `B_t` sits above every notch's target (the Regent, 2026-11-13: "Lift only, untouched"). */
    private val HOT: TemperedRow get() = SCANNED.copy(lowBandLevelDb = 5.0)

    @Test
    fun `a hot row is untouched at every publication site and is not demoted from native DSD`() {
        rows[C] = TemperedRowRead(HOT)
        val p = publisher(dispatcher = Dispatchers.Unconfined)
        current = C
        assertEquals(IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(p.coldStart(C, fixedDsdRegime = false)))
        assertEquals(IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(p.publishAtJoin(C)))
        assertEquals(IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(p.atReset()))
        assertEquals(expected(HOT), p.atReset())
        // The row is in hand and does not resolve to a running stage: the DSD launch is not demoted for it.
        assertEquals(false, p.resolvableHeld(C, policy))
        assertEquals(false, p.resolvableForPrewarm(C))
        // And through the bounded read, with nothing held.
        val fresh = publisher(dispatcher = Dispatchers.Unconfined)
        assertEquals(false, fresh.resolvableForPrewarm(C))
    }

    /**
     * TA1: `stageUnavailable()` (the dispatcher's catch when the stage's construction throws and the session runs with no stage): after a cold
     *   start that resolved Tempered, it flips `displayed` to Identity and fires `onDisplayedActiveChanged(false)` once; a later join, reset
     *   and re-resolution for that session stay Identity (a readout can never show a stage that is not running); a new cold start restores
     *   normal resolution (Tempered again, edge true).
     * TA2: the fidelity readout never claims a correction the session does not carry.
     * TA3: edges exactly [true, false, true]; the reason is exactly IdentityReason.STAGE_UNAVAILABLE.
     */
    @Test
    fun `a stage that could not be built withdraws the display and keeps identity until the next cold start`() {
        val p = publisher(dispatcher = Dispatchers.Unconfined)
        val edges = mutableListOf<Boolean>()
        p.onDisplayedActiveChanged = { edges += it }
        current = B
        p.onBoundaryReached(p.coldStart(B))
        assertTrue("control: the cold start resolved Tempered", p.displayed is TemperedResolution.Tempered)
        assertEquals(listOf(true), edges)

        assertEquals("stageUnavailable() returns the withdrawn resolution", IdentityReason.STAGE_UNAVAILABLE, reasonOf(p.stageUnavailable()))
        assertEquals(IdentityReason.STAGE_UNAVAILABLE, reasonOf(p.displayed!!))
        assertEquals("the active-changed callback fired with false", listOf(true, false), edges)

        assertEquals("a reset stays withdrawn", IdentityReason.STAGE_UNAVAILABLE, reasonOf(p.atReset()))
        assertEquals("a join stays withdrawn", IdentityReason.STAGE_UNAVAILABLE, reasonOf(p.publishAtJoin(B)))
        p.prefetchForSwap(C) { true }
        current = C
        val joinC = p.publishAtJoin(C)
        assertEquals("a later track's join stays withdrawn", IdentityReason.STAGE_UNAVAILABLE, reasonOf(joinC))
        p.onBoundaryReached(joinC)
        assertEquals("a later reset stays withdrawn", IdentityReason.STAGE_UNAVAILABLE, reasonOf(p.atReset()))
        assertEquals("the display stays withdrawn", IdentityReason.STAGE_UNAVAILABLE, reasonOf(p.displayed!!))
        assertEquals("no further edges while withdrawn", listOf(true, false), edges)

        current = B
        val again = p.coldStart(B)
        assertEquals("a new cold start restores normal resolution", expected(SCANNED), again)
        assertTrue(p.displayed is TemperedResolution.Tempered)
        assertEquals(listOf(true, false, true), edges)
    }

    /**
     * TA1: a PendingTransition's resolution carrying Tempered, prepared BEFORE the stage failed to build, reaches `onBoundaryReached` after the
     *   failure and shows Identity (STAGE_UNAVAILABLE), never the carried Tempered; no extra edge fires (the display was already withdrawn).
     * TA2: a seamless boundary cannot resurrect a readout for a stage that is not running.
     */
    @Test
    fun `a tempered resolution carried from before the failure shows identity at the boundary`() {
        val p = publisher(dispatcher = Dispatchers.Unconfined)
        val edges = mutableListOf<Boolean>()
        p.onDisplayedActiveChanged = { edges += it }
        current = B
        p.onBoundaryReached(p.coldStart(B))
        p.prefetchForSwap(C) { true }
        current = C
        val carried = p.publishAtJoin(C) // the transition's carriage, prepared while the stage still lived
        assertTrue("control: the carried resolution is Tempered", carried is TemperedResolution.Tempered)
        p.stageUnavailable()
        assertEquals(listOf(true, false), edges)
        p.onBoundaryReached(carried)
        assertEquals(IdentityReason.STAGE_UNAVAILABLE, reasonOf(p.displayed!!))
        assertEquals("no extra edge", listOf(true, false), edges)
    }

    /** TA1: `stageUnavailable()` while the display is already Identity fires no callback, before any cold start and when called twice. */
    @Test
    fun `withdrawing an already-identity display fires no callback`() {
        val p = publisher(dispatcher = Dispatchers.Unconfined)
        val edges = mutableListOf<Boolean>()
        p.onDisplayedActiveChanged = { edges += it }
        assertEquals(IdentityReason.STAGE_UNAVAILABLE, reasonOf(p.stageUnavailable()))
        assertTrue("nothing to withdraw: no edge", edges.isEmpty())
        current = B
        p.coldStart(B) // resets the flag, resolves Tempered
        assertEquals(listOf(true), edges)
        p.stageUnavailable()
        p.stageUnavailable()
        assertEquals("one withdrawal, one edge", listOf(true, false), edges)
    }

    @Test
    fun `the display goes tempered to identity when a thin track is followed by a hot one`() {
        rows[C] = TemperedRowRead(HOT)
        val p = publisher(dispatcher = Dispatchers.Unconfined)
        val edges = mutableListOf<Boolean>()
        p.onDisplayedActiveChanged = { edges += it }
        current = B
        p.onBoundaryReached(p.coldStart(B))
        assertTrue(p.displayed is TemperedResolution.Tempered)
        p.prefetchForSwap(C) { true } // the swap's PREPARE lands the hot row for the join
        current = C
        val hot = p.publishAtJoin(C)
        assertEquals(IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(hot))
        p.onBoundaryReached(hot)
        assertEquals(hot, p.displayed)
        assertEquals(listOf(true, false), edges)
    }

    @Test
    fun `the stage reset onto a hot resolution is inactive and leaves a buffer bit-identical`() {
        val res = expected(HOT)
        assertEquals(IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(res))
        val proc = TemperedProcessor(2, 48_000)
        proc.reset(res, fromRest = true, trackFrame = 0L)
        assertTrue(!proc.isActive)
        val frames = 4_800
        val buf = FloatArray(frames * 2) { i -> (0.4 * sin(2 * PI * 60 * (i / 2) / 48_000.0 + i % 2)).toFloat() }
        val before = buf.copyOf()
        proc.process(buf, frames)
        for (i in buf.indices) assertEquals("sample $i", before[i].toRawBits(), buf[i].toRawBits())
    }

    internal companion object {
        private const val A = 1L
        private const val B = 2L
        private const val C = 3L

        /** A real scan's row: a bass-light stereo signal through the production meter (as in TemperedResolutionTest). */
        val SCANNED: TemperedRow by lazy {
            val fs = 48_000
            val n = 4 * fs
            val x = FloatArray(n * 2)
            for (i in 0 until n) {
                for (c in 0 until 2) {
                    val t = i.toDouble() / fs
                    x[i * 2 + c] = (0.1 * sin(2 * PI * 55 * t + 0.4 * c) + 0.15 * sin(2 * PI * 95 * t) +
                        0.25 * sin(2 * PI * 1000 * t + 0.7 * c) + 0.05 * sin(2 * PI * 4000 * t)).toFloat()
                }
            }
            val acc = LoudnessAccumulator(channelCount = 2, sampleRateHz = fs, measureLowBand = true)
            acc.accumulate(x, n)
            val r = acc.finish()
            val low = r.lowBand!!
            TemperedRow.of(
                LoudnessMeasurementEntity(
                    songId = B, fingerprint = "f", bitDepth = 24, sampleRate = fs, mimeType = "audio/flac", fileSize = 1L,
                    integratedLufs = r.integratedLoudnessLufs!!, truePeakDbtp = r.truePeakDbtp!!,
                    measuredAtMs = 1L, provenance = LoudnessProvenance.SCANNED,
                    lowBandLevelDb = low.lowBandLevelDb, lowCornerHz = low.cornerHz, lowPeakDbtp = low.lowPeakDbtp,
                    sourceEnvelopePeakDbtp = low.sourceEnvelopePeakDbtp, scanSampleRateHz = low.scanSampleRateHz, shelfLowCross = low.shelfLowCross,
                    shelfLowPower = low.shelfLowPower, shelfLoudnessCross = low.shelfLoudnessCross,
                    shelfLoudnessPower = low.shelfLoudnessPower,
                    emptyBand40Db = low.emptyBand40Db, emptyBand50Db = low.emptyBand50Db,
                    emptyBand63Db = low.emptyBand63Db, emptyBand80Db = low.emptyBand80Db,
                    synthBand40Db = low.synthBand40Db, synthBand50Db = low.synthBand50Db,
                    synthBand63Db = low.synthBand63Db, synthBand80Db = low.synthBand80Db,
                    shapingPeakDbtp = low.shapingPeakDbtp, bandReferenceDb = low.bandReferenceDb,
                    shapingLoudnessCross = low.shapingLoudnessCross, shapingShelfLoudnessCross = low.shapingShelfLoudnessCross,
                    shapingLoudnessPower = low.shapingLoudnessPower,
                    upperPeakDbtp = low.upperPeakDbtp, upperLoudnessCross = low.upperLoudnessCross, upperShelfLoudnessCross = low.upperShelfLoudnessCross,
                    upperShapingLoudnessCross = low.upperShapingLoudnessCross, upperLoudnessPower = low.upperLoudnessPower,
                ),
            )
        }
    }
}
