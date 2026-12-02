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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Returned Level, L2 (HARDWARE bound): [HvcRangeClamp.clampAndSnap]'s `ceilingDb` parameter, and the two bound
 * helpers the dispatch and the displayed level share.
 *
 * TA1: on a grid whose step does NOT divide `|usableMinDb|` (usable min -50 dB, step 0.7 dB) a nearest-point snap above the
 *   ceiling gives way to the last grid point AT OR BELOW it; a ceiling exactly on the grid keeps it; a ceiling below the range
 *   floors at the usable minimum; callers without a ceiling are unchanged against a hand-written copy of the old algorithm;
 *   a null range ignores the ceiling.
 * TA2: normalization never lifts the Feature Unit above its bound even by a grid rounding.
 * TA3: lock L2 ("the snap at the ceiling rounds down, never up"); invariant I1; Conductus (floor snap, null range).
 */
class HvcRangeClampCeilingTest {

    private val range = HvcVolumeRange(usableMinDb = -50f, maxDb = 0f, resDb = 0.7f)   // 0.7 does not divide 50

    /** The pre-rite algorithm, hand-copied: what a caller without a ceiling must still get. */
    private fun oldClampAndSnap(rawDb: Float, r: HvcVolumeRange?): Float {
        if (r == null) return rawDb.coerceIn(-60f, 0f)
        val clamped = rawDb.coerceIn(r.usableMinDb, r.maxDb)
        if (r.resDb <= 0f) return clamped
        val steps = kotlin.math.round((clamped - r.usableMinDb) / r.resDb).toInt()
        val snapped = r.usableMinDb + steps * r.resDb
        return snapped.coerceIn(r.usableMinDb, r.maxDb)
    }

    @Test
    fun `the grid step does not divide the usable minimum (the premise)`() {
        assertTrue(50f / 0.7f - Math.floor((50f / 0.7f).toDouble()) > 0.1)
    }

    @Test
    fun `a nearest grid point above the ceiling gives way to the point below it`() {
        // ceiling -9.5: grid points are -50 + 0.7k; k=57 -> -10.1, k=58 -> -9.4. The nearest to -9.5 is -9.4 (above it).
        val noCeiling = HvcRangeClamp.clampAndSnap(-9.5f, range)
        assertEquals("without a ceiling the nearest point stands, above -9.5", -9.4f, noCeiling, 1e-4f)
        val withCeiling = HvcRangeClamp.clampAndSnap(-9.0f, range, ceilingDb = -9.5f)
        assertEquals("the floor snap at the ceiling", -10.1f, withCeiling, 1e-4f)
        assertTrue(withCeiling <= -9.5f)
    }

    @Test
    fun `no snapped value ever exceeds the ceiling on a grid of ceilings and raw values`() {
        var ceiling = -49.9f
        while (ceiling <= 0f) {
            for (raw in listOf(-60f, -33.3f, ceiling - 0.2f, ceiling, ceiling + 0.35f, 5f)) {
                val out = HvcRangeClamp.clampAndSnap(raw, range, ceilingDb = ceiling)
                assertTrue("raw=$raw ceiling=$ceiling out=$out", out <= ceiling + 1e-4f)
                assertTrue(out >= range.usableMinDb - 1e-4f)
                // on the grid anchored at usableMin
                val k = (out - range.usableMinDb) / range.resDb
                assertEquals("on grid: out=$out", 0.0, (k - Math.round(k)).toDouble(), 1e-3)
            }
            ceiling += 0.37f
        }
    }

    @Test
    fun `a ceiling exactly on a grid point keeps that point`() {
        val onGrid = -50f + 50 * 0.7f   // -15 dB
        assertEquals(onGrid, HvcRangeClamp.clampAndSnap(-3f, range, ceilingDb = onGrid), 1e-4f)
        assertEquals(onGrid, HvcRangeClamp.clampAndSnap(onGrid, range, ceilingDb = onGrid), 1e-4f)
    }

    @Test
    fun `a ceiling below the usable minimum floors at the usable minimum, above the maximum at the maximum`() {
        assertEquals(-50f, HvcRangeClamp.clampAndSnap(-20f, range, ceilingDb = -80f), 1e-4f)
        val atMax = HvcRangeClamp.clampAndSnap(-0.1f, range, ceilingDb = 25f)
        assertEquals("a loose ceiling is the range's own maximum", HvcRangeClamp.clampAndSnap(-0.1f, range), atMax, 1e-4f)
    }

    @Test
    fun `callers without a ceiling are unchanged against the old algorithm`() {
        for (r in listOf(range, HvcVolumeRange(-37f, 4f, 0.25f), HvcVolumeRange(-60f, 0f, 1f), HvcVolumeRange(-20f, 0f, 0f))) {
            var raw = -80f
            while (raw <= 15f) {
                assertEquals("raw=$raw r=$r", oldClampAndSnap(raw, r).toRawBits(), HvcRangeClamp.clampAndSnap(raw, r).toRawBits())
                raw += 0.31f
            }
        }
    }

    @Test
    fun `a null range ignores the ceiling and keeps the fallback envelope`() {
        assertEquals(-60f, HvcRangeClamp.clampAndSnap(-99f, null, ceilingDb = -10f), 0f)
        assertEquals(0f, HvcRangeClamp.clampAndSnap(7f, null, ceilingDb = -10f), 0f)
        assertEquals(-5f, HvcRangeClamp.clampAndSnap(-5f, null, ceilingDb = -10f), 0f)
    }

    // ---- the shared bound helpers ----

    @Test
    fun `normalizationCeilingDb is min(range max, max(0, volume)) and null without a range`() {
        val r = HvcVolumeRange(-60f, 12f, 0.5f)
        assertEquals(0f, HvcRangeClamp.normalizationCeilingDb(-20f, r)!!, 0f)
        assertEquals(6f, HvcRangeClamp.normalizationCeilingDb(6f, r)!!, 0f)
        assertEquals("the range's maximum bounds a higher setpoint", 4f, HvcRangeClamp.normalizationCeilingDb(9f, HvcVolumeRange(-60f, 4f, 0.5f))!!, 0f)
        assertNull(HvcRangeClamp.normalizationCeilingDb(-20f, null))
    }

    @Test
    fun `boundedNormalizationDb lowers a boost to the headroom, passes a cut, and is the identity without a range`() {
        val r = HvcVolumeRange(-60f, 0f, 0.5f)
        assertEquals(5f, HvcRangeClamp.boundedNormalizationDb(8f, -5f, r), 0f)
        assertEquals(-3f, HvcRangeClamp.boundedNormalizationDb(-3f, -5f, r), 0f)
        assertEquals(8f, HvcRangeClamp.boundedNormalizationDb(8f, -5f, null), 0f)
    }

    @Test
    fun `the dispatch composition of the bound and the floor snap never lands above the unit's bound`() {
        // PlaybackService: effective = clampAndSnap(volume + boundedNorm, range, ceilingDb); the balance sites re-clamp with the same ceiling
        val r = HvcVolumeRange(-50f, 8f, 0.7f)
        for (vol in listOf(-45.3f, -20f, -4.4f, -0.2f, 0f, 2.6f, 6f)) for (want in listOf(-6f, 0f, 3f, 20f)) {
            val ceiling = HvcRangeClamp.normalizationCeilingDb(vol, r)
            val bounded = HvcRangeClamp.boundedNormalizationDb(want, vol, r)
            val eff = HvcRangeClamp.clampAndSnap(vol + bounded, r, ceiling)
            for (bal in listOf(0f, -3f)) {
                val ch = HvcRangeClamp.clampAndSnap(eff + bal, r, ceiling)
                assertTrue("vol=$vol want=$want bal=$bal ch=$ch ceiling=$ceiling", ch <= ceiling!! + 1e-4f)
            }
        }
    }

    // ---- C6: a zero normalization offset is byte-identical to before; only a non-zero one carries the ceiling ----

    /**
     * The dispatch (PlaybackService SET_CUR) passes a ceiling only when `hardwareNormalization && rgOffsetDb != 0f`. Zero offset:
     * no ceiling, so the nearest snap of the pre-rite algorithm (byte-identical, including a setpoint that lands above its own
     * "ceiling" on a non-dividing grid); non-zero: the floor snap with the ceiling.
     */
    @Test
    fun `C6 zero offset passes no ceiling and snaps nearest as before, non-zero floors at the ceiling`() {
        val volume = -9.5f                                  // nearest grid point is -9.4, above the unit's own bound at -9.5 (volume <= 0 -> bound 0 here)
        val ceiling = HvcRangeClamp.normalizationCeilingDb(volume, range)
        assertEquals("the unit bound at a negative setpoint is unity", 0f, ceiling!!, 0f)
        // zero offset: ceilingDb = null
        assertEquals(oldClampAndSnap(volume + 0f, range), HvcRangeClamp.clampAndSnap(volume + 0f, range, null), 0f)
        assertEquals(-9.4f, HvcRangeClamp.clampAndSnap(volume, range, null), 1e-4f)
        // non-zero offset with a tight ceiling: the floor snap
        val tight = -9.5f
        val floored = HvcRangeClamp.clampAndSnap(-9.0f, range, tight)
        assertEquals(-10.1f, floored, 1e-4f)
        assertTrue(floored <= tight)
    }

    /** Declared unreachable on the JVM: `PlaybackService.onSetCur`'s dispatch body (a Service). Pinned by source. */
    @Test
    fun `C6 source pin - the dispatch gates the ceiling on a non-zero HARDWARE offset`() {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        var src: String? = null
        while (dir != null && src == null) {
            val f = java.io.File(dir, "app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt")
            if (f.exists()) src = f.readText().lines().joinToString("\n")
            dir = dir.parentFile
        }
        assertTrue("PlaybackService.kt found", src != null)
        val s = src!!
        assertTrue(s.contains("val boundNormalization = hardwareNormalization && rgOffsetDb != 0f"))
        assertTrue(s.contains("val normalizationCeilingDb = if (boundNormalization) HvcRangeClamp.normalizationCeilingDb(db, range) else null"))
        assertTrue(s.contains("val boundedOffsetDb = if (boundNormalization) HvcRangeClamp.boundedNormalizationDb(rgOffsetDb, db, range) else rgOffsetDb"))
        assertTrue(s.contains("HvcRangeClamp.clampAndSnap(db + boundedOffsetDb, range, normalizationCeilingDb)"))
    }
}
