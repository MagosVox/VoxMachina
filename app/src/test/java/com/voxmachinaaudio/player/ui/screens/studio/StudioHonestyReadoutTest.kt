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

package com.voxmachinaaudio.player.ui.screens.studio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tuning Studio Gate G1b — proof artifacts for the honesty readout's pure
 * composition arithmetic (`memory/proposed/crusade_of_the_tuning_studio.md`
 * §5, construction 6). No Compose/ViewModel dependency — every function
 * under test is a plain `(Double?, Float, Float) -> X` composition over two
 * already-shipped values (source dBTP + analytic EQ peak gain; headroom is a
 * third, always-present, un-composed value). Same footing as
 * [TuningStudioShellRoutingAndGuardsTest] — Compose-free predicate proof.
 */
class StudioHonestyReadoutTest {

    // ---- estimatedPostEqTruePeakDbtp — the sum ----

    @Test
    fun `estimatedPostEqTruePeakDbtp sums source dBTP and EQ peak gain`() {
        assertEquals(-0.6, estimatedPostEqTruePeakDbtp(sourceTruePeakDbtp = -3.6, eqPeakGainDb = 3.0f)!!, 0.0001)
    }

    @Test
    fun `estimatedPostEqTruePeakDbtp with zero EQ gain returns the source value unchanged`() {
        assertEquals(-1.2, estimatedPostEqTruePeakDbtp(sourceTruePeakDbtp = -1.2, eqPeakGainDb = 0f)!!, 0.0001)
    }

    @Test
    fun `estimatedPostEqTruePeakDbtp with a cut (negative EQ gain) lowers the estimate`() {
        assertEquals(-9.0, estimatedPostEqTruePeakDbtp(sourceTruePeakDbtp = -3.0, eqPeakGainDb = -6.0f)!!, 0.0001)
    }

    // ---- Null-fallback discipline — the source-of-truth for "never fabricate" ----

    @Test
    fun `estimatedPostEqTruePeakDbtp is null when the source is unassayed — never fabricates 0 or the gain alone`() {
        assertNull(estimatedPostEqTruePeakDbtp(sourceTruePeakDbtp = null, eqPeakGainDb = 5.0f))
        assertNull(estimatedPostEqTruePeakDbtp(sourceTruePeakDbtp = null, eqPeakGainDb = 0f))
    }

    // ---- formatEstimatedTruePeak — "—" fallback + one-decimal dBTP format ----

    @Test
    fun `formatEstimatedTruePeak renders one-decimal dBTP when source is present`() {
        assertEquals("\u22120.6 dBTP", formatEstimatedTruePeak(sourceTruePeakDbtp = -3.6, eqPeakGainDb = 3.0f))
    }

    @Test
    fun `formatEstimatedTruePeak renders the em-dash when source is null — never a fabricated number`() {
        assertEquals("—", formatEstimatedTruePeak(sourceTruePeakDbtp = null, eqPeakGainDb = 3.0f))
    }

    // ---- formatHeadroom — always present, never "—" ----

    @Test
    fun `formatHeadroom renders one-decimal dB regardless of value`() {
        assertEquals("\u22124.0 dB", formatHeadroom(-4.0f))
        assertEquals("0.0 dB", formatHeadroom(0f))
        assertEquals("\u221212.0 dB", formatHeadroom(-12.0f))
    }

    // ---- studioHonestyReadoutText — the full label, "est." binding + null-fallback + always-present headroom ----

    @Test
    fun `studioHonestyReadoutText labels the estimate 'est' and composes both terms when source is present`() {
        val text = studioHonestyReadoutText(sourceTruePeakDbtp = -3.6, eqPeakGainDb = 3.0f, headroomDb = -4.0f)
        assertEquals("est. true-peak \u22120.6 dBTP · headroom \u22124.0 dB", text)
        assertTrue("label must read 'est.' — never present as an exact measurement", text.startsWith("est. true-peak"))
    }

    @Test
    fun `studioHonestyReadoutText shows em-dash for true-peak when unassayed while headroom still renders`() {
        val text = studioHonestyReadoutText(sourceTruePeakDbtp = null, eqPeakGainDb = 3.0f, headroomDb = -4.0f)
        assertEquals("est. true-peak — · headroom \u22124.0 dB", text)
    }

    @Test
    fun `studioHonestyReadoutText headroom term is present even when EQ gain is the shipped-null-diagnostic zero default`() {
        // Mirrors the TuningStudioShell call-site fallback (diag.eq?.peakGainDb ?: 0f)
        // when EQ is FLAT/DISABLED/ABSENT — headroom is a config-level policy value,
        // independent of whether the EqProcessor is even instantiated.
        val text = studioHonestyReadoutText(sourceTruePeakDbtp = -2.0, eqPeakGainDb = 0f, headroomDb = -4.0f)
        assertEquals("est. true-peak \u22122.0 dBTP · headroom \u22124.0 dB", text)
    }
}
