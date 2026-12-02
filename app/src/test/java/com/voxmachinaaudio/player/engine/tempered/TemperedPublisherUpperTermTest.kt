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

import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * Displayed = applied for the fourth term (Basshead's Coda G2; Returned Level L5): the resolution the publisher publishes and shows, the one the stage constructed at the same session rate runs,
 * and the pure resolver's answer for that row, rate and notch agree on `g`, `H_t`, `netLevelDb` and the bound. The law has no rate branch (the Regent, 2026-11-15, "Proven bound everywhere":
 * `T4 = 2g·P_full` at every session rate), so one test covers the scan's own rate and a resampled session; only tiers 2 and 3 still carry rate terms.
 *
 * The row is [TemperedPublisherTest.SCANNED], a REAL scan row: a stereo signal through the production accumulator, so its upper-band figures are the scan's own (G1).
 *
 * TA1: [TemperedPublisher.coldStart] with the session's rate (the call the engine makes beside the stage's construction) returns a resolution; [TemperedPublisher.onBoundaryReached] shows it; a
 * [TemperedProcessor] is reset to it; asserts `displayed`, the stage's `resolution`, a later [TemperedPublisher.atReset] and `TemperedResolution.resolve(.., sessionRateHz)` are one value with `g > 0`
 * and `T4 = 2g·P_full` (derived as `boundLinear − B₀`, B₀ read from the same row with the term withheld), at the row's scan rate and at a different session rate; a lift-only resolution is equal at the two rates;
 * with a null session rate (the DSD launch's resolvability read, [TemperedPublisher.resolvableHeld]) the answer is Tempered or not exactly as it is with the term withheld: the size is never read.
 *
 * TA2: the figure the Pipeline Card and the readout show for the upper-band raise, its bound and the level it states is the figure the stage applies, at whatever rate the track plays.
 *
 * TA3: `memory/proposed/campaign_rite_of_the_bassheads_coda.md` §15 "Displayed = applied" (as amended by "Proven bound everywhere"), §7 I7; the Returned Level's L5.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TemperedPublisherUpperTermTest {

    private val scheduler = TestScope()
    private val id = 7L
    private val policy = FidelityPolicy.SOURCE_MATCHING
    private val tiers = TemperedPublisher.TIERS

    private fun publisher(row: TemperedRow) = TemperedPublisher(
        scope = scheduler, currentTrackId = { id }, slider = { 10 }, policy = { policy }, io = Dispatchers.Unconfined, coldReadTimeoutMs = 50L,
    ).also { p -> p.rowResolver = { TemperedRowRead(row) } }

    private fun pFull(row: TemperedRow) = 10.0.pow(row.fullPeakDbtp / 20.0)

    private fun assertDisplayedIsApplied(name: String, row: TemperedRow, sessionRate: Int): TemperedResolution.Tempered {
        val p = publisher(row)
        val published = p.coldStart(id, sessionRateHz = sessionRate)
        p.onBoundaryReached(published)
        val stage = TemperedProcessor(2, sessionRate).apply { reset(published, fromRest = true, trackFrame = 0L) }
        val expected = TemperedResolution.resolve(row, 10, policy, tiers, sessionRate)
        assertEquals("$name: the published resolution is the resolver's", expected, published)
        assertEquals("$name: the shown resolution is the published one", published, p.displayed)
        assertEquals("$name: the stage runs the published one", published, stage.resolution)
        assertEquals("$name: a later reset keeps the session's rate", published, p.atReset())
        val t = published as TemperedResolution.Tempered
        val shown = p.displayed as TemperedResolution.Tempered
        val applied = stage.resolution as TemperedResolution.Tempered
        assertEquals("$name: g", shown.upperGain, applied.upperGain, 0.0)
        assertEquals("$name: H_t", shown.headroomLinear, applied.headroomLinear, 0.0)
        assertEquals("$name: net level", shown.netLevelDb, applied.netLevelDb, 0.0)
        assertEquals("$name: the bound", shown.boundLinear, applied.boundLinear, 0.0)
        assertTrue("$name: the term is in force on this real row (g = ${t.upperGain})", t.upperGain > 0.0)
        return t
    }

    @Test
    fun `displayed equals applied at the scan's rate and in a resampled session, with T4 = 2g P_full`() {
        for ((name, row, session) in listOf(
            Triple("scan's rate", TemperedPublisherTest.SCANNED, 48_000),
            Triple("resampled", TemperedPublisherTest.SCANNED.copy(scanSampleRateHz = 44_100), 48_000),
        )) {
            val t = assertDisplayedIsApplied(name, row, session)
            // B0: the same row and session with the term withheld by a null K product (the other tiers' bound terms unchanged).
            val withheld = TemperedResolution.resolve(row.copy(upperLoudnessCross = null), 10, policy, tiers, session) as TemperedResolution.Tempered
            assertEquals("$name: T4 = 2g·P_full", 2.0 * t.upperGain * pFull(row), t.boundLinear - withheld.boundLinear, 1e-9)
        }
        val lift = setOf(com.voxmachinaaudio.player.data.loudness.TemperedTier.LIFT)
        val same = TemperedResolution.resolve(TemperedPublisherTest.SCANNED, 10, policy, lift, 48_000)
        assertEquals("lift only: no rate term of tier 2 or 3, so the rate changes nothing", same, TemperedResolution.resolve(TemperedPublisherTest.SCANNED, 10, policy, lift, 44_100))
        assertTrue((same as TemperedResolution.Tempered).upperGain > 0.0)
    }

    @Test
    fun `the null-session-rate callers decide Tempered or not without reading the size`() {
        val withTerm = TemperedPublisherTest.SCANNED
        val withheld = withTerm.copy(upperLoudnessCross = null)
        for ((name, row) in listOf("with the term" to withTerm, "with the term withheld" to withheld)) {
            val p = publisher(row)
            val cold = p.coldStart(id) // the DSD launch's read: no session rate yet
            assertEquals("$name: the rate-less cold start is the resolver's rate-less answer", TemperedResolution.resolve(row, 10, policy, tiers, null), cold)
            assertEquals("$name: the regime decision", true, p.resolvableHeld(id, policy))
        }
        // Tempered or not is the same with and without the term; only the term's own figures differ.
        val a = TemperedResolution.resolve(withTerm, 10, policy, tiers, null) as TemperedResolution.Tempered
        val b = TemperedResolution.resolve(withheld, 10, policy, tiers, null) as TemperedResolution.Tempered
        assertTrue(a.upperGain > 0.0)
        assertEquals(0.0, b.upperGain, 0.0)
        assertEquals(a.shelfGain, b.shelfGain, 0.0)
        assertEquals(a.reachesTarget, b.reachesTarget)
    }
}
