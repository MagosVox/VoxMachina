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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fan-out order tests for [QueueFanOut] — Rite of the Unbidden Level, Gate
 * 2. `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.3, INV-5,
 * §16 ("fan-out order incl. current-track-behind-N+1 and work-stealing at
 * edges").
 */
class QueueFanOutTest {

    @Test
    fun `interior anchor fans out N+1, N-1, N+2, N-2, outward with current last`() {
        // size=9, anchor=4 -> forward 5,6,7,8; backward 3,2,1,0; current 4.
        val order = QueueFanOut.computeOrder(anchorIndex = 4, size = 9)

        val expectedIndices = listOf(5, 3, 6, 2, 7, 1, 8, 0, 4)
        assertEquals(expectedIndices, order.map { it.displayIndex })
        assertEquals(QueueFanOut.Direction.CURRENT, order.last().direction)
    }

    @Test
    fun `current track is always the last position emitted (INV-5)`() {
        val order = QueueFanOut.computeOrder(anchorIndex = 2, size = 5)
        assertEquals(QueueFanOut.Position(2, QueueFanOut.Direction.CURRENT), order.last())
    }

    @Test
    fun `anchor at start of queue — backward exhausted immediately, forward continues (work-stealing at edge)`() {
        val order = QueueFanOut.computeOrder(anchorIndex = 0, size = 5)
        // No backward entries possible; forward should cover 1,2,3,4, then current=0.
        assertEquals(listOf(1, 2, 3, 4, 0), order.map { it.displayIndex })
        assertTrue(order.dropLast(1).all { it.direction == QueueFanOut.Direction.FORWARD })
    }

    @Test
    fun `anchor at end of queue — forward exhausted immediately, backward continues (work-stealing at edge)`() {
        val order = QueueFanOut.computeOrder(anchorIndex = 4, size = 5)
        assertEquals(listOf(3, 2, 1, 0, 4), order.map { it.displayIndex })
        assertTrue(order.dropLast(1).all { it.direction == QueueFanOut.Direction.BACKWARD })
    }

    @Test
    fun `single-track queue emits only the current position`() {
        val order = QueueFanOut.computeOrder(anchorIndex = 0, size = 1)
        assertEquals(listOf(QueueFanOut.Position(0, QueueFanOut.Direction.CURRENT)), order)
    }

    @Test
    fun `empty queue emits nothing`() {
        assertEquals(emptyList<QueueFanOut.Position>(), QueueFanOut.computeOrder(anchorIndex = -1, size = 0))
    }

    @Test
    fun `anchor out of range emits nothing rather than crashing`() {
        assertEquals(emptyList<QueueFanOut.Position>(), QueueFanOut.computeOrder(anchorIndex = 99, size = 5))
        assertEquals(emptyList<QueueFanOut.Position>(), QueueFanOut.computeOrder(anchorIndex = -5, size = 5))
    }

    @Test
    fun `every non-current index in range is emitted exactly once`() {
        val size = 12
        val anchor = 7
        val order = QueueFanOut.computeOrder(anchorIndex = anchor, size = size)
        val indices = order.map { it.displayIndex }
        assertEquals(size, indices.size) // every position 0 until size, no duplicates
        assertEquals((0 until size).toSet(), indices.toSet())
    }

    @Test
    fun `two-track queue — anchor 0 fans to 1 then current`() {
        val order = QueueFanOut.computeOrder(anchorIndex = 0, size = 2)
        assertEquals(
            listOf(
                QueueFanOut.Position(1, QueueFanOut.Direction.FORWARD),
                QueueFanOut.Position(0, QueueFanOut.Direction.CURRENT),
            ),
            order,
        )
    }
}
