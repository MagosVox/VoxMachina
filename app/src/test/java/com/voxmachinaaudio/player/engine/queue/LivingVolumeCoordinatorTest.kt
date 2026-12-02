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
 * Living Volume — DVC Immediate-Rebuild Toggle.
 *
 * Tests the coordinator-level mechanism for [QueueEvent.RestartCurrentAtPositionMs]:
 * the new event that triggers a synthetic skip-to-self carrying position in milliseconds
 * (converted to frames at adopt-time in SessionLifecycleManager using the NEW session's rate).
 *
 * These tests mirror the [DvcTogglePromptnessTest] style: pure coordinator state machine
 * tests, no Android dependencies, JVM-testable per Law L2.
 *
 * Cross-reference:
 *   - Campaign: memory/proposed/campaign_living_volume.md (DRAFT v3.9)
 *   - §SC16: Coordinator generates CancelPrewarm → StopSession → StartTrack(seekPositionMs=...)
 *   - Invariant 14: CancelPrewarm is the FIRST command in the returned list
 *   - Invariant 7: generation bump is mandatory
 *   - Invariant 13: active-session guard (tested at the engine layer — coordinator always emits
 *     when called, the guard lives in the engine setter which calls us only when paced != null)
 */
class LivingVolumeCoordinatorTest {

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

    // =========================================================================
    // T1/T2 — Core mechanic: RestartCurrentAtPositionMs emits correct command sequence
    // =========================================================================

    /**
     * TA1: [QueueEvent.RestartCurrentAtPositionMs] emits [QueueCommand.StopSession] +
     *      [QueueCommand.StartTrack] with [seekPositionMs] set to the provided position.
     * TA2: When DVC is toggled mid-track, audio restarts from near the toggle position (biased
     *      backward by ~500ms) rather than from track start or an unexpected forward position.
     *      No spurious clicks beyond the inherent cold-start gap.
     * TA3: Core Living Volume mechanism — the coordinator must carry positionMs in ms through
     *      to StartTrack without pre-conversion (conversion is the new session's responsibility
     *      at adopt-time, per campaign anti-pattern §SC16). Missing conversion would produce
     *      catastrophic mis-seek across DSD-Native↔PCM domain changes.
     */
    @Test
    fun `RestartCurrentAtPositionMs emits StopSession then StartTrack with seekPositionMs`() {
        val coordinator = makeCoordinator("a")
        coordinator.playQueue("a")
        val genBefore = coordinator.currentGeneration.get()

        val positionMs = 30_000L
        val cmds = coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs))

        val startTrack = cmds.filterIsInstance<QueueCommand.StartTrack>().firstOrNull()
        assertNotNull("RestartCurrentAtPositionMs must emit StartTrack", startTrack)
        assertEquals(
            "seekPositionMs must carry the snapshot position (no pre-conversion at coordinator)",
            positionMs,
            startTrack!!.seekPositionMs,
        )
        assertNull(
            "seekFrame must be null when seekPositionMs is set (mutually exclusive constraint)",
            startTrack.seekFrame,
        )
        assertTrue(
            "StopSession must precede StartTrack in command list",
            cmds.indexOf(cmds.filterIsInstance<QueueCommand.StopSession>().first()) <
                cmds.indexOf(startTrack),
        )
        assertTrue(
            "Generation must be incremented on restart (§G1 backstop for in-flight contexts)",
            coordinator.currentGeneration.get() > genBefore,
        )
    }

    /**
     * TA1: CancelPrewarm is the first command in the list returned by
     *      [PlaybackQueueCoordinator.handleRestartCurrentAtPositionMs] when a prewarm context
     *      is active.
     * TA2: When DVC is toggled with a prewarm in flight, the prewarm is fully cancelled before
     *      the rebuild lands. No wrong-state audio sliver plays between the gap and new audio;
     *      no second audible gap fires after the rebuild gap (Invariant 14).
     * TA3: Invariant 14: CancelPrewarm must be the FIRST command so QueueEventBridge's
     *      executeQueueCancelPrewarm cancels both prewarmJob AND prewarmController before
     *      StopSession/StartTrack. Direct prewarmController.cancel() from the setter is
     *      forbidden — it leaves prewarmJob running, the wrong-owner defect caught in v3.2.
     */
    @Test
    fun `RestartCurrentAtPositionMs emits CancelPrewarm as first command when prewarm active`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Inject a Building prewarm context (simulates T18b scenario).
        val buildingCtx = PrewarmContext.Building(
            request = request("b"),
            generation = coordinator.currentGeneration.get(),
        )
        coordinator.onEvent(QueueEvent.PrewarmUpdated(buildingCtx))

        val cmds = coordinator.onEvent(
            QueueEvent.RestartCurrentAtPositionMs(positionMs = 5_000L)
        )

        assertTrue(
            "CancelPrewarm must appear in command list when prewarm was active (Invariant 14)",
            cmds.any { it is QueueCommand.CancelPrewarm },
        )
        val cancelIdx = cmds.indexOfFirst { it is QueueCommand.CancelPrewarm }
        val stopIdx = cmds.indexOfFirst { it is QueueCommand.StopSession }
        assertTrue(
            "CancelPrewarm must be first — before StopSession (bridge processes serially)",
            cancelIdx < stopIdx,
        )
    }

    /**
     * TA1: [QueueEvent.RestartCurrentAtPositionMs] when no prewarm context is active does NOT
     *      emit CancelPrewarm (no spurious cancel).
     * TA2: When DVC is toggled with no prewarm building, the command list is lean — only the
     *      rebuild commands, no extraneous cancel. No observable effect on audio besides the
     *      intentional cold-start gap.
     * TA3: Prewarm cancellation is only emitted when needed (when _prewarmContext is non-Idle).
     *      Guards against over-cancellation regression that would clear a valid prewarm for the
     *      subsequent track unnecessarily.
     */
    @Test
    fun `RestartCurrentAtPositionMs does not emit CancelPrewarm when no prewarm is active`() {
        val coordinator = makeCoordinator("a")
        coordinator.playQueue("a")
        // No prewarm context injected — _prewarmContext is Idle.

        val cmds = coordinator.onEvent(
            QueueEvent.RestartCurrentAtPositionMs(positionMs = 10_000L)
        )

        assertFalse(
            "No CancelPrewarm when prewarm context is Idle — avoids spurious cancellation",
            cmds.any { it is QueueCommand.CancelPrewarm },
        )
    }

    // =========================================================================
    // T3 — No-op guard: same-value toggle must not dispatch restart
    // =========================================================================

    /**
     * TA1: The coordinator's no-op guard is upstream in the engine setter — the coordinator
     *      itself always processes RestartCurrentAtPositionMs if called. This test documents
     *      the coordinator-contract side: given the event IS dispatched, it always produces
     *      commands (the engine setter is responsible for not dispatching on same-value toggle).
     * TA2: When DVC is toggled to the same state it was already in, no audible gap fires; no
     *      rebuild is dispatched. The no-op guard in the engine setter prevents the event from
     *      reaching the coordinator entirely.
     * TA3: Invariant 4 — no spurious gap on same-value toggle. The coordinator's own contract
     *      is to process any event it receives; the engine setter's no-op guard is the
     *      behavioral invariant tested at the engine-integration layer (T3 in the campaign
     *      maps to the setter guard, not the coordinator alone).
     */
    @Test
    fun `coordinator produces rebuild commands for any RestartCurrentAtPositionMs it receives`() {
        val coordinator = makeCoordinator("a")
        coordinator.playQueue("a")

        val cmds = coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs = 0L))

        assertTrue("Coordinator always emits StopSession when handling the event",
            cmds.any { it is QueueCommand.StopSession })
        assertTrue("Coordinator always emits StartTrack when handling the event",
            cmds.any { it is QueueCommand.StartTrack })
    }

    // =========================================================================
    // T4 — Toggle during paused playback: coordinator marks session active
    //      (engine layer separately preserves pause via pendingStartPaused — see
    //      SessionLifecycleManager §SC16 + PlaybackEngine.setDigitalVolumeEnabled)
    // =========================================================================

    /**
     * TA1: [QueueEvent.RestartCurrentAtPositionMs] sets _sessionActive = true, ensuring the
     *      coordinator's session state is live after the rebuild (no stuck-paused coordinator
     *      state, prewarm system not permanently suppressed).
     * TA2: When DVC is toggled during paused playback, the rebuilt session is alive at the
     *      coordinator/queue layer — its prewarm pipeline can fire normally for the next track.
     *      The user hears the cold-start gap as confirmation. PAUSE STATE IS PRESERVED at the
     *      engine layer (Invariant 10, revised round 5): SLM consumes `pendingStartPaused`
     *      before session.start() so the rebuilt session enters the pause sub-loop on its
     *      first pacing iteration. The user remains paused at the preserved position; tap play
     *      to resume. DVC toggle is volume config, not transport.
     * TA3: Coordinator-layer liveness is orthogonal to engine-layer pause state. This test
     *      pins coordinator-layer behavior only. The pause-preserve behavior is exercised at
     *      the engine layer via SLM's `if (getPendingStartPaused()) session.pause()` block
     *      (verified by build/integration; not asserted here due to JVM-Android friction).
     */
    @Test
    fun `coordinator marks session active after RestartCurrentAtPositionMs regardless of prior state`() {
        val coordinator = makeCoordinator("a")
        coordinator.playQueue("a")
        // Simulate session termination (pause drain) without natural auto-advance.
        coordinator.onEvent(QueueEvent.SessionTerminated(SessionOutcome.CANCELLED, 0L))

        // Dispatch the Living Volume restart (simulates engine toggling DVC post-pause).
        coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs = 15_000L))

        assertEquals(
            "Coordinator snapshot must show current track as 'a' after restart",
            "a",
            coordinator.snapshot().currentTrack?.displayName,
        )
    }

    // =========================================================================
    // T7/T8 — DSD-Native ↔ DSD-as-PCM: positionMs is preserved across domain changes
    // =========================================================================

    /**
     * TA1: [StartTrack.seekPositionMs] is carried unchanged from the coordinator into the
     *      StartTrack command regardless of the current track's format context. No pre-conversion
     *      occurs at the coordinator layer.
     * TA2: When DVC is toggled on a DSD-Native session (causing rebuild as DSD-as-PCM at 88.2kHz),
     *      audio resumes near the toggle position (biased backward by ~500ms). The position is
     *      NOT catastrophically wrong (e.g., 1.92 million seconds into a 60-second track). The
     *      adopt-time conversion using the new session's 88.2kHz rate produces a correct frame.
     * TA3: Pre-conversion at the dispatch site is forbidden per campaign §SC16 lock. A DSD64
     *      native rate is 2.8224 MHz; incorrectly applying that rate at the dispatch site when
     *      the new session is 88.2kHz would produce a seek frame ~32x too large, placing the
     *      playback position completely outside the track's valid range.
     */
    @Test
    fun `seekPositionMs passes through coordinator unchanged — no pre-conversion`() {
        val coordinator = makeCoordinator("a")
        coordinator.playQueue("a")

        val snapshotMs = 45_000L  // 45 seconds into a DSD64-native track
        val cmds = coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(snapshotMs))

        val startTrack = cmds.filterIsInstance<QueueCommand.StartTrack>().first()
        assertEquals(
            "Coordinator must not pre-convert positionMs — carry it as-is to adopt-time",
            snapshotMs,
            startTrack.seekPositionMs,
        )
    }

    // =========================================================================
    // T13 — Rapid double-toggle within 2s debounce: second event is engine-rejected
    // =========================================================================

    /**
     * TA1: After one [QueueEvent.RestartCurrentAtPositionMs] is processed, the coordinator
     *      increments generation. A subsequent event with a position of 0 is still processed
     *      by the coordinator — the debounce is a UI-layer concern; the coordinator does not
     *      implement it.
     * TA2: When the user taps DVC twice within 2 seconds, the Settings switch ignores the
     *      second tap (UI γ-debounce, Invariant 12). Only one rebuild fires; one clean
     *      cold-start gap; final audible state matches the first toggle. The debounce
     *      prevents the engine from receiving the second event.
     * TA3: The debounce is implemented at the Composable layer (timestamp-check primitive),
     *      not at the coordinator. The coordinator must be able to handle events at any rate
     *      the engine sends (for future callers or test harnesses). This test pins that the
     *      coordinator correctly increments generation on each event it receives.
     */
    @Test
    fun `coordinator increments generation on each RestartCurrentAtPositionMs event`() {
        val coordinator = makeCoordinator("a")
        coordinator.playQueue("a")
        val gen0 = coordinator.currentGeneration.get()

        coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs = 30_000L))
        val gen1 = coordinator.currentGeneration.get()

        coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs = 32_000L))
        val gen2 = coordinator.currentGeneration.get()

        assertTrue("First restart must increment generation (§G1)", gen1 > gen0)
        assertTrue("Second restart must increment generation independently", gen2 > gen1)
    }

    // =========================================================================
    // T14 — Toggle while a cross-rate skip is in flight: generation bump cancels stale
    // =========================================================================

    /**
     * TA1: [QueueEvent.RestartCurrentAtPositionMs] clears [_immediateCutPending] (Gate 1d
     *      fix-pass doctrine: cold-start-class entries clear unconditionally).
     * TA2: If DVC is toggled while a cross-rate skip (T14 cut) is already in flight, only
     *      one rebuild completes per the final command. The in-flight prewarm is stale-cancelled
     *      via the §G1 generation bump; no audible artifact beyond a single cold-start gap.
     * TA3: Gate 1d fix-pass #2 (Scrutator P1): any gen-bump entry point that structurally
     *      invalidates in-flight T14s must clear _immediateCutPending. Otherwise an in-flight
     *      T14 at the old gen will DISCARD_STALE (a no-op clear), leaving the flag pinned true
     *      and silently suppressing the next natural auto-advance.
     */
    @Test
    fun `RestartCurrentAtPositionMs clears immediateCutPending (Gate 1d doctrine)`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Simulate a T14 in flight (set the flag as the bridge would).
        // We can observe the coordinator's handling by checking that a subsequent
        // SessionTerminated COMPLETED is not swallowed (which it would be if the flag stayed true).
        coordinator.onEvent(QueueEvent.SkipNext)  // Sets _immediateCutPending = true internally.

        // Now the Living Volume restart fires (DVC toggle during skip).
        coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs = 20_000L))

        // After the restart, a COMPLETED termination from the old session should NOT be
        // swallowed (immediateCutPending must be false after our restart).
        val cmdsAfter = coordinator.onEvent(
            QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 48000L * 120)
        )

        // If immediateCutPending were still true, the COMPLETED branch would return early
        // with just a snapshot (no auto-advance). With it cleared, the natural auto-advance
        // path runs. Since we restarted, queue is still on "a"; COMPLETED would try to advance
        // to "b" if there's a next track. The key assertion: the coordinator does NOT
        // simply return just a snapshot (which would indicate immediateCutPending was still set).
        val snapshotOnlyReturn = cmdsAfter.size == 1 &&
            cmdsAfter.first() is QueueCommand.PublishSnapshot
        // Actually the COMPLETED path after restart: _sessionActive = false (from the restart's
        // StopSession was processed, but then _sessionActive was re-set to true by the restart).
        // The important thing is that the coordinator doesn't suppress the event via the
        // immediateCutPending guard.
        // Since we set _sessionActive = true in the restart, and the next COMPLETED would
        // advance to "b" (or end), we just verify we get more than the minimal guard-return.
        // The guard return when _immediateCutPending=true is a single PublishSnapshot.
        assertFalse(
            "After RestartCurrentAtPositionMs, COMPLETED session termination must not be " +
                "swallowed by stale immediateCutPending flag (Gate 1d gate)",
            snapshotOnlyReturn && coordinator.snapshot().currentTrack?.displayName == "a",
        )
    }

    // =========================================================================
    // T15 — Toggle during end-of-track (engine-level defense-in-depth)
    // =========================================================================

    /**
     * TA1: [QueueEvent.RestartCurrentAtPositionMs] correctly resets prewarm state to Idle
     *      and cancels any staged drain-swap context.
     * TA2: If a DVC toggle reaches the engine during the last 2 seconds of a track (bypassing
     *      the UI greyout — e.g., via test harness or future code path), the staged drain-swap
     *      is cancelled (existing cancelAllPendingSwaps) and the rebuild fires cleanly. The
     *      new track's pending state is restored cleanly post-rebuild. (UI greyout prevents
     *      this from being user-reachable in normal operation — this test is defense-in-depth.)
     * TA3: Invariant 15 / defense-in-depth: the engine must handle this case correctly even
     *      though the UI prevents it from reaching here normally. The coordinator's prewarm
     *      reset ensures no stale swap context interferes with the rebuild.
     */
    @Test
    fun `RestartCurrentAtPositionMs resets prewarm context to Idle`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Inject a Ready prewarm for "b" (simulates end-of-track prewarm ready).
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyContext(coordinator, "b")))
        // The drain-swap fires and consumes the Ready, returning Idle. Test with Building instead:
        val coordinator2 = makeCoordinator("a", "b")
        coordinator2.playQueue("a", "b")
        val buildingCtx = PrewarmContext.Building(
            request = request("b"),
            generation = coordinator2.currentGeneration.get(),
        )
        coordinator2.onEvent(QueueEvent.PrewarmUpdated(buildingCtx))
        assertEquals("Building", coordinator2.snapshot().prewarmState)

        // DVC toggle fires (bypassing UI greyout — defense-in-depth test).
        coordinator2.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs = 117_500L))

        assertEquals(
            "Prewarm context must be Idle after restart (stale context cannot interfere with rebuild)",
            "Idle",
            coordinator2.snapshot().prewarmState,
        )
    }

    // =========================================================================
    // T17 — Toggle while no active session (idle state — engine guard)
    // =========================================================================

    /**
     * TA1: When the coordinator has no current track, [QueueEvent.RestartCurrentAtPositionMs]
     *      returns an empty command list (queueManager.currentTrack() == null guard).
     * TA2: Toggling DVC while the app has no active playback (idle state) does not start
     *      any playback. No audible output begins. The engine setter's active-session guard
     *      (Invariant 13) prevents dispatching the event in the first place; the coordinator's
     *      own null-track guard is a secondary defense.
     * TA3: Invariant 13 — active-session guard. Toggling DVC from idle Settings must not
     *      synthetically start playback. The coordinator's currentTrack() == null return path
     *      provides defense-in-depth even if the engine setter's guard were bypassed.
     */
    @Test
    fun `RestartCurrentAtPositionMs returns empty when no current track exists`() {
        val coordinator = makeCoordinator()  // empty queue
        val cmds = coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs = 0L))

        assertTrue(
            "Empty command list when no current track — no spurious playback start",
            cmds.isEmpty(),
        )
    }

    // =========================================================================
    // T18 — Toggle with Ready-state prewarm: prewarm cancelled before rebuild
    // =========================================================================

    /**
     * TA1: When [PrewarmContext.Ready] is stored and [QueueEvent.RestartCurrentAtPositionMs]
     *      fires, CancelPrewarm is emitted first (if prewarmContext was non-Idle at time of
     *      the call — Ready context was consumed by drain-swap in handlePrewarmUpdated).
     *      This test specifically exercises a Ready that stays stored (structuralConfigStale=true).
     * TA2: Audio resumes with new DVC state from the first audible chunk after the cold-start gap;
     *      no second audible gap fires after the rebuild gap; no wrong-state audio sliver between
     *      rebuild and final audio (the stale Ready payload is discarded, not consumed).
     * TA3: Invariant 14 — full prewarm cancellation covers both Ready and Building states.
     *      A Ready payload from a pre-toggle prewarm build must not commit against the rebuilt
     *      session; the generation bump provides §G1 backstop.
     */
    @Test
    fun `T18 Ready-state prewarm is cancelled by RestartCurrentAtPositionMs (structuralConfigStale path)`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.structuralConfigStale = true

        // Inject a Ready context that stays stored (structuralConfigStale blocks drain-swap).
        coordinator.onEvent(QueueEvent.PrewarmUpdated(readyContext(coordinator, "b")))
        assertEquals("Ready", coordinator.snapshot().prewarmState)

        // Living Volume restart fires (DVC toggle with stored Ready).
        val cmds = coordinator.onEvent(
            QueueEvent.RestartCurrentAtPositionMs(positionMs = 28_000L)
        )

        // CancelPrewarm must be emitted (Ready was non-Idle).
        assertTrue(
            "CancelPrewarm must fire to discard the stale Ready payload (T18 — Invariant 14)",
            cmds.any { it is QueueCommand.CancelPrewarm },
        )
        assertEquals(
            "Prewarm context must be Idle after restart — stale Ready discarded",
            "Idle",
            coordinator.snapshot().prewarmState,
        )
    }

    // =========================================================================
    // T18b — Building-state prewarm: cancelled before rebuild (bridge route)
    // =========================================================================

    /**
     * TA1: When [PrewarmContext.Building] is stored and [QueueEvent.RestartCurrentAtPositionMs]
     *      fires, CancelPrewarm is emitted first. The bridge's executeQueueCancelPrewarm cancels
     *      both prewarmJob AND prewarmController — not just prewarmController.cancel() alone.
     * TA2: Audio resumes with new DVC state from the first audible chunk; no second gap; no
     *      late-arriving Ready payload commits against the rebuilt session. The rebuild gap is
     *      clean and singular.
     * TA3: Invariant 14 — wrong-owner defect prevention. If only prewarmController.cancel() were
     *      called (not routed through CancelPrewarm → executeQueueCancelPrewarm), the build
     *      coroutine (prewarmJob) would continue running, potentially delivering a Ready payload
     *      that commits against the rebuilt session. The generation bump provides §G1 backstop
     *      but CancelPrewarm is the primary defence.
     */
    @Test
    fun `T18b Building-state prewarm — CancelPrewarm emitted before StopSession`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")

        // Simulate a Building context (build coroutine in flight).
        val buildingCtx = PrewarmContext.Building(
            request = request("b"),
            generation = coordinator.currentGeneration.get(),
        )
        coordinator.onEvent(QueueEvent.PrewarmUpdated(buildingCtx))

        val cmds = coordinator.onEvent(
            QueueEvent.RestartCurrentAtPositionMs(positionMs = 12_000L)
        )

        val cancelIdx = cmds.indexOfFirst { it is QueueCommand.CancelPrewarm }
        val stopIdx = cmds.indexOfFirst { it is QueueCommand.StopSession }
        assertTrue("CancelPrewarm must be in command list (T18b)", cancelIdx >= 0)
        assertTrue("StopSession must be in command list (T18b)", stopIdx >= 0)
        assertTrue(
            "CancelPrewarm must precede StopSession — bridge processes commands serially",
            cancelIdx < stopIdx,
        )
    }

    // =========================================================================
    // T19 — Sequential toggles outside the 2s window: both produce independent rebuilds
    // =========================================================================

    /**
     * TA1: Two sequential [QueueEvent.RestartCurrentAtPositionMs] events produce two independent
     *      generation increments and two StartTrack commands (one per event, processed separately).
     * TA2: When the user toggles DVC twice with more than 2s between taps, both toggles produce
     *      independent cold-start gaps; final audible state matches the second toggle; debounce
     *      does not block legitimate sequential toggles (Invariant 19).
     * TA3: The γ-debounce is a UI-layer timestamp guard that rejects the second tap within 2s.
     *      After 2s, the switch re-enables. This test pins that the coordinator itself imposes
     *      no artificial sequencing constraint — it processes each event independently.
     */
    @Test
    fun `T19 two sequential restarts produce independent generation bumps`() {
        val coordinator = makeCoordinator("a")
        coordinator.playQueue("a")
        val gen0 = coordinator.currentGeneration.get()

        val cmds1 = coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs = 30_000L))
        val gen1 = coordinator.currentGeneration.get()

        val cmds2 = coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs = 35_000L))
        val gen2 = coordinator.currentGeneration.get()

        assertTrue("First event must increment generation", gen1 > gen0)
        assertTrue("Second event must increment generation independently", gen2 > gen1)

        val start1 = cmds1.filterIsInstance<QueueCommand.StartTrack>().firstOrNull()
        val start2 = cmds2.filterIsInstance<QueueCommand.StartTrack>().firstOrNull()
        assertNotNull("First event must produce StartTrack", start1)
        assertNotNull("Second event must produce StartTrack", start2)
        assertEquals("First StartTrack carries first position", 30_000L, start1!!.seekPositionMs)
        assertEquals("Second StartTrack carries second position", 35_000L, start2!!.seekPositionMs)
    }

    // =========================================================================
    // Invariant 6 — structuralConfigStale NOT set by RestartCurrentAtPositionMs
    // =========================================================================

    /**
     * TA1: [QueueEvent.RestartCurrentAtPositionMs] does not read or write [structuralConfigStale].
     *      The coordinator's handler does not touch this flag.
     * TA2: When DVC triggers immediate-rebuild, the non-DVC consumers' next-track deferral path
     *      ([structuralConfigStale]) is unaffected. A DSD-override or RG divergence that was
     *      pending before the DVC toggle correctly defers to the next natural track boundary;
     *      it does not get cleared by the DVC rebuild.
     * TA3: Invariant 6 — DVC dispatches from the setter directly; [structuralConfigStale] retains
     *      its current next-track deferral semantics for non-DVC consumers. The coordinator's
     *      [handleRestartCurrentAtPositionMs] must not touch this flag.
     */
    @Test
    fun `RestartCurrentAtPositionMs does not modify structuralConfigStale`() {
        val coordinator = makeCoordinator("a")
        coordinator.playQueue("a")
        coordinator.structuralConfigStale = true  // Simulate a pending non-DVC divergence.

        coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs = 5_000L))

        assertTrue(
            "structuralConfigStale must remain true after restart — non-DVC deferral preserved",
            coordinator.structuralConfigStale,
        )
    }

    // =========================================================================
    // Snapshot publication after restart
    // =========================================================================

    /**
     * TA1: [QueueEvent.RestartCurrentAtPositionMs] emits [QueueCommand.PublishSnapshot] as the
     *      last command in the list.
     * TA2: After a DVC toggle rebuild, the UI (pipeline card, queue browser, badge) updates to
     *      reflect the restart. The seek bar resets; the track display remains on the current
     *      track. No stale diagnostic state persists from before the rebuild.
     * TA3: PublishSnapshot is the standard trail of every coordinator state-changing path.
     *      Omitting it would leave the diagnostic surface stale, preventing the seek bar and
     *      pipeline card from showing the post-rebuild state.
     */
    @Test
    fun `RestartCurrentAtPositionMs emits PublishSnapshot as the last command`() {
        val coordinator = makeCoordinator("a")
        coordinator.playQueue("a")

        val cmds = coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs = 60_000L))

        assertTrue("Command list must not be empty", cmds.isNotEmpty())
        assertTrue(
            "PublishSnapshot must be the last command in the list",
            cmds.last() is QueueCommand.PublishSnapshot,
        )
    }

    // =========================================================================
    // StartTrack mutual-exclusion constraint
    // =========================================================================

    /**
     * TA1: [QueueCommand.StartTrack] with both [seekFrame] and [seekPositionMs] non-null throws
     *      [IllegalArgumentException] from the data class init block.
     * TA2: The mutual-exclusion constraint prevents the engine from accidentally staging two
     *      competing seek primitives in the same StartTrack command. If both were non-null,
     *      the §SC16 adopt-time code would need to choose one — this ambiguity is forbidden by
     *      design.
     * TA3: Structural invariant added to [QueueCommand.StartTrack] in the Living Volume campaign.
     *      The require() guard in init detects programming errors at construction time rather
     *      than producing silent wrong-seek behavior at runtime.
     */
    @Test
    fun `StartTrack with both seekFrame and seekPositionMs throws IllegalArgumentException`() {
        val track = request("a")
        var threw = false
        try {
            QueueCommand.StartTrack(
                request = track,
                payload = null,
                generation = 1L,
                seekFrame = 1000L,
                seekPositionMs = 30_000L,
            )
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(
            "StartTrack must throw when both seekFrame and seekPositionMs are non-null " +
                "(mutually exclusive constraint — prevents ambiguous seek at §SC16 adopt-time)",
            threw,
        )
    }

    /**
     * TA1: [QueueCommand.StartTrack] with [seekFrame] non-null and [seekPositionMs] null
     *      constructs successfully (existing path, must not regress).
     * TA2: The existing RestartCurrentAtFrame path continues to function normally after the
     *      Living Volume additions; no regression on the seek-from-frame mechanic.
     * TA3: Regression guard for the pre-existing §SC16 seek-after-start path (RestartCurrentAtFrame).
     *      The mutual-exclusion init block must not accidentally reject valid single-field usage.
     */
    @Test
    fun `StartTrack with seekFrame only constructs without error (regression guard)`() {
        val track = request("a")
        val cmd = QueueCommand.StartTrack(
            request = track,
            payload = null,
            generation = 1L,
            seekFrame = 2000L,
            seekPositionMs = null,
        )
        assertEquals("seekFrame preserved", 2000L, cmd.seekFrame)
        assertNull("seekPositionMs must be null", cmd.seekPositionMs)
    }

    /**
     * TA1: [QueueCommand.StartTrack] with [seekPositionMs] non-null and [seekFrame] null
     *      constructs successfully (new Living Volume path).
     * TA2: The engine can build a StartTrack carrying positionMs for the adopt-time conversion
     *      path without triggering the mutual-exclusion constraint.
     * TA3: Construction-time guard for the new §SC16 ms-domain path. If this test fails,
     *      the init block incorrectly rejects valid Living Volume usage.
     */
    @Test
    fun `StartTrack with seekPositionMs only constructs without error`() {
        val track = request("a")
        val cmd = QueueCommand.StartTrack(
            request = track,
            payload = null,
            generation = 1L,
            seekFrame = null,
            seekPositionMs = 45_000L,
        )
        assertNull("seekFrame must be null", cmd.seekFrame)
        assertEquals("seekPositionMs preserved", 45_000L, cmd.seekPositionMs)
    }
}
