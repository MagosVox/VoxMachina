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

package com.voxmachinaaudio.player.audio.hvc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-JVM tests for [HvcVolumeRange.fromRaw] rejection set, with focus on the
 * Rite of the Measured Step — G1b addition: a non-sentinel range narrower than its own
 * step (`span < wRES`) must be rejected as degenerate.
 *
 * Values are raw Q7.8 units (1 unit = 1/256 dB). SILENCE_SENTINEL = -32768 (0x8000).
 */
class HvcVolumeRangeFromRawTest {

    // =========================================================================
    // G1b — non-sentinel span < wRES rejection (Logis [P2] counterexample)
    // =========================================================================

    @Test
    fun `non-sentinel span narrower than one step is rejected`() {
        // Logis counterexample: wMIN=0, wMAX=1 (span 1/256 dB), wRES=200 (~0.78 dB).
        // span (1) < wRES (200) → fewer than two usable positions → HVC_DEGENERATE.
        assertNull(HvcVolumeRange.fromRaw(rawMin = 0, rawMax = 1, rawRes = 200))
    }

    @Test
    fun `non-sentinel span exactly one step is accepted (two positions)`() {
        // span == wRES → exactly two grid positions (wMIN and wMIN+wRES=wMAX). Usable.
        val r = HvcVolumeRange.fromRaw(rawMin = 0, rawMax = 256, rawRes = 256)
        assertNotNull(r)
        assertEquals(0f, r!!.usableMinDb, 1e-6f)
        assertEquals(1f, r.maxDb, 1e-6f)
        assertEquals(1f, r.resDb, 1e-6f)
    }

    @Test
    fun `non-sentinel span wider than one step is accepted`() {
        // wMIN=-15360 (-60 dB), wMAX=0, wRES=256 (1 dB) → span 60 dB, many positions.
        val r = HvcVolumeRange.fromRaw(rawMin = -15360, rawMax = 0, rawRes = 256)
        assertNotNull(r)
        assertEquals(-60f, r!!.usableMinDb, 1e-6f)
        assertEquals(0f, r.maxDb, 1e-6f)
    }

    // =========================================================================
    // Pre-existing rejection set — unchanged (regression guard)
    // =========================================================================

    @Test
    fun `wRES zero is rejected`() {
        assertNull(HvcVolumeRange.fromRaw(rawMin = -15360, rawMax = 0, rawRes = 0))
    }

    @Test
    fun `inverted range is rejected`() {
        assertNull(HvcVolumeRange.fromRaw(rawMin = 0, rawMax = -256, rawRes = 256))
    }

    @Test
    fun `zero-span range is rejected`() {
        assertNull(HvcVolumeRange.fromRaw(rawMin = -256, rawMax = -256, rawRes = 256))
    }

    // =========================================================================
    // Sentinel branch — behavior UNCHANGED by G1b (the new guard is non-sentinel only)
    // =========================================================================

    @Test
    fun `sentinel with usable range above is still accepted`() {
        // wMIN=0x8000, wMAX=0, wRES=256 → clamped floor -32512, huge usable range. Accept.
        val r = HvcVolumeRange.fromRaw(
            rawMin = HvcVolumeRange.SILENCE_SENTINEL,
            rawMax = 0,
            rawRes = 256,
        )
        assertNotNull(r)
        // usableMinDb is the clamped floor (sentinel excluded): (-32768+256)/256 = -127 dB.
        assertEquals(-127f, r!!.usableMinDb, 1e-6f)
        assertEquals(0f, r.maxDb, 1e-6f)
    }

    @Test
    fun `sentinel with no usable range above is still rejected`() {
        // wMAX == wMIN + wRES → clamped floor == maxS → rejected (unchanged sentinel path).
        assertNull(
            HvcVolumeRange.fromRaw(
                rawMin = HvcVolumeRange.SILENCE_SENTINEL,
                rawMax = HvcVolumeRange.SILENCE_SENTINEL + 256,
                rawRes = 256,
            ),
        )
    }
}
