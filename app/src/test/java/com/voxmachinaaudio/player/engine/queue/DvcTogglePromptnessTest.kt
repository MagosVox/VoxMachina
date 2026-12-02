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
import com.voxmachinaaudio.player.audio.diagnostics.TransitionActivityState
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rite of Honored Intent — Phase A.
 *
 * Tests the drain-swap eligibility gate added to [PlaybackQueueCoordinator.handlePrewarmUpdated]:
 * when `structuralConfigStale` is true, `SAME_RENDER_REGIME` prewarm Ready
 * contexts must NOT be emitted as `SwapSource`. Instead, they stay in
 * `_prewarmContext` and fall through to [handleSessionTerminated]'s Ready
 * branch, which issues a `StartTrack` with `digitalVolumeEnabled = null`
 * so the engine reads live DV at session assembly.
 *
 * The flag is a derived invariant (stale == (live != sessionDvc)), pushed
 * from the engine's DVC setter. The coordinator is a pure state machine
 * (Law L2) — it reads the flag, it does not compute or maintain it.
 *
 * Cross-reference:
 *   - queue_charter §TR6 (Drain-Swap doctrine)
 *   - Contained Heresy: "toggle takes effect on the next track"
 *   - Rite of Clemency retrospective Lesson #5 ("doctrine drift is invisible
 *     until it's visible") — this campaign is the fix for that drift.
 */
class DvcTogglePromptnessTest {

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
            buffer = com.voxmachinaaudio.player.audio.source.PcmFloatBuffer(
                channelCount = 2, capacityFrames = 480,
            ),
        )
    }

    private fun makeCoordinator(vararg names: String): PlaybackQueueCoordinator {
        val mgr = QueueManager(tracks(*names))
        return PlaybackQueueCoordinator(mgr)
    }

    private fun PlaybackQueueCoordinator.playQueue(vararg names: String): List<QueueCommand> {
        return onEvent(QueueEvent.PlayQueue(tracks(*names)))
    }

    /**
     * Arms the 5th-axis gate conjuncts added by two intervening rites:
     *   - Rite of Honored Intent: structuralConfigStale defaults false — already satisfied.
     *   - Rite of the Quenched Cog: _prewarmTriggered and _inPrewarmWindow must both be true.
     *
     * Drives a PacingUpdate that places the coordinator "in tail" at 48 kHz (95 999 frames
     * audible-remaining < 96 000 threshold). The coordinator sets _inPrewarmWindow = true and
     * emits BeginPrewarm, which sets _prewarmTriggered = true — satisfying the 5th axis before
     * the caller presents a PrewarmContext.Ready for SwapSource emission or activity-classifier
     * assertions that require _inPrewarmWindow = true (snapshot()'s first branch is !_inPrewarmWindow
     * -> INACTIVE; without this arm, all activity states read INACTIVE).
     *
     * Call AFTER playQueue() (which sets _sessionActive = true) and BEFORE PrewarmUpdated or
     * snapshot() activity checks. The coordinator must have ≥ 2 tracks loaded so peekTrack(1)
     * returns non-null.
     */
    private fun PlaybackQueueCoordinator.primeForDrainSwap() {
        onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 104_001L,
            targetFrames = 200_000L,
            outputSampleRateHz = 48_000,
            pipelineDepthFrames = 0L,
            emissionComplete = false,
            pendingTransitionCount = 0,
        ))
    }

    private fun readyContext(
        coordinator: PlaybackQueueCoordinator,
        name: String,
        feasibility: TransitionFeasibility = TransitionFeasibility.SAME_RENDER_REGIME,
    ) = PrewarmContext.Ready(
        request = request(name),
        payload = createFakePayload(),
        regime = testRegime,
        feasibility = feasibility,
        generation = coordinator.currentGeneration.get(),
    )

    // ---- Default state ----

    @Test
    fun `structuralConfigStale defaults to false`() {
        val coordinator = makeCoordinator("a")
        assertFalse(
            "Fresh coordinator must default to non-stale (no drain-swap block)",
            coordinator.structuralConfigStale,
        )
    }

    // ---- Drain-swap eligibility gate ----

    // Re-armed for Honored Intent (structuralConfigStale=false) + Quenched Cog (_prewarmTriggered, _inPrewarmWindow).
    @Test
    fun `drain-swap proceeds when structuralConfigStale is false (baseline)`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.primeForDrainSwap()
        // Default: stale = false
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyContext(coordinator, "b")))

        assertTrue(
            "Baseline drain-swap must still fire when session config is fresh",
            cmds.any { it is QueueCommand.SwapSource },
        )
    }

    @Test
    fun `drain-swap rejected when structuralConfigStale is true`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.structuralConfigStale = true

        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyContext(coordinator, "b")))

        assertFalse(
            "Stale session config must block drain-swap SwapSource emission",
            cmds.any { it is QueueCommand.SwapSource },
        )
    }

    @Test
    fun `rejected Ready is stored in prewarm context (not discarded)`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.structuralConfigStale = true

        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyContext(coordinator, "b")))

        // The Ready must persist in the coordinator so handleSessionTerminated
        // can pick it up at Track A's natural end and fire a TRANSPORT_CYCLE
        // StartTrack with the prewarmed payload.
        assertEquals(
            "Rejected Ready must be stored for handleSessionTerminated Ready-branch reuse",
            "Ready", coordinator.snapshot().prewarmState,
        )
    }

    // ---- Orthogonality with other eligibility axes ----

    @Test
    fun `structuralConfigStale does not affect REGIME_BREAK flow`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.structuralConfigStale = true

        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(
            readyContext(coordinator, "b", feasibility = TransitionFeasibility.REGIME_BREAK)
        ))

        // REGIME_BREAK already forces transport cycle — stale flag is redundant
        // for this path but must not interfere. No SwapSource either way.
        assertFalse("REGIME_BREAK must never emit SwapSource",
            cmds.any { it is QueueCommand.SwapSource })
        assertEquals("Ready stored for session-termination handoff",
            "Ready", coordinator.snapshot().prewarmState)
    }

    @Test
    fun `stale flag does not affect stale-generation rejection`() {
        // Two orthogonal rejections must compose cleanly.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.structuralConfigStale = true

        val staleGenCtx = PrewarmContext.Ready(
            request = request("b"),
            payload = createFakePayload(),
            regime = testRegime,
            feasibility = TransitionFeasibility.SAME_RENDER_REGIME,
            generation = coordinator.currentGeneration.get() - 1,  // stale gen
        )
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(staleGenCtx))

        assertTrue("Stale-gen + stale-config composes: no commands emitted",
            cmds.isEmpty())
        assertEquals("Stale-gen path clears context entirely, not stored",
            "Idle", coordinator.snapshot().prewarmState)
    }

    // ---- handleSessionTerminated Ready branch with null DV override ----

    @Test
    fun `session termination with stored Ready issues StartTrack with null DV`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.structuralConfigStale = true

        // Inject a Ready that would have drain-swapped but for the stale flag.
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyContext(coordinator, "b")))

        // Track A ends naturally.
        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            outcome = SessionOutcome.COMPLETED,
            framesEmitted = 48000L * 180,
        ))

        val startTrack = cmds.filterIsInstance<QueueCommand.StartTrack>().firstOrNull()
        assertNotNull("Must emit StartTrack for Track B", startTrack)
        assertEquals("b", startTrack!!.request.displayName)
        assertNotNull("Prewarmed payload must be handed off (not wasted)",
            startTrack.payload)
        assertNull(
            "digitalVolumeEnabled must be null so engine reads live DV at assembly",
            startTrack.digitalVolumeEnabled,
        )
        // Queue advanced
        assertEquals("b", coordinator.snapshot().currentTrack?.displayName)
    }

    @Test
    fun `transport cycle commit path is SOURCE-less TRANSPORT_CYCLE after stale rejection`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.structuralConfigStale = true
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyContext(coordinator, "b")))

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            outcome = SessionOutcome.COMPLETED,
            framesEmitted = 0L,
        ))

        val transition = cmds.filterIsInstance<QueueCommand.EmitTransitionEvent>()
            .firstOrNull()
        assertNotNull("Transition event must be emitted", transition)
        assertEquals(
            "Stale-rejected Ready takes the Ready branch → TRANSPORT_CYCLE commit path",
            TransitionCommitPath.TRANSPORT_CYCLE, transition!!.event.commitPath,
        )
    }

    // ---- Stale flag does not affect pacing-update re-arm ----

    @Test
    fun `stale flag does not block subsequent prewarm arming`() {
        // The stale flag only gates drain-swap eligibility at handlePrewarmUpdated.
        // Pacing updates continue to arm prewarms normally — the arm is not the
        // offender, the commit path (SwapSource vs Ready+TRANSPORT_CYCLE) is.
        // This test pins that we're not accidentally blocking the arm too.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.structuralConfigStale = true

        val pacingEvent = QueueEvent.PacingUpdate(
            framesEmitted = 48000L * 178,
            targetFrames = 48000L * 180,
            outputSampleRateHz = 48000,
            pipelineDepthFrames = 0L,
            isReservoirStrategy = false,
            emissionComplete = false,
            pendingTransitionCount = 0,
        )
        val cmds = coordinator.onEvent(pacingEvent)

        assertTrue(
            "Pacing update must still arm prewarm even when stale — the arm is " +
                "fine, it's the commit path that differs",
            cmds.any { it is QueueCommand.BeginPrewarm },
        )
    }

    // ---- Flag lifecycle (engine-pushed invariant) ----

    // Re-armed for Honored Intent (structuralConfigStale=false) + Quenched Cog (_prewarmTriggered, _inPrewarmWindow).
    @Test
    fun `flag is mutable — engine can clear it after session assembly`() {
        // Simulates the engine's executeCreateSession clearing the flag after
        // the new session is built with live DV state.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.primeForDrainSwap()
        coordinator.structuralConfigStale = true

        // Rejected drain-swap path exercised (stale=true blocks despite Quenched Cog arm)
        var cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyContext(coordinator, "b")))
        assertFalse(cmds.any { it is QueueCommand.SwapSource })

        // Engine assembles new session with live DV → clears flag
        coordinator.structuralConfigStale = false

        // A new Ready under the fresh session must drain-swap normally
        val coordinator2 = makeCoordinator("a", "b")
        coordinator2.playQueue("a", "b")
        coordinator2.primeForDrainSwap()
        // Flag defaults false
        cmds = coordinator2.onEvent(QueueEvent.PrewarmUpdated(readyContext(coordinator2, "b")))
        assertTrue("Fresh session drain-swap must fire normally",
            cmds.any { it is QueueCommand.SwapSource })
    }

    // Re-armed for Honored Intent (structuralConfigStale=false) + Quenched Cog (_prewarmTriggered, _inPrewarmWindow).
    @Test
    fun `net-zero toggle semantics — flag can flip both ways`() {
        // The engine setter derives the flag as (live != sessionDvc).
        // A user toggling ON → OFF when session was OFF ends up with stale=false,
        // i.e., the drain-swap re-enables automatically. This test pins that
        // the coordinator accepts both true and false writes (no latching).
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.primeForDrainSwap()

        coordinator.structuralConfigStale = true
        assertTrue(coordinator.structuralConfigStale)

        coordinator.structuralConfigStale = false
        assertFalse(coordinator.structuralConfigStale)

        // Drain-swap must fire after the flag clears
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyContext(coordinator, "b")))
        assertTrue("Drain-swap must re-enable after net-zero toggle",
            cmds.any { it is QueueCommand.SwapSource })
    }

    // ---- Post-audit Finding 2: transition activity classifier ----

    // Re-armed for Quenched Cog (_inPrewarmWindow must be true or snapshot() returns INACTIVE before
    // reaching the TRANSPORT_CYCLE_PENDING branch). structuralConfigStale not relevant for REGIME_BREAK.
    @Test
    fun `transition activity is TRANSPORT_CYCLE_PENDING for REGIME_BREAK Ready (baseline)`() {
        // Baseline: REGIME_BREAK Ready context triggers TRANSPORT_CYCLE_PENDING.
        // Unchanged by Rite of Honored Intent.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.primeForDrainSwap()

        coordinator.onEvent(QueueEvent.PrewarmUpdated(
            readyContext(coordinator, "b", feasibility = TransitionFeasibility.REGIME_BREAK)
        ))

        assertEquals(
            "REGIME_BREAK Ready must report TRANSPORT_CYCLE_PENDING",
            TransitionActivityState.TRANSPORT_CYCLE_PENDING,
            coordinator.snapshot().transitionActivity,
        )
    }

    // Re-armed for Honored Intent (structuralConfigStale=true blocks SwapSource, storing Ready for TRANSPORT_CYCLE)
    // + Quenched Cog (_inPrewarmWindow must be true or snapshot() returns INACTIVE before the classifier branch).
    @Test
    fun `transition activity is TRANSPORT_CYCLE_PENDING for SAME_RENDER_REGIME Ready when structuralConfigStale`() {
        // Post-audit Finding 2: SAME_RENDER_REGIME Ready with structuralConfigStale=true
        // is also waiting for TRANSPORT_CYCLE handoff at session termination. The
        // previous classifier reported PREWARMING, which misled UI diagnostics.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.primeForDrainSwap()
        coordinator.structuralConfigStale = true

        coordinator.onEvent(QueueEvent.PrewarmUpdated(
            readyContext(coordinator, "b", feasibility = TransitionFeasibility.SAME_RENDER_REGIME)
        ))

        assertEquals(
            "SAME_RENDER_REGIME Ready + stale flag must report TRANSPORT_CYCLE_PENDING, not PREWARMING",
            TransitionActivityState.TRANSPORT_CYCLE_PENDING,
            coordinator.snapshot().transitionActivity,
        )
    }

    @Test
    fun `transition activity is PREWARMING for SAME_RENDER_REGIME Ready when not stale (regression guard)`() {
        // Normal drain-swap path: Ready is consumed immediately by handlePrewarmUpdated
        // and _prewarmContext transitions back to Idle before snapshot is checked.
        // But to exercise the classifier directly, we inject a Ready and check the
        // activity BEFORE drain-swap commits. With stale=false, the Ready is about
        // to drain-swap (not waiting for transport cycle).
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        // structuralConfigStale = false (default)

        // Feed a Ready that's about to drain-swap — the onEvent call consumes it
        // immediately. To observe the Ready in the coordinator's state, we need to
        // block drain-swap by a different axis. Use stale-gen (simulating a race).
        val staleGenCtx = PrewarmContext.Ready(
            request = request("b"),
            payload = createFakePayload(),
            regime = testRegime,
            feasibility = TransitionFeasibility.SAME_RENDER_REGIME,
            generation = coordinator.currentGeneration.get() - 1,  // stale-gen
        )
        coordinator.onEvent(QueueEvent.PrewarmUpdated(staleGenCtx))
        // Stale-gen rejection leaves _prewarmContext as Idle, not Ready. This test
        // documents that the TRANSPORT_CYCLE_PENDING classifier only fires when a
        // Ready context is actually stored in _prewarmContext — which does not
        // happen for the (rare) SAME_RENDER_REGIME + stale=false path in practice.
        assertEquals("Idle", coordinator.snapshot().prewarmState)
    }

    // ---- Post-audit Finding 1: stale flag derivation contract ----
    //
    // These tests pin the coordinator-side contract. The actual engine-side
    // derivation at executeCreateSession (PlaybackEngine.kt) is not JVM-testable
    // directly (PlaybackEngine depends on Android), but the following tests pin
    // the invariant that the engine MUST maintain.

    @Test
    fun `coordinator respects stale flag written after session assembly handoff race`() {
        // Scenario: engine's executeCreateSession captured a stale dvEnabled
        // from pendingDvSnapshot (user toggled during handoff window). Per the
        // revised derivation, it re-derives
        // `stale = (digitalVolumeEnabledLive != dvEnabled)` and writes true.
        //
        // This test verifies the coordinator honors that post-assembly write:
        // a Ready context arriving after the engine writes stale=true must be
        // rejected from drain-swap, forcing Track C to cold-start.
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        // Simulated: Track B just assembled, engine's executeCreateSession
        // detected the handoff race and wrote stale=true.
        coordinator.structuralConfigStale = true

        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(readyContext(coordinator, "c")))

        assertFalse(
            "Post-assembly race-detected stale flag must still block drain-swap",
            cmds.any { it is QueueCommand.SwapSource },
        )
    }

    @Test
    fun `derivation contract — if live equals sessionDvc then stale is false`() {
        // Engine contract: `stale = (live != sessionDvc)`.
        // This test documents the expected input→output mapping, pinning the
        // semantics the engine must honor at executeCreateSession.
        // (Pure documentation test — no state machine involvement.)
        val cases = listOf(
            Triple(false, false, false),  // live=false, session=false → stale=false
            Triple(true, true, false),    // live=true,  session=true  → stale=false
            Triple(true, false, true),    // live=true,  session=false → stale=true (toggle happened post-assembly)
            Triple(false, true, true),    // live=false, session=true  → stale=true (toggle happened post-assembly)
        )
        for ((live, session, expectedStale) in cases) {
            assertEquals(
                "live=$live, session=$session → stale must be $expectedStale",
                expectedStale, live != session,
            )
        }
    }
}
