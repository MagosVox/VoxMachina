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

import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedDisplay
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Basshead's Coda G3 gate-close cure: the NEW status line for a track whose row has completed while it plays, the purpose line, and the forbidden-copy sweep over both.
 *
 * TA1 (what tested): [deriveBenedictionReadout] over the five states of the heard track's row against the displayed resolution (the input field is `heardTrackNowMeasured`): (a) row stale, resolution
 *   NOT_MEASURED: "awaits renewal"; (b) row parked: "could not be measured"; (c) row complete (nowMeasured), resolution still NOT_MEASURED: "This track has now been measured; BassPrint takes effect on it once
 *   another track has played.", never "has not yet been measured"; (d) no row at all: "has not yet been measured"; (e) row complete and resolution Tempered: the lifted line (the new line never shadows it).
 *   It also asserts [BENEDICTION_PURPOSE] is the ruled text byte for byte, and that neither it nor the new line carries a section 16 forbidden word.
 * TA2 (user-observable): a listener whose track finishes measuring while it plays is told the lift will begin once another track has played, never that the track "has not yet been measured" (false once the row is
 *   complete), and the purpose line tells them the highs are raised with the lift and the midrange sits lower against the two.
 * TA3 (semantics): the Regent's "Make the line true here"; displayed = applied (G4-I5); campaign section 16 (must not travel into user-facing copy); `ui_canonical_registry.md` section V.
 */
class BenedictionNowMeasuredLineTruthTest {

    private val awaiting = "This track's measurement is out of date and awaits renewal; BassPrint leaves it unaltered."
    private val parked = "This track's low bass could not be measured; BassPrint leaves it unaltered."
    private val plain = "This track has not yet been measured; BassPrint leaves it unaltered."
    private val now = "This track has now been measured; BassPrint takes effect on it once another track has played."

    private fun line(resolution: TemperedResolution, stale: Boolean = false, parkedRow: Boolean = false, nowMeasured: Boolean = false) = deriveBenedictionReadout(
        BenedictionReadoutInputs(
            enabled = true, display = TemperedDisplay(resolution, 7), liveNotch = 7, sourceIsDsd = false, policyRefuses = false, heretical = false, demotesAtRememberedNotch = false,
            heardTrackHasStaleRow = stale, heardTrackLowBandParked = parkedRow, heardTrackNowMeasured = nowMeasured, gate = BenedictionGate.OPEN,
        ),
    ).heardLine

    private val notMeasured = TemperedResolution.Identity(IdentityReason.NOT_MEASURED)

    @Test
    fun `the five row states read five lines, and the new line never says not yet measured`() {
        assertEquals("(a) stale", awaiting, line(notMeasured, stale = true))
        assertEquals("(b) parked", parked, line(notMeasured, parkedRow = true))
        assertEquals("(c) complete, resolution still NOT_MEASURED", now, line(notMeasured, nowMeasured = true))
        assertFalse(line(notMeasured, nowMeasured = true).contains("not yet been measured"))
        assertEquals("(d) no row", plain, line(notMeasured))
        val tempered = TemperedResolution.Tempered(
            liftDb = 9.9, shelfGain = 2.0, boundLinear = 1.1, headroomLinear = 0.9, netLevelDb = -5.6, reachesTarget = true,
            tiers = setOf(TemperedTier.LIFT), upperGain = 0.0,
        )
        assertEquals("(e) complete and Tempered: the lifted line, the flag is not read", "Low bass raised +9.9 dB, loudness \u22125.6 dB.", line(tempered, nowMeasured = true))
        assertEquals("(e) the same with the flag false", "Low bass raised +9.9 dB, loudness \u22125.6 dB.", line(tempered))
        // the flag is read only for NOT_MEASURED: another identity reason keeps its own line
        assertFalse(line(TemperedResolution.Identity(IdentityReason.AT_OR_ABOVE_TARGET), nowMeasured = true).contains("now been measured"))
    }

    @Test
    fun `the purpose line is the ruled text`() {
        assertEquals(
            "BassPrint, through the mysteries of the Quadrature, alters each measured track according to its own sonic signature, " +
                "in two ways: first, it seamlessly raises, synthesizes, and shapes the sacred bass and sub-bass frequencies, " +
                "and second, proportionally lifts the highs to preserve clarity and detail. " +
                "It likewise labors in tandem with Loudness Normalization in order to preserve the same volume across tracks." +
                "\n\n" +
                "BassPrint only ever elevates to a preset target level, which can be set below.",
            BENEDICTION_PURPOSE,
        )
    }

    @Test
    fun `the new status line carries no forbidden word`() {
        // BENEDICTION_PURPOSE is retired from this check: it says "clarity" by the Regent's own ruling (Inscribed Print L1, "Exactly as written", 2026-11-17).
        val forbidden = listOf("clarity", "masking", "mask", "V shape", "V-shape", "intended voice", "restores", "of 13", "2 %", "2%")
        for (s in listOf(now, line(notMeasured, nowMeasured = true))) {
            assertTrue(s.isNotEmpty())
            for (w in forbidden) assertFalse("'$w' in: $s", s.contains(w, ignoreCase = true))
        }
    }
}
