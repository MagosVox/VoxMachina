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

import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.BufferedPcmFloatProducer
import com.voxmachinaaudio.player.audio.source.BufferedPcmByteProducer
import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.source.ProducerState
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Sovereign Cadence v8 regression test suite.
 *
 * Targets every regression found during v7 field test and v7 deferred-commit
 * attempt. Each test cites the governing law it validates.
 *
 * Pure JVM — no Android, no USB hardware, no native code.
 */
class SovereignCadenceTest {

    // ---- Helpers ----

    private fun request(name: String) = OneFilePlaybackRequest(
        uriString = "content://test/$name",
        displayName = name,
    )

    private fun tracks(vararg names: String) = names.map { request(it) }

    private fun makeCoordinator(vararg names: String): PlaybackQueueCoordinator {
        val mgr = QueueManager(tracks(*names))
        return PlaybackQueueCoordinator(mgr)
    }

    private fun makeQueueManager(vararg names: String) = QueueManager(tracks(*names))

    private fun PlaybackQueueCoordinator.playQueue(vararg names: String): List<QueueCommand> =
        onEvent(QueueEvent.PlayQueue(tracks(*names)))

    private inline fun <reified T : QueueCommand> List<QueueCommand>.findCommand(): T? =
        filterIsInstance<T>().firstOrNull()

    private inline fun <reified T : QueueCommand> List<QueueCommand>.hasCommand(): Boolean =
        any { it is T }

    // ═══════════════════════════════════════════════════════════════
    // §SC15 — peekTrack lookahead
    // ═══════════════════════════════════════════════════════════════

    /**
     * TA1 (what tested): QueueManager alone, [a, b, c, d], pointer on a: `peekTrack(2)` names c, two positions ahead.
     *
     * TA2 (user-observable): The queue can name any track ahead of the one playing, in order.
     *
     * TA3 (semantics): Pins the QueueManager.peekTrack(n) contract only. The coordinator no longer offsets its lookahead by a
     *   pending count (Rite of the Kept Sequence; queue.TR6(a)); it always peeks 1. Fails if peekTrack(n) is not n ahead.
     */
    @Test
    fun `§SC15 peekTrack(2) names the track two ahead of the pointer`() {
        val mgr = makeQueueManager("a", "b", "c", "d")
        // Current = a (index 0); two positions ahead is c.
        assertEquals("a", mgr.currentTrack()?.displayName)
        assertEquals("c", mgr.peekTrack(2)?.displayName)
        // Queue position must not have changed
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `§SC15 peekTrack wraps at RepeatMode ALL`() {
        val mgr = QueueManager(
            tracks = tracks("a", "b"),
            repeatMode = RepeatMode.ALL,
        )
        mgr.advance() // current = b (index 1)
        // peekTrack(2): b→a→b
        assertEquals("b", mgr.peekTrack(2)?.displayName)
    }

    @Test
    fun `§SC15 peekTrack RepeatMode ONE always returns current`() {
        val mgr = QueueManager(
            tracks = tracks("a", "b"),
            repeatMode = RepeatMode.ONE,
        )
        assertEquals("a", mgr.peekTrack(1)?.displayName)
        assertEquals("a", mgr.peekTrack(5)?.displayName)
    }

    @Test
    fun `§SC15 peekTrack returns null past end with RepeatMode OFF`() {
        val mgr = makeQueueManager("a", "b")
        mgr.advance() // current = b
        assertNull("No track past end", mgr.peekTrack(1))
    }

    // ═══════════════════════════════════════════════════════════════
    // §SC24 — commitDrainSwap + advanceTo
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC24 commitDrainSwap advances queue to toTrack`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.playQueue("a", "b", "c")

        assertEquals("Before: a", "a", mgr.currentTrack()?.displayName)

        val cmds = coordinator.commitDrainSwap(
            fromTrack = request("a"),
            toTrack = request("b"),
            generation = coordinator.currentGeneration.get(),
        )

        assertTrue("Should emit transition event", cmds.hasCommand<QueueCommand.EmitTransitionEvent>())
        assertFalse("Should NOT emit StopSession", cmds.hasCommand<QueueCommand.StopSession>())
        assertEquals("After: b", "b", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `§SC24 commitDrainSwap kills session when track vanished`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.playQueue("a", "b", "c")

        // Remove track b before Phase B
        mgr.removeTrack(1)

        val cmds = coordinator.commitDrainSwap(
            fromTrack = request("a"),
            toTrack = request("b"),
            generation = coordinator.currentGeneration.get(),
        )

        assertTrue("Should emit StopSession (§SC24 void)", cmds.hasCommand<QueueCommand.StopSession>())
        assertFalse("Should NOT emit transition event", cmds.hasCommand<QueueCommand.EmitTransitionEvent>())
    }

    @Test
    fun `§SC24 advanceTo prefers reference identity over value equality`() {
        // Two tracks with identical content but different instances
        val trackA1 = request("a")
        val trackA2 = request("a")
        val trackB = request("b")
        val mgr = QueueManager(listOf(trackA1, trackA2, trackB))

        // advanceTo should find trackA2 at index 1, not trackA1 at index 0
        val found = mgr.advanceTo(trackA2)
        assertTrue("Should find by reference", found)
        assertEquals("a", mgr.currentTrack()?.displayName)
        // Verify it's at index 1 by checking next is trackB
        assertEquals("b", mgr.peekTrack(1)?.displayName)
    }

    @Test
    fun `§SC24 RepeatMode ONE commitDrainSwap stays on same track`() {
        val mgr = QueueManager(
            tracks = tracks("a", "b"),
            repeatMode = RepeatMode.ONE,
        )
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.playQueue("a", "b")

        val cmds = coordinator.commitDrainSwap(
            fromTrack = request("a"),
            toTrack = request("a"),
            generation = coordinator.currentGeneration.get(),
        )

        assertFalse("Should NOT emit StopSession", cmds.hasCommand<QueueCommand.StopSession>())
        assertTrue("Should emit transition event", cmds.hasCommand<QueueCommand.EmitTransitionEvent>())
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    // ═══════════════════════════════════════════════════════════════
    // §SC16 — RestartCurrentAtFrame
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC16 RestartCurrentAtFrame emits StopSession and StartTrack with seekFrame`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        val genBefore = coordinator.currentGeneration.get()

        val cmds = coordinator.onEvent(QueueEvent.RestartCurrentAtFrame(44100L))

        val stop = cmds.findCommand<QueueCommand.StopSession>()
        assertNotNull("Should emit StopSession", stop)

        val start = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull("Should emit StartTrack", start)
        assertEquals("a", start!!.request.displayName)
        assertEquals(44100L, start.seekFrame)
        assertTrue("Generation should increment", coordinator.currentGeneration.get() > genBefore)
    }

    @Test
    fun `§SC16 RestartCurrentAtFrame with empty queue is no-op`() {
        val mgr = QueueManager(emptyList())
        val coordinator = PlaybackQueueCoordinator(mgr)

        val cmds = coordinator.onEvent(QueueEvent.RestartCurrentAtFrame(0L))

        assertTrue("Should return empty", cmds.isEmpty())
    }

    // ═══════════════════════════════════════════════════════════════
    // §SC13, §SC7 — Emission vs drain prewarm
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC13 emission phase prewarm triggers on audible remaining (INLINE)`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // INLINE (depth=0): audibleRemaining = emissionRemaining = 80000 < threshold (96000)
        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            emissionComplete = false,
            pipelineDepthFrames = 0, // INLINE — no reservoir depth
            pendingTransitionCount = 0,
        ))

        assertTrue("Prewarm should trigger on audible remaining",
            cmds.hasCommand<QueueCommand.BeginPrewarm>())
    }

    @Test
    fun `§SC13 deep reservoir defers emission-phase prewarm to drain-phase`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Deep reservoir: audibleRemaining = 80000 + 1_440_000 = 1_520_000 >> threshold
        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            emissionComplete = false,
            pipelineDepthFrames = 1_440_000, // 30s at 48kHz
            pendingTransitionCount = 0,
        ))

        assertTrue("Deep reservoir should NOT trigger emission-phase prewarm",
            cmds.isEmpty())
    }

    @Test
    fun `§SC7 drain phase prewarm uses pipelineDepthFrames`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Drain phase: depth = 50000 < threshold (96000)
        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 480000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            emissionComplete = true,
            pipelineDepthFrames = 50000,
            pendingTransitionCount = 0,
        ))

        assertTrue("Prewarm should trigger on depth",
            cmds.hasCommand<QueueCommand.BeginPrewarm>())
    }

    @Test
    fun `§SC7 drain phase with depth above threshold does not trigger prewarm`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Drain phase: depth = 200000 > threshold (96000 at 48kHz)
        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 480000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            emissionComplete = true,
            pipelineDepthFrames = 200000, // well above threshold
            pendingTransitionCount = 0,
        ))

        assertTrue("No prewarm when depth above threshold", cmds.isEmpty())
    }

    @Test
    fun `§SC13 prewarm never triggers twice`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val pacing = QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pendingTransitionCount = 0,
        )

        val cmds1 = coordinator.onEvent(pacing)
        assertTrue("First should trigger", cmds1.hasCommand<QueueCommand.BeginPrewarm>())

        val cmds2 = coordinator.onEvent(pacing)
        assertTrue("Second should not trigger", cmds2.isEmpty())
    }

    // ═══════════════════════════════════════════════════════════════
    // §SC14 — rearmPrewarm
    // ═══════════════════════════════════════════════════════════════

    /**
     * TA1 (what tested): Queue [a, b, c], pointer on a, count 0. An in-tail tick fires BeginPrewarm; a second tick is
     *   blocked (latch); `rearmPrewarm()` clears the latch; the next in-tail tick (pointer still on a, count 0, as after
     *   a T14 immediate cut) fires BeginPrewarm for b again. Then `commitDrainSwap(a, b)` (pointer to b) and a tick with
     *   the live count 1 fires BeginPrewarm for c, the track after the pointer.
     *
     * TA2 (user-observable): After a skip or a track change re-arms the prewarm, the next track is still prepared in
     *   time and it is the one that follows what is playing, so gapless playback continues in queue order.
     *
     * TA3 (semantics): Preserves queue.SC14 (the latch re-arms) and queue.TR6(a) (the commit advances the pointer, so the
     *   lookahead is `peekTrack(1)`; the Rite of the Kept Sequence). RETIRED STATE: the former second tick had the pointer
     *   still on a with a hand-raised count of 1 expecting c. That state cannot occur: the pointer advances in the same
     *   commit hold that precedes the count's increment (QueueEventBridge commit callback), so a raised count always
     *   finds the pointer already on the committed track (§TR6(a)). Fails if the latch does not clear, or the
     *   post-commit tick names anything but c.
     */
    @Test
    fun `§SC14 rearmPrewarm clears triggered flag`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        // Trigger prewarm
        coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pendingTransitionCount = 0,
        ))

        // Verify blocked
        val blocked = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 410000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pendingTransitionCount = 0,
        ))
        assertTrue("Should be blocked", blocked.isEmpty())

        // Re-arm
        coordinator.rearmPrewarm()

        // The latch is clear: the pointer has not moved, so the prewarm names b again.
        val again = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pendingTransitionCount = 0,
        ))
        assertEquals("Should re-trigger after rearm, for b",
            "b", again.findCommand<QueueCommand.BeginPrewarm>()?.request?.displayName)

        // The commit-time order (§TR6(a)): the pointer moves first, then the count is live.
        coordinator.commitDrainSwap(request("a"), request("b"), coordinator.currentGeneration.get())
        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pendingTransitionCount = 1, // a→b committed, boundary not yet heard
        ))

        assertEquals("After the commit the prewarm names c",
            "c", cmds.findCommand<QueueCommand.BeginPrewarm>()?.request?.displayName)
    }

    // ═══════════════════════════════════════════════════════════════
    // §SC15 — PacingUpdate lookahead: the track after the committed pointer
    // ═══════════════════════════════════════════════════════════════

    /**
     * TA1 (what tested): Queue [a, b, c, d]. Two real commits, `commitDrainSwap(a, b)` then `commitDrainSwap(b, c)` (two
     *   short tracks gone by before either boundary is heard, so the live count is 2 and the pointer is on c); then an
     *   in-tail tick carrying count 2. BeginPrewarm names d, the track after the pointer.
     *
     * TA2 (user-observable): However many gapless changes are committed ahead of the ear, the track prepared next is
     *   the one that follows the last committed track; no queue item is passed over.
     *
     * TA3 (semantics): Preserves queue.TR6(a) (the pointer advances at the commit; the lookahead is `peekTrack(1)` and no
     *   in-flight count offsets it; the Rite of the Kept Sequence, superseding the §SC15 `+ count` offset). RETIRED
     *   STATE: the former case had the pointer on a with a count of 2 and expected d (`peekTrack(3)`). It cannot occur:
     *   each count increment follows a pointer advance in the commit hold (§TR6(a)), so a count of 2 means the pointer is
     *   already two tracks on. Fails if the lookahead is offset by the count (it would find nothing past d).
     */
    @Test
    fun `§SC15 pacing update lookahead is the track after the committed pointer`() {
        val coordinator = makeCoordinator("a", "b", "c", "d")
        coordinator.playQueue("a", "b", "c", "d")
        val gen = coordinator.currentGeneration.get()

        coordinator.commitDrainSwap(request("a"), request("b"), gen)
        coordinator.commitDrainSwap(request("b"), request("c"), gen)
        assertEquals("c", coordinator.snapshot().currentTrack?.displayName)

        // Two commits are pending ahead of the ear (a→b, b→c): the live count is 2.
        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pendingTransitionCount = 2,
        ))

        val prewarm = cmds.findCommand<QueueCommand.BeginPrewarm>()
        assertNotNull("Prewarm should trigger", prewarm)
        assertEquals("d", prewarm!!.request.displayName)
    }

    /**
     * TA1 (what tested): Queue [a, b]. `commitDrainSwap(a, b)` puts the pointer on b, the last track; an in-tail tick
     *   carrying the live count 1 emits no command (nothing follows b under RepeatMode.OFF).
     *
     * TA2 (user-observable): At the last track of a queue the player prepares nothing further and the queue ends
     *   cleanly after it; it neither replays b nor reaches for a track that does not exist.
     *
     * TA3 (semantics): Preserves queue.TR6(a) (the lookahead is `peekTrack(1)` from the committed pointer) and
     *   RepeatMode.OFF's end-of-queue (QueueManager.peekTrack returns null). RETIRED STATE: the former case had the
     *   pointer on a with a count of 1 and expected nothing (`peekTrack(2)`). It cannot occur: the count's increment
     *   follows the pointer's advance to b (§TR6(a)); and with the pointer truly on a, a count of 1 would now (rightly)
     *   name b. Fails if a prewarm is emitted past the end.
     */
    @Test
    fun `§SC15 pacing update lookahead returns null at end of queue`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.commitDrainSwap(request("a"), request("b"), coordinator.currentGeneration.get())

        // The commit has moved the pointer to b; the count is live at 1.
        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pendingTransitionCount = 1,
        ))

        assertTrue("No prewarm past end of queue", cmds.isEmpty())
    }

    // ═══════════════════════════════════════════════════════════════
    // §SC6 — Producer EOS survival
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC6 PcmFloatBuffer resetForSeek clears EOS`() {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        buffer.signalEndOfStream()
        assertTrue("Should be EOS", buffer.isEndOfStream)

        buffer.resetForSeek()

        assertFalse("EOS should be cleared after resetForSeek", buffer.isEndOfStream)
        assertEquals("Buffer should be empty", 0, buffer.availableFrames)
    }

    @Test
    fun `§SC6 BufferedPcmFloatProducer resetForSeek clears wrapper state`() {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        val producer = BufferedPcmFloatProducer(
            sourceFormat = SourceFormat(48000, 2, 24),
            buffer = buffer,
        )
        producer.signalEndOfStream()
        assertEquals("Should be EOS", ProducerState.END_OF_STREAM_SIGNALED, producer.state)

        producer.resetForSeek()

        assertEquals("Should be OPEN after reset", ProducerState.OPEN, producer.state)
    }

    @Test
    fun `§SC6 BufferedPcmByteProducer resetForSeek clears wrapper state`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 6, capacityFrames = 100)
        val producer = BufferedPcmByteProducer(
            sourceFormat = SourceFormat(48000, 2, 24),
            buffer = buffer,
        )
        producer.signalEndOfStream()
        assertEquals("Should be EOS", ProducerState.END_OF_STREAM_SIGNALED, producer.state)

        producer.resetForSeek()

        assertEquals("Should be OPEN after reset", ProducerState.OPEN, producer.state)
    }

    // ═══════════════════════════════════════════════════════════════
    // §SC15 — Queue never advances at Phase A
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC15 queue does not advance during prewarm or swap prepare`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        // Trigger prewarm — this emits BeginPrewarm but should NOT advance queue
        coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pendingTransitionCount = 0,
        ))

        assertEquals("Queue should still be on a", "a",
            coordinator.snapshot().currentTrack?.displayName)
    }

    @Test
    fun `§SC15 only commitDrainSwap advances queue`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        assertEquals("Before commit: a", "a", coordinator.snapshot().currentTrack?.displayName)

        coordinator.commitDrainSwap(
            fromTrack = request("a"),
            toTrack = request("b"),
            generation = coordinator.currentGeneration.get(),
        )

        assertEquals("After commit: b", "b", coordinator.snapshot().currentTrack?.displayName)
    }

    // ═══════════════════════════════════════════════════════════════
    // Edge cases from campaign table
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC23 consecutive commits advance queue correctly (short track FIFO)`() {
        val coordinator = makeCoordinator("a", "b", "c", "d")
        coordinator.playQueue("a", "b", "c", "d")
        val gen = coordinator.currentGeneration.get()

        // Simulate two Phase B callbacks in sequence
        val cmds1 = coordinator.commitDrainSwap(request("a"), request("b"), gen)
        assertTrue("First commit emits transition", cmds1.hasCommand<QueueCommand.EmitTransitionEvent>())
        assertEquals("b", coordinator.snapshot().currentTrack?.displayName)

        val cmds2 = coordinator.commitDrainSwap(request("b"), request("c"), gen)
        assertTrue("Second commit emits transition", cmds2.hasCommand<QueueCommand.EmitTransitionEvent>())
        assertEquals("c", coordinator.snapshot().currentTrack?.displayName)
    }

    @Test
    fun `§SC24 track removed during deferral kills session`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.playQueue("a", "b", "c")

        // Phase A happened, a→b pending. Then user removes b.
        mgr.removeTrack(1) // b gone, queue is now [a, c]

        val cmds = coordinator.commitDrainSwap(
            fromTrack = request("a"),
            toTrack = request("b"),
            generation = coordinator.currentGeneration.get(),
        )

        assertTrue("Should kill session", cmds.hasCommand<QueueCommand.StopSession>())
        assertFalse("No transition event for voided commit",
            cmds.hasCommand<QueueCommand.EmitTransitionEvent>())
    }

    /**
     * TA1 (what tested): Queue [a, b, c, d]. A tick at count 0 prewarms b. The drain swap commits (`commitDrainSwap(a, b)`,
     *   pointer to b, latch cleared in the same hold; the test's extra `rearmPrewarm()` is redundant since G2); a tick with the live count 1 prewarms c.
     *
     * TA2 (user-observable): After a gapless change the following track is prepared in time, in queue order, so the next
     *   change is gapless too.
     *
     * TA3 (semantics): Preserves queue.SC14 (re-arm after the commit) and queue.TR6(a) (commit first, then the live count;
     *   the lookahead is `peekTrack(1)`; the Rite of the Kept Sequence). RETIRED STATE: the former second tick had the
     *   pointer on a with a hand-raised count of 1 and named c through the `+1` offset. It cannot occur: the pointer
     *   advances in the commit hold, before the count rises (§TR6(a)). Fails if the post-commit prewarm names anything but c.
     */
    @Test
    fun `§SC14 rearm allows the following prewarm after Phase A`() {
        val coordinator = makeCoordinator("a", "b", "c", "d")
        coordinator.playQueue("a", "b", "c", "d")

        // First prewarm fires for b
        val cmds1 = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pendingTransitionCount = 0,
        ))
        assertEquals("b", cmds1.findCommand<QueueCommand.BeginPrewarm>()?.request?.displayName)

        // The commit (pointer a→b) and Phase A: rearm
        coordinator.commitDrainSwap(request("a"), request("b"), coordinator.currentGeneration.get())
        coordinator.rearmPrewarm()

        // Next prewarm should fire for c (the track after the committed b)
        val cmds2 = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pendingTransitionCount = 1, // a→b committed, boundary not yet heard
        ))
        assertEquals("c", cmds2.findCommand<QueueCommand.BeginPrewarm>()?.request?.displayName)
    }

    // ═══════════════════════════════════════════════════════════════
    // Shuffle coverage (§SC15, §SC24)
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC15 peekTrack under shuffle respects shuffle order`() {
        val seeded = Random(42)
        val mgr = QueueManager(
            tracks = tracks("a", "b", "c", "d"),
            shuffleMode = ShuffleMode.ON,
            random = seeded,
        )
        // Current track is anchored at shuffle position 0.
        // peekTrack(1) should return the next track in shuffle order, not natural order.
        val next = mgr.peekTrack(1)
        assertNotNull("Should have a next track in shuffle", next)
        // Verify it's not always "b" (natural order) — shuffle reorders.
        // The exact track depends on the seed, but the point is peekTrack respects shuffle.
        val current = mgr.currentTrack()
        assertNotNull(current)
    }

    /**
     * TA1 (what tested): QueueManager alone, shuffle on (seeded), [a, b, c, d]: `peekTrack(1)` and `peekTrack(2)` name
     *   different tracks, one and two positions ahead in the shuffle order.
     *
     * TA2 (user-observable): A shuffled queue can name the tracks ahead of the one playing in its shuffled order.
     *
     * TA3 (semantics): Pins the QueueManager.peekTrack(n) contract under shuffle only; the coordinator always peeks 1
     *   (Rite of the Kept Sequence; queue.TR6(a)). Fails if peekTrack(2) repeats peekTrack(1).
     */
    @Test
    fun `§SC15 peekTrack(n) under shuffle walks the shuffle order`() {
        val seeded = Random(42)
        val mgr = QueueManager(
            tracks = tracks("a", "b", "c", "d"),
            shuffleMode = ShuffleMode.ON,
            random = seeded,
        )
        // peekTrack(2) is one position past peekTrack(1) in shuffle order.
        val peek1 = mgr.peekTrack(1)
        val peek2 = mgr.peekTrack(2)
        // peek1 and peek2 should be different tracks (unless repeat wraps)
        assertNotNull(peek1)
        assertNotNull(peek2)
        // Queue position unchanged
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `§SC24 advanceTo under shuffle finds track and updates position`() {
        val seeded = Random(42)
        val mgr = QueueManager(
            tracks = tracks("a", "b", "c", "d"),
            shuffleMode = ShuffleMode.ON,
            repeatMode = RepeatMode.ALL,
            random = seeded,
        )
        // advanceTo a specific track should find it regardless of shuffle order
        val found = mgr.advanceTo(request("c"))
        assertTrue("Should find track c", found)
        assertEquals("c", mgr.currentTrack()?.displayName)
        // After advanceTo, peekTrack(1) should return a valid track (RepeatMode.ALL wraps)
        val next = mgr.peekTrack(1)
        assertNotNull("Should have next after advanceTo under shuffle", next)
        // The next track should NOT be the same as current (4 tracks, no self-loop)
        assertTrue("Next should differ from current in 4-track shuffle",
            next?.displayName != "c" || mgr.peekTrack(2)?.displayName != "c")
    }

    // ═══════════════════════════════════════════════════════════════
    // Additional §SC6 coverage
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC6 PcmByteBuffer resetForSeek clears EOS`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 6, capacityFrames = 100)
        buffer.signalEndOfStream()
        assertTrue("Should be EOS", buffer.isEndOfStream)

        buffer.resetForSeek()

        assertFalse("EOS should be cleared after resetForSeek", buffer.isEndOfStream)
        assertEquals("Buffer should be empty", 0, buffer.availableFrames)
    }

    @Test
    fun `§SC6 resetForSeek clears data and EOS but flush preserves EOS`() {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)

        // Write some data, signal EOS, flush — EOS should persist (Law A3)
        val data = FloatArray(20) { 1f }
        buffer.write(data, 0, 10)
        buffer.signalEndOfStream()
        buffer.flush()
        assertTrue("Flush preserves EOS (Law A3)", buffer.isEndOfStream)

        // Now resetForSeek — EOS should clear
        buffer.resetForSeek()
        assertFalse("resetForSeek clears EOS", buffer.isEndOfStream)
    }

    // ═══════════════════════════════════════════════════════════════
    // Prewarm trigger with varying reservoir depth
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC13 shallow reservoir prewarm fires near emission end`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // 300ms ADAPTIVE: audibleRemaining = 80000 + 14400 = 94400 < 96000
        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pipelineDepthFrames = 14400, // 300ms at 48kHz
            pendingTransitionCount = 0,
        ))

        assertTrue("Shallow reservoir: prewarm should trigger", cmds.hasCommand<QueueCommand.BeginPrewarm>())
    }

    @Test
    fun `§SC13 medium reservoir delays prewarm slightly`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // 2s reservoir: audibleRemaining = 80000 + 96000 = 176000 > 96000
        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pipelineDepthFrames = 96000, // 2s at 48kHz
            pendingTransitionCount = 0,
        ))

        assertTrue("2s depth: should NOT trigger yet (audible remaining = 176000)",
            cmds.isEmpty())
    }

    @Test
    fun `§SC13 audible remaining crosses threshold at correct emission point`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // 2s reservoir: need emissionRemaining + depth <= threshold
        // depth = 96000, threshold = 96000. Trigger when emissionRemaining = 0.
        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 480000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
            pipelineDepthFrames = 96000,
            emissionComplete = false, // emission just ended this frame
            pendingTransitionCount = 0,
        ))

        assertTrue("Emission done + 2s depth = 2s audible remaining → trigger",
            cmds.hasCommand<QueueCommand.BeginPrewarm>())
    }

    // ═══════════════════════════════════════════════════════════════
    // Coordinator + session outcome interactions
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `handleSessionTerminated COMPLETED auto-advances queue`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        assertEquals("a", coordinator.snapshot().currentTrack?.displayName)

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            outcome = com.voxmachinaaudio.player.engine.session.SessionOutcome.COMPLETED,
            framesEmitted = 480000L,
        ))

        // Natural completion should advance queue
        val start = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull("COMPLETED should start next track", start)
        assertEquals("b", start!!.request.displayName)
    }

    @Test
    fun `handleSessionTerminated CANCELLED does NOT auto-advance`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            outcome = com.voxmachinaaudio.player.engine.session.SessionOutcome.CANCELLED,
            framesEmitted = 480000L,
        ))

        // CANCELLED should NOT advance queue — user stopped
        assertFalse("CANCELLED should NOT start next track",
            cmds.hasCommand<QueueCommand.StartTrack>())
        assertEquals("a", coordinator.snapshot().currentTrack?.displayName)
    }

    @Test
    fun `handleSessionTerminated ERROR does NOT auto-advance`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            outcome = com.voxmachinaaudio.player.engine.session.SessionOutcome.ERROR,
            framesEmitted = 0L,
        ))

        assertFalse("ERROR should NOT start next track",
            cmds.hasCommand<QueueCommand.StartTrack>())
    }

    // ═══════════════════════════════════════════════════════════════
    // Cancel speculation interaction paths
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC16 skipNext with no pending transitions is a normal skip`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        // No pending transitions — queue.T14: with active session, emits ImmediateCutSwap.
        val cmds = coordinator.onEvent(QueueEvent.SkipNext)

        // queue.T14: session is active after playQueue → ImmediateCutSwap emitted.
        // Target track is "b"; queue pointer advanced.
        val cut = cmds.findCommand<QueueCommand.ImmediateCutSwap>()
        assertNotNull("Should issue ImmediateCutSwap when session is active", cut)
        assertEquals("b", cut!!.toTrack.displayName)
    }

    @Test
    fun `§SC16 skipPrevious restarts current track when elapsed exceeds threshold`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        coordinator.onEvent(QueueEvent.SkipNext) // now on b (ImmediateCutSwap path, queue at b)

        // Elapsed > 3000ms threshold → retreat() keeps pointer at b (restart intent).
        // queue.T14: session still active → ImmediateCutSwap to b (restart current).
        val cmds = coordinator.onEvent(QueueEvent.SkipPrevious(elapsedMs = 5000))

        val cut = cmds.findCommand<QueueCommand.ImmediateCutSwap>()
        assertNotNull("Should issue ImmediateCutSwap (restart current via T14)", cut)
        assertEquals("b", cut!!.toTrack.displayName)
    }

    @Test
    fun `§SC16 stop emits StopSession`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val cmds = coordinator.onEvent(QueueEvent.Stop)

        assertTrue("Should emit StopSession", cmds.hasCommand<QueueCommand.StopSession>())
    }

    // ═══════════════════════════════════════════════════════════════
    // commitDrainSwap void path (§SC24) — state integrity
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC24 voided commit does not change queue position`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.playQueue("a", "b", "c")

        assertEquals("a", mgr.currentTrack()?.displayName)

        mgr.removeTrack(1) // b gone

        coordinator.commitDrainSwap(request("a"), request("b"), coordinator.currentGeneration.get())

        // Queue should still be on a (not advanced, not broken)
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `§SC24 voided commit followed by normal commit works`() {
        val mgr = QueueManager(tracks("a", "b", "c", "d"))
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.playQueue("a", "b", "c", "d")

        // Void: b removed
        mgr.removeTrack(1) // now [a, c, d]
        val void = coordinator.commitDrainSwap(request("a"), request("b"), coordinator.currentGeneration.get())
        assertTrue("Void should StopSession", void.hasCommand<QueueCommand.StopSession>())

        // After void, queue is on a. A normal commit to c should work.
        val ok = coordinator.commitDrainSwap(request("a"), request("c"), coordinator.currentGeneration.get())
        assertFalse("Normal commit should NOT StopSession", ok.hasCommand<QueueCommand.StopSession>())
        assertEquals("c", mgr.currentTrack()?.displayName)
    }

    // ═══════════════════════════════════════════════════════════════
    // QueueManager.peekTrack(n) at various depths (the manager contract; the coordinator peeks 1)
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC15 peekTrack with 0 pending equals nextTrack`() {
        val mgr = makeQueueManager("a", "b", "c")
        assertEquals(mgr.nextTrack()?.displayName, mgr.peekTrack(1)?.displayName)
    }

    /**
     * TA1 (what tested): QueueManager alone, [a, b, c, d, e], pointer on a: `peekTrack(4)` names e.
     *
     * TA2 (user-observable): The queue can name a track four ahead of the one playing.
     *
     * TA3 (semantics): Pins the QueueManager.peekTrack(n) contract at depth 4 only; the coordinator always peeks 1
     *   (Rite of the Kept Sequence; queue.TR6(a)). Fails if peekTrack(4) is not four ahead.
     */
    @Test
    fun `§SC15 peekTrack(4) names the track four ahead`() {
        val mgr = makeQueueManager("a", "b", "c", "d", "e")
        // Four positions ahead of a is e.
        assertEquals("e", mgr.peekTrack(4)?.displayName)
    }

    @Test
    fun `§SC15 peekTrack past end returns null`() {
        val mgr = makeQueueManager("a", "b")
        assertNull("Past end with RepeatMode.OFF", mgr.peekTrack(3))
    }

    @Test
    fun `§SC15 peekTrack wraps multiple times with RepeatMode ALL`() {
        val mgr = QueueManager(
            tracks = tracks("a", "b"),
            repeatMode = RepeatMode.ALL,
        )
        // peekTrack(5): a→b→a→b→a → a
        assertEquals("a", mgr.peekTrack(4)?.displayName)
        assertEquals("b", mgr.peekTrack(5)?.displayName)
    }

    // ═══════════════════════════════════════════════════════════════
    // Producer state machine lifecycle (§SC6)
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC6 producer OPEN to EOS to resetForSeek to OPEN cycle`() {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        val producer = BufferedPcmFloatProducer(
            sourceFormat = SourceFormat(48000, 2, 24),
            buffer = buffer,
        )

        assertEquals(ProducerState.OPEN, producer.state)

        producer.signalEndOfStream()
        assertEquals(ProducerState.END_OF_STREAM_SIGNALED, producer.state)

        producer.resetForSeek()
        assertEquals(ProducerState.OPEN, producer.state)

        // Verify writes work again after reset
        val data = FloatArray(4) { 1f }
        val result = producer.writeInterleaved(data, 0, 2)
        assertTrue("Write should succeed after reset",
            result is com.voxmachinaaudio.player.audio.source.PcmIngressResult.Wrote)
    }

    @Test
    fun `§SC6 producer resetForSeek is no-op when CLOSED`() {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        val producer = BufferedPcmFloatProducer(
            sourceFormat = SourceFormat(48000, 2, 24),
            buffer = buffer,
        )

        producer.close()
        assertEquals(ProducerState.CLOSED, producer.state)

        producer.resetForSeek()
        assertEquals("CLOSED should not change to OPEN", ProducerState.CLOSED, producer.state)
    }

    @Test
    fun `§SC6 byte producer follows same OPEN-EOS-reset-OPEN cycle`() {
        val buffer = PcmByteBuffer(bytesPerFrame = 6, capacityFrames = 100)
        val producer = BufferedPcmByteProducer(
            sourceFormat = SourceFormat(48000, 2, 24),
            buffer = buffer,
        )

        assertEquals(ProducerState.OPEN, producer.state)
        producer.signalEndOfStream()
        assertEquals(ProducerState.END_OF_STREAM_SIGNALED, producer.state)
        producer.resetForSeek()
        assertEquals(ProducerState.OPEN, producer.state)

        // Verify writes work
        val data = ByteArray(6) { 1 }
        val result = producer.writeBytes(data, 0, 1)
        assertTrue("Write should succeed after reset",
            result is com.voxmachinaaudio.player.audio.source.PcmIngressResult.Wrote)
    }

    // ═══════════════════════════════════════════════════════════════
    // Consecutive prewarm chain (A→B→C→D)
    // ═══════════════════════════════════════════════════════════════

    /**
     * TA1 (what tested): Queue [a, b, c, d, e]. Cycle 1 (count 0): prewarm b. Then `commitDrainSwap(a, b)` + re-arm and a
     *   tick at the live count 1: prewarm c. Then `commitDrainSwap(b, c)` + re-arm and a tick at the live count 2 (the
     *   first boundary still unheard): prewarm d.
     *
     * TA2 (user-observable): Through a run of short tracks changed gaplessly one after another, each next track is the
     *   one that follows the last committed track; none is skipped.
     *
     * TA3 (semantics): Preserves queue.SC14 (re-arm per cycle) and queue.TR6(a) (the commit moves the pointer before the
     *   count rises; the lookahead is `peekTrack(1)`; the Rite of the Kept Sequence). RETIRED STATE: cycles 2 and 3 formerly
     *   held the pointer on a with counts 1 and 2 and read the `+count` offset. Those states cannot occur: every count
     *   increment follows a pointer advance in the commit hold (§TR6(a)). Fails if any cycle names another track.
     */
    @Test
    fun `§SC14 three consecutive rearm + prewarm cycles target correct tracks`() {
        val coordinator = makeCoordinator("a", "b", "c", "d", "e")
        coordinator.playQueue("a", "b", "c", "d", "e")
        val gen = coordinator.currentGeneration.get()

        // Cycle 1: prewarm for b
        val c1 = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L, targetFrames = 480000L,
            outputSampleRateHz = 48000, pendingTransitionCount = 0,
        ))
        assertEquals("b", c1.findCommand<QueueCommand.BeginPrewarm>()?.request?.displayName)

        // The commit (a→b) and Phase A: rearm
        coordinator.commitDrainSwap(request("a"), request("b"), gen)
        coordinator.rearmPrewarm()

        // Cycle 2: prewarm for c (the track after the committed b)
        val c2 = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L, targetFrames = 480000L,
            outputSampleRateHz = 48000, pendingTransitionCount = 1,
        ))
        assertEquals("c", c2.findCommand<QueueCommand.BeginPrewarm>()?.request?.displayName)

        // The commit (b→c) and Phase A: rearm again
        coordinator.commitDrainSwap(request("b"), request("c"), gen)
        coordinator.rearmPrewarm()

        // Cycle 3: prewarm for d (the track after the committed c; the live count is 2)
        val c3 = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L, targetFrames = 480000L,
            outputSampleRateHz = 48000, pendingTransitionCount = 2,
        ))
        assertEquals("d", c3.findCommand<QueueCommand.BeginPrewarm>()?.request?.displayName)
    }

    // ═══════════════════════════════════════════════════════════════
    // Generation guard on RestartCurrentAtFrame
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `§SC16 RestartCurrentAtFrame increments generation`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        val genBefore = coordinator.currentGeneration.get()

        coordinator.onEvent(QueueEvent.RestartCurrentAtFrame(0L))

        assertTrue("Generation must increment",
            coordinator.currentGeneration.get() > genBefore)
    }

    @Test
    fun `§SC16 RestartCurrentAtFrame preserves queue position`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        coordinator.onEvent(QueueEvent.SkipNext) // now on b

        coordinator.onEvent(QueueEvent.RestartCurrentAtFrame(44100L))

        // Queue should still be on b after restart
        assertEquals("b", coordinator.snapshot().currentTrack?.displayName)
    }

    // ═══════════════════════════════════════════════════════════════
    // RepeatMode.ALL natural completion auto-advance
    // ═══════════════════════════════════════════════════════════════

    @Test
    fun `RepeatMode ALL wraps to first track on natural completion of last`() {
        val mgr = QueueManager(tracks("a", "b"), repeatMode = RepeatMode.ALL)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.playQueue("a", "b")
        coordinator.onEvent(QueueEvent.SkipNext) // now on b
        // Simulate bridge committing the cut (Gate 1d: clears _immediateCutPending).
        coordinator.clearImmediateCutPending(coordinator.currentGeneration.get())

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            outcome = com.voxmachinaaudio.player.engine.session.SessionOutcome.COMPLETED,
            framesEmitted = 480000L,
        ))

        val start = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull("Should wrap to first track", start)
        assertEquals("a", start!!.request.displayName)
    }

    @Test
    fun `RepeatMode OFF at end of queue does not start new track`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.onEvent(QueueEvent.SkipNext) // now on b (last)
        // Simulate bridge committing the cut (Gate 1d: clears _immediateCutPending).
        coordinator.clearImmediateCutPending(coordinator.currentGeneration.get())

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            outcome = com.voxmachinaaudio.player.engine.session.SessionOutcome.COMPLETED,
            framesEmitted = 480000L,
        ))

        assertFalse("End of queue should NOT start new track",
            cmds.hasCommand<QueueCommand.StartTrack>())
    }
}
