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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class PlaybackQueueCoordinatorTest {

    /**
     * TA1: Feeds the real coordinator a Ready next track with a captured Wide pair for both regime-break and same-regime
     *   transitions; requires the emitted StartTrack or SwapSource command to carry the identical pair.
     * TA2: A prepared track keeps its chosen format whether transition requires a session restart or a drain-swap.
     * TA3: Wide Measure I2: immutable target propagation crosses both queue adoption doors without consulting live edits.
     */
    @Test
    fun `Wide target snapshot crosses restart and drain swap commands`() {
        val captured = com.voxmachinaaudio.player.common.WideOutputTarget(96_000, 16)
        for (feasibility in listOf(TransitionFeasibility.REGIME_BREAK, TransitionFeasibility.SAME_RENDER_REGIME)) {
            val coordinator = makeCoordinator("a", "b")
            coordinator.playQueue("a", "b")
            if (feasibility == TransitionFeasibility.SAME_RENDER_REGIME) coordinator.onEvent(inTailPacingUpdate())
            val ready = PrewarmContext.Ready(
                request("b"), createFakePayload(), testRegime, feasibility, coordinator.currentGeneration.get(),
                wideOutputTargetSnapshot = captured,
            )
            val prepared = coordinator.onEvent(QueueEvent.PrewarmUpdated(ready))
            if (feasibility == TransitionFeasibility.SAME_RENDER_REGIME) {
                assertEquals(captured, prepared.filterIsInstance<QueueCommand.SwapSource>().single().wideOutputTargetSnapshot)
            } else {
                val completed = coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 100_000L))
                assertEquals(captured, completed.filterIsInstance<QueueCommand.StartTrack>().single().wideOutputTargetSnapshot)
            }
        }
    }

    private val testRegime = TransportRegime(
        alternateSetting = 2,
        sampleRateHz = 48000,
        channelCount = 2,
        bitResolution = 24,
        subslotSize = 3,
        payloadFormat = PayloadFormat.S24_3LE,
        descriptorBitDepth = 24,
        realizedCase = AdmissionCase.NATIVE,
    )

    private fun request(name: String) = OneFilePlaybackRequest(
        uriString = "content://test/$name",
        displayName = name,
    )

    private fun tracks(vararg names: String) = names.map { request(it) }

    private fun createFakePayload(): SessionPayload.FloatPayload =
        SessionPayload.FloatPayload(createFakePipeline())

    private fun createFakePipeline(): BufferedSourcePipeline.Pipeline {
        val fakeSource = object : PcmFloatSource {
            override val sampleRateHz = 48000
            override val channelCount = 2
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        return BufferedSourcePipeline.Pipeline(
            source = fakeSource,
            producerThread = Thread {},
            format = SourceFormat(48000, 2, 24),
            readyLatch = CountDownLatch(0),
            stopFlag = AtomicBoolean(false),
            upstream = fakeSource,
            buffer = com.voxmachinaaudio.player.audio.source.PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
        )
    }

    private fun makeCoordinator(vararg names: String): PlaybackQueueCoordinator {
        val mgr = QueueManager(tracks(*names))
        return PlaybackQueueCoordinator(mgr)
    }

    private fun PlaybackQueueCoordinator.playQueue(vararg names: String): List<QueueCommand> {
        return onEvent(QueueEvent.PlayQueue(tracks(*names)))
    }

    // ---- Helpers for command inspection ----

    private inline fun <reified T : QueueCommand> List<QueueCommand>.findCommand(): T? =
        filterIsInstance<T>().firstOrNull()

    private inline fun <reified T : QueueCommand> List<QueueCommand>.hasCommand(): Boolean =
        any { it is T }

    private inline fun <reified T : QueueCommand> List<QueueCommand>.commandCount(): Int =
        count { it is T }

    // ---- PlayQueue ----

    @Test
    fun `PlayQueue starts first track with cold start`() {
        val coordinator = makeCoordinator("a", "b", "c")
        val cmds = coordinator.playQueue("a", "b", "c")

        val start = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull("Should issue StartTrack", start)
        assertEquals("a", start!!.request.displayName)
        assertNull("First track has no pre-warmed payload", start.payload)
    }

    // ---- Skip during playback ----

    @Test
    fun `skip next -- generation incremented before any other action`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        val genBefore = coordinator.currentGeneration.get()

        val cmds = coordinator.onEvent(QueueEvent.SkipNext)

        assertTrue("Generation should increment", coordinator.currentGeneration.get() > genBefore)
        // queue.T14: with active session, ImmediateCutSwap is emitted; target is "b".
        // StartTrack is absent (bridge handles the session handoff asynchronously).
        val cut = cmds.findCommand<QueueCommand.ImmediateCutSwap>()
        assertEquals("b", cut?.toTrack?.displayName)
    }

    @Test
    fun `skip next -- stale pre-warm cancelled`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        // Simulate pre-warm in progress
        coordinator.onEvent(QueueEvent.PrewarmUpdated(
            PrewarmContext.Building(request("b"), coordinator.currentGeneration.get())))

        val cmds = coordinator.onEvent(QueueEvent.SkipNext)
        assertTrue("CancelPrewarm issued", cmds.hasCommand<QueueCommand.CancelPrewarm>())
    }

    @Test
    fun `skip next -- new track started`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        val cmds = coordinator.onEvent(QueueEvent.SkipNext)
        // queue.T14: with an active session, coordinator emits ImmediateCutSwap instead of
        // StartTrack. The bridge handles the actual session handoff asynchronously.
        val cut = cmds.findCommand<QueueCommand.ImmediateCutSwap>()
        assertNotNull("ImmediateCutSwap should be issued when session is active", cut)
        assertEquals("b", cut!!.toTrack.displayName)
        // Queue has been advanced — snapshot reflects the new track.
        assertEquals("b", coordinator.snapshot().currentTrack?.displayName)
    }

    // ---- Skip during pre-warm building ----

    @Test
    fun `skip during pre-warm building -- generation incremented`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        coordinator.onEvent(QueueEvent.PrewarmUpdated(
            PrewarmContext.Building(request("b"), coordinator.currentGeneration.get())))

        val genBefore = coordinator.currentGeneration.get()
        coordinator.onEvent(QueueEvent.SkipNext)
        assertTrue(coordinator.currentGeneration.get() > genBefore)
    }

    // ---- Skip during pre-warm ready ----

    @Test
    fun `skip during pre-warm ready SAME_REGIME -- queue still on a, skip moves to b`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, coordinator.currentGeneration.get())
        // §TR6: swap prepared but queue NOT advanced — current is still "a"
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))
        assertEquals("a", coordinator.snapshot().currentTrack?.displayName)

        // Skip: session is active → queue.T14 path. Queue advances to "b", ImmediateCutSwap emitted.
        val cmds = coordinator.onEvent(QueueEvent.SkipNext)
        val cut = cmds.findCommand<QueueCommand.ImmediateCutSwap>()
        assertNotNull("ImmediateCutSwap should be issued", cut)
        assertEquals("b", cut!!.toTrack.displayName)
        assertEquals("b", coordinator.snapshot().currentTrack?.displayName)
    }

    @Test
    fun `skip during pre-warm ready REGIME_BREAK -- cancels pre-warm`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        val differentRegime = testRegime.copy(sampleRateHz = 96000)
        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            differentRegime, TransitionFeasibility.REGIME_BREAK, coordinator.currentGeneration.get())
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        // Pre-warm was NOT consumed (REGIME_BREAK deferred). Skip cancels it.
        val cmds = coordinator.onEvent(QueueEvent.SkipNext)
        assertTrue("CancelPrewarm issued", cmds.hasCommand<QueueCommand.CancelPrewarm>())
    }

    // ---- 5 rapid skips ----

    @Test
    fun `5 rapid skips -- only final target starts a session`() {
        val coordinator = makeCoordinator("a", "b", "c", "d", "e", "f")
        coordinator.playQueue("a", "b", "c", "d", "e", "f")

        // 5 rapid skips — the adapter stops intermediate sessions
        for (i in 1..5) {
            coordinator.onEvent(QueueEvent.SkipNext)
        }

        val snap = coordinator.snapshot()
        assertEquals("f", snap.currentTrack?.displayName)
        assertEquals(5, snap.currentIndex)
        // PlayQueue increments generation to 1, then 5 skips → 6
        assertEquals(6L, coordinator.currentGeneration.get())
    }

    @Test
    fun `5 rapid skips -- generation reflects skip count`() {
        val coordinator = makeCoordinator("a", "b", "c", "d", "e", "f")
        coordinator.playQueue("a", "b", "c", "d", "e", "f")

        val genAfterPlay = coordinator.currentGeneration.get()
        repeat(5) { coordinator.onEvent(QueueEvent.SkipNext) }
        assertEquals(genAfterPlay + 5, coordinator.currentGeneration.get())
    }

    // ---- Pre-warm Ready + SAME_RENDER_REGIME → immediate SwapSource (TRANSITION_CHARTER T1, SOURCE_SWAP) ----

    @Test
    fun `prewarm ready SAME_RENDER_REGIME -- SwapSource emitted, no transition event`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Arm prewarm: in-tail tick sets _prewarmTriggered=true (required by Errant-3 guard).
        coordinator.onEvent(inTailPacingUpdate())

        val pipeline = createFakePipeline()
        val payload = SessionPayload.FloatPayload(pipeline)
        val gen = coordinator.currentGeneration.get()
        val readyCtx = PrewarmContext.Ready(
            request("b"), payload,
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)

        // §TR6: PrewarmUpdated emits SwapSource (deferred) — no transition event, no queue advance
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        val swap = cmds.findCommand<QueueCommand.SwapSource>()
        assertNotNull("SwapSource should be emitted on prewarm ready", swap)
        assertEquals(SessionPayload.FloatPayload(pipeline), swap!!.payload)
        assertEquals("b", swap.request.displayName)

        // No StopSession, no transition event (deferred to commit)
        assertFalse("No StopSession for same-regime swap", cmds.hasCommand<QueueCommand.StopSession>())
        assertFalse("No transition event at prepare time (H1)", cmds.hasCommand<QueueCommand.EmitTransitionEvent>())
    }

    @Test
    fun `prewarm ready SAME_RENDER_REGIME -- commit emits transition event before snapshot`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val gen = coordinator.currentGeneration.get()
        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        // §TR6: transition event and snapshot deferred to commitDrainSwap
        val commitCmds = coordinator.commitDrainSwap(request("a"), request("b"), gen)

        // Law D3: EmitTransitionEvent before PublishSnapshot
        val eventIdx = commitCmds.indexOfFirst { it is QueueCommand.EmitTransitionEvent }
        val snapIdx = commitCmds.indexOfFirst { it is QueueCommand.PublishSnapshot }
        assertTrue("Transition event must precede snapshot", eventIdx < snapIdx)
        assertTrue("Transition event must exist", eventIdx >= 0)
    }

    @Test
    fun `prewarm ready SAME_RENDER_REGIME -- queue advances on commit, not prepare`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        val gen = coordinator.currentGeneration.get()
        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        // §TR6: queue NOT advanced at prepare time (H2)
        assertEquals("a", coordinator.snapshot().currentTrack?.displayName)

        // Queue advances on commit
        coordinator.commitDrainSwap(request("a"), request("b"), gen)
        assertEquals("b", coordinator.snapshot().currentTrack?.displayName)
    }

    // ---- Pre-warm Ready + REGIME_BREAK → deferred to session termination (TRANSITION_CHARTER T1, TRANSPORT_CYCLE; queue.TP4) ----

    @Test
    fun `prewarm ready REGIME_BREAK -- no immediate swap, waits for session termination`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val differentRegime = testRegime.copy(sampleRateHz = 96000)
        val gen = coordinator.currentGeneration.get()
        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            differentRegime, TransitionFeasibility.REGIME_BREAK, gen)
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        // No SwapSource — regime break deferred
        assertFalse("No SwapSource for REGIME_BREAK", cmds.hasCommand<QueueCommand.SwapSource>())
        // Queue should NOT advance yet
        assertEquals("a", coordinator.snapshot().currentTrack?.displayName)
    }

    @Test
    fun `prewarm ready REGIME_BREAK -- session termination uses StartTrack`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val pipeline = createFakePipeline()
        val payload = SessionPayload.FloatPayload(pipeline)
        val differentRegime = testRegime.copy(sampleRateHz = 96000)
        val gen = coordinator.currentGeneration.get()
        val readyCtx = PrewarmContext.Ready(
            request("b"), payload,
            differentRegime, TransitionFeasibility.REGIME_BREAK, gen)
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        // Now session terminates naturally
        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.COMPLETED, 100000L))

        val start = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull("StartTrack should be issued for REGIME_BREAK", start)
        assertEquals(payload, start!!.payload)
        assertEquals("b", start.request.displayName)
    }

    // ---- Natural completion — pre-warm failed ----

    @Test
    fun `natural completion with pre-warm failed -- degrades to cold start`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val gen = coordinator.currentGeneration.get()
        coordinator.onEvent(QueueEvent.PrewarmUpdated(
            PrewarmContext.Failed(request("b"), "test failure", gen)))

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.COMPLETED, 100000L))

        val start = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull("Should cold-start next track", start)
        assertNull("No payload for cold start", start!!.payload)
        assertEquals("b", start.request.displayName)
    }

    // ---- Natural completion — no next track ----

    @Test
    fun `natural completion with no next track RepeatMode OFF -- queue ends`() {
        val coordinator = makeCoordinator("a")
        coordinator.playQueue("a")

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.COMPLETED, 100000L))

        val start = cmds.findCommand<QueueCommand.StartTrack>()
        assertNull("No StartTrack when queue ends", start)
    }

    // ---- RepeatMode.ONE loop ----

    @Test
    fun `RepeatMode ONE -- generation incremented at intent issuance`() {
        val mgr = QueueManager(tracks("a", "b"), repeatMode = RepeatMode.ONE)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(tracks("a", "b")))

        val genBefore = coordinator.currentGeneration.get()
        coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 100000L))

        assertTrue("Generation should increment for repeat-one loop",
            coordinator.currentGeneration.get() > genBefore)
    }

    @Test
    fun `RepeatMode ONE -- restarts same track`() {
        val mgr = QueueManager(tracks("a", "b"), repeatMode = RepeatMode.ONE)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(tracks("a", "b")))

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.COMPLETED, 100000L))

        val start = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull(start)
        assertEquals("a", start!!.request.displayName)
    }

    // ---- RepeatMode.ALL wrap ----

    @Test
    fun `RepeatMode ALL -- wraps from last to first`() {
        val mgr = QueueManager(tracks("a", "b"), repeatMode = RepeatMode.ALL)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(tracks("a", "b")))

        // Skip to last track
        coordinator.onEvent(QueueEvent.SkipNext) // now at "b"
        // Simulate bridge committing the cut (Gate 1d: clears _immediateCutPending).
        coordinator.clearImmediateCutPending(coordinator.currentGeneration.get())

        // Complete last track
        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.COMPLETED, 100000L))

        val start = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull(start)
        assertEquals("a", start!!.request.displayName) // wrapped
    }

    // ---- TransitionFeasibility in QueueSnapshot ----

    @Test
    fun `SAME_RENDER_REGIME prewarm consumed immediately -- snapshot shows null feasibility`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Arm prewarm: in-tail tick sets _prewarmTriggered=true (required by Errant-3 guard).
        coordinator.onEvent(inTailPacingUpdate())

        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, coordinator.currentGeneration.get())
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        // Prewarm consumed by SwapSource → context is Idle → snapshot feasibility null
        val snap = coordinator.snapshot()
        assertNull(snap.transitionFeasibility)
    }

    @Test
    fun `REGIME_BREAK prewarm stored -- snapshot shows feasibility`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val differentRegime = testRegime.copy(sampleRateHz = 44100)
        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            differentRegime, TransitionFeasibility.REGIME_BREAK, coordinator.currentGeneration.get())
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        // REGIME_BREAK prewarm stored, not consumed → snapshot shows feasibility
        val snap = coordinator.snapshot()
        assertEquals(TransitionFeasibility.REGIME_BREAK, snap.transitionFeasibility)
    }

    // ---- TransitionCommitPath in diagnostics ----

    @Test
    fun `skip emits COLD_START commitPath`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val cmds = coordinator.onEvent(QueueEvent.SkipNext)
        // queue.T14: with active session, ImmediateCutSwap is emitted.
        // Transition event and snapshot are deferred to commitImmediateCut at cut time.
        // commitImmediateCut emits SOURCE_SWAP (not COLD_START) — the T14 path.
        // Fallback (cold-start) emits COLD_START via fallThroughToColdStart.
        val cut = cmds.findCommand<QueueCommand.ImmediateCutSwap>()
        if (cut != null) {
            // T14 path: no transition event in coordinator commands.
            assertFalse("No transition event in ImmediateCutSwap coordinator commands",
                cmds.hasCommand<QueueCommand.EmitTransitionEvent>())
        } else {
            // Cold-start path (no active session): COLD_START commit path.
            val event = cmds.findCommand<QueueCommand.EmitTransitionEvent>()!!.event
            assertEquals(TransitionCommitPath.COLD_START, event.commitPath)
            val snap = cmds.findCommand<QueueCommand.PublishSnapshot>()!!.snapshot
            assertEquals(TransitionCommitPath.COLD_START, snap.lastCommitPath)
        }
    }

    @Test
    fun `SAME_RENDER_REGIME commit emits SOURCE_SWAP commitPath`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Arm prewarm: in-tail tick sets _prewarmTriggered=true (required by the Errant-3 guard in
        // handlePrewarmUpdated — a Ready only stages a SwapSource when prewarm intent is live). This
        // matches production ordering: BeginPrewarm fires from the pacing tail before any Ready arrives.
        coordinator.onEvent(inTailPacingUpdate())

        val gen = coordinator.currentGeneration.get()
        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        val prewarmCmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        // The full production path must fire: handlePrewarmUpdated stages the drain-swap (SwapSource
        // emitted) — not merely the isolated commitDrainSwap call below. Without this assertion the
        // test would pass even if the Errant-3 guard dropped the swap.
        assertNotNull(
            "SAME_RENDER_REGIME Ready with live intent must emit SwapSource via handlePrewarmUpdated",
            prewarmCmds.findCommand<QueueCommand.SwapSource>(),
        )

        // §TR6: transition event emitted at commit time, not prepare time
        val commitCmds = coordinator.commitDrainSwap(request("a"), request("b"), gen)

        val event = commitCmds.findCommand<QueueCommand.EmitTransitionEvent>()!!.event
        assertEquals(TransitionCommitPath.SOURCE_SWAP, event.commitPath)

        val snap = commitCmds.findCommand<QueueCommand.PublishSnapshot>()!!.snapshot
        assertEquals(TransitionCommitPath.SOURCE_SWAP, snap.lastCommitPath)
    }

    // ---- Constitutional Amendment Phase II Gate II.1: HC4 regression tests ----
    //
    // Under the narrowed recomputeStructuralConfigStale, convolver-axis
    // events (IR swap, master-enable transition) no longer force
    // TRANSPORT_CYCLE. Drain-swap remains eligible across those transitions.
    // Tests A and B drive the coordinator through a SAME_RENDER_REGIME Ready
    // context with structuralConfigStale=false (representing "engine hot-
    // swapped the convolver processor, no structural axis moved") and assert
    // the commitPath is SOURCE_SWAP. Test C is the control: fidelity policy
    // change is a structural axis — stale flag set true — and drain-swap
    // must be rejected → TRANSPORT_CYCLE.

    @Test
    fun `IR swap leaves drain-swap eligible -- SOURCE_SWAP commitPath after IR change`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Phase II D1: IR swap does NOT flip structuralConfigStale. The
        // engine hot-swaps the ConvolverProcessor via applyConvolverHotSwap()
        // and recomputeStructuralConfigStale() stays false because convolver
        // is no longer a structural axis.
        coordinator.structuralConfigStale = false

        // Arm prewarm: in-tail tick sets _prewarmTriggered=true (required by Errant-3 guard).
        coordinator.onEvent(inTailPacingUpdate())

        val gen = coordinator.currentGeneration.get()
        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        val prewarmCmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        // Drain-swap must have been emitted (SwapSource present).
        assertNotNull(
            "Drain-swap SwapSource must be emitted post-IR-swap (Phase II D1)",
            prewarmCmds.findCommand<QueueCommand.SwapSource>(),
        )

        // Commit the deferred drain-swap and verify SOURCE_SWAP.
        val commitCmds = coordinator.commitDrainSwap(request("a"), request("b"), gen)
        val event = commitCmds.findCommand<QueueCommand.EmitTransitionEvent>()!!.event
        assertEquals(TransitionCommitPath.SOURCE_SWAP, event.commitPath)

        val snap = commitCmds.findCommand<QueueCommand.PublishSnapshot>()!!.snapshot
        assertEquals(TransitionCommitPath.SOURCE_SWAP, snap.lastCommitPath)
    }

    @Test
    fun `Convolver master enable transition leaves drain-swap eligible -- SOURCE_SWAP commitPath after enable toggle`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Phase II D2: convolver master-enable transition does NOT flip
        // structuralConfigStale. The engine hot-swaps the processor and the
        // narrowed recompute leaves the flag false.
        coordinator.structuralConfigStale = false

        // Arm prewarm: in-tail tick sets _prewarmTriggered=true (required by Errant-3 guard).
        coordinator.onEvent(inTailPacingUpdate())

        val gen = coordinator.currentGeneration.get()
        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        val prewarmCmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        assertNotNull(
            "Drain-swap SwapSource must be emitted post-convolver-enable (Phase II D2)",
            prewarmCmds.findCommand<QueueCommand.SwapSource>(),
        )

        val commitCmds = coordinator.commitDrainSwap(request("a"), request("b"), gen)
        val event = commitCmds.findCommand<QueueCommand.EmitTransitionEvent>()!!.event
        assertEquals(TransitionCommitPath.SOURCE_SWAP, event.commitPath)

        val snap = commitCmds.findCommand<QueueCommand.PublishSnapshot>()!!.snapshot
        assertEquals(TransitionCommitPath.SOURCE_SWAP, snap.lastCommitPath)
    }

    @Test
    fun `Fidelity policy change forces TRANSPORT_CYCLE -- control test for stale flag`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Control: a structural axis change (fidelity policy here, driven
        // through the stale-flag surrogate) MUST reject drain-swap even
        // under SAME_RENDER_REGIME feasibility and fall through to
        // TRANSPORT_CYCLE on session termination. Proves the stale flag
        // still gates correctly on structural axes.
        coordinator.structuralConfigStale = true

        val gen = coordinator.currentGeneration.get()
        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        val prewarmCmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        // Drain-swap rejected at the prewarm gate — no SwapSource command.
        assertNull(
            "Drain-swap must be rejected when structuralConfigStale=true",
            prewarmCmds.findCommand<QueueCommand.SwapSource>(),
        )

        // Session terminates naturally → Ready context promoted via
        // TRANSPORT_CYCLE handoff.
        val terminatedCmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.COMPLETED, 480000L))
        val event = terminatedCmds.findCommand<QueueCommand.EmitTransitionEvent>()!!.event
        assertEquals(TransitionCommitPath.TRANSPORT_CYCLE, event.commitPath)

        val snap = terminatedCmds.findCommand<QueueCommand.PublishSnapshot>()!!.snapshot
        assertEquals(TransitionCommitPath.TRANSPORT_CYCLE, snap.lastCommitPath)
    }

    @Test
    fun `REGIME_BREAK session termination emits TRANSPORT_CYCLE commitPath`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val differentRegime = testRegime.copy(sampleRateHz = 44100)
        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            differentRegime, TransitionFeasibility.REGIME_BREAK, coordinator.currentGeneration.get())
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.COMPLETED, 480000L))
        val event = cmds.findCommand<QueueCommand.EmitTransitionEvent>()!!.event
        assertEquals(TransitionCommitPath.TRANSPORT_CYCLE, event.commitPath)

        val snap = cmds.findCommand<QueueCommand.PublishSnapshot>()!!.snapshot
        assertEquals(TransitionCommitPath.TRANSPORT_CYCLE, snap.lastCommitPath)
    }

    @Test
    fun `failed prewarm session termination emits COLD_START commitPath`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val failedCtx = PrewarmContext.Failed(request("b"), "decode error", coordinator.currentGeneration.get())
        coordinator.onEvent(QueueEvent.PrewarmUpdated(failedCtx))

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.COMPLETED, 480000L))
        val event = cmds.findCommand<QueueCommand.EmitTransitionEvent>()!!.event
        assertEquals(TransitionCommitPath.COLD_START, event.commitPath)
    }

    // ---- Diagnostic ordering ----

    @Test
    fun `TrackTransitionEvent precedes QueueSnapshot in every skip`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        val cmds = coordinator.onEvent(QueueEvent.SkipNext)
        // queue.T14: with an active session, coordinator emits ImmediateCutSwap — transition
        // event and snapshot are deferred to commitImmediateCut at cut time (queue.D3 ordering
        // is enforced there). Verify ImmediateCutSwap is present and transition/snapshot are absent.
        val cut = cmds.findCommand<QueueCommand.ImmediateCutSwap>()
        if (cut != null) {
            // T14 path: transition event and snapshot deferred — no ordering to check here.
            // D3 ordering is verified in the commitImmediateCut path.
            assertFalse("No EmitTransitionEvent in ImmediateCutSwap command list",
                cmds.hasCommand<QueueCommand.EmitTransitionEvent>())
            assertFalse("No PublishSnapshot in ImmediateCutSwap command list",
                cmds.hasCommand<QueueCommand.PublishSnapshot>())
        } else {
            // Cold-start path (no active session): D3 ordering applies.
            val eventIdx = cmds.indexOfFirst { it is QueueCommand.EmitTransitionEvent }
            val snapIdx = cmds.indexOfFirst { it is QueueCommand.PublishSnapshot }
            assertTrue("Event index $eventIdx must precede snapshot index $snapIdx",
                eventIdx in 0 until snapIdx)
        }
    }

    // ---- PacingUpdate triggers pre-warm ----

    @Test
    fun `PacingUpdate triggers pre-warm when below threshold`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L, // 80000 remaining < 96000 threshold
            outputSampleRateHz = 48000,
        ))

        val prewarm = cmds.findCommand<QueueCommand.BeginPrewarm>()
        assertNotNull("BeginPrewarm should be issued", prewarm)
        assertEquals("b", prewarm!!.request.displayName)
    }

    @Test
    fun `PacingUpdate does not trigger when above threshold`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 100000L,
            targetFrames = 480000L, // 380000 remaining > 96000 threshold
            outputSampleRateHz = 48000,
        ))

        assertTrue("No commands expected", cmds.isEmpty())
    }

    @Test
    fun `PacingUpdate only triggers once per track`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // First update triggers
        val cmds1 = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L, targetFrames = 480000L, outputSampleRateHz = 48000))
        assertTrue(cmds1.hasCommand<QueueCommand.BeginPrewarm>())

        // Second update does not re-trigger
        val cmds2 = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 410000L, targetFrames = 480000L, outputSampleRateHz = 48000))
        assertTrue("Second pacing update should not trigger pre-warm", cmds2.isEmpty())
    }

    // ---- Stop ----

    @Test
    fun `Stop increments generation and stops session`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val genBefore = coordinator.currentGeneration.get()
        val cmds = coordinator.onEvent(QueueEvent.Stop)

        assertTrue(coordinator.currentGeneration.get() > genBefore)
        assertTrue(cmds.hasCommand<QueueCommand.StopSession>())
    }

    // ---- Cancelled session does not auto-advance ----

    @Test
    fun `cancelled session does not auto-advance`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.CANCELLED, 50000L))

        assertNull(cmds.findCommand<QueueCommand.StartTrack>())
    }

    // ---- Error session does not auto-advance ----

    @Test
    fun `error session does not auto-advance`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.ERROR, 0L))

        assertNull(cmds.findCommand<QueueCommand.StartTrack>())
    }

    // ---- PlayQueue loads track list into QueueManager ----

    @Test
    fun `PlayQueue with track list loads tracks into manager`() {
        // Start with empty manager
        val mgr = QueueManager(emptyList())
        val coordinator = PlaybackQueueCoordinator(mgr)

        val cmds = coordinator.onEvent(QueueEvent.PlayQueue(
            tracks = tracks("trackA", "trackB"),
            startIndex = 0,
        ))

        val start = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull("Should start trackA", start)
        assertEquals("trackA", start!!.request.displayName)

        val snap = coordinator.snapshot()
        assertEquals("trackA", snap.currentTrack?.displayName)
        assertEquals("trackB", snap.nextTrack?.displayName)
        assertEquals(2, snap.queueSize)
    }

    @Test
    fun `PlayQueue with startIndex loads and positions correctly`() {
        val mgr = QueueManager(emptyList())
        val coordinator = PlaybackQueueCoordinator(mgr)

        coordinator.onEvent(QueueEvent.PlayQueue(
            tracks = tracks("x", "y", "z"),
            startIndex = 1,
        ))

        assertEquals("y", coordinator.snapshot().currentTrack?.displayName)
        assertEquals(1, coordinator.snapshot().currentIndex)
    }

    @Test
    fun `PlayQueue increments generation`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val genAfterFirst = coordinator.currentGeneration.get()
        coordinator.onEvent(QueueEvent.PlayQueue(tracks("x", "y")))
        assertTrue("Generation should increment on new PlayQueue",
            coordinator.currentGeneration.get() > genAfterFirst)
    }

    @Test
    fun `PlayQueue replaces previous queue`() {
        val mgr = QueueManager(tracks("old1", "old2"))
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(tracks("old1", "old2")))

        // Now load a different queue
        coordinator.onEvent(QueueEvent.PlayQueue(tracks("new1", "new2", "new3")))

        val snap = coordinator.snapshot()
        assertEquals("new1", snap.currentTrack?.displayName)
        assertEquals(3, snap.queueSize)
    }

    // ---- TR6: Regime immutability — SwapSource does not emit transport commands ----

    @Test
    fun `SwapSource path emits no StopSession or StartTrack -- regime unchanged`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Arm prewarm: in-tail tick sets _prewarmTriggered=true (required by Errant-3 guard).
        coordinator.onEvent(inTailPacingUpdate())

        val readyCtx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, coordinator.currentGeneration.get())
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyCtx))

        // SwapSource emitted — no transport teardown/rebuild
        assertTrue(cmds.hasCommand<QueueCommand.SwapSource>())
        assertFalse("No StopSession — regime unchanged", cmds.hasCommand<QueueCommand.StopSession>())
        assertFalse("No StartTrack — session continues", cmds.hasCommand<QueueCommand.StartTrack>())
    }

    // ---- TR7: PacingUpdate returns commands synchronously, does not block ----

    @Test
    fun `PacingUpdate returns BeginPrewarm command without executing pre-warm`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // This call must return immediately with a command — never block
        val cmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 400000L,
            targetFrames = 480000L,
            outputSampleRateHz = 48000,
        ))

        // Returns BeginPrewarm as a command — execution is the adapter's responsibility
        val prewarm = cmds.findCommand<QueueCommand.BeginPrewarm>()
        assertNotNull("BeginPrewarm command returned", prewarm)
        // No other heavy commands — just the command to be dispatched
        assertFalse("No StartTrack", cmds.hasCommand<QueueCommand.StartTrack>())
        assertFalse("No StopSession", cmds.hasCommand<QueueCommand.StopSession>())
    }

    // ---- Gap 4: Natural completion with no pre-warm triggered, next track exists ----

    @Test
    fun `natural completion without pre-warm -- cold starts next track`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Session completes without any PacingUpdate triggering pre-warm
        // (e.g., short track where threshold was never crossed)
        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.COMPLETED, 50000L))

        // Should cold-start "b" — no pre-warm was available
        val start = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull("Should auto-advance to next track", start)
        assertEquals("b", start!!.request.displayName)
        assertNull("Payload should be null (cold start)", start.payload)

        val event = cmds.findCommand<QueueCommand.EmitTransitionEvent>()!!.event
        assertEquals(TransitionFeasibility.UNKNOWN, event.feasibility)
        assertEquals(TransitionCommitPath.COLD_START, event.commitPath)
    }

    // ---- Gap 5: RepeatMode.ONE transition event carries correct diagnostics ----

    @Test
    fun `RepeatMode ONE transition event has UNKNOWN feasibility and COLD_START commitPath`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.onEvent(QueueEvent.SetRepeatMode(RepeatMode.ONE))

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            SessionOutcome.COMPLETED, 480000L))

        val event = cmds.findCommand<QueueCommand.EmitTransitionEvent>()!!.event
        assertEquals("a", event.fromTrack?.displayName)
        assertEquals("a", event.toTrack.displayName)
        assertEquals(TransitionFeasibility.UNKNOWN, event.feasibility)
        assertEquals(TransitionCommitPath.COLD_START, event.commitPath)
    }

    // ---- JumpTo: Gate 1c (queue.T14 ImmediateCutSwap emission) ----

    @Test
    fun `jumpTo active session -- emits ImmediateCutSwap not StopSession or StartTrack`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        val cmds = coordinator.onEvent(QueueEvent.JumpTo(2))
        // queue.T14: active session -> ImmediateCutSwap; bridge handles eligibility and fallback.
        val cut = cmds.findCommand<QueueCommand.ImmediateCutSwap>()
        assertNotNull("ImmediateCutSwap should be issued when session is active", cut)
        assertEquals("a", cut!!.fromTrack?.displayName)
        assertEquals("c", cut.toTrack.displayName)
        assertFalse("StopSession must not be emitted on T14 path", cmds.hasCommand<QueueCommand.StopSession>())
        assertFalse("StartTrack must not be emitted on T14 path", cmds.hasCommand<QueueCommand.StartTrack>())
    }

    @Test
    fun `jumpTo out-of-bounds index clamps -- T14 still targets a valid track`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        // QueueManager.jumpTo uses coerceIn(indices); an out-of-bounds rawIndex clamps to the
        // last valid track. toTrack is therefore never null for a non-empty queue, so the
        // T14 guard fires and the cold-start branch for (_sessionActive && toTrack == null)
        // is unreachable through JumpTo under normal play.
        val cmds = coordinator.onEvent(QueueEvent.JumpTo(999))
        val cut = cmds.findCommand<QueueCommand.ImmediateCutSwap>()
        assertNotNull("JumpTo(999) should clamp and still emit ImmediateCutSwap", cut)
        assertEquals("c", cut!!.toTrack.displayName)
    }

    @Test
    fun `jumpTo active session -- queue pointer reflects target after emission`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        coordinator.onEvent(QueueEvent.JumpTo(1))
        assertEquals("b", coordinator.snapshot().currentTrack?.displayName)
    }

    @Test
    fun `jumpTo no active session -- cold-start path emits StopSession and StartTrack`() {
        val coordinator = makeCoordinator("a", "b", "c")
        // playQueue starts a session; stop it before testing cold-start
        coordinator.playQueue("a", "b", "c")
        coordinator.onEvent(QueueEvent.Stop)

        val cmds = coordinator.onEvent(QueueEvent.JumpTo(2))
        assertFalse("ImmediateCutSwap must not be emitted without active session",
            cmds.hasCommand<QueueCommand.ImmediateCutSwap>())
        assertTrue("StartTrack must be emitted on cold-start path", cmds.hasCommand<QueueCommand.StartTrack>())
    }

    // ---- Gate 1d: SessionTerminated × T14 race guard ----

    @Test
    fun `SessionTerminated arriving after SkipNext T14 emission does not auto-advance`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        // Emit SkipNext — expect ImmediateCutSwap to b (sets _immediateCutPending).
        val skipCmds = coordinator.onEvent(QueueEvent.SkipNext)
        val cut = skipCmds.findCommand<QueueCommand.ImmediateCutSwap>()
        assertNotNull("SkipNext on active session should emit ImmediateCutSwap", cut)
        assertEquals("b", cut!!.toTrack.displayName)

        // Now SessionTerminated(COMPLETED) races in before bridge commits.
        // The guard must suppress auto-advance: only PublishSnapshot should be returned.
        val termCmds = coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 480000L))
        assertFalse("StartTrack must NOT be emitted while _immediateCutPending is true",
            termCmds.hasCommand<QueueCommand.StartTrack>())
        assertFalse("ImmediateCutSwap must NOT be re-emitted",
            termCmds.hasCommand<QueueCommand.ImmediateCutSwap>())
        assertTrue("PublishSnapshot must be returned to update UI",
            termCmds.hasCommand<QueueCommand.PublishSnapshot>())
        assertEquals("Only PublishSnapshot should be in the list", 1, termCmds.size)
    }

    @Test
    fun `clearImmediateCutPending re-enables natural-termination auto-advance`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        // Emit SkipNext to arm the pending flag.
        coordinator.onEvent(QueueEvent.SkipNext)

        // SessionTerminated while pending — guard fires (covered by previous test).
        coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 480000L))

        // Simulate bridge commit clearing the flag.
        coordinator.clearImmediateCutPending(coordinator.currentGeneration.get())

        // Now natural termination should auto-advance normally — expect StartTrack.
        val termCmds = coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 480000L))
        assertTrue("After clearImmediateCutPending, auto-advance should emit StartTrack",
            termCmds.hasCommand<QueueCommand.StartTrack>())
    }

    @Test
    fun `CE1 -- double-skip with DISCARD_STALE clear of older gen preserves guard for newer gen`() {
        // Gate 1d fix-pass (Logis P1): generation-scoped clearImmediateCutPending.
        // Scenario: user double-taps SkipNext. First T14 (gen=N+1) is DISCARD_STALE'd
        // when second T14 (gen=N+2) lands. The bridge's DISCARD_STALE branch calls
        // clearImmediateCutPending(N+1) — must be a no-op since currentGen is N+2.
        // A SessionTerminated(COMPLETED) from the original N session must then still
        // be guarded (gen=N+2 T14 is still in flight).
        val coordinator = makeCoordinator("a", "b", "c", "d")
        coordinator.playQueue("a", "b", "c", "d")
        val genN = coordinator.currentGeneration.get()

        // First SkipNext — T14 at gen=N+1.
        val firstSkip = coordinator.onEvent(QueueEvent.SkipNext)
        val firstCut = firstSkip.findCommand<QueueCommand.ImmediateCutSwap>()
        assertNotNull("First SkipNext should emit ImmediateCutSwap", firstCut)
        val genN1 = firstCut!!.generation
        assertEquals("First T14 generation should be N+1", genN + 1L, genN1)

        // Second SkipNext — T14 at gen=N+2.
        val secondSkip = coordinator.onEvent(QueueEvent.SkipNext)
        val secondCut = secondSkip.findCommand<QueueCommand.ImmediateCutSwap>()
        assertNotNull("Second SkipNext should emit ImmediateCutSwap", secondCut)
        val genN2 = secondCut!!.generation
        assertEquals("Second T14 generation should be N+2", genN + 2L, genN2)
        assertEquals("currentGeneration should be N+2", genN2, coordinator.currentGeneration.get())

        // Simulate bridge DISCARD_STALE of the older gen=N+1 T14.
        // Generation-scoped guard: N+1 < N+2, so this clear must be a no-op.
        coordinator.clearImmediateCutPending(genN1)

        // Deliver SessionTerminated(COMPLETED) from the original N session.
        // The gen=N+2 T14 is still in flight — guard must suppress auto-advance.
        val termCmds = coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 480000L))
        assertFalse("StartTrack must NOT be emitted — gen=N+2 T14 still in flight",
            termCmds.hasCommand<QueueCommand.StartTrack>())
        assertFalse("ImmediateCutSwap must NOT be re-emitted",
            termCmds.hasCommand<QueueCommand.ImmediateCutSwap>())
        assertTrue("PublishSnapshot must be returned",
            termCmds.hasCommand<QueueCommand.PublishSnapshot>())
        assertEquals("Only PublishSnapshot should be emitted", 1, termCmds.size)

        // Restore clean state — bridge commits gen=N+2.
        coordinator.clearImmediateCutPending(genN2)
    }

    @Test
    fun `JumpTo followed by SessionTerminated -- race guard suppresses auto-advance`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        // Emit JumpTo(2) — expect ImmediateCutSwap to c (sets _immediateCutPending).
        val jumpCmds = coordinator.onEvent(QueueEvent.JumpTo(2))
        val cut = jumpCmds.findCommand<QueueCommand.ImmediateCutSwap>()
        assertNotNull("JumpTo on active session should emit ImmediateCutSwap", cut)
        assertEquals("c", cut!!.toTrack.displayName)

        // SessionTerminated races in — guard must suppress auto-advance.
        val termCmds = coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 480000L))
        assertFalse("StartTrack must NOT be emitted while _immediateCutPending is true",
            termCmds.hasCommand<QueueCommand.StartTrack>())
        assertFalse("ImmediateCutSwap must NOT be re-emitted",
            termCmds.hasCommand<QueueCommand.ImmediateCutSwap>())
        assertTrue("PublishSnapshot must be returned to update UI",
            termCmds.hasCommand<QueueCommand.PublishSnapshot>())
        assertEquals("Only PublishSnapshot should be in the list", 1, termCmds.size)
    }

    // ---- Gate 1d fix-pass #2 (Scrutator P1) ----

    @Test
    fun `Seam 1 -- Stop after SkipNext T14 clears immediateCutPending so next natural advance is not swallowed`() {
        // Scenario: Skip, then Stop. SkipNext sets _immediateCutPending=true at gen=N+1.
        // Stop bumps gen to N+2 without issuing its own T14. Any still-racing T14 captured
        // at gen=N+1 will DISCARD_STALE — clearImmediateCutPending(N+1) is a no-op at
        // currentGen=N+2. Without the fix, the flag is pinned true forever and the next
        // natural SessionTerminated(COMPLETED) after Play resumes is silently suppressed.
        // With the fix, Stop clears the flag unconditionally.
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        // Skip — arms the pending flag at gen=N+1.
        val skipCmds = coordinator.onEvent(QueueEvent.SkipNext)
        assertNotNull("SkipNext should emit ImmediateCutSwap", skipCmds.findCommand<QueueCommand.ImmediateCutSwap>())

        // Stop — bumps gen to N+2, must clear _immediateCutPending.
        coordinator.onEvent(QueueEvent.Stop)

        // Simulate the racing T14 coroutine's DISCARD_STALE at the OLD generation.
        // With the generation-scoped clear, this is a no-op at currentGen=N+2 —
        // which is correct, because the T14 captured gen=N+1 and Stop bumped past it.
        // The fix's unconditional clear in handleStop made this harmless either way.
        val staleGen = coordinator.currentGeneration.get() - 1L
        coordinator.clearImmediateCutPending(staleGen)

        // Play a fresh queue — natural end now must auto-advance.
        coordinator.playQueue("x", "y", "z")
        val termCmds = coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 480000L))
        assertTrue("After Stop cleared the pending flag, natural end must auto-advance to the next track",
            termCmds.hasCommand<QueueCommand.StartTrack>())
    }

    @Test
    fun `Seam 1b -- PlayQueue with stale T14 pending also clears the flag`() {
        // Analogous to Seam 1 but the gen-bump entry is PlayQueue (user loads a new queue
        // while an older T14 was mid-flight). Without the clear, the stale flag would
        // propagate into the new queue and swallow its first natural auto-advance.
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        coordinator.onEvent(QueueEvent.SkipNext) // arms _immediateCutPending at gen=N+1

        // User loads a new queue before the T14 finished — PlayQueue bumps gen.
        coordinator.playQueue("x", "y", "z")

        // Any stale DISCARD_STALE from the prior T14 arrives — generation-guarded no-op.
        val staleGen = coordinator.currentGeneration.get() - 1L
        coordinator.clearImmediateCutPending(staleGen)

        // Natural end of "x" must advance to "y".
        val termCmds = coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 480000L))
        assertTrue("After PlayQueue cleared the stale pending flag, natural end must auto-advance",
            termCmds.hasCommand<QueueCommand.StartTrack>())
    }

    @Test
    fun `Seam 2 -- SessionTerminated with ERROR outcome bypasses the T14 suppression guard`() {
        // Scenario: a T14 is in-flight (_immediateCutPending=true). A hardware/session
        // ERROR arrives before the bridge commits. Previously the guard suppressed ALL
        // SessionTerminated events while pending — which meant the errored session never
        // got cleaned up and _sessionActive / _prewarmTriggered stayed dirty. The fix
        // restricts the suppression to COMPLETED (the only natural-end case that races
        // the T14 commit); ERROR / CANCELLED / PAUSE_DRAIN_FAILURE flow through the
        // normal handler so the session cleans up.
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")

        // Arm T14.
        coordinator.onEvent(QueueEvent.SkipNext)

        // Deliver SessionTerminated(ERROR). The guard must NOT swallow this — the
        // coordinator must process it as a non-natural termination (no auto-advance,
        // but _sessionActive cleared, prewarm reset, snapshot published).
        val termCmds = coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.ERROR, 1000L))

        // Non-natural termination: no StartTrack, no new ImmediateCutSwap.
        assertFalse("ERROR must not trigger auto-advance",
            termCmds.hasCommand<QueueCommand.StartTrack>())
        assertFalse("ERROR must not re-emit ImmediateCutSwap",
            termCmds.hasCommand<QueueCommand.ImmediateCutSwap>())
        // But the snapshot must be emitted — proving the normal handler ran (not the
        // suppression early-return, which would also emit a snapshot but leaves
        // _sessionActive/_prewarmTriggered dirty).
        assertTrue("Snapshot must be published",
            termCmds.hasCommand<QueueCommand.PublishSnapshot>())

        // Prove the normal handler actually ran by observing that the next natural
        // completion (after a new SessionTerminated(COMPLETED) at the same pending
        // state) is no longer suppressed — the ERROR path cleaned up session state
        // and the in-flight T14 is left to FAIL_COLD_START at commit time (bridge
        // responsibility). Here we focus on the coordinator invariant: the suppression
        // guard did NOT consume the ERROR.
        // Minimal additional check — a subsequent COMPLETED under a fresh play still
        // auto-advances (proves state is not wedged).
        coordinator.playQueue("x", "y", "z")
        val followUp = coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 480000L))
        assertTrue("After ERROR was processed and a fresh queue played, COMPLETED must auto-advance",
            followUp.hasCommand<QueueCommand.StartTrack>())
    }

    @Test
    fun `Seam 2b -- SessionTerminated with CANCELLED outcome also bypasses suppression guard`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        coordinator.onEvent(QueueEvent.SkipNext)  // arm T14

        val termCmds = coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.CANCELLED, 1000L))
        assertFalse("CANCELLED must not trigger auto-advance",
            termCmds.hasCommand<QueueCommand.StartTrack>())
        assertTrue("Snapshot must be published",
            termCmds.hasCommand<QueueCommand.PublishSnapshot>())
    }

    // ---- Rite of the Quenched Cog — glow gate + stay-latch reset + Errant-3 guard ----
    //
    // These tests drive the coordinator's FSM (onEvent → List<QueueCommand>, snapshot()
    // projects state) and verify the four changes introduced by the Rite.

    // Helper: threshold in frames at 48 kHz = 96 000.
    // "In-tail" PacingUpdate: remaining ≤ threshold.
    // "Not-in-tail" PacingUpdate: remaining >> threshold.
    private fun inTailPacingUpdate() = QueueEvent.PacingUpdate(
        framesEmitted = 400000L,
        targetFrames = 480000L, // 80 000 remaining < 96 000 threshold
        outputSampleRateHz = 48000,
    )

    private fun notInTailPacingUpdate() = QueueEvent.PacingUpdate(
        framesEmitted = 10000L,
        targetFrames = 480000L, // 470 000 remaining >> 96 000 threshold
        outputSampleRateHz = 48000,
    )

    @Test
    fun `QCog-1 -- glow gate quenches stale latch after seek`() {
        // Drive to SWAP_ARMED: in-tail PacingUpdate → BeginPrewarm; PrewarmUpdated(Ready SAME_RENDER)
        // → SwapSource emitted, context→Idle, _prewarmTriggered stays true.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Arm prewarm via in-tail tick.
        val armCmds = coordinator.onEvent(inTailPacingUpdate())
        assertNotNull("BeginPrewarm must fire on in-tail tick", armCmds.findCommand<QueueCommand.BeginPrewarm>())

        // Deliver Ready(SAME_RENDER) → SwapSource staged, context→Idle.
        val gen = coordinator.currentGeneration.get()
        coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen,
        )))

        // Snapshot must show SWAP_ARMED while in-tail (_inPrewarmWindow still true from the
        // last PacingUpdate — no new tick yet).
        assertEquals(
            "Snapshot must show SWAP_ARMED while in-tail and latch armed",
            com.voxmachinaaudio.player.audio.diagnostics.TransitionActivityState.SWAP_ARMED,
            coordinator.snapshot().transitionActivity,
        )

        // Now deliver a NOT-in-tail PacingUpdate (simulating backward seek: framesEmitted rebases).
        // SR fires: _prewarmTriggered cleared + CancelPrewarm + PublishSnapshot.
        val seekCmds = coordinator.onEvent(notInTailPacingUpdate())
        assertTrue("SR must emit CancelPrewarm", seekCmds.hasCommand<QueueCommand.CancelPrewarm>())
        assertTrue("SR must emit PublishSnapshot", seekCmds.hasCommand<QueueCommand.PublishSnapshot>())

        // After the SR tick the glow gate must show INACTIVE.
        assertEquals(
            "Glow must be INACTIVE after seek-away clears the latch",
            com.voxmachinaaudio.player.audio.diagnostics.TransitionActivityState.INACTIVE,
            coordinator.snapshot().transitionActivity,
        )
    }

    @Test
    fun `QCog-2 -- glow lights when genuinely in-tail`() {
        // A standard in-tail PacingUpdate followed by a Building prewarm must produce PREWARMING.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Arm prewarm.
        coordinator.onEvent(inTailPacingUpdate())

        // Deliver Building context.
        coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Building(
            request("b"), coordinator.currentGeneration.get(),
        )))

        // _inPrewarmWindow is true (set by the in-tail tick); _prewarmTriggered is true;
        // context is Building → PREWARMING.
        assertEquals(
            "Glow must be PREWARMING when in-tail and prewarm building",
            com.voxmachinaaudio.player.audio.diagnostics.TransitionActivityState.PREWARMING,
            coordinator.snapshot().transitionActivity,
        )
    }

    @Test
    fun `QCog-3 -- SR resets orphaned latch and re-arms prewarm`() {
        // After SR fires (not-in-tail PacingUpdate clears latch), a subsequent in-tail tick
        // must fire BeginPrewarm again — proving the prewarm gate was re-opened.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Drive to SWAP_ARMED: arm + stage swap.
        coordinator.onEvent(inTailPacingUpdate())
        val gen = coordinator.currentGeneration.get()
        coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen,
        )))

        // SR fires: not-in-tail tick clears _prewarmTriggered.
        val srCmds = coordinator.onEvent(notInTailPacingUpdate())
        assertTrue("SR must emit CancelPrewarm", srCmds.hasCommand<QueueCommand.CancelPrewarm>())

        // Re-approach tail: another in-tail tick must re-arm BeginPrewarm.
        val reArmCmds = coordinator.onEvent(inTailPacingUpdate())
        assertNotNull(
            "BeginPrewarm must re-fire after SR reset (gaplessness restored)",
            reArmCmds.findCommand<QueueCommand.BeginPrewarm>(),
        )
    }

    @Test
    fun `QCog-4 -- SR does not fire when context is Ready (REGIME_BREAK preserved)`() {
        // A backward seek while a REGIME_BREAK Ready is waiting must NOT trigger the SR branch —
        // the predicate requires _prewarmContext is Idle. The waiting Ready survives and the
        // glow gate quenches it visually without cancelling it.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Arm prewarm via in-tail tick.
        coordinator.onEvent(inTailPacingUpdate())

        // Deliver REGIME_BREAK Ready — context stays Ready (NOT consumed by SwapSource).
        val gen = coordinator.currentGeneration.get()
        coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime.copy(sampleRateHz = 96000), TransitionFeasibility.REGIME_BREAK, gen,
        )))

        // Not-in-tail PacingUpdate — SR must NOT fire (context is Ready, not Idle).
        val seekCmds = coordinator.onEvent(notInTailPacingUpdate())
        assertFalse(
            "SR must NOT emit CancelPrewarm when context is Ready (REGIME_BREAK preserved)",
            seekCmds.hasCommand<QueueCommand.CancelPrewarm>(),
        )

        // Context must still be Ready — the waiting regime-break transition is intact.
        val snap = coordinator.snapshot()
        assertEquals(
            "REGIME_BREAK Ready must survive the not-in-tail tick",
            TransitionFeasibility.REGIME_BREAK,
            snap.transitionFeasibility,
        )

        // Glow must be INACTIVE (gate quenched visually without cancelling Ready).
        assertEquals(
            "Glow must be INACTIVE (gate) even while REGIME_BREAK Ready is waiting",
            com.voxmachinaaudio.player.audio.diagnostics.TransitionActivityState.INACTIVE,
            snap.transitionActivity,
        )
    }

    @Test
    fun `QCog-5 -- SR excluded in machinery windows`() {
        // targetFrames == Long.MAX_VALUE (T14/pinned) must suppress the SR even when not-in-tail
        // and the latch appears orphaned — to avoid disrupting ImmediateCutSwap machinery.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Manually arm _prewarmTriggered via an in-tail tick (latch set) then simulate a state
        // where context has been cleared to Idle (as after a staged drain-swap) but we deliver a
        // pinned PacingUpdate (targetFrames=MAX_VALUE, not in-tail).
        coordinator.onEvent(inTailPacingUpdate())
        // Stage drain-swap to put context→Idle with _prewarmTriggered=true.
        val gen = coordinator.currentGeneration.get()
        coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen,
        )))
        // Context is now Idle, _prewarmTriggered=true — SR preconditions (sans machinery window).

        // Deliver a pinned PacingUpdate (targetFrames=MAX_VALUE, very low framesEmitted — NOT in-tail
        // by the effective-remaining computation: MAX_VALUE - small + depth >> threshold).
        val pinnedCmds = coordinator.onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 0L,
            targetFrames = Long.MAX_VALUE,
            outputSampleRateHz = 48000,
        ))

        assertFalse(
            "SR must NOT emit CancelPrewarm when targetFrames == Long.MAX_VALUE (pinned/T14 window)",
            pinnedCmds.hasCommand<QueueCommand.CancelPrewarm>(),
        )
    }

    @Test
    fun `QCog-6 -- Errant-3 guard late Ready with _prewarmTriggered false does not emit SwapSource`() {
        // Simulate the post-SR state: SR cleared _prewarmTriggered=false but the prewarm IO job
        // completed and delivers a Ready(SAME_RENDER) while the generation is still current.
        // The Errant-3 guard (&&_prewarmTriggered) must reject it — no SwapSource emitted.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Drive to SWAP_ARMED then SR to clear the latch.
        coordinator.onEvent(inTailPacingUpdate())
        val gen = coordinator.currentGeneration.get()
        coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen,
        )))
        coordinator.onEvent(notInTailPacingUpdate()) // SR fires, _prewarmTriggered=false

        // Late Ready arrives (cooperative cancel did not stop the job in time).
        // Generation is still current — only the Errant-3 guard blocks it.
        val lateCmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen,
        )))
        assertFalse(
            "SwapSource must NOT be emitted for a late Ready when _prewarmTriggered is false (Errant-3 guard)",
            lateCmds.hasCommand<QueueCommand.SwapSource>(),
        )
    }

    @Test
    fun `QCog-7 -- trigger unchanged in-tail PacingUpdate from clean state fires BeginPrewarm`() {
        // Verify the existing §SC13 emission-phase trigger still fires correctly after the
        // hoist refactor — no behavioural regression to the prewarm trigger itself.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        val cmds = coordinator.onEvent(inTailPacingUpdate())
        val prewarm = cmds.findCommand<QueueCommand.BeginPrewarm>()
        assertNotNull("BeginPrewarm must fire from a clean idle state on an in-tail tick", prewarm)
        assertEquals("b", prewarm!!.request.displayName)

        // Second tick must be suppressed (latch set).
        val cmds2 = coordinator.onEvent(inTailPacingUpdate())
        assertFalse("Second in-tail tick must NOT re-fire (latch guard unchanged)",
            cmds2.hasCommand<QueueCommand.BeginPrewarm>())
    }

    // ---- Rite of the Restless Procession — reorder + identity delete (Gate 2 path) ----

    @Test
    fun `MoveTrack reorders and emits a fresh snapshot -- no generation bump`() {
        val coordinator = makeCoordinator("a", "b", "c")
        val genBefore = coordinator.currentGeneration.get()

        // current = a(0). Move b(1) → position 2.
        val cmds = coordinator.onEvent(QueueEvent.MoveTrack(1, 2))

        val snap = cmds.findCommand<QueueCommand.PublishSnapshot>()
        assertNotNull("MoveTrack must emit PublishSnapshot (I6)", snap)
        assertEquals(
            listOf("a", "c", "b"),
            snap!!.snapshot.displayOrder.map { it.request.displayName },
        )
        assertEquals("MoveTrack must NOT bump generation (I4)",
            genBefore, coordinator.currentGeneration.get())
    }

    @Test
    fun `RemoveTrackByEntryId deletes the right track by identity after a reorder`() {
        val coordinator = makeCoordinator("a", "b", "c")
        // Read entryIds via the snapshot emitted even by a guard-rejected no-op move.
        val seed = coordinator.onEvent(QueueEvent.MoveTrack(0, 0))
            .findCommand<QueueCommand.PublishSnapshot>()!!.snapshot
        val cId = seed.displayOrder.first { it.request.displayName == "c" }.entryId

        // Reorder so c's raw index shifts (move b(1) → tail 2 → [a, c, b]).
        coordinator.onEvent(QueueEvent.MoveTrack(1, 2))

        // Delete c by identity — must remove c, not whatever now sits at its old raw index.
        val cmds = coordinator.onEvent(QueueEvent.RemoveTrackByEntryId(cId))
        val after = cmds.findCommand<QueueCommand.PublishSnapshot>()
        assertNotNull("RemoveTrackByEntryId must emit PublishSnapshot", after)
        assertEquals(
            listOf("a", "b"),
            after!!.snapshot.displayOrder.map { it.request.displayName },
        )
    }

    private fun removeCommittedCurrentFrom(
        names: Array<String>, current: Int, landOnEntryId: (QueueManager) -> Long?, landOnTrack: OneFilePlaybackRequest?,
    ): QueueManager {
        val mgr = QueueManager(tracks(*names)).also { it.jumpTo(current) }
        val landOn = landOnEntryId(mgr)
        PlaybackQueueCoordinator(mgr).removeCommittedCurrent(current, landOn, landOnTrack)
        return mgr
    }

    /** Pins that removeCommittedCurrent with a held entry id that is absent leaves the pointer where the removal put it, not on a value-equal entry. */
    @Test
    fun `removeCommittedCurrent with an absent held id does not land on a value-equal entry`() {
        val names = arrayOf("a", "z", "b", "c")
        val absent = removeCommittedCurrentFrom(names, current = 2, landOnEntryId = { 99_999L }, landOnTrack = request("a"))
        assertEquals(listOf("a", "z", "c"), absent.snapshot().tracks.map { it.displayName })
        assertEquals("the pointer stays where the removal left it", "c", absent.currentTrack()?.displayName)

        val noId = removeCommittedCurrentFrom(names, current = 2, landOnEntryId = { null }, landOnTrack = request("a"))
        assertEquals("with no id held the request still lands by value", "a", noId.currentTrack()?.displayName)

        val byId = removeCommittedCurrentFrom(names, current = 2, landOnEntryId = { it.entryIds()[1] }, landOnTrack = request("a"))
        assertEquals("a present id lands by that id", "z", byId.currentTrack()?.displayName)
    }

    private fun QueueManager.entryIds(): List<Long> = displayOrderSnapshot().first.map { it.entryId }
}
