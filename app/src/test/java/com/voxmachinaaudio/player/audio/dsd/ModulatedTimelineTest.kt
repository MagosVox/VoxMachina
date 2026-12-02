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

package com.voxmachinaaudio.player.audio.dsd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * Rite of the Shaped Bit, Gate 2-A - [ModulatedTimeline] and [ModulatedStreamSpec]'s pure derivations.
 * Expected values are computed with [BigInteger] (a different arithmetic than the production Long
 * multiply-first) or hand-figured. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatedTimelineTest {

    private fun big(x: Long) = BigInteger.valueOf(x)

    /**
     * TA1 (what tested): Over the sample-rate set (44.1k and 48k families, 11 025..768 000) x the five
     *   targets x offsets {0, 1, 7, 1 000 000, 123 456 789} compares `sourceFrameForByteOffset` and
     *   `byteOffsetForSourceFrame` with BigInteger floor-division references; asserts the landed offset
     *   never exceeds the requested one and the landing is idempotent (landing a landed offset is a no-op).
     * TA2 (user-observable): A scrub in a modulated track lands on the frame the listener pointed at,
     *   never later, and a second seek to the same place does not drift.
     * TA3 (semantics): The timeline law in [ModulatedTimeline]'s KDoc (multiply-first, floor to the frame, ceiling back to the byte, landed offset).
     */
    @Test
    fun `the mapping equals the BigInteger reference and landing is idempotent`() {
        val rates = listOf(11_025, 12_000, 44_100, 48_000, 96_000, 192_000, 352_800, 384_000, 705_600, 768_000)
        val targets = listOf(2_822_400L, 5_644_800L, 11_289_600L, 22_579_200L, 45_158_400L)
        for (rate in rates) for (t in targets) for (offset in listOf(0L, 1L, 7L, 1_000_000L, 123_456_789L)) {
            val bps = t / 8
            val frame = big(offset).multiply(big(rate.toLong())).divide(big(bps)).toLong()
            assertEquals("frame rate=$rate t=$t off=$offset", frame, ModulatedTimeline.sourceFrameForByteOffset(offset, rate, t))
            val product = big(frame).multiply(big(bps))
            val back = product.add(big(rate.toLong() - 1)).divide(big(rate.toLong())).toLong() // ceiling
            assertEquals("back rate=$rate t=$t off=$offset", back, ModulatedTimeline.byteOffsetForSourceFrame(frame, rate, t))
            val landed = ModulatedTimeline.landedByteOffset(offset, rate, t)
            assertEquals(back, landed)
            assertTrue("landed $landed passed requested $offset", landed <= offset)
            assertEquals("landing is idempotent", landed, ModulatedTimeline.landedByteOffset(landed, rate, t))
        }
    }

    /**
     * TA1 (what tested): A day (86 400 s) of DSD512 and of DSD1024 bytes per channel (22 579 200 / 8 and
     *   45 158 400 / 8, x 86 400) mapped at a 768 kHz source rate agrees with BigInteger and does not
     *   overflow [Long] (the DSD1024 product is 3.7 x 10^17); the same for `framesAtRate` of a day of
     *   768 kHz frames into the packed rate.
     * TA2 (user-observable): A very long recording at the highest rate seeks and reports its duration
     *   correctly rather than wrapping to a negative position.
     * TA3 (semantics): The KDoc's overflow claim ("the largest product is a few 10^17, inside Long").
     */
    @Test
    fun `a day of DSD512 and DSD1024 at 768 kHz does not overflow`() {
        for (target in listOf(22_579_200L, 45_158_400L)) {
            val bps = target / 8
            val dayBytes = bps * 86_400L
            val expected = big(dayBytes).multiply(big(768_000)).divide(big(bps)).toLong()
            assertEquals("target=$target", 768_000L * 86_400L, expected)
            assertEquals("target=$target", expected, ModulatedTimeline.sourceFrameForByteOffset(dayBytes, 768_000, target))
            val packed = target / 8 / 4 // 4-byte-subslot packed rate (frames per second)
            val framesDay = 768_000L * 86_400L
            assertEquals(
                "target=$target",
                big(framesDay).multiply(big(packed)).divide(big(768_000)).toLong(),
                ModulatedTimeline.framesAtRate(framesDay, packed, 768_000L),
            )
        }
    }

    /**
     * TA1 (what tested): Negative offsets and frames clamp to 0; a non-positive source rate and a
     *   target that is not a positive multiple of 8 throw [IllegalArgumentException]; `bytesPerSecond`
     *   of DSD64 is 352 800.
     * TA2 (user-observable): A bad seek request (negative position) lands at the start rather than
     *   corrupting the timeline.
     * TA3 (semantics): The KDoc of each function in [ModulatedTimeline].
     */
    @Test
    fun `edges clamp or refuse`() {
        assertEquals(0L, ModulatedTimeline.sourceFrameForByteOffset(-5, 44_100, 2_822_400L))
        assertEquals(0L, ModulatedTimeline.byteOffsetForSourceFrame(-5, 44_100, 2_822_400L))
        assertEquals(352_800L, ModulatedTimeline.bytesPerSecond(2_822_400L))
        assertThrows(IllegalArgumentException::class.java) { ModulatedTimeline.sourceFrameForByteOffset(1, 0, 2_822_400L) }
        assertThrows(IllegalArgumentException::class.java) { ModulatedTimeline.bytesPerSecond(2_822_401L) }
        assertThrows(IllegalArgumentException::class.java) { ModulatedTimeline.bytesPerSecond(0L) }
        assertThrows(IllegalArgumentException::class.java) { ModulatedTimeline.framesAtRate(1, 1, 0) }
    }

    private fun description(rational: Boolean, stages: Int) = DsdModulatorBridge.Description(
        headroomDb = -6.02, loopOrder = 7, rationalFrontEnd = rational, rationalP = if (rational) 147 else 0,
        rationalQ = if (rational) 80 else 0, stageCount = stages, groupDelayFrames = 55.0, groupDelayMs = 1.2,
        leadingDelayTrimmed = true, tailFlushFrames = 0,
    )

    private fun spec(sourceHz: Int, description: DsdModulatorBridge.Description) = ModulatedStreamSpec(
        sourceRateHz = sourceHz, target = DsdRate.DSD256, description = description,
    )

    /**
     * TA1 (what tested): [ModulatedStreamSpec.oversampleLabel] is "x64" for six halfband stages without
     *   a front end and "147/80 -> x32" for five stages with one; `headroomDb` is the description's;
     *   `of(...)` calls the injected describe exactly once with the target's bit rate and stores its
     *   answer.
     * TA2 (user-observable): The Signal Path's oversampling row is derived from the unit's own
     *   description of this track, not a constant.
     * TA3 (semantics): [ModulatedStreamSpec]'s KDoc ("never from constants").
     */
    @Test
    fun `the spec derives its labels from the description`() {
        assertEquals("x64", spec(44_100, description(rational = false, stages = 6)).oversampleLabel)
        assertEquals("147/80 -> x32", spec(48_000, description(rational = true, stages = 5)).oversampleLabel)
        assertEquals(-6.02, spec(44_100, description(false, 6)).headroomDb, 0.0)

        val calls = mutableListOf<Pair<Int, Int>>()
        val d = description(true, 5)
        val built = ModulatedStreamSpec.of(48_000, DsdRate.DSD128) { s, t -> calls += s to t; d }
        assertEquals(listOf(48_000 to 5_644_800), calls)
        assertEquals(d, built.description)
    }

    /**
     * TA1 (what tested): [ModulatedStreamSpec.packedFramesFor] of 441 000 source frames at 44.1 kHz
     *   into a 705 600 Hz packed rate is 7 056 000; of 480 000 frames at 48 kHz into 705 600 is
     *   7 056 000 (multiply-first keeps the exact figure for the non-integer 48 kHz ratio).
     * TA2 (user-observable): A ten-second track reports ten seconds of duration at either source family.
     * TA3 (semantics): [ModulatedTimeline.framesAtRate] (multiply-first); hand-figured.
     */
    @Test
    fun `packed frames keep the exact duration for both families`() {
        assertEquals(7_056_000L, spec(44_100, description(false, 6)).packedFramesFor(441_000, 705_600))
        assertEquals(7_056_000L, spec(48_000, description(true, 5)).packedFramesFor(480_000, 705_600))
    }
}
