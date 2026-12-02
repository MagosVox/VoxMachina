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

import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Emission-cadence tests for [QueueOrderPublisher] — Rite of the Unbidden
 * Level, Gate 2. `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §6.3, §13 G2, §16 ("publisher emission on mutation + advance").
 *
 * [PlaybackDiagnostics.queue] is fed directly here (a plain [MutableStateFlow]
 * standing in for [com.voxmachinaaudio.player.engine.PlaybackEngine.playbackDiagnostics])
 * — the point under test is [QueueOrderPublisher]'s narrowing/dedup
 * behavior, not [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]'s
 * publish cadence (that call chain is traced, not re-tested, in
 * [QueueOrderPublisher]'s own KDoc).
 *
 * **`mappingDispatcher` injection (Remediation Wave 2 [P1] fixup).**
 * [QueueOrderPublisher.queueOrder] now hops onto a dispatcher via `flowOn`
 * (production default [kotlinx.coroutines.Dispatchers.Default], the
 * off-Main cure) before `stateIn`. Every construction site below passes the
 * SAME [UnconfinedTestDispatcher] the `runTest` scope itself uses, so the
 * mapping still executes synchronously with the `.value` reads these tests
 * perform immediately after — a real [kotlinx.coroutines.Dispatchers.Default]
 * hop is a genuine thread switch `runTest`'s virtual-time scheduler cannot
 * fast-forward through, which would make these tests flaky without this
 * injection.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QueueOrderPublisherTest {

    private fun request(id: Long) = OneFilePlaybackRequest(id = id, uriString = "content://stub/$id", displayName = "Track $id")

    private fun snapshot(
        songIds: List<Long>,
        currentDisplayIndex: Int,
        currentGeneration: Long = 1L,
    ): QueueSnapshot {
        val entries = songIds.mapIndexed { i, id -> QueueDisplayEntry(i, i, id, request(id)) }
        return QueueSnapshot(
            currentIndex = currentDisplayIndex,
            queueSize = songIds.size,
            currentTrack = entries.getOrNull(currentDisplayIndex)?.request,
            nextTrack = null,
            previousTrack = null,
            repeatMode = RepeatMode.OFF,
            shuffleMode = ShuffleMode.OFF,
            transitionPolicy = TransitionPolicy.PREWARMED_HARD_CUT,
            prewarmState = "Idle",
            transitionFeasibility = null,
            lastCommitPath = null,
            currentGeneration = currentGeneration,
            displayOrder = entries,
            currentDisplayIndex = currentDisplayIndex,
        )
    }

    @Test
    fun `no active session (null queue) maps to EMPTY, never a raw null`() = runTest(UnconfinedTestDispatcher()) {
        val diagnostics = MutableStateFlow(PlaybackDiagnostics(queue = null))
        val publisher = QueueOrderPublisher(diagnostics, backgroundScope, UnconfinedTestDispatcher(testScheduler))

        assertEquals(QueueOrderSnapshot.EMPTY, publisher.queueOrder.value)
    }

    @Test
    fun `narrows a populated queue snapshot to songIds + generation + currentDisplayIndex`() = runTest(UnconfinedTestDispatcher()) {
        val diagnostics = MutableStateFlow(
            PlaybackDiagnostics(queue = snapshot(songIds = listOf(10L, 20L, 30L), currentDisplayIndex = 1, currentGeneration = 5L)),
        )
        val publisher = QueueOrderPublisher(diagnostics, backgroundScope, UnconfinedTestDispatcher(testScheduler))

        assertEquals(
            QueueOrderSnapshot(playOrderSongIds = listOf(10L, 20L, 30L), generation = 5L, currentDisplayIndex = 1),
            publisher.queueOrder.value,
        )
    }

    @Test
    fun `a queue mutation (shape change) re-emits`() = runTest(UnconfinedTestDispatcher()) {
        val diagnostics = MutableStateFlow(
            PlaybackDiagnostics(queue = snapshot(songIds = listOf(10L, 20L), currentDisplayIndex = 0)),
        )
        val publisher = QueueOrderPublisher(diagnostics, backgroundScope, UnconfinedTestDispatcher(testScheduler))

        diagnostics.value = PlaybackDiagnostics(queue = snapshot(songIds = listOf(10L, 20L, 30L), currentDisplayIndex = 0))

        assertEquals(listOf(10L, 20L, 30L), publisher.queueOrder.value.playOrderSongIds)
    }

    @Test
    fun `a playhead advance (currentDisplayIndex change) re-emits`() = runTest(UnconfinedTestDispatcher()) {
        val diagnostics = MutableStateFlow(
            PlaybackDiagnostics(queue = snapshot(songIds = listOf(10L, 20L, 30L), currentDisplayIndex = 0)),
        )
        val publisher = QueueOrderPublisher(diagnostics, backgroundScope, UnconfinedTestDispatcher(testScheduler))

        diagnostics.value = PlaybackDiagnostics(queue = snapshot(songIds = listOf(10L, 20L, 30L), currentDisplayIndex = 1))

        assertEquals(1, publisher.queueOrder.value.currentDisplayIndex)
    }

    @Test
    fun `an unrelated diagnostics field change (byte-identical queue) does not re-emit a distinct value`() = runTest(UnconfinedTestDispatcher()) {
        val q = snapshot(songIds = listOf(10L, 20L), currentDisplayIndex = 0)
        val diagnostics = MutableStateFlow(PlaybackDiagnostics(queue = q))
        val publisher = QueueOrderPublisher(diagnostics, backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val before = publisher.queueOrder.value

        // Same queue, different unrelated tier (pacing) — distinctUntilChanged
        // means the mapped QueueOrderSnapshot is unchanged, so no new emission
        // instance results (value equality holds either way; the real
        // assertion is that no crash/looping occurs and the value is stable).
        diagnostics.value = PlaybackDiagnostics(queue = q, pacing = null)

        assertEquals(before, publisher.queueOrder.value)
    }

    @Test
    fun `empty queue snapshot maps currentDisplayIndex -1`() = runTest(UnconfinedTestDispatcher()) {
        val diagnostics = MutableStateFlow(
            PlaybackDiagnostics(queue = snapshot(songIds = emptyList(), currentDisplayIndex = -1)),
        )
        val publisher = QueueOrderPublisher(diagnostics, backgroundScope, UnconfinedTestDispatcher(testScheduler))

        assertEquals(emptyList<Long>(), publisher.queueOrder.value.playOrderSongIds)
        assertEquals(-1, publisher.queueOrder.value.currentDisplayIndex)
    }

    // =========================================================================
    // Cheap-key blind spot (Remediation Wave 2 [P1] cure's own disclosed
    // acceptance, pinned per Wave-2 Veritas item 2) — a same-size/same-
    // generation/same-index reorder where both swapped positions sit on the
    // SAME side of currentDisplayIndex (so the anchor's own index never
    // moves) is the one shape-mutation none of CheapQueueKey's three fields
    // (generation, currentDisplayIndex, displayOrder.size) can see. The
    // production code stands as adjudicated (§6.3 fan-out priority reads by
    // POSITION relative to the anchor; a same-content reorder that leaves
    // the anchor's own index unchanged does not change what the scanner
    // should measure next until the NEXT genuine mutation catches it up) —
    // these two tests are REGRESSION GUARDS pinning that disclosed
    // acceptance, not new production behavior.
    // =========================================================================

    @Test
    fun `a same-size same-generation same-index reorder on one side of the anchor does NOT re-emit (disclosed cheap-key blind spot)`() = runTest(UnconfinedTestDispatcher()) {
        // Anchor at index 2 (songId 30L); songIds 40L/50L (both AFTER the
        // anchor, same side) swap places — size/generation/currentDisplayIndex
        // all identical before and after, so CheapQueueKey cannot distinguish
        // the two snapshots and the upstream distinctUntilChanged discards
        // the second emission before it ever reaches the id-list map.
        val diagnostics = MutableStateFlow(
            PlaybackDiagnostics(queue = snapshot(songIds = listOf(10L, 20L, 30L, 40L, 50L), currentDisplayIndex = 2, currentGeneration = 1L)),
        )
        val publisher = QueueOrderPublisher(diagnostics, backgroundScope, UnconfinedTestDispatcher(testScheduler))
        val before = publisher.queueOrder.value
        assertEquals(listOf(10L, 20L, 30L, 40L, 50L), before.playOrderSongIds)

        // Reorder 40L/50L in place — same size, same generation, same index.
        diagnostics.value = PlaybackDiagnostics(
            queue = snapshot(songIds = listOf(10L, 20L, 30L, 50L, 40L), currentDisplayIndex = 2, currentGeneration = 1L),
        )

        assertEquals(
            "a same-size/same-generation/same-index reorder must NOT re-emit — " +
                "this is the disclosed CheapQueueKey blind spot (QueueOrderPublisher's own KDoc), " +
                "pinned here so a future CheapQueueKey edit gets a regression guard",
            before,
            publisher.queueOrder.value,
        )
    }

    @Test
    fun `the NEXT genuine mutation after a blind-spot reorder re-anchors to the full correct post-reorder order`() = runTest(UnconfinedTestDispatcher()) {
        val diagnostics = MutableStateFlow(
            PlaybackDiagnostics(queue = snapshot(songIds = listOf(10L, 20L, 30L, 40L, 50L), currentDisplayIndex = 2, currentGeneration = 1L)),
        )
        val publisher = QueueOrderPublisher(diagnostics, backgroundScope, UnconfinedTestDispatcher(testScheduler))

        // Step 1: the blind-spot reorder — silently missed, per the test above.
        diagnostics.value = PlaybackDiagnostics(
            queue = snapshot(songIds = listOf(10L, 20L, 30L, 50L, 40L), currentDisplayIndex = 2, currentGeneration = 1L),
        )
        assertEquals(
            "sanity: the reorder alone must still be unobserved at this point",
            listOf(10L, 20L, 30L, 40L, 50L),
            publisher.queueOrder.value.playOrderSongIds,
        )

        // Step 2: a genuine mutation (a skip — currentDisplayIndex advances,
        // generation bumps, exactly as PlaybackQueueCoordinator.handleSkipNext
        // does in production) lands ON TOP OF the already-reordered queue —
        // the self-heal: the NEXT real cheap-key change re-anchors to the
        // FULL current state, including the reorder the blind spot missed,
        // never a stale pre-reorder order.
        diagnostics.value = PlaybackDiagnostics(
            queue = snapshot(songIds = listOf(10L, 20L, 30L, 50L, 40L), currentDisplayIndex = 3, currentGeneration = 2L),
        )

        assertEquals(
            "the next genuine mutation must re-anchor to the FULL correct post-reorder " +
                "order (50L before 40L) — the self-heal the blind spot's own acceptance relies on",
            listOf(10L, 20L, 30L, 50L, 40L),
            publisher.queueOrder.value.playOrderSongIds,
        )
        assertEquals(3, publisher.queueOrder.value.currentDisplayIndex)
        assertEquals(2L, publisher.queueOrder.value.generation)
    }

    // =========================================================================
    // The deliberate network-stream wall (network feature-boundary inventory
    // [P2] cure) — `id == 0L` (the OneFilePlaybackRequest.id sentinel for
    // non-library callers, e.g. network streams) is excluded from the scan
    // domain AT THE PUBLISHER, so 0L never reaches QueueDomainScanner and
    // never burns a wasted shared-key broker.tryClaimForScan(0L) claim; the
    // scanner's own DAO bail is defense-in-depth, not the wall. The anchor
    // index is re-based into the filtered list to preserve the scanner's
    // positional fan-out contract (see the publisher's own wall comment).
    // =========================================================================

    @Test
    fun `network-stream (0L) ids never enter the scan domain — filtered at the publisher, anchor re-based`() = runTest(UnconfinedTestDispatcher()) {
        // A stream BEFORE the playhead: [stream, 10L, 20L], anchor=1 (10L playing).
        val diagnostics = MutableStateFlow(
            PlaybackDiagnostics(queue = snapshot(songIds = listOf(0L, 10L, 20L), currentDisplayIndex = 1)),
        )
        val publisher = QueueOrderPublisher(diagnostics, backgroundScope, UnconfinedTestDispatcher(testScheduler))

        val order = publisher.queueOrder.value
        assertEquals(
            "0L ids must never reach the scanner — the publisher IS the wall",
            listOf(10L, 20L),
            order.playOrderSongIds,
        )
        assertEquals(
            "the anchor must re-base into the filtered list and still point at the playing 10L",
            0,
            order.currentDisplayIndex,
        )
        assertEquals(10L, order.playOrderSongIds[order.currentDisplayIndex])
    }

    @Test
    fun `anchor sitting ON a playing network stream re-bases to the next library entry`() = runTest(UnconfinedTestDispatcher()) {
        // [10L, stream, 20L], anchor=1 (the STREAM is playing) — the re-based
        // anchor lands on the nearest forward library neighbor (20L).
        val diagnostics = MutableStateFlow(
            PlaybackDiagnostics(queue = snapshot(songIds = listOf(10L, 0L, 20L), currentDisplayIndex = 1)),
        )
        val publisher = QueueOrderPublisher(diagnostics, backgroundScope, UnconfinedTestDispatcher(testScheduler))

        val order = publisher.queueOrder.value
        assertEquals(listOf(10L, 20L), order.playOrderSongIds)
        assertEquals(1, order.currentDisplayIndex)
        assertEquals(20L, order.playOrderSongIds[order.currentDisplayIndex])
    }

    @Test
    fun `an all-stream queue publishes an empty scan domain`() = runTest(UnconfinedTestDispatcher()) {
        val diagnostics = MutableStateFlow(
            PlaybackDiagnostics(queue = snapshot(songIds = listOf(0L, 0L), currentDisplayIndex = 0)),
        )
        val publisher = QueueOrderPublisher(diagnostics, backgroundScope, UnconfinedTestDispatcher(testScheduler))

        assertEquals(
            "streams have no library row and nothing to scan — the domain is empty",
            emptyList<Long>(),
            publisher.queueOrder.value.playOrderSongIds,
        )
    }
}
