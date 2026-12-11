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

package com.voxmachinaaudio.player.data.db

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure-JVM proof of [tickerDrain]: the read re-runs on every ticker emission, one list each. */
@OptIn(ExperimentalCoroutinesApi::class)
class TickerDrainTest {

    @Test
    fun `one emitted list per ticker emission, read re-run each time`() = runTest {
        var n = 0
        val out = tickerDrain(flowOf(1L, 2L, 3L)) { listOf(++n) }.toList()
        assertEquals(listOf(listOf(1), listOf(2), listOf(3)), out)
    }

    @Test
    fun `no ticker emission yields no list and no read`() = runTest {
        var reads = 0
        val out = tickerDrain(flowOf<Long>()) { reads++; listOf(reads) }.toList()
        assertEquals(emptyList<List<Int>>(), out)
        assertEquals(0, reads)
    }

    @Test
    fun `equal successive lists are not deduplicated`() = runTest {
        val out = tickerDrain(flowOf(1L, 1L, 1L)) { listOf("same") }.toList()
        assertEquals(listOf(listOf("same"), listOf("same"), listOf("same")), out)
    }
}
