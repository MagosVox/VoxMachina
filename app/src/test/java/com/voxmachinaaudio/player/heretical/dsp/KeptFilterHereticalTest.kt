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

package com.voxmachinaaudio.player.heretical.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Kept Filter, G2 (L6 / L7): a cut band (HIGH_PASS / LOW_PASS) is an active band whatever its stored gain, and its stored
 * gain is never a boost. Tree: heretical/dsp (the declared mirror). Oracles are hand-figured from the lock (campaign section 7c L6, 7d "G2 lock as built", 7e L7), never produced by
 * the code under test (TA1-TA3).
 *
 * Reachable on the JVM: the band predicate, EqConfiguration.isFlat(), and the processor's peak / auto-attenuation (the Kotlin fallback runs
 * where the native library is absent). The pipeline status counts live inside DspChainManager / SessionCreationDispatcher and need a live
 * processor and the native library; they are witnessed structurally in KeptFilterStatusStructureTest, not behaviourally.
 */
class KeptFilterHereticalTest {

    private fun band(type: FilterType, gainDb: Float, enabled: Boolean = true, freq: Float = 1000f) =
        BiquadBand(freq, gainDb, 1.0f, type, enabled)

    private fun config(vararg bands: BiquadBand, preampDb: Float = 0f) =
        EqConfiguration(
            mode = EqMode.PARAMETRIC,
            bands = bands.toList(),
            enabled = true,
            preampDb = preampDb,
        )

    // TA1: altersSignal() over the full truth table. TA2: it is the one question every status, flatness and curve site asks, so a wrong
    // row mislabels a real filter as flat (silent) or a no-op as active. TA3: lock L6 (enabled AND (type ignores gain OR gain != 0)).
    @Test
    fun `altersSignal truth table`() {
        for (type in listOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF)) {
            assertFalse("$type disabled at +3 dB", band(type, 3f, enabled = false).altersSignal())
            assertFalse("$type at 0 dB", band(type, 0f).altersSignal())
            assertFalse("$type at -0 dB", band(type, -0f).altersSignal())
            assertTrue("$type at +3 dB", band(type, 3f).altersSignal())
            assertTrue("$type at -3 dB", band(type, -3f).altersSignal())
        }
        for (type in listOf(FilterType.HIGH_PASS, FilterType.LOW_PASS)) {
            assertFalse("$type disabled at 0 dB", band(type, 0f, enabled = false).altersSignal())
            assertFalse("$type disabled at +6 dB", band(type, 6f, enabled = false).altersSignal())
            assertTrue("$type at 0 dB", band(type, 0f).altersSignal())
            assertTrue("$type at +6 dB", band(type, 6f).altersSignal())
            assertTrue("$type at -6 dB", band(type, -6f).altersSignal())
        }
    }

    // TA1: ignoresGain is true for exactly HIGH_PASS and LOW_PASS. TA2: the cut's gain slider/figure is a stored number, not a filter parameter.
    // TA3: lock "FilterType.ignoresGain (true for HIGH_PASS, LOW_PASS)".
    @Test
    fun `ignoresGain is true for the two cuts only`() {
        assertEquals(
            setOf(FilterType.HIGH_PASS, FilterType.LOW_PASS),
            FilterType.values().filter { it.ignoresGain }.toSet(),
        )
    }

    // TA1: isFlat() of an HP-only config at preamp 0 and default headroom is false. TA2: a cuts-only import must build the EQ, not be silently dropped
    // (Juris P1-1 / Scrutator, section 7e). TA3: L6.
    @Test
    fun `isFlat is false for a high-pass only config`() {
        assertFalse(config(band(FilterType.HIGH_PASS, 0f, freq = 30f)).isFlat())
        assertFalse(config(band(FilterType.LOW_PASS, 0f, freq = 18000f)).isFlat())
    }

    // TA1: a PEAK at 0 dB alone is flat; a disabled HP is flat; HP + a 0 dB PEAK is not; a disabled config is flat even with an HP.
    // TA2: nothing else about flatness changed ("a PK or shelf band at gain 0 stays inactive"). TA3: L6.
    @Test
    fun `isFlat is unchanged for gain-bearing types and for disabled cuts`() {
        assertTrue(config(band(FilterType.PEAK, 0f)).isFlat())
        assertTrue(config(band(FilterType.LOW_SHELF, 0f)).isFlat())
        assertTrue(config(band(FilterType.HIGH_SHELF, 0f)).isFlat())
        assertTrue(config(band(FilterType.HIGH_PASS, 0f, enabled = false, freq = 30f)).isFlat())
        assertFalse(config(band(FilterType.HIGH_PASS, 0f, freq = 30f), band(FilterType.PEAK, 0f)).isFlat())
        assertTrue(
            EqConfiguration(EqMode.PARAMETRIC, listOf(band(FilterType.HIGH_PASS, 0f, freq = 30f)), enabled = false).isFlat(),
        )
    }

    // TA1: HP holding +6 dB beside PK +2 dB: peak 2 dB, auto-attenuation -2 dB (hand figure: the maximum over bands whose type does not ignore gain).
    // TA2: a cut's stored gain must not lower the listening level for nothing. TA3: L7.
    @Test
    fun `level reduction peak ignores a cut band's stored gain`() {
        for (cut in listOf(FilterType.HIGH_PASS, FilterType.LOW_PASS)) {
            val p = EqProcessor(48000)
            p.configure(listOf(band(cut, 6f, freq = 30f), band(FilterType.PEAK, 2f)), userHeadroomDb = 0f)
            assertEquals("$cut +6 beside PEAK +2: peak", 2f, p.peakGainDb(), 1e-6f)
            assertEquals("auto-attenuation", -2f, p.autoAttenuationDb(), 1e-6f)
        }
    }

    // TA1: a cut alone holding +6 dB gives peak 0 and no attenuation; a PEAK +6 beside a cut holding +2 gives 6. TA2: as above. TA3: L7.
    @Test
    fun `cut band alone is never the peak and a larger boost still is`() {
        val alone = EqProcessor(48000)
        alone.configure(listOf(band(FilterType.HIGH_PASS, 6f, freq = 30f)), userHeadroomDb = 0f)
        assertEquals(0f, alone.peakGainDb(), 0f)
        assertEquals(0f, alone.autoAttenuationDb(), 0f)

        val both = EqProcessor(48000)
        both.configure(listOf(band(FilterType.HIGH_PASS, 2f, freq = 30f), band(FilterType.PEAK, 6f)), userHeadroomDb = 0f)
        assertEquals(6f, both.peakGainDb(), 1e-6f)
    }
}
