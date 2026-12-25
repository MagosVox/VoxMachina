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
import java.lang.reflect.Modifier
import kotlin.random.Random

/**
 * The next-entry id the queue publishes, for a reader that may not take the queue's lock, equals [QueueManager.trueNextEntryId]
 * after every change. Every public method is named here as a change or a read, so a new one cannot be added unexamined.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
class QueuePublishedNextEntryTest {

    private fun track(n: Int) = OneFilePlaybackRequest(id = n.toLong(), uriString = "content://song/$n", displayName = "song $n")

    private val changes: Map<String, (QueueManager, Random) -> Unit> = mapOf(
        "advance" to { q, _ -> q.advance() },
        "retreat" to { q, _ -> q.retreat() },
        "jumpTo" to { q, r -> q.jumpTo(r.nextInt(6)) },
        "resumeAt" to { q, r -> q.resumeAt(r.nextInt(6)) },
        "loadTracks" to { q, r -> q.loadTracks(List(r.nextInt(5)) { track(it) }, r.nextInt(3)) },
        "setRepeatMode" to { q, r -> q.setRepeatMode(RepeatMode.entries[r.nextInt(RepeatMode.entries.size)]) },
        "setShuffleMode" to { q, r -> q.setShuffleMode(ShuffleMode.entries[r.nextInt(ShuffleMode.entries.size)]) },
        "addTrack" to { q, r -> q.addTrack(track(r.nextInt(100))) },
        "insertAfterCurrent" to { q, r -> q.insertAfterCurrent(List(1 + r.nextInt(2)) { track(r.nextInt(100)) }) },
        "removeTrack" to { q, r -> q.removeTrack(r.nextInt(6)) },
        "moveDisplayEntry" to { q, r -> q.moveDisplayEntry(r.nextInt(q.snapshot().tracks.size + 1).coerceAtMost(maxOf(0, q.snapshot().tracks.size - 1)), r.nextInt(maxOf(1, q.snapshot().tracks.size))) },
        "advanceTo" to { q, r -> q.snapshot().tracks.let { if (it.isNotEmpty()) q.advanceTo(it[r.nextInt(it.size)]) } },
        "advanceIfNext" to { q, r ->
            val from = q.currentEntryId()
            val to = if (r.nextBoolean()) q.trueNextEntryId() else q.displayOrderSnapshot().first.firstOrNull()?.entryId
            if (from != null && to != null) q.advanceIfNext(from, to)
        },
        "advanceToEntryId" to { q, r -> q.displayOrderSnapshot().first.let { if (it.isNotEmpty()) q.advanceToEntryId(it[r.nextInt(it.size)].entryId) } },
    )

    private val reads = setOf(
        "currentTrack", "getShuffleMode", "nextTrack", "currentEntryId", "nextEntryId", "trueNextEntryId", "previousTrack",
        "peekTrack", "indexOfTrack", "rawIndexOfEntryId", "snapshot", "displayOrderSnapshot", "displayWindow", "pointerViewAt",
        "trackOfEntryId", "getPublishedNextEntryId",
    )

    private fun check(q: QueueManager, after: String) {
        val next = if (q.snapshot().repeatMode == RepeatMode.ONE) null else q.trueNextEntryId()
        assertEquals("published next after $after", next, q.publishedNextEntryId)
    }

    /**
     * TA1: the public methods of QueueManager are exactly the changes and reads listed here.
     * TA2: none directly: a new way of editing the queue that forgets to publish would let a removed or replaced song be heard.
     * TA3: local contract: every change publishes the next entry.
     */
    @Test
    fun `every public method of the queue is known to this test`() {
        val declared = QueueManager::class.java.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.name }
            .filterNot { it.contains('$') }
            .toSortedSet()
        assertEquals((changes.keys + reads).toSortedSet(), declared)
    }

    /**
     * TA1: from a new queue, and after each of 4,000 seeded random changes (every method, shuffle and repeat included, down to an
     *   empty queue), the published id equals trueNextEntryId, and is null under repeat-one.
     * TA2: whatever the listener does to the queue, the song that joins on is the one the queue shows as next.
     * TA3: local contract: the queue publishes at the end of every change it makes.
     */
    @Test
    fun `the published next entry is true after every change`() {
        val names = changes.keys.sorted()
        for (seed in 0 until 20) {
            val random = Random(seed)
            val shuffle = if (seed % 2 == 0) ShuffleMode.OFF else ShuffleMode.ON
            val q = QueueManager(List(seed % 5) { track(it) }, shuffleMode = shuffle, random = Random(seed))
            check(q, "construction, seed $seed")
            repeat(200) { step ->
                // loadTracks is drawn as often as the rest: it refills a queue that removals have emptied.
                val name = names[random.nextInt(names.size)]
                changes.getValue(name)(q, random)
                check(q, "$name (seed $seed step $step)")
            }
        }
    }
}
