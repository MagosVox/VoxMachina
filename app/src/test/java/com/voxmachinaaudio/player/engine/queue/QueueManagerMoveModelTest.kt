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

class QueueManagerMoveModelTest {

    private val names = listOf("a", "b", "c", "d", "e", "f", "g")

    private fun manager(shuffle: ShuffleMode, current: Int) = QueueManager(
        names.map { OneFilePlaybackRequest(id = it.first().code.toLong(), uriString = "file:///$it.flac", displayName = it) },
        shuffleMode = shuffle,
        random = ZeroRandom(),
    ).also { it.jumpTo(current) }

    private fun QueueManager.rows() = displayOrderSnapshot().first.map { it.request.displayName to it.entryId }

    /**
     * TA1: every (from, to) pair of a seven-track queue, shuffle OFF and ON, with the current track at the start, in the
     *   middle and at the end of the list; each result is compared with a plain list on which the row is removed at
     *   `from` and added at `to`, unchanged when the two are equal or either is the current row. Asserts the rows with
     *   their entry ids, the current entry, and the next and previous track.
     * TA2: dragging a row puts it where it was dropped, the playing song goes on, and no song is lost or doubled.
     * TA3: queue.Q10 and the sub-charter's queue-owned permutation: a move changes order only.
     */
    @Test
    fun `every move equals remove then add on a plain list`() {
        for (shuffle in ShuffleMode.values()) for (current in listOf(0, 3, 6)) {
            val start = manager(shuffle, current)
            for (from in names.indices) for (to in names.indices) {
                val queue = manager(shuffle, current)
                val model = start.rows().toMutableList()
                val playing = model[start.displayOrderSnapshot().second]
                val anchor = model.indexOf(playing)
                if (from != to && from != anchor && to != anchor) model.add(to, model.removeAt(from))

                queue.moveDisplayEntry(from, to)

                val label = "$shuffle current=$current $from->$to"
                assertEquals(label, model, queue.rows())
                assertEquals(label, playing.second, queue.currentEntryId())
                val at = model.indexOf(playing)
                assertEquals(label, at, queue.displayOrderSnapshot().second)
                assertEquals(label, model.getOrNull(at + 1)?.first, queue.nextTrack()?.displayName)
                assertEquals(label, model.getOrNull(at - 1)?.first, queue.previousTrack()?.displayName)
            }
        }
    }
}
