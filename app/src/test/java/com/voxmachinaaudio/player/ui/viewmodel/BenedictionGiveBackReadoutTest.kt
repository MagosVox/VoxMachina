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
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Returned Level, L5 / L6: the BassPrint readout states the level actually applied, and the give-back's dialog and
 * note derive from the live selectors by three pure truth tables.
 *
 * TA1:
 * - the heard-track line in its three cases: nothing returned (the stage's own cost, as before), the whole cost returned
 *   ("loudness is unchanged"), a part returned (the remaining level and what was returned); the shelf-bound clause survives each;
 * - the Pipeline Card's row shows the applied level (net + returned);
 * - [benedictionGiveBackCanFlow] and [benedictionShowsGiveBackNote], every row of each table; the kept note and its link.
 * TA2: the listener is never told a loudness cost that was returned, and is told, quietly and only while it matters, when the level cannot be returned.
 * TA3: L5 (displayed = applied), L6 (note whenever on and unable to flow; never a prompt). Rite of the Gated Print: the dialog's tests are retired
 *   (the dialog and its once-ever flag are deleted, campaign section 5); the note's stay (lock L5).
 */
class BenedictionGiveBackReadoutTest {

    private fun lifted(liftDb: Double = 3.2, netDb: Double = -4.0, reaches: Boolean = true) = TemperedResolution.Tempered(
        liftDb = liftDb, shelfGain = 0.45, boundLinear = 1.1, headroomLinear = 0.9, netLevelDb = netDb,
        reachesTarget = reaches, tiers = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING),
    )

    private fun line(returnedDb: Float, resolution: TemperedResolution = lifted()) = deriveBenedictionReadout(
        BenedictionReadoutInputs(
            enabled = true, display = TemperedDisplay(resolution, 7), liveNotch = 7, sourceIsDsd = false,
            policyRefuses = false, heretical = false, demotesAtRememberedNotch = false, returnedDb = returnedDb, gate = BenedictionGate.OPEN,
        ),
    ).heardLine

    @Test
    fun `nothing returned states the stage own cost, as before the rite`() {
        assertEquals("Low bass raised +3.2 dB, loudness \u22124.0 dB.", line(0f))
        assertEquals("a returned level below the print floor is not stated", "Low bass raised +3.2 dB, loudness \u22124.0 dB.", line(0.04f))
    }

    @Test
    fun `the whole cost returned says loudness is unchanged`() {
        val l = line(4.0f)
        assertEquals("Low bass raised +3.2 dB. Loudness Normalization returns the level this costs, so loudness is unchanged.", l)
        assertFalse("no figure for a cost that was returned", l.contains("\u22124.0"))
    }

    @Test
    fun `a part returned names the remaining level and what came back`() {
        assertEquals("Low bass raised +3.2 dB, loudness \u22122.5 dB after Loudness Normalization returned 1.5 dB.", line(1.5f))
    }

    @Test
    fun `a net gain is never reported as a returned cost`() {
        assertEquals("Low bass raised +3.2 dB, loudness +0.6 dB.", line(0f, lifted(netDb = 0.6)))
    }

    @Test
    fun `the shelf-bound clause survives every case`() {
        val short = lifted(reaches = false)
        val tail = " The lift has reached its limit, short of the level you chose."
        assertTrue(line(0f, short).endsWith(tail))
        assertTrue(line(4.0f, short).endsWith(tail))
        assertTrue(line(1.5f, short).endsWith(tail))
    }

    @Test
    fun `the Pipeline Card row shows the applied level, net plus returned`() {
        val d = TemperedDisplay(lifted(), 7)
        assertEquals("+3.2 dB · loudness \u22124.0 dB", benedictionCardRowText(d))
        assertEquals("+3.2 dB · loudness \u22122.5 dB", benedictionCardRowText(d, 1.5f))
        assertEquals("+3.2 dB · loudness +0.0 dB", benedictionCardRowText(d, 4.0f))
        assertNull("not a running stage", benedictionCardRowText(TemperedDisplay(TemperedResolution.Identity(IdentityReason.NOT_MEASURED), 7), 1f))
        assertNull(benedictionCardRowText(null, 1f))
    }

    // ---- L6 truth tables ----

    @Test
    fun `give-back can flow only for the LOUDNESS source on a sink that carries it`() {
        for (source in NormalizationSource.values()) for (sink in RgSink.values()) for (dvc in listOf(false, true)) for (hvc in listOf(false, true)) {
            val expected = source == NormalizationSource.LOUDNESS && sink != RgSink.DISABLED &&
                (sink != RgSink.DIGITAL || dvc) && (sink != RgSink.HARDWARE || hvc)
            assertEquals("$source/$sink/dvc=$dvc/hvc=$hvc", expected, benedictionGiveBackCanFlow(source, sink, dvc, hvc))
        }
        assertTrue(benedictionGiveBackCanFlow(NormalizationSource.LOUDNESS, RgSink.DIGITAL, true, false))
        assertTrue(benedictionGiveBackCanFlow(NormalizationSource.LOUDNESS, RgSink.HARDWARE, true, true))
        assertFalse(benedictionGiveBackCanFlow(NormalizationSource.LOUDNESS, RgSink.DISABLED, true, true))
        assertFalse(benedictionGiveBackCanFlow(NormalizationSource.REPLAYGAIN, RgSink.DIGITAL, true, true))
        assertFalse(benedictionGiveBackCanFlow(NormalizationSource.NONE, RgSink.HARDWARE, true, true))
    }

    /** C1: a DIGITAL sink with the structural DVC gate off carries nothing, so the give-back cannot flow; HARDWARE rides the HVC, not that gate (N6.2). */
    @Test
    fun `C1 DIGITAL without DVC cannot flow, DIGITAL with DVC can, HARDWARE flows only with a usable HVC`() {
        assertFalse(benedictionGiveBackCanFlow(NormalizationSource.LOUDNESS, RgSink.DIGITAL, false, true))
        assertTrue(benedictionGiveBackCanFlow(NormalizationSource.LOUDNESS, RgSink.DIGITAL, true, false))
        assertTrue(benedictionGiveBackCanFlow(NormalizationSource.LOUDNESS, RgSink.HARDWARE, false, true))
        assertTrue(benedictionGiveBackCanFlow(NormalizationSource.LOUDNESS, RgSink.HARDWARE, true, true))
        assertFalse("N6.2: HARDWARE without a usable HVC carries nothing", benedictionGiveBackCanFlow(NormalizationSource.LOUDNESS, RgSink.HARDWARE, true, false))
        assertFalse(benedictionGiveBackCanFlow(NormalizationSource.LOUDNESS, RgSink.HARDWARE, false, false))
    }

    @Test
    fun `the note stands only while on and unable to flow`() {
        assertTrue(benedictionShowsGiveBackNote(on = true, canFlow = false))
        assertFalse(benedictionShowsGiveBackNote(on = true, canFlow = true))
        assertFalse(benedictionShowsGiveBackNote(on = false, canFlow = false))
        assertFalse(benedictionShowsGiveBackNote(on = false, canFlow = true))
    }

    /**
     * TA1: the kept passive note and its link are non-blank, the link text is the one the gated line shares, and the note names its cause (the present output cannot carry the level), verbatim.
     * TA2: a listener whose gate is open but whose level cannot be returned reads one quiet line with its way out.
     * TA3: Rite of the Gated Print lock L5 ("Keep today's note for it"); split from the retired dialog test, which also held this still-true pin.
     */
    @Test
    fun `the kept note and its link stand`() {
        assertTrue(BENEDICTION_GIVE_BACK_NOTE.isNotBlank() && BENEDICTION_GIVE_BACK_NOTE_LINK.isNotBlank())
        assertEquals("Open normalization settings", BENEDICTION_GIVE_BACK_NOTE_LINK)
        assertEquals("The level BassPrint takes from a track is not being returned, because the present output cannot carry it.", BENEDICTION_GIVE_BACK_NOTE)
    }
}
