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

package com.voxmachinaaudio.player.audio.assay

import com.voxmachinaaudio.player.audio.assay.QuickenedMeasureSignals.Signal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Quickened Measure, lock §3 I3: `accumulate` allocates nothing per sample, per frame or per hop in steady
 * state, and a retired block allocates exactly what base's did: its figure boxed into the block list, with the list's
 * amortised growth. A non-silent signal (music, so every block is scored) is fed one frame per call and the thread's
 * allocated bytes are read around each call (the `getThreadAllocatedBytes` probe of `TemperedStageTiersTest`).
 *
 * - Every frame that retires no block, every frame that opens one included, reads 0 bytes.
 * - The retire frames together read exactly what the same number of `add`s to a fresh `mutableListOf<Double>()`
 *   reads by the same probe in the same JVM: one boxed Double per retired block plus the list's growth, nothing more.
 *   A non-zero figure, so the probe is seen to read.
 * - With the low band on, the retained series is preallocated for 64 scored blocks and grows only past them; both
 *   signals score fewer (27 and 12), so its growth term is zero here and the budget is the same.
 *
 * Read on the fifth round, after the compiled shapes have settled, with the low band off and on, at a five-block and a
 * four-block rate.
 */
class QuickenedMeasureAllocationTest {

    @Test
    fun `accumulate allocates nothing per frame or hop, and one boxed figure per retired block`() {
        for ((fs, seconds) in listOf(11_025 to 3.0, 44_100 to 1.5)) {
            val x = QuickenedMeasureSignals.make(Signal.MUSIC, fs, 2, (seconds * fs).toInt() + 37)
            for (lowBand in listOf(false, true)) {
                var measured: QuickenedMeasureSignals.FrameAllocations? = null
                for (round in 0 until 5) {
                    val acc = LoudnessAccumulator(2, fs, measureLowBand = lowBand)
                    measured = QuickenedMeasureSignals.frameAllocations(x, 2, fs) { b, n -> acc.accumulate(b, n) }
                }
                val m = measured!!
                var budget = 0L
                for (round in 0 until 5) budget = QuickenedMeasureSignals.boxedListAddBytes(m.retireFrames, -23.0 - round)
                val context = "fs=$fs lowBand=$lowBand"
                assertTrue("$context: blocks retired (${m.retireFrames}), fewer than the series' 64", m.retireFrames in 10 until 64)
                assertTrue("$context: the probe reads the boxed figures ($budget bytes)", budget > 0L)
                assertEquals("$context: bytes allocated outside the retire frames", 0L, m.outsideRetires)
                assertEquals("$context: bytes allocated at the ${m.retireFrames} retire frames", budget, m.atRetires)
            }
        }
    }
}
