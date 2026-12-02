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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Risen Wire Gate 6 (The Seamless Voice), parity ledger §8 [P2] — network-aware
 * prewarm budget.
 *
 * The 2s prewarm threshold and 2s producer readyLatch were budgeted from LOCAL
 * worst-case (~861ms, itemized at [PrewarmController.PREWARM_THRESHOLD_MS]).
 * An HTTP(S) next track adds the network open (5s connect ceiling + probe +
 * server-paced ring fill), so every slow-server advance silently degraded to a
 * cold start. The cure is ONE branch: HTTP(S) next track selects the network
 * budget (8s threshold / 8s latch); everything else keeps the local budget
 * unchanged.
 *
 * TA1 — pins BOTH arms of BOTH constants (2000/8000ms, 2/8s) so neither budget
 *       can drift silently.
 * TA2 — proves the trigger site ([PlaybackQueueCoordinator.handlePacingUpdate])
 *       actually selects per NEXT track's arm: at a remaining-frames count
 *       between the two thresholds, a network next track fires BeginPrewarm and
 *       a local next track does not.
 */
class NetworkPrewarmBudgetTest {

    // ---- Pure budget-selection pins (TA1) ----

    @Test
    fun `local arm threshold is 2000ms`() {
        assertEquals(2000L, PrewarmController.PREWARM_THRESHOLD_MS)
        assertEquals(2000L, PrewarmController.prewarmThresholdMsFor("content://media/audio/1"))
        assertEquals(2000L, PrewarmController.prewarmThresholdMsFor("file:///storage/x.flac"))
        assertEquals(2000L, PrewarmController.prewarmThresholdMsFor(null))
    }

    @Test
    fun `network arm threshold is 8000ms`() {
        assertEquals(8000L, PrewarmController.PREWARM_THRESHOLD_NETWORK_MS)
        assertEquals(8000L, PrewarmController.prewarmThresholdMsFor("http://192.168.1.10:8200/a.flac"))
        assertEquals(8000L, PrewarmController.prewarmThresholdMsFor("https://server.local/b.flac"))
        // Scheme match is case-insensitive — mirrors the isHttpUri idiom.
        assertEquals(8000L, PrewarmController.prewarmThresholdMsFor("HTTP://Server/x.flac"))
    }

    @Test
    fun `local arm readyLatch budget is 2 seconds`() {
        assertEquals(2L, PrewarmController.PREWARM_READY_LATCH_LOCAL_SECONDS)
        assertEquals(2L, PrewarmController.prewarmReadyLatchSecondsFor("content://media/audio/1"))
        assertEquals(2L, PrewarmController.prewarmReadyLatchSecondsFor(null))
    }

    @Test
    fun `network arm readyLatch budget is 8 seconds`() {
        assertEquals(8L, PrewarmController.PREWARM_READY_LATCH_NETWORK_SECONDS)
        assertEquals(8L, PrewarmController.prewarmReadyLatchSecondsFor("http://nas/track.flac"))
        assertEquals(8L, PrewarmController.prewarmReadyLatchSecondsFor("https://nas/track.flac"))
    }

    @Test
    fun `isHttpUri does not match schemes merely containing http`() {
        assertTrue(PrewarmController.isHttpUri("http://x"))
        assertTrue(PrewarmController.isHttpUri("https://x"))
        assertFalse(PrewarmController.isHttpUri("content://http.fake/x"))
        assertFalse(PrewarmController.isHttpUri("httpx://x"))
        assertFalse(PrewarmController.isHttpUri(null))
    }

    // ---- Trigger-site behavior (TA2) ----

    private fun localRequest(name: String) = OneFilePlaybackRequest(
        uriString = "content://test/$name",
        displayName = name,
    )

    private fun networkRequest(name: String) = OneFilePlaybackRequest(
        uriString = "http://192.168.1.10:8200/$name.flac",
        displayName = name,
    )

    /**
     * At 48kHz: local threshold = 96 000 frames; network threshold = 384 000.
     * 200 000 frames remaining sits strictly between the two — in-tail for a
     * network next track, out-of-tail for a local one.
     */
    private fun betweenBudgetsPacingUpdate() = QueueEvent.PacingUpdate(
        framesEmitted = 280_000L,
        targetFrames = 480_000L, // 200 000 remaining
        outputSampleRateHz = 48000,
    )

    /** 80 000 remaining — inside even the local 96 000-frame window. */
    private fun insideLocalBudgetPacingUpdate() = QueueEvent.PacingUpdate(
        framesEmitted = 400_000L,
        targetFrames = 480_000L,
        outputSampleRateHz = 48000,
    )

    @Test
    fun `network next track widens the prewarm window -- fires between budgets`() {
        val mgr = QueueManager(listOf(localRequest("a"), networkRequest("b")))
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(listOf(localRequest("a"), networkRequest("b"))))

        val cmds = coordinator.onEvent(betweenBudgetsPacingUpdate())
        val begin = cmds.filterIsInstance<QueueCommand.BeginPrewarm>().firstOrNull()
        assertNotNull(
            "Network next track must arm prewarm at 200k frames remaining (8s window)",
            begin,
        )
        assertEquals("b", begin!!.request.displayName)
    }

    @Test
    fun `local next track keeps the tight window -- silent between budgets`() {
        val mgr = QueueManager(listOf(localRequest("a"), localRequest("b")))
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(listOf(localRequest("a"), localRequest("b"))))

        val cmds = coordinator.onEvent(betweenBudgetsPacingUpdate())
        assertNull(
            "Local next track must NOT arm prewarm at 200k frames remaining (2s window unchanged)",
            cmds.filterIsInstance<QueueCommand.BeginPrewarm>().firstOrNull(),
        )
    }

    @Test
    fun `local next track still arms inside the local window`() {
        val mgr = QueueManager(listOf(localRequest("a"), localRequest("b")))
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(listOf(localRequest("a"), localRequest("b"))))

        val cmds = coordinator.onEvent(insideLocalBudgetPacingUpdate())
        assertNotNull(
            "Local next track must arm prewarm inside the 96k-frame window (no regression)",
            cmds.filterIsInstance<QueueCommand.BeginPrewarm>().firstOrNull(),
        )
    }
}
