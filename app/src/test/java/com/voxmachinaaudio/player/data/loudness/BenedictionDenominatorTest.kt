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

import com.voxmachinaaudio.player.ui.viewmodel.benedictionReadyLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TA statement (JVM unit tier, pure functions): the P2-5 readiness surface. `Snapshot.benedictionDenominator` is the measurable
 * denominator less `lowBandParkedTracks`, clamped at 0, and leaves `measurableDenominator` and `coveragePercent` untouched;
 * `benedictionReadyLine` discloses the parked count (none, singular, plural with thousands separators). Proves the arithmetic
 * and wording; not the DAO count or the view model wiring.
 */
class BenedictionDenominatorTest {

    private fun snap(parked: Int, total: Long = 5_000, measured: Int = 4_000, ready: Int = 10) =
        LoudnessCoverageWitness.Snapshot(
            totalTracks = total, measuredTracks = measured, unreadableTracks = 0,
            lowBandReadyTracks = ready, lowBandParkedTracks = parked,
        )

    /** TA1: K=0 no clause; K=1 singular; K=2 and K=1234 plural with thousands. TA2: the listener is told how many are left out. */
    @Test
    fun `ready line discloses the parked count`() {
        assertEquals("10 of 5,000 tracks are prepared for BassPrint.", benedictionReadyLine(snap(0), true))
        assertEquals(
            "10 of 4,999 tracks are prepared for BassPrint. 1 track's low bass could not be measured; BassPrint leaves it unaltered.",
            benedictionReadyLine(snap(1), true),
        )
        assertEquals(
            "10 of 4,998 tracks are prepared for BassPrint. 2 tracks' low bass could not be measured; BassPrint leaves them unaltered.",
            benedictionReadyLine(snap(2), true),
        )
        assertEquals(
            "10 of 3,766 tracks are prepared for BassPrint. 1,234 tracks' low bass could not be measured; BassPrint leaves them unaltered.",
            benedictionReadyLine(snap(1234), true),
        )
    }

    /** TA1: the consent and null-snapshot branches are untouched by the clause. */
    @Test
    fun `no consent or no snapshot is unchanged by the clause`() {
        assertEquals("No track has yet been measured.", benedictionReadyLine(snap(3), false))
        assertNull(benedictionReadyLine(null, true))
    }

    /** TA1: the clamp at 0 and the invariance of the loudness bar. */
    @Test
    fun `benediction denominator clamps and the loudness denominator is unchanged`() {
        assertEquals(4_990L, snap(10).benedictionDenominator)
        assertEquals(0L, snap(9_999, total = 5_000).benedictionDenominator)
        assertTrue(benedictionReadyLine(snap(9_999), true)!!.startsWith("10 of 0 tracks"))
        val base = snap(0)
        val withParked = snap(700)
        assertEquals(base.measurableDenominator, withParked.measurableDenominator)
        assertEquals(5_000L, withParked.measurableDenominator)
        assertEquals(base.coveragePercent, withParked.coveragePercent)
        assertEquals(base.isFullyCovered, withParked.isFullyCovered)
        assertNotEquals(withParked.benedictionDenominator, withParked.measurableDenominator)
    }
}
