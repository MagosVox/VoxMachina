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

package com.voxmachinaaudio.player.data.loudness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LoudnessCoverageWitness] — Rite of the Unbidden Level, Gate 5. `memory/
 * proposed/campaign_rite_of_the_unbidden_level.md` §9.2, §13 G5, INV-7.
 */
class LoudnessCoverageWitnessTest {

    @Test
    fun `denominator excludes unreadable tracks — INV-7`() {
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 100, measuredTracks = 90, unreadableTracks = 10)
        assertEquals(90L, snapshot.measurableDenominator)
        assertEquals(100, snapshot.coveragePercent)
        assertTrue("bar must be able to reach a TRUE 100% (INV-7)", snapshot.isFullyCovered)
    }

    @Test
    fun `coverage percent floor-rounds — never overstates`() {
        // 33/100 = 33.33...% — must floor to 33, not round to 33 either way here,
        // but the boundary case below (1/3) is the genuine floor-rounding proof.
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 100, measuredTracks = 1, unreadableTracks = 0)
        assertEquals(1, snapshot.coveragePercent) // 1/100 = 1% exactly, sanity check
    }

    @Test
    fun `coverage percent floor-rounds a fractional case down, not up`() {
        // 1 measured of 3 measurable = 33.33...% — must report 33, never 34.
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 3, measuredTracks = 1, unreadableTracks = 0)
        assertEquals(33, snapshot.coveragePercent)
    }

    @Test
    fun `empty library reports 0 percent, never a divide-by-zero`() {
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 0, measuredTracks = 0, unreadableTracks = 0)
        assertEquals(0L, snapshot.measurableDenominator)
        assertEquals(0, snapshot.coveragePercent)
        assertFalse(snapshot.isFullyCovered)
    }

    @Test
    fun `a library where every track is unreadable reports 0 percent and is NOT fully covered`() {
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 5, measuredTracks = 0, unreadableTracks = 5)
        assertEquals(0L, snapshot.measurableDenominator)
        assertEquals(0, snapshot.coveragePercent)
        assertFalse("a zero denominator must never report isFullyCovered=true", snapshot.isFullyCovered)
    }

    @Test
    fun `unsupportedFormatTracks also narrows the denominator, defaulting to zero`() {
        val snapshot = LoudnessCoverageWitness.Snapshot(
            totalTracks = 100,
            measuredTracks = 50,
            unreadableTracks = 0,
            unsupportedFormatTracks = 50,
        )
        assertEquals(50L, snapshot.measurableDenominator)
        assertEquals(100, snapshot.coveragePercent)
    }

    @Test
    fun `default unsupportedFormatTracks is zero — no unsupported-format cohort in this codebase today`() {
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 10, measuredTracks = 5, unreadableTracks = 0)
        assertEquals(0, snapshot.unsupportedFormatTracks)
    }

    @Test
    fun `a partially-covered library reports a coverage percent strictly between 0 and 100 and is NOT fully covered`() {
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 1000, measuredTracks = 250, unreadableTracks = 0)
        assertEquals(25, snapshot.coveragePercent)
        assertFalse(snapshot.isFullyCovered)
    }

    @Test
    fun `an inconsistent race (unreadable exceeding total) degrades to a zero denominator, never negative`() {
        // Defensive case only — should not occur in practice (two independent
        // queries momentarily disagreeing across a write race). The floor
        // must never let a negative denominator reach the division.
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 5, measuredTracks = 0, unreadableTracks = 10)
        assertEquals(0L, snapshot.measurableDenominator)
        assertEquals(0, snapshot.coveragePercent)
    }

    // ── hasMeasurableWorkRemaining — the transient-status display gate.
    //    Rite of the Measured Sigil, INV-MS-1 (Logis G1 [P1]/[P0] proof artifact).

    @Test
    fun `partial coverage has measurable work remaining — sigil owed`() {
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 1000, measuredTracks = 250, unreadableTracks = 0)
        assertTrue(snapshot.hasMeasurableWorkRemaining)
    }

    @Test
    fun `full coverage has NO measurable work remaining — sigil suppressed at 100 percent`() {
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 100, measuredTracks = 90, unreadableTracks = 10)
        assertTrue("precondition: this is a true 100%", snapshot.isFullyCovered)
        assertFalse(snapshot.hasMeasurableWorkRemaining)
    }

    @Test
    fun `EMPTY library has NO measurable work remaining — the empty-library cure (Logis G1 P1)`() {
        // The whole point of hasMeasurableWorkRemaining vs bare !isFullyCovered:
        // an empty library is NOT fully covered (denominator 0), yet nothing is
        // owed — the sigil must not spin for a library with nothing to measure.
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 0, measuredTracks = 0, unreadableTracks = 0)
        assertFalse("empty library is not fully covered...", snapshot.isFullyCovered)
        assertFalse("...but still has NO measurable work remaining", snapshot.hasMeasurableWorkRemaining)
    }

    @Test
    fun `all-unreadable library has NO measurable work remaining — zero denominator suppresses`() {
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 5, measuredTracks = 0, unreadableTracks = 5)
        assertFalse(snapshot.isFullyCovered)
        assertFalse(snapshot.hasMeasurableWorkRemaining)
    }

    @Test
    fun `single unmeasured track has measurable work remaining`() {
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 1, measuredTracks = 0, unreadableTracks = 0)
        assertTrue(snapshot.hasMeasurableWorkRemaining)
    }

    @Test
    fun `single measured track has NO measurable work remaining`() {
        val snapshot = LoudnessCoverageWitness.Snapshot(totalTracks = 1, measuredTracks = 1, unreadableTracks = 0)
        assertFalse(snapshot.hasMeasurableWorkRemaining)
    }
}
