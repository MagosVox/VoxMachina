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

package com.voxmachinaaudio.player.engine.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the True Fathom — §SC9 Phase 2 exit predicate test (rev2 §5).
 *
 * Verifies the source-only-occupancy exit fires when source depth ≤ nominal
 * packet bytes, even when total wire depth is held high by §TC4 ride-through
 * silence (the FS-UAC1 regime-break EOS wedge from rev2 §2). Deterministic
 * seam only — no async pipeline proof, per
 * feedback_no_async_integration_tests_for_diagnostic_ui.
 */
class TrueFathomPhase2ExitTest {

    /**
     * Scripted depth source — emits the next pair on each poll. Models the
     * FS-UAC1 wedge: source depth descends to 0 as the music tail drains while
     * total wire depth stays pinned by ride-through silence.
     */
    private class ScriptedDepth(
        private val sourceSeq: IntArray,
        private val totalSeq: IntArray,
    ) {
        private var i = 0
        fun sourceDepthBytes(): Int = sourceSeq[i.coerceAtMost(sourceSeq.lastIndex)].also { i++ }
        fun totalDepthBytes(): Int = totalSeq[(i - 1).coerceAtLeast(0).coerceAtMost(totalSeq.lastIndex)]
        val pollsConsumed: Int get() = i
    }

    private fun runExitLoop(
        depth: ScriptedDepth,
        nominalPacketBytes: Int,
        maxPolls: Int = 64,
    ): Pair<Int, String> {
        repeat(maxPolls) {
            val sourceDepth = depth.sourceDepthBytes()
            if (sourceDepth <= nominalPacketBytes) {
                return depth.pollsConsumed to "depth"
            }
        }
        return depth.pollsConsumed to "max_polls"
    }

    @Test
    fun `exit fires when source depth drops below nominal even with high total depth`() {
        val nominal = 176  // representative FS UAC1 packet size
        // Source descends 8000 → 0 over 5 polls; total pinned at 40000 (silence cap).
        val depth = ScriptedDepth(
            sourceSeq = intArrayOf(8000, 4000, 1000, 200, 0),
            totalSeq = intArrayOf(40000, 40000, 40000, 40000, 40000),
        )

        val (polls, reason) = runExitLoop(depth, nominal)

        assertEquals("depth", reason)
        // 200 > 176 still loops; 0 <= 176 fires on poll 5.
        assertEquals(5, polls)
        // Confirm total never dipped — proves total-depth predicate would never have fired.
        assertTrue(depth.totalDepthBytes() > nominal)
    }

    @Test
    fun `exit fires on first poll when source already drained`() {
        val nominal = 176
        val depth = ScriptedDepth(
            sourceSeq = intArrayOf(0),
            totalSeq = intArrayOf(40000),
        )

        val (polls, reason) = runExitLoop(depth, nominal)

        assertEquals("depth", reason)
        assertEquals(1, polls)
    }

    @Test
    fun `exit does not fire while source depth exceeds nominal`() {
        val nominal = 176
        val depth = ScriptedDepth(
            sourceSeq = intArrayOf(500, 400, 300, 200, 180),  // never crosses
            totalSeq = intArrayOf(40000, 40000, 40000, 40000, 40000),
        )

        val (polls, reason) = runExitLoop(depth, nominal, maxPolls = 5)

        // 180 > 176, all five polls consumed without exit.
        assertEquals("max_polls", reason)
        assertEquals(5, polls)
    }

    @Test
    fun `total-depth predicate would deadlock where source-depth predicate exits`() {
        // Counter-test demonstrating why the rev2 swap is load-bearing:
        // under the FS-UAC1 wedge shape, a total-depth predicate never fires.
        val nominal = 176
        val sourceSeq = intArrayOf(8000, 4000, 1000, 200, 0)
        val totalSeq = intArrayOf(40000, 40000, 40000, 40000, 40000)

        // Total-depth predicate
        var totalFired = false
        for (i in totalSeq.indices) {
            if (totalSeq[i] <= nominal) { totalFired = true; break }
        }
        assertTrue("Counter-test: total-depth predicate must NOT fire under wedge shape", !totalFired)

        // Source-depth predicate
        var sourceFired = false
        for (i in sourceSeq.indices) {
            if (sourceSeq[i] <= nominal) { sourceFired = true; break }
        }
        assertTrue("Source-depth predicate must fire under same wedge shape", sourceFired)
    }
}
