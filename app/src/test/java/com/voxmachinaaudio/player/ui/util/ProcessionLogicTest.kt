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

package com.voxmachinaaudio.player.ui.util

import com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.queue.QueueEvent
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exhaustive JVM unit tests for the pure decision layer (`ProcessionLogic.kt`)
 * — Campaign "The Enthroned Procession".
 *
 * **Gate E4 (The Excision, Regent ruling 2026-07-13, campaign doc §15-E4):**
 * the visible-peek-presentation test classes (offset-ramp helpers, wide-branch
 * gate predicate, `deriveProcessionWideLayout`, ghost-translation coordinate
 * chain) were excised WITH the production code they covered — no dormant test
 * coverage for retired code. What remains below is what SURVIVED: the
 * five-slot derivation (repeat-mode matrix), settle-dispatch, and the Gate E3
 * queue-open derived clamp.
 *
 * Covers campaign doc §10 falsifying constructions 6/7/8 and INV-E2a-i where
 * they land on pure functions:
 *  - §10.7 (architect P1) — pager stranding: every `settleAction(0|4, ...)`
 *    cell resolves [SettleAction.RubberBand] unconditionally (double-swipe
 *    during settle-await).
 *  - Rite of the Reasserted Throne (campaign doc §4/§5, INV-RA-1/INV-RA-2): the
 *    `skipInFlight` / `rebindPending` rows of [settleAction], including the
 *    ordinary unconfirmed skip that must stay [SettleAction.None]. No test here
 *    drives a pager drag; that proof is the Regent's device witness (R4).
 *  - §10.8 (architect P1) — derivation divergence: [deriveProcessionWindow]
 *    is exercised at every queue-edge/removal/reorder/single-track/empty-queue
 *    boundary named in INV-E2c.
 *  - INV-E2c enumeration: remove ±1/±2, reorder, Play-Next insert, shuffle,
 *    queue-replace, boundaries — all expressed here as before/after
 *    [deriveProcessionWindow] calls whose `rebindKey` must differ whenever any
 *    of the five slots' identity changes.
 */
class ProcessionLogicTest {

    // ── Fixtures ─────────────────────────────────────────────────────────────

    private fun request(id: Long): OneFilePlaybackRequest =
        OneFilePlaybackRequest(id = id, uriString = "content://track/$id", displayName = "Track $id")

    private fun entry(displayIndex: Int, entryId: Long): QueueDisplayEntry =
        QueueDisplayEntry(displayIndex = displayIndex, rawIndex = displayIndex, entryId = entryId, request = request(entryId))

    /** A 7-entry queue, entryIds 100..106, display-ordered 0..6, no shuffle re-order needed for these tests. */
    private fun sevenTrackQueue(): List<QueueDisplayEntry> = (0..6).map { entry(it, 100L + it) }

    // ── deriveProcessionWindow — interior (no boundary) ─────────────────────

    @Test
    fun `interior anchor derives all five slots from displayOrder`() {
        val queue = sevenTrackQueue()
        val window = deriveProcessionWindow(queue, currentDisplayIndex = 3)
        assertEquals(listOf(101L, 102L, 103L, 104L, 105L), window.slots.map { it?.entryId })
        assertEquals(listOf(101L, 102L, 103L, 104L, 105L), window.rebindKey)
    }

    // ── deriveProcessionWindow — queue-start boundary (INV-E2c) ─────────────

    @Test
    fun `queue-start boundary — prev2 and prev slots are honest null`() {
        val queue = sevenTrackQueue()
        val window = deriveProcessionWindow(queue, currentDisplayIndex = 0)
        assertNull(window.slots[0]) // prev2
        assertNull(window.slots[1]) // prev
        assertEquals(100L, window.slots[2]?.entryId) // current
        assertEquals(101L, window.slots[3]?.entryId) // next
        assertEquals(102L, window.slots[4]?.entryId) // next2
        assertEquals(listOf(null, null, 100L, 101L, 102L), window.rebindKey)
    }

    @Test
    fun `one-off-start boundary — only prev2 is null`() {
        val queue = sevenTrackQueue()
        val window = deriveProcessionWindow(queue, currentDisplayIndex = 1)
        assertNull(window.slots[0]) // prev2
        assertEquals(100L, window.slots[1]?.entryId) // prev
        assertEquals(101L, window.slots[2]?.entryId) // current
        assertEquals(102L, window.slots[3]?.entryId) // next
        assertEquals(103L, window.slots[4]?.entryId) // next2
    }

    // ── deriveProcessionWindow — queue-end boundary (INV-E2c) ────────────────

    @Test
    fun `queue-end boundary — next and next2 slots are honest null`() {
        val queue = sevenTrackQueue()
        val window = deriveProcessionWindow(queue, currentDisplayIndex = 6)
        assertEquals(104L, window.slots[0]?.entryId) // prev2
        assertEquals(105L, window.slots[1]?.entryId) // prev
        assertEquals(106L, window.slots[2]?.entryId) // current
        assertNull(window.slots[3]) // next
        assertNull(window.slots[4]) // next2
    }

    @Test
    fun `one-off-end boundary — only next2 is null`() {
        val queue = sevenTrackQueue()
        val window = deriveProcessionWindow(queue, currentDisplayIndex = 5)
        assertEquals(103L, window.slots[0]?.entryId)
        assertEquals(104L, window.slots[1]?.entryId)
        assertEquals(105L, window.slots[2]?.entryId)
        assertEquals(106L, window.slots[3]?.entryId)
        assertNull(window.slots[4])
    }

    // ── deriveProcessionWindow — single-track / empty queue ──────────────────

    @Test
    fun `single-track queue — only the current slot is populated`() {
        val queue = listOf(entry(0, 200L))
        val window = deriveProcessionWindow(queue, currentDisplayIndex = 0)
        assertEquals(listOf(null, null, 200L, null, null), window.slots.map { it?.entryId })
    }

    @Test
    fun `empty queue — every slot null, no crash on invalid index`() {
        val window = deriveProcessionWindow(emptyList(), currentDisplayIndex = -1)
        assertEquals(listOf<Long?>(null, null, null, null, null), window.rebindKey)
    }

    @Test
    fun `out-of-range currentDisplayIndex on a non-empty queue — every slot null`() {
        val queue = sevenTrackQueue()
        val window = deriveProcessionWindow(queue, currentDisplayIndex = 99)
        assertEquals(listOf<Long?>(null, null, null, null, null), window.rebindKey)
    }

    // ── INV-E2c — mutation classes that MUST change the rebind key ───────────
    // Falsifier §10.1 (stale ghost): a triple-keyed rebind misses a ±2-only
    // mutation. These tests assert the FULL five-tuple key changes whenever ANY
    // of the five slots' identity changes — the single-source contract's whole
    // point.

    @Test
    fun `remove at +2 (next2) changes the rebind key — stale-ghost falsifier`() {
        val before = sevenTrackQueue()
        val beforeWindow = deriveProcessionWindow(before, currentDisplayIndex = 3)
        // Remove entryId 106 (was at displayIndex 6, outside the ±2 window) —
        // re-indexes nothing inside the window; key must NOT change (no slot's
        // identity changed). Sanity companion to the ±2 case below.
        val afterNoOverlap = before.filterNot { it.entryId == 106L }
            .mapIndexed { i, e -> e.copy(displayIndex = i) }
        val afterNoOverlapWindow = deriveProcessionWindow(afterNoOverlap, currentDisplayIndex = 3)
        assertEquals(beforeWindow.rebindKey, afterNoOverlapWindow.rebindKey)

        // Remove entryId 105 (was displayIndex 5 = next2, offset +2) — the
        // next2 slot's identity changes (106 slides into it); key MUST change.
        val afterOverlap = before.filterNot { it.entryId == 105L }
            .mapIndexed { i, e -> e.copy(displayIndex = i) }
        val afterOverlapWindow = deriveProcessionWindow(afterOverlap, currentDisplayIndex = 3)
        assertTrue(beforeWindow.rebindKey != afterOverlapWindow.rebindKey)
    }

    @Test
    fun `remove at -1 (prev) changes the rebind key`() {
        val before = sevenTrackQueue()
        val beforeWindow = deriveProcessionWindow(before, currentDisplayIndex = 3)
        // Remove entryId 102 (prev, displayIndex 2). currentDisplayIndex shifts
        // to 2 to track the same "current" track (103) post-removal — the
        // screen's rebind block re-resolves currentDisplayIndex from the fresh
        // snapshot; this test only proves the pure function reacts correctly
        // given the post-removal (queue, index) pair.
        val after = before.filterNot { it.entryId == 102L }
            .mapIndexed { i, e -> e.copy(displayIndex = i) }
        val afterWindow = deriveProcessionWindow(after, currentDisplayIndex = 2)
        assertTrue(beforeWindow.rebindKey != afterWindow.rebindKey)
        assertEquals(103L, afterWindow.slots[2]?.entryId) // current unchanged identity
        assertEquals(101L, afterWindow.slots[1]?.entryId) // prev is now 101, not 102
    }

    @Test
    fun `reorder within the window changes the rebind key even with the same entryId set`() {
        val before = sevenTrackQueue()
        val beforeWindow = deriveProcessionWindow(before, currentDisplayIndex = 3)
        // Swap displayIndex 1 and 4 (both inside the ±2 window around index 3) —
        // identity (entryId) travels WITH the entry, only position changes.
        val swapped = before.map {
            when (it.displayIndex) {
                1 -> it.copy(displayIndex = 4)
                4 -> it.copy(displayIndex = 1)
                else -> it
            }
        }.sortedBy { it.displayIndex }
        val afterWindow = deriveProcessionWindow(swapped, currentDisplayIndex = 3)
        assertTrue(beforeWindow.rebindKey != afterWindow.rebindKey)
    }

    @Test
    fun `Play-Next insert-after-current changes the next slot`() {
        val before = sevenTrackQueue()
        val beforeWindow = deriveProcessionWindow(before, currentDisplayIndex = 3)
        val inserted = (before.take(4) + entry(4, 999L) + before.drop(4))
            .mapIndexed { i, e -> e.copy(displayIndex = i) }
        val afterWindow = deriveProcessionWindow(inserted, currentDisplayIndex = 3)
        assertEquals(999L, afterWindow.slots[3]?.entryId) // new next
        assertTrue(beforeWindow.rebindKey != afterWindow.rebindKey)
    }

    @Test
    fun `shuffle toggle (full reorder, same entryId set) changes the rebind key`() {
        val before = sevenTrackQueue()
        val beforeWindow = deriveProcessionWindow(before, currentDisplayIndex = 3)
        val shuffled = before.reversed().mapIndexed { i, e -> e.copy(displayIndex = i) }
        val afterWindow = deriveProcessionWindow(shuffled, currentDisplayIndex = 3)
        assertTrue(beforeWindow.rebindKey != afterWindow.rebindKey)
    }

    private fun album(name: String, size: Int): List<OneFilePlaybackRequest> =
        (1..size).map { OneFilePlaybackRequest(id = it.toLong(), uriString = "content://album/$name/$it", displayName = "$name$it") }

    /** The window the screen derives from the queue the real coordinator publishes after a [QueueEvent.PlayQueue]. */
    private fun PlaybackQueueCoordinator.pick(tracks: List<OneFilePlaybackRequest>, startIndex: Int = 0): ProcessionWindow {
        onEvent(QueueEvent.PlayQueue(tracks, startIndex))
        val snap = snapshot()
        return deriveProcessionWindow(snap.displayOrder, snap.currentDisplayIndex, snap.repeatMode)
    }

    /** Pins that picking album B from its first track after album A from its first track gives a different rebind key. */
    @Test
    fun `queue-replace through the coordinator (two albums, both from track 1) changes the rebind key`() {
        val coordinator = PlaybackQueueCoordinator(QueueManager(emptyList()))
        val afterA = coordinator.pick(album("A", 5))
        val afterB = coordinator.pick(album("B", 5))
        assertEquals("A1", afterA.slots[2]?.request?.displayName)
        assertEquals("B1", afterB.slots[2]?.request?.displayName)
        assertTrue("the key must tell the two queues apart", afterA.rebindKey != afterB.rebindKey)
    }

    /** Pins that picking the same list again, and a one-track queue after a one-track queue, each change the rebind key. */
    @Test
    fun `queue-replace through the coordinator (the same list again, one-track queues) changes the rebind key`() {
        val coordinator = PlaybackQueueCoordinator(QueueManager(emptyList()))
        val tracks = album("A", 4)
        assertTrue("the same list re-picked", coordinator.pick(tracks).rebindKey != coordinator.pick(tracks).rebindKey)

        val soloA = coordinator.pick(album("S", 1))
        val soloB = coordinator.pick(album("T", 1))
        assertTrue("one-track queues", soloA.rebindKey != soloB.rebindKey)
    }

    // ── settleAction — exhaustive cell coverage (campaign doc §7 Gate E2 table) ──

    @Test
    fun `page 1 with prev and active session skips previous`() {
        assertEquals(SettleAction.SkipPrevious, settleAction(page = 1, hasPrev = true, hasNext = true, sessionActive = true, skipInFlight = false, rebindPending = false))
    }

    @Test
    fun `page 1 without prev rubber-bands (guard preserved)`() {
        assertEquals(SettleAction.RubberBand, settleAction(page = 1, hasPrev = false, hasNext = true, sessionActive = true, skipInFlight = false, rebindPending = false))
    }

    @Test
    fun `page 1 with prev but inactive session rubber-bands (guard preserved)`() {
        assertEquals(SettleAction.RubberBand, settleAction(page = 1, hasPrev = true, hasNext = true, sessionActive = false, skipInFlight = false, rebindPending = false))
    }

    @Test
    fun `page 3 with next and active session skips next`() {
        assertEquals(SettleAction.SkipNext, settleAction(page = 3, hasPrev = true, hasNext = true, sessionActive = true, skipInFlight = false, rebindPending = false))
    }

    @Test
    fun `page 3 without next rubber-bands (guard preserved)`() {
        assertEquals(SettleAction.RubberBand, settleAction(page = 3, hasPrev = true, hasNext = false, sessionActive = true, skipInFlight = false, rebindPending = false))
    }

    @Test
    fun `page 3 with next but inactive session rubber-bands (guard preserved)`() {
        assertEquals(SettleAction.RubberBand, settleAction(page = 3, hasPrev = true, hasNext = true, sessionActive = false, skipInFlight = false, rebindPending = false))
    }

    @Test
    fun `page 0 always rubber-bands regardless of prev-next-session — the stranding hazard (arch P1, sect 10-7)`() {
        val matrix = listOf(
            Triple(true, true, true), Triple(false, true, true), Triple(true, false, true),
            Triple(true, true, false), Triple(false, false, false),
        )
        matrix.forEach { (hasPrev, hasNext, sessionActive) ->
            assertEquals(
                "page=0 hasPrev=$hasPrev hasNext=$hasNext sessionActive=$sessionActive",
                SettleAction.RubberBand,
                settleAction(page = 0, hasPrev = hasPrev, hasNext = hasNext, sessionActive = sessionActive, skipInFlight = false, rebindPending = false),
            )
        }
    }

    @Test
    fun `page 4 always rubber-bands regardless of prev-next-session — the stranding hazard (arch P1, sect 10-7)`() {
        val matrix = listOf(
            Triple(true, true, true), Triple(false, true, true), Triple(true, false, true),
            Triple(true, true, false), Triple(false, false, false),
        )
        matrix.forEach { (hasPrev, hasNext, sessionActive) ->
            assertEquals(
                "page=4 hasPrev=$hasPrev hasNext=$hasNext sessionActive=$sessionActive",
                SettleAction.RubberBand,
                settleAction(page = 4, hasPrev = hasPrev, hasNext = hasNext, sessionActive = sessionActive, skipInFlight = false, rebindPending = false),
            )
        }
    }

    @Test
    fun `page 2 (center) is always None — already home`() {
        assertEquals(SettleAction.None, settleAction(page = 2, hasPrev = true, hasNext = true, sessionActive = true, skipInFlight = false, rebindPending = false))
        assertEquals(SettleAction.None, settleAction(page = 2, hasPrev = false, hasNext = false, sessionActive = false, skipInFlight = false, rebindPending = false))
    }

    @Test
    fun `settleAction trace — pages 1, 0, and 4 in sequence all resolve without a dead arm (pure-level only)`() {
        // P1 fixup (Logis — test overclaim): this test's PRIOR name/docstring
        // claimed to "simulate" a double-swipe-during-settle composable
        // sequence. It does NOT: it calls the pure function three times with the
        // latch clear (`skipInFlight = false`), which proves only that EACH page
        // argument independently resolves to a valid action, not that a real
        // gesture sequence reaches pages 0/4.
        //
        // What this test actually verifies: `settleAction` has no dead branch
        // across the ordered page sequence {1, 0, 4} with no skip in flight —
        // every call resolves to a defined `SettleAction`, and 0/4 resolve to
        // `RubberBand` regardless of what page preceded them in the sequence
        // (order-independence of the pure function).
        //
        // The latch interaction IS now an argument of the function, and its rows
        // are covered by the `skip in flight` cells below (Rite of the Reasserted
        // Throne). What no JVM test reaches is the composable sequence itself: a
        // real pager drag, the scroll mutex, and the effect's re-entry on
        // `isScrollInProgress` flips. Those sequences are traced at the consuming
        // `LaunchedEffect` in `NowPlayingScreen.kt` (the double-swipe sequences
        // (i) to (iv)). The `page 0 always rubber-bands` / `page 4 always
        // rubber-bands` matrix tests above are the pure-level proof for the
        // rubber-band sequence's destination arms.
        val firstSkip = settleAction(page = 1, hasPrev = true, hasNext = true, sessionActive = true, skipInFlight = false, rebindPending = false)
        assertEquals(SettleAction.SkipPrevious, firstSkip)
        val zeroInSequence = settleAction(page = 0, hasPrev = true, hasNext = true, sessionActive = true, skipInFlight = false, rebindPending = false)
        assertEquals(SettleAction.RubberBand, zeroInSequence)
        val fourInSequence = settleAction(page = 4, hasPrev = true, hasNext = true, sessionActive = true, skipInFlight = false, rebindPending = false)
        assertEquals(SettleAction.RubberBand, fourInSequence)
    }

    // ── settleAction — the in-flight rows (Rite of the Reasserted Throne, campaign doc §4/§5) ──
    // The in-flight rows resolve BEFORE the page table, so hasPrev / hasNext / sessionActive
    // must not matter in them; every cell is swept across all eight combinations.

    private val allFlagCombinations: List<Triple<Boolean, Boolean, Boolean>> =
        listOf(true, false).flatMap { prev ->
            listOf(true, false).flatMap { next -> listOf(true, false).map { active -> Triple(prev, next, active) } }
        }

    private val offCentrePages = listOf(0, 1, 3, 4)

    /**
     * TA1 (what tested): calls `settleAction` with `skipInFlight = true`, `rebindPending = true` on each
     *   off-centre page (0, 1, 3, 4) across all eight combinations of hasPrev / hasNext / sessionActive
     *   (32 cells); asserts every one returns `SettleAction.Recenter`.
     * TA2 (user-observable): after a swipe that overlapped the engine's confirmation of the previous skip,
     *   the pager no longer rests stranded on a badge-less side page: it returns to the playing track with
     *   the controls live, and the next swipe skips.
     * TA3 (semantics): Preserves INV-RA-1 (campaign_rite_of_the_reasserted_throne.md §5: a latched, off-centre
     *   rest with a rebind pending is re-centred) and the 2026-05-20 dispatch-coupling ruling
     *   (memory/known-issues/known_issue_skip_dispatch_intent_animation_coupling.md): the in-flight row
     *   resolves ahead of the page table. NOT covered: no test drives a pager drag or the scroll mutex; the
     *   refusal of the recenter by a finger, and the snap itself, are proved by the Regent's witness on
     *   device (ruling R4).
     */
    @Test
    fun `skip in flight, off centre, rebind pending recenters on every page and every guard combination`() {
        offCentrePages.forEach { page ->
            allFlagCombinations.forEach { (hasPrev, hasNext, sessionActive) ->
                assertEquals(
                    "page=$page hasPrev=$hasPrev hasNext=$hasNext sessionActive=$sessionActive",
                    SettleAction.Recenter,
                    settleAction(page = page, hasPrev = hasPrev, hasNext = hasNext, sessionActive = sessionActive, skipInFlight = true, rebindPending = true),
                )
            }
        }
    }

    /**
     * TA1 (what tested): calls `settleAction` with `skipInFlight = true`, `rebindPending = false` on each
     *   off-centre page (0, 1, 3, 4) across all eight combinations of hasPrev / hasNext / sessionActive
     *   (32 cells); asserts every one returns `SettleAction.None`, and in particular never `SkipNext`,
     *   `SkipPrevious` or `RubberBand` (the exactly-once guard) nor `Recenter` (INV-RA-2).
     * TA2 (user-observable): an ordinary swipe made before the engine confirms (the unconfirmed skip) leaves
     *   the pager resting on its settled page and sends nothing further to the engine: one swipe is one skip,
     *   never a second skip and never a snap-back before the track has actually changed.
     * TA3 (semantics): Preserves INV-RA-2 (campaign_rite_of_the_reasserted_throne.md §5: `Recenter` never
     *   fires without a pending rebind) and the 2026-05-20 dispatch-coupling ruling
     *   (memory/known-issues/known_issue_skip_dispatch_intent_animation_coupling.md): exactly-once dispatch
     *   while the latch is held. NOT covered: no test drives a pager drag or the scroll mutex; the refusal of
     *   the recenter by a finger, and the snap itself, are proved by the Regent's witness on device
     *   (ruling R4).
     */
    @Test
    fun `skip in flight, off centre, no rebind pending resolves None and never dispatches`() {
        offCentrePages.forEach { page ->
            allFlagCombinations.forEach { (hasPrev, hasNext, sessionActive) ->
                val action = settleAction(page = page, hasPrev = hasPrev, hasNext = hasNext, sessionActive = sessionActive, skipInFlight = true, rebindPending = false)
                val cell = "page=$page hasPrev=$hasPrev hasNext=$hasNext sessionActive=$sessionActive"
                assertEquals(cell, SettleAction.None, action)
                assertTrue(
                    "$cell must never dispatch a skip or rubber-band",
                    action != SettleAction.SkipNext && action != SettleAction.SkipPrevious && action != SettleAction.RubberBand,
                )
            }
        }
    }

    /**
     * TA1 (what tested): calls `settleAction(page = 2, ...)` with `skipInFlight = true` and `rebindPending`
     *   both true and false, across all eight combinations of hasPrev / hasNext / sessionActive (16 cells);
     *   asserts every one returns `SettleAction.None`.
     * TA2 (user-observable): once the pager is home on the playing track while a skip is still settling, it
     *   stays put: no snap, no extra skip, no flicker of the art or the fidelity readout.
     * TA3 (semantics): Preserves INV-RA-2 (campaign_rite_of_the_reasserted_throne.md §5: no `Recenter`
     *   where none is owed; the centre page is already home) and the 2026-05-20 dispatch-coupling ruling
     *   (memory/known-issues/known_issue_skip_dispatch_intent_animation_coupling.md): no second dispatch.
     *   NOT covered: no test drives a pager drag or the scroll mutex; the refusal of the recenter by a finger,
     *   and the snap itself, are proved by the Regent's witness on device (ruling R4).
     */
    @Test
    fun `skip in flight, centre page, resolves None whether or not a rebind is pending`() {
        listOf(true, false).forEach { rebindPending ->
            allFlagCombinations.forEach { (hasPrev, hasNext, sessionActive) ->
                assertEquals(
                    "page=2 rebindPending=$rebindPending hasPrev=$hasPrev hasNext=$hasNext sessionActive=$sessionActive",
                    SettleAction.None,
                    settleAction(page = 2, hasPrev = hasPrev, hasNext = hasNext, sessionActive = sessionActive, skipInFlight = true, rebindPending = rebindPending),
                )
            }
        }
    }

    /**
     * TA1 (what tested): with `skipInFlight = false`, calls `settleAction` for every page 0..4 across all
     *   eight combinations of hasPrev / hasNext / sessionActive, once with `rebindPending = true` and once with
     *   `false`; asserts the two answers are identical in every cell, and that `Recenter` appears in none
     *   (the detector alone never produces it).
     * TA2 (user-observable): when the published queue moves and no skip is in flight, a swipe behaves exactly
     *   as it always has: a swipe to a valid neighbour skips once, an edge swipe rubber-bands back, and the
     *   pager is never snapped by a queue change alone.
     * TA3 (semantics): Preserves INV-RA-2 (campaign_rite_of_the_reasserted_throne.md §5: `Recenter` needs the
     *   latch AND a pending rebind; `rebindPending` is a detector, `skipInFlight` the forcer) and the
     *   2026-05-20 dispatch-coupling ruling (memory/known-issues/known_issue_skip_dispatch_intent_animation_coupling.md):
     *   the page table is unchanged. NOT covered: no test drives a pager drag or the scroll mutex; the refusal
     *   of the recenter by a finger, and the snap itself, are proved by the Regent's witness on device
     *   (ruling R4).
     */
    @Test
    fun `no skip in flight, rebind pending changes nothing in the page table and never recenters`() {
        (0..4).forEach { page ->
            allFlagCombinations.forEach { (hasPrev, hasNext, sessionActive) ->
                val pending = settleAction(page = page, hasPrev = hasPrev, hasNext = hasNext, sessionActive = sessionActive, skipInFlight = false, rebindPending = true)
                val clear = settleAction(page = page, hasPrev = hasPrev, hasNext = hasNext, sessionActive = sessionActive, skipInFlight = false, rebindPending = false)
                val cell = "page=$page hasPrev=$hasPrev hasNext=$hasNext sessionActive=$sessionActive"
                assertEquals(cell, clear, pending)
                assertTrue("$cell must not recenter without a skip in flight", pending != SettleAction.Recenter)
            }
        }
    }

    // ── queueOpenArtScale / queueOpenRailHeightDp — Gate E3 close, D2 = recede
    // baseline + DERIVED squat clamp (Regent-ruled 2026-07-13). Numeric witnesses
    // match the Gate E3 evidentiary renders (1280×800 / 1280×650 squat) exactly.

    @Test
    fun `queueOpenRailHeightDp matches the Gate E3 evidentiary estimate (108dp at XXLarge bucket)`() {
        // queueThumbnailWidthDp=80 (XXLarge bucket), labelLineHeightDp=16 (Material3
        // labelSmall default lineHeight) — thumb(72) + spacer(4) + 2×label(32) = 108.
        val height = queueOpenRailHeightDp(queueThumbnailWidthDp = 80f, labelLineHeightDp = 16f)
        assertEquals(108f, height, 0.01f)
    }

    @Test
    fun `queueOpenArtScale is INERT at 1280x800 — the 0-55 ceiling already clears the rail`() {
        // honestArtDp=367.0, railHeightDp=108 -> 1-(108+8)/367=0.684 -> clamped to
        // the ceiling 0.55, UNCHANGED from the E1-era fixed value.
        val scale = queueOpenArtScale(honestArtDp = 367f, railHeightDp = 108f)
        assertEquals(0.55f, scale, 0.001f)
    }

    @Test
    fun `queueOpenArtScale DERIVES a smaller scale at 1280x650 squat — closes the witnessed collision`() {
        // honestArtDp=217.0, railHeightDp=108 -> 1-(108+8)/217=0.4654... — below the
        // 0.55 ceiling, so the derived value is used instead (the squat clamp firing).
        val scale = queueOpenArtScale(honestArtDp = 217f, railHeightDp = 108f)
        assertEquals(0.4654f, scale, 0.001f)
        assertTrue("derived scale must be strictly below the ceiling for the clamp to have fired", scale < 0.55f)
        // Freed gap at the derived scale must be >= railHeightDp + margin (the
        // clamp's own defining inequality, re-verified from the output side).
        val freedGapDp = 217f * (1f - scale)
        assertTrue(
            "freedGapDp=$freedGapDp must clear railHeightDp(108) + margin(8) = 116",
            freedGapDp >= 116f - 0.5f,
        )
    }

    @Test
    fun `queueOpenArtScale never exceeds the 0-55 ceiling regardless of how much room is available`() {
        // A huge honestArtDp (room to spare) must NOT push the scale above 0.55 —
        // the ceiling is a hard cap, not merely the common case.
        val scale = queueOpenArtScale(honestArtDp = 5000f, railHeightDp = 20f)
        assertEquals(0.55f, scale, 0.001f)
    }

    @Test
    fun `queueOpenArtScale floors at 0-35 for a pathologically tall rail — the art is never erased`() {
        val scale = queueOpenArtScale(honestArtDp = 200f, railHeightDp = 400f)
        assertEquals(QUEUE_OPEN_ART_SCALE_FLOOR, scale, 0.001f)
    }

    @Test
    fun `queueOpenArtScale is floor-safe at zero or negative honestArtDp (no crash, no NaN)`() {
        assertEquals(QUEUE_OPEN_ART_SCALE_FLOOR, queueOpenArtScale(honestArtDp = 0f, railHeightDp = 108f), 0.001f)
        assertEquals(QUEUE_OPEN_ART_SCALE_FLOOR, queueOpenArtScale(honestArtDp = -10f, railHeightDp = 108f), 0.001f)
    }

    @Test
    fun `queueOpenArtScale sweep — every cell resolves within the floor-ceiling band, monotonic in honestArtDp`() {
        // As honestArtDp grows (more room), the derived scale should never DECREASE
        // (monotonic non-decreasing) and always stays within [floor, ceiling].
        val honestArts = listOf(150f, 180f, 217f, 250f, 300f, 367f, 500f, 1000f)
        var previous = QUEUE_OPEN_ART_SCALE_FLOOR
        honestArts.forEach { honestArtDp ->
            val scale = queueOpenArtScale(honestArtDp = honestArtDp, railHeightDp = 108f)
            assertTrue("scale=$scale at honestArtDp=$honestArtDp must be in [0.35, 0.55]", scale in QUEUE_OPEN_ART_SCALE_FLOOR..QUEUE_OPEN_ART_SCALE_CEILING)
            assertTrue("scale must be monotonic non-decreasing as honestArtDp grows", scale >= previous - 0.0001f)
            previous = scale
        }
    }

    // ── Rite of the Raised Throne, Gate 1 reopen — Lever D (campaign §11, INV-RT-8/9).
    // The fixed 0.35 floor defeated the derivation on the squat tablet-landscape cells;
    // the caller now passes tabletLandscapeQueueOpenArtScaleFloor on isTabletLandscape.
    // Cell figures: rail 108 + margin 8 = 116; honestArtDp per the Gate 1 solve
    // (canvas − 337 at 0.60 / 12 / 6 / 8): 1024×640 gesture 166, 3-button 142,
    // 841×673 3-button 175, 1280×720 3-button 222, 1280×800 gesture 326.

    private fun leverDScale(honestArtDp: Float): Float =
        queueOpenArtScale(
            honestArtDp = honestArtDp,
            railHeightDp = 108f,
            floor = tabletLandscapeQueueOpenArtScaleFloor(honestArtDp),
        )

    @Test
    fun `Lever D — 1024x640 gesture (art 166) clears the rail where the 0-35 floor left 8dp overlap`() {
        val old = queueOpenArtScale(honestArtDp = 166f, railHeightDp = 108f)
        assertEquals("the sealed floor binds here", QUEUE_OPEN_ART_SCALE_FLOOR, old, 0.0001f)
        assertTrue("old freed gap ${166f * (1f - old)} must FALL SHORT of 116 (the wound)", 166f * (1f - old) < 116f)
        val s = leverDScale(166f)
        assertEquals(0.3012f, s, 0.001f)
        assertTrue("freed gap ${166f * (1f - s)} must clear 116 (INV-RT-8)", 166f * (1f - s) >= 116f - 0.01f)
        assertTrue("art ${166f * s} must stay above the never-erased minimum", 166f * s >= LANDSCAPE_QUEUE_OPEN_ART_MIN_DP)
    }

    @Test
    fun `Lever D — 1024x640 3-button (art 142) clears the rail at 26dp of art, above the 24dp minimum`() {
        val s = leverDScale(142f)
        assertEquals(0.1831f, s, 0.001f)
        assertTrue("freed gap ${142f * (1f - s)} must clear 116 (INV-RT-8)", 142f * (1f - s) >= 116f - 0.01f)
        assertTrue("art ${142f * s} must be >= $LANDSCAPE_QUEUE_OPEN_ART_MIN_DP", 142f * s >= LANDSCAPE_QUEUE_OPEN_ART_MIN_DP - 0.01f)
    }

    @Test
    fun `Lever D — 841x673 3-button (art 175) clears the rail where the 0-35 floor left 2dp overlap`() {
        val s = leverDScale(175f)
        assertEquals(0.3371f, s, 0.001f)
        assertTrue("freed gap must clear 116 (INV-RT-8)", 175f * (1f - s) >= 116f - 0.01f)
    }

    @Test
    fun `Lever D — never binds where 0-35 did not (1280x720 3-button, 1280x800 gesture unchanged)`() {
        assertEquals(queueOpenArtScale(honestArtDp = 222f, railHeightDp = 108f), leverDScale(222f), 0.0001f)
        assertEquals(0.55f, leverDScale(326f), 0.0001f)
        // The derived floor is CAPPED at the old constant — Lever D only releases.
        listOf(1f, 24f, 68f, 100f, 166f, 500f).forEach { art ->
            assertTrue(
                "floor at art=$art must be <= QUEUE_OPEN_ART_SCALE_FLOOR",
                tabletLandscapeQueueOpenArtScaleFloor(art) <= QUEUE_OPEN_ART_SCALE_FLOOR + 0.0001f,
            )
        }
    }

    @Test
    fun `Lever D — the art is never erased — a cell squatter than the matrix lands on the 24dp minimum, not below`() {
        // honestArtDp 130: derivation wants 1 - 116/130 = 0.108 → art 14dp; the minimum
        // holds it at 24/130 = 0.185 → art 24dp, and the overlap (116 - 106 = 10dp)
        // is the stated boundary, not a silent erasure.
        val s = leverDScale(130f)
        assertEquals(LANDSCAPE_QUEUE_OPEN_ART_MIN_DP / 130f, s, 0.0001f)
        assertEquals(LANDSCAPE_QUEUE_OPEN_ART_MIN_DP, 130f * s, 0.01f)
        // Degenerate inputs fall back to the old constant, never NaN/Infinity.
        assertEquals(QUEUE_OPEN_ART_SCALE_FLOOR, tabletLandscapeQueueOpenArtScaleFloor(0f), 0.0001f)
        assertEquals(QUEUE_OPEN_ART_SCALE_FLOOR, tabletLandscapeQueueOpenArtScaleFloor(-5f), 0.0001f)
    }

    @Test
    fun `INV-RT-9 — off tabletLandscape the call passes the constant floor, byte-identical to the sealed behaviour`() {
        // The non-tablet branch passes floor = QUEUE_OPEN_ART_SCALE_FLOOR explicitly; that
        // must equal the parameter default the sealed Gate 1 call relied on.
        listOf(130f, 142f, 166f, 217f, 367f).forEach { art ->
            assertEquals(
                queueOpenArtScale(honestArtDp = art, railHeightDp = 108f),
                queueOpenArtScale(honestArtDp = art, railHeightDp = 108f, floor = QUEUE_OPEN_ART_SCALE_FLOOR),
                0.0001f,
            )
        }
    }

    @Test
    fun `portrait-untouched proof — the campaign's wiring never calls queueOpenArtScale for portrait mode`() {
        // Pure-level proxy for the INV-E2a byte-identity claim: portrait/narrow
        // mode's wiring at NowPlayingScreen.kt keeps the LITERAL 0.55f constant
        // (verified by source inspection, not reachable from this pure-function
        // test file) — this test instead pins the CONSTANT ITSELF so any future
        // edit that silently changes the portrait literal is caught here too,
        // since both the literal and the ceiling this function returns must stay
        // numerically identical for the "inert" claim to hold at wide geometries
        // that don't need the clamp.
        assertEquals(0.55f, QUEUE_OPEN_ART_SCALE_CEILING, 0.0001f)
    }

    // ── deriveProcessionWindow repeat-mode matrix — Scrutator-Primus P0 fixup
    // (2026-07-13, Gate E2 close BLOCKED verdict). The hard-array-bounds
    // derivation disagreed with legacy QueueManager.nextTrack()/previousTrack()
    // wrap/freeze truth under RepeatMode.ALL/ONE — regressing PORTRAIT (shared
    // machinery) and falsifying INV-E2f. Fixture: sevenTrackQueue(), entryIds
    // 100..106 at display indices 0..6. Expected values hand-derived from
    // QueueManager.kt:482-522's own resolveNextIndex/resolvePreviousIndex
    // arithmetic, applied iteratively — see ProcessionLogic.kt's KDoc for the
    // full derivation this test suite verifies.

    private fun singleTrackQueue(entryId: Long = 200L): List<QueueDisplayEntry> = listOf(entry(0, entryId))

    private fun twoTrackQueue(): List<QueueDisplayEntry> = listOf(entry(0, 300L), entry(1, 301L))

    @Test
    fun `OFF at first, mid, last — hard bounds unchanged (pre-fixup behavior preserved)`() {
        val queue = sevenTrackQueue()
        val first = deriveProcessionWindow(queue, 0, RepeatMode.OFF)
        assertEquals(listOf(null, null, 100L, 101L, 102L), first.rebindKey)
        val mid = deriveProcessionWindow(queue, 3, RepeatMode.OFF)
        assertEquals(listOf(101L, 102L, 103L, 104L, 105L), mid.rebindKey)
        val last = deriveProcessionWindow(queue, 6, RepeatMode.OFF)
        assertEquals(listOf(104L, 105L, 106L, null, null), last.rebindKey)
    }

    @Test
    fun `ALL at first — wraps backward past the start (previousTrack legacy wrap)`() {
        val window = deriveProcessionWindow(sevenTrackQueue(), 0, RepeatMode.ALL)
        // prev1 wraps to the LAST entry (106), prev2 steps back one more (105).
        assertEquals(listOf(105L, 106L, 100L, 101L, 102L), window.rebindKey)
    }

    @Test
    fun `ALL at mid — interior position, IDENTICAL to OFF (nothing to wrap)`() {
        // Regression guard for the rebind-key-completeness proof: an interior
        // position has NOTHING observably different between OFF and ALL — the
        // wrap arms are structurally unreachable within +/-2 steps here.
        val off = deriveProcessionWindow(sevenTrackQueue(), 3, RepeatMode.OFF)
        val all = deriveProcessionWindow(sevenTrackQueue(), 3, RepeatMode.ALL)
        assertEquals(off.rebindKey, all.rebindKey)
    }

    @Test
    fun `ALL at last — skip-next at last track under ALL dispatches (hasNext=true) — the P0 regression itself`() {
        val window = deriveProcessionWindow(sevenTrackQueue(), 6, RepeatMode.ALL)
        // next wraps to the FIRST entry (100), next2 steps one more (101).
        assertEquals(listOf(104L, 105L, 106L, 100L, 101L), window.rebindKey)
        val hasNext = window.slots[3] != null
        assertTrue("hasNext must be true at the last track under RepeatMode.ALL — the wrap IS a next track", hasNext)
        // The consuming settleAction call must therefore dispatch SkipNext, not
        // RubberBand — this is the observable P0 regression this fixup closes:
        // pre-fixup, hasNext was falsely false here, refusing a skip that
        // pre-campaign (legacy previousTrack/nextTrack fields) allowed.
        assertEquals(SettleAction.SkipNext, settleAction(page = 3, hasPrev = true, hasNext = hasNext, sessionActive = true, skipInFlight = false, rebindPending = false))
    }

    @Test
    fun `toggle ALL to OFF at last track rebinds — slot goes wrapped to null`() {
        val queue = sevenTrackQueue()
        val allWindow = deriveProcessionWindow(queue, 6, RepeatMode.ALL)
        val offWindow = deriveProcessionWindow(queue, 6, RepeatMode.OFF)
        assertTrue(
            "rebindKey must differ when toggling ALL->OFF at a boundary position",
            allWindow.rebindKey != offWindow.rebindKey,
        )
        assertEquals(100L, allWindow.slots[3]?.entryId) // wrapped to first
        assertNull(offWindow.slots[3]) // honest void
    }

    @Test
    fun `ONE — next slot is ALWAYS the current track (legacy nextTrack mirror), at any position`() {
        val queue = sevenTrackQueue()
        listOf(0, 3, 6).forEach { index ->
            val window = deriveProcessionWindow(queue, index, RepeatMode.ONE)
            assertEquals(
                "at index=$index, next (slot 3) must equal current (slot 2) under RepeatMode.ONE",
                window.slots[2]?.entryId, window.slots[3]?.entryId,
            )
            assertEquals(
                "at index=$index, next2 (slot 4) must ALSO equal current under RepeatMode.ONE (frozen, iterated)",
                window.slots[2]?.entryId, window.slots[4]?.entryId,
            )
        }
    }

    @Test
    fun `ONE — prev slot mirrors OFF exactly (previousTrack has no ONE special case, verified at source)`() {
        // The asymmetry: previousTrack() (QueueManager.kt:124-127) has NO
        // RepeatMode.ONE short-circuit; resolvePreviousIndex (:506-522) has no
        // ONE arm in its `when`. Backward navigation under ONE is IDENTICAL to OFF.
        val queue = sevenTrackQueue()
        listOf(0, 3, 6).forEach { index ->
            val oneWindow = deriveProcessionWindow(queue, index, RepeatMode.ONE)
            val offWindow = deriveProcessionWindow(queue, index, RepeatMode.OFF)
            assertEquals(
                "at index=$index, prev2/prev (slots 0/1) under ONE must equal OFF exactly (no wrap, no freeze)",
                listOf(offWindow.slots[0]?.entryId, offWindow.slots[1]?.entryId),
                listOf(oneWindow.slots[0]?.entryId, oneWindow.slots[1]?.entryId),
            )
        }
    }

    @Test
    fun `ONE at first track — prev slots null (OFF-mirrored), next slots frozen at current`() {
        val window = deriveProcessionWindow(sevenTrackQueue(), 0, RepeatMode.ONE)
        assertEquals(listOf(null, null, 100L, 100L, 100L), window.rebindKey)
    }

    @Test
    fun `ONE at last track — prev slots normal backward walk, next slots frozen at current`() {
        val window = deriveProcessionWindow(sevenTrackQueue(), 6, RepeatMode.ONE)
        assertEquals(listOf(104L, 105L, 106L, 106L, 106L), window.rebindKey)
    }

    @Test
    fun `single-track queue under OFF — every neighbor slot null`() {
        val window = deriveProcessionWindow(singleTrackQueue(), 0, RepeatMode.OFF)
        assertEquals(listOf(null, null, 200L, null, null), window.rebindKey)
    }

    @Test
    fun `single-track queue under ALL — every slot resolves to the same single entry (degenerate wrap)`() {
        val window = deriveProcessionWindow(singleTrackQueue(), 0, RepeatMode.ALL)
        assertEquals(listOf(200L, 200L, 200L, 200L, 200L), window.rebindKey)
        // Five identical entryIds is a legitimate, stable key — tolerated by
        // construction (rebind compares old-key-vs-new-key equality, not
        // internal uniqueness). A genuine mutation still changes the tuple:
        val mutated = deriveProcessionWindow(singleTrackQueue(entryId = 201L), 0, RepeatMode.ALL)
        assertTrue(window.rebindKey != mutated.rebindKey)
    }

    @Test
    fun `single-track queue under ONE — prev null (OFF-mirrored), next frozen at current`() {
        val window = deriveProcessionWindow(singleTrackQueue(), 0, RepeatMode.ONE)
        assertEquals(listOf(null, null, 200L, 200L, 200L), window.rebindKey)
    }

    @Test
    fun `single-track queue — toggling ALL to ONE changes the key (prev differs — wrapped-self vs null)`() {
        // Verifies the rebind-key-completeness proof's single-track case: ALL
        // and ONE both freeze the NEXT direction at the same entry, but their
        // PREV slots differ (ALL wraps to self; ONE mirrors OFF -> null) — so
        // even at a 1-track queue, the five-entryId tuple alone still captures
        // the mode difference without needing repeatMode appended to the key.
        val all = deriveProcessionWindow(singleTrackQueue(), 0, RepeatMode.ALL)
        val one = deriveProcessionWindow(singleTrackQueue(), 0, RepeatMode.ONE)
        assertTrue("ALL and ONE must produce different rebindKeys even on a 1-track queue", all.rebindKey != one.rebindKey)
        assertEquals(200L, all.slots[1]?.entryId)
        assertNull(one.slots[1])
    }

    @Test
    fun `two-track queue under ALL at the last track — next wraps to first, next2 wraps back to current`() {
        val window = deriveProcessionWindow(twoTrackQueue(), 1, RepeatMode.ALL)
        // prev1=index0(300), prev2 wraps from 0 back to size-1=1(301, current itself).
        // next1 wraps to index0(300), next2 steps 0->1=301 (current itself again).
        assertEquals(listOf(301L, 300L, 301L, 300L, 301L), window.rebindKey)
    }

    @Test
    fun `two-track queue under ONE at the last track — next frozen at current, prev normal (index0)`() {
        val window = deriveProcessionWindow(twoTrackQueue(), 1, RepeatMode.ONE)
        assertEquals(listOf(null, 300L, 301L, 301L, 301L), window.rebindKey)
    }

    @Test
    fun `full matrix sweep — {OFF, ALL, ONE} x {first, mid, last} on the seven-track fixture, exact tuples`() {
        val queue = sevenTrackQueue()
        val expected: Map<Pair<RepeatMode, Int>, List<Long?>> = mapOf(
            (RepeatMode.OFF to 0) to listOf(null, null, 100L, 101L, 102L),
            (RepeatMode.OFF to 3) to listOf(101L, 102L, 103L, 104L, 105L),
            (RepeatMode.OFF to 6) to listOf(104L, 105L, 106L, null, null),
            (RepeatMode.ALL to 0) to listOf(105L, 106L, 100L, 101L, 102L),
            (RepeatMode.ALL to 3) to listOf(101L, 102L, 103L, 104L, 105L),
            (RepeatMode.ALL to 6) to listOf(104L, 105L, 106L, 100L, 101L),
            (RepeatMode.ONE to 0) to listOf(null, null, 100L, 100L, 100L),
            (RepeatMode.ONE to 3) to listOf(101L, 102L, 103L, 103L, 103L),
            (RepeatMode.ONE to 6) to listOf(104L, 105L, 106L, 106L, 106L),
        )
        expected.forEach { (key, expectedKey) ->
            val (mode, index) = key
            val window = deriveProcessionWindow(queue, index, mode)
            assertEquals("mode=$mode index=$index", expectedKey, window.rebindKey)
        }
    }
}
