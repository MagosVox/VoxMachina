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

package com.voxmachinaaudio.player.engine.dsp

import com.voxmachinaaudio.player.audio.UsbIsoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.voxmachinaaudio.player.heretical.dsp.ROOM_TAPS_TOP as hereticalRoomTapsTop
import com.voxmachinaaudio.player.heretical.dsp.ceiling as hereticalCeiling

/**
 * Rite of the Anchored Ceiling G1: the room convolver's tap ceiling,
 * `ceiling(rate) = min(131,072, floor(65,536 * 768,000 / rate))` in 64-bit integer arithmetic, one function per lane.
 *
 * ORACLE DISCIPLINE: every figure below is a hand literal of the campaign's table (§1), re-derived here from the formula
 * (65,536 * 768,000 = 50,331,648,000, divided by the rate, rounded down, held at 131,072), never read off a device and never
 * the production function used as its own oracle.
 *
 * HAND FIGURES (50,331,648,000 / rate):
 * - 768,000 -> 65,536.0 -> 65,536.   705,600 -> 71,331.7 -> 71,331.   384,000 -> 131,072.0 -> 131,072 (the clamp meets the formula exactly).
 * - 352,800 -> 142,663.4 -> clamped to 131,072.   192,000 -> 262,144.   176,400 -> 285,326.8.   96,000 -> 524,288.   88,200 -> 570,653.6.
 * - 48,000 -> 1,048,576.   44,100 -> 1,141,307.2: all clamped to 131,072.
 */
class AnchoredCeilingTest {

    private companion object {
        /** The campaign's §1 table, rate to taps. */
        val TABLE = listOf(
            768_000 to 65_536, 705_600 to 71_331, 384_000 to 131_072, 352_800 to 131_072, 192_000 to 131_072,
            176_400 to 131_072, 96_000 to 131_072, 88_200 to 131_072, 48_000 to 131_072, 44_100 to 131_072,
        )

        /** The anchor: the cost, in tap-frames per second, of 65,536 taps at 768 kHz. */
        const val ANCHOR = 65_536L * 768_000L
    }

    // TA1: the §1 table, all ten rates, both lanes, EXACT hand literals (see the class KDoc): 768 kHz 65,536; 705.6 kHz 71,331; 384, 352.8, 192, 176.4, 96, 88.2, 48 and 44.1 kHz 131,072.
    // TA2: a listener's room is as long as the DAC's rate can afford: twice the old room at every rate up to 384 kHz, the old room at 768 kHz.
    // TA3: Rite of the Anchored Ceiling §1 (the table, re-derived by Logis and Juris), AC-I5 (one function per lane, agreeing). Mutations: a rounded-up quotient (705.6 kHz reads 71,332), a missing clamp
    //   (44.1 kHz reads 1,141,307), the clamp at 65,536 (every rate reads the old room) -> a pin fails.
    @Test
    fun `the ceiling table is the campaign's, all ten rates, both lanes`() {
        for ((rate, taps) in TABLE) {
            assertEquals("engine $rate", taps, ceiling(rate))
            assertEquals("heretical $rate", taps, hereticalCeiling(rate))
        }
        assertEquals(131_072, ROOM_TAPS_TOP)
        assertEquals(131_072, hereticalRoomTapsTop)
    }

    // TA1: the boundary pins. 384,000 Hz: the formula gives exactly 131,072 (50,331,648,000 / 384,000 = 131,072.0) and the clamp is not needed; 384,001 Hz: 131,071 (131,071.7 rounded DOWN, one tap below the clamp);
    //   352,800 Hz: the formula gives 142,663 (142,663.4) and the clamp holds it at 131,072; 705,600 Hz: 71,331 (71,331.7, rounded down); 705,601 Hz: 71,331; 768,001 Hz: 65,535 (65,535.9, rounded down).
    // TA2: the ceiling steps down exactly where the cost would pass the anchor, never a tap above it.
    // TA3: §1 (rounded down, so no rate costs more than 768 kHz; the clamp answers "no floor rate"). The code rounds DOWN (Long division, then the clamp). Mutations: round-to-nearest (705,600 reads 71,332, 384,001 reads 131,072 and 768,001 reads 65,536) -> a pin fails.
    @Test
    fun `the boundaries step down at the rate where the cost would pass the anchor`() {
        for (c in listOf<(Int) -> Int>(::ceiling, ::hereticalCeiling)) {
            assertEquals(131_072, c(384_000))
            assertEquals(131_071, c(384_001))
            assertEquals(131_072, c(352_800))
            assertEquals(71_331, c(705_600))
            assertEquals(71_331, c(705_601))
            assertEquals(65_536, c(768_000))
            assertEquals(65_535, c(768_001))
            assertEquals("the clamp holds a low rate", 131_072, c(8_000))
            assertEquals("the clamp holds the lowest admitted rate", 131_072, c(UsbIsoMath.RATE_ADMISSION_HZ.first))
        }
    }

    // TA1: AC-I1 as arithmetic: for EVERY rate of the admission band (UsbIsoMath.RATE_ADMISSION_HZ, 8,000..6,000,000, every integer), ceiling(rate) * rate <= 65,536 * 768,000, in Long arithmetic, in both lanes;
    //   the ceiling is at least 1 (a room of at least one tap at every admitted rate); and it never exceeds 131,072. At 384,000 Hz the product is exactly 131,072 * 384,000 = 50,331,648,000 = the anchor.
    // TA2: no DAC rate the Engine admits makes the room cost more per chunk than 768 kHz at 65,536 taps (the baseline the rite measures against).
    // TA3: AC-I1; §1 "rounding down means no rate costs more than 768 kHz". Mutation: any round-up -> some rate in the band exceeds the anchor -> fails.
    @Test
    fun `no admitted rate's ceiling costs more than the 768 kHz anchor`() {
        var maxProduct = 0L
        for (rate in UsbIsoMath.RATE_ADMISSION_HZ) {
            val e = ceiling(rate)
            val h = hereticalCeiling(rate)
            assertEquals("lanes agree at $rate", e, h)
            assertTrue("ceiling($rate) = $e is at least 1", e >= 1)
            assertTrue("ceiling($rate) = $e is at most 131,072", e <= 131_072)
            val product = e.toLong() * rate.toLong()
            assertTrue("ceiling($rate) * $rate = $product exceeds the anchor $ANCHOR", product <= ANCHOR)
            if (product > maxProduct) maxProduct = product
        }
        assertEquals("the anchor is met exactly (384 kHz: 131,072 x 384,000)", ANCHOR, maxProduct)
        assertEquals(ANCHOR, 131_072L * 384_000L)
        assertEquals(ANCHOR, 65_536L * 768_000L)
    }

    // TA1: the ceiling is monotone non-increasing in the rate across the admission band's own rates (8,000 .. 6,000,000 by 1,000) and refuses a rate that is not positive (0, -1).
    // TA2: a faster DAC never gets a longer room than a slower one.
    // TA3: §1 (a function of the rate alone). Mutation: a ceiling that grows with the rate -> a pin fails.
    @Test
    fun `the ceiling never grows with the rate and refuses a non-positive rate`() {
        var prev = Int.MAX_VALUE
        var rate = 8_000
        while (rate <= 6_000_000) {
            val c = ceiling(rate)
            assertTrue("ceiling($rate) = $c rose above $prev", c <= prev)
            prev = c
            rate += 1_000
        }
        assertThrows(IllegalArgumentException::class.java) { ceiling(0) }
        assertThrows(IllegalArgumentException::class.java) { ceiling(-1) }
        assertThrows(IllegalArgumentException::class.java) { hereticalCeiling(0) }
    }

    // TA1: AC-I5, SOURCE PIN (comments stripped): the ceiling formula's anchor `65_536L * 768_000L` appears exactly once in each lane's main source tree (engine/ and heretical/, every .kt), in IrResampleDispatcher.kt,
    //   so every cut site reads the one function; and no `MAX_TAPS` survives in either lane (ConvolverIr, the loader, the dispatcher and the re-fit all read `ceiling(`). Declared limit: a structural pin;
    //   SKIPPED LOUDLY when the source is not on disk.
    // TA2: a cut site that kept a private copy of the ceiling would drift from the function the others read, shortening or lengthening one lane's room alone.
    // TA3: AC-I5; Wayward Rite complete-segregation (each lane keeps its own copy of the one function).
    @Test
    fun `the ceiling formula is written once per lane and MAX_TAPS is gone`() {
        fun strip(t: String) = t.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")
        val root = listOf(java.io.File("app/src/main/java/com/voxmachinaaudio/player"), java.io.File("src/main/java/com/voxmachinaaudio/player")).firstOrNull { it.isDirectory }
        if (root == null) { println("SKIPPED LOUDLY: app/src/main not on disk from ${System.getProperty("user.dir")}"); return }
        for (lane in listOf("engine", "heretical")) {
            var anchors = 0
            var maxTaps = 0
            java.io.File(root, lane).walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                val text = strip(file.readText().replace("\r\n", "\n"))
                anchors += Regex("""65_536L\s*\*\s*768_000L""").findAll(text).count()
                maxTaps += Regex("""\bMAX_TAPS\b""").findAll(text).count()
            }
            assertEquals("$lane: the ceiling's anchor is written once", 1, anchors)
            assertFalse("$lane: no MAX_TAPS survives", maxTaps > 0)
        }
        assertTrue(java.io.File(root, "engine/dsp/IrResampleDispatcher.kt").readText().contains("fun ceiling("))
        assertTrue(java.io.File(root, "heretical/dsp/IrResampleDispatcher.kt").readText().contains("fun ceiling("))
    }

    // TA1: the EQ's history ring does not move: EqProcessor.HISTORY_FRAMES is the literal 65,536 + 4,096 = 69,632 (the room's 131,072 does not reach it), and the room's ring is fixed at 131,072 + 4,096 = 135,168 frames,
    //   not by rate (ConvolverProcessor.ROOM_HISTORY_FRAMES).
    // TA2: a flip to a longer room warms from a whole history, and the EQ keeps its own ring.
    // TA3: §2 (the ring and the flip snapshot fixed at 131,072 + 4,096; HISTORY_FRAMES pinned to a literal), AC-I2. Mutation: HISTORY_FRAMES following the ceiling -> 135,168 -> fails.
    @Test
    fun `the EQ ring is pinned and the room's ring is fixed at the top ceiling`() {
        assertEquals(69_632, EqProcessor.HISTORY_FRAMES)
        assertEquals(135_168, ConvolverProcessor.ROOM_HISTORY_FRAMES)
    }

    // TA1: the Kotlin room limit is the native one: ROOM_TAPS_TOP (both lanes) equals the integer value of kConvolverMaxRoomTaps read as TEXT from app/src/main/cpp/convolver.h (the native side pins it
    //   to resampler_fft::kMaxSize / 8 with a static_assert in convolver.cpp). SKIPPED LOUDLY when the header is not on disk.
    // TA2: a room the Kotlin side admits is never one the native door refuses, nor the reverse.
    // TA3: Rite of the Anchored Ceiling G1 cure (architect P1). Mutation: either constant moved alone -> fails.
    @Test
    fun `the Kotlin room limit equals the native kConvolverMaxRoomTaps`() {
        val header = listOf(java.io.File("app/src/main/cpp/convolver.h"), java.io.File("src/main/cpp/convolver.h")).firstOrNull { it.isFile }
        if (header == null) { println("SKIPPED LOUDLY: convolver.h not on disk from ${System.getProperty("user.dir")}"); return }
        val m = Regex("""kConvolverMaxRoomTaps\s*=\s*(\d+)\s*;""").find(header.readText())
        assertTrue("kConvolverMaxRoomTaps is declared in convolver.h", m != null)
        val native = m!!.groupValues[1].toInt()
        assertEquals(native, ROOM_TAPS_TOP)
        assertEquals(native, hereticalRoomTapsTop)
    }

    // TA1: the two lanes' ceiling functions agree at every listed standard rate and across a sweep of the admission band (8,000 .. 6,000,000 step 997).
    // TA2: a listener's room is the same length whichever lane plays it.
    // TA3: AC-I5 (one function per lane, agreeing). Mutation: a one-lane change of the formula -> some rate differs.
    @Test
    fun `the lanes' ceilings agree across the rate sweep`() {
        for ((rate, _) in TABLE) assertEquals("rate $rate", ceiling(rate), hereticalCeiling(rate))
        var rate = 8_000
        while (rate <= 6_000_000) {
            assertEquals("rate $rate", ceiling(rate), hereticalCeiling(rate))
            rate += 997
        }
    }
}
