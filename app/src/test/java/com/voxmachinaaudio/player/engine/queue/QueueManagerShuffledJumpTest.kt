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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Test

class QueueManagerShuffledJumpTest {

    private fun track(name: String) = OneFilePlaybackRequest(
        id = name.first().code.toLong(), uriString = "file:///$name.flac", displayName = name, durationMs = 1_000L,
    )

    private fun QueueManager.playOrder() =
        displayOrderSnapshot().first.map { it.request.displayName to it.entryId }

    /**
     * TA1: six tracks, shuffle ON with every draw 0 (by hand: a c d e f b), then a jump to raw index 3; asserts the
     *   play order with its entry ids is unchanged, the pointer is on that entry, and next and previous are its
     *   neighbours in the shuffled order.
     * TA2: moving to a song of a shuffled queue leaves the rest of the queue where the listener saw it.
     * TA3: preserves the sub-charter's queue-owned shuffle permutation (Law Q8): a jump moves the pointer only.
     */
    @Test
    fun `a jump in a shuffled queue keeps the order and the entry ids`() {
        val queue = QueueManager(
            listOf("a", "b", "c", "d", "e", "f").map(::track),
            shuffleMode = ShuffleMode.ON,
            random = ZeroRandom(),
        )
        val order = listOf("a" to 0L, "c" to 2L, "d" to 3L, "e" to 4L, "f" to 5L, "b" to 1L)
        assertEquals(order, queue.playOrder())

        queue.jumpTo(3)

        assertEquals(order, queue.playOrder())
        assertEquals(3L, queue.currentEntryId())
        assertEquals(2, queue.displayOrderSnapshot().second)
        assertEquals("e", queue.nextTrack()?.displayName)
        assertEquals("c", queue.previousTrack()?.displayName)
    }
}
