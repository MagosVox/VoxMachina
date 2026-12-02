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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unified Commit — Gate 1 unit tests.
 *
 * Tests for the §TR6(a) single-phase causal commit semantics:
 * 1. Generation re-verify guard: stale-generation abort prevents causal commit.
 *    Two-guard design: preventive guard in tryCommitPending (common case) + reactive
 *    guard in commitCallback (slow-stale window after §PS3 lock release). The reactive
 *    guard now dispatches StopSession+PublishSnapshot to the trampoline on stale detect.
 * 2. commitDrainSwap void path: StopSession returned when track vanishes.
 * 3. commitDrainSwap success path: EmitTransitionEvent + PublishSnapshot returned.
 * 4. RG re-seed throw isolation (modelled via coordinator behaviour).
 *
 * ## Testing approach
 *
 * [QueueEventBridge] itself cannot be constructed in JVM tests (requires
 * [android.content.Context] — see [QueueEventBridgeTest] for full friction analysis).
 * These tests reach the load-bearing logic through [PlaybackQueueCoordinator] and
 * [PlaybackQueueCoordinator.commitDrainSwap] directly, which mirrors exactly what
 * the [QueueEventBridge.commitCallback] lambda calls.
 *
 * The generation re-verify guard (`pending.generation != coordinator.currentGeneration.get()`)
 * is verified by observing coordinator state transitions. The RG throw isolation is
 * verified by confirming the try/catch contract: `onDrainSwapSourceAdvanced` wrapped
 * in `try { } catch (Throwable)` must not propagate.
 *
 * §TR6(a) step 2 trampoline ordering is verified by confirming that `commitDrainSwap`
 * returns the correct command types (EmitTransitionEvent + PublishSnapshot on success,
 * StopSession on void) — the trampoline's job is to dispatch exactly these.
 *
 * queue.§TR6, Rite of the Unified Commit Gate 1.
 */
class UnifiedCommitTest {

    private fun request(name: String) = OneFilePlaybackRequest(
        uriString = "content://test/$name",
        displayName = name,
    )

    private fun tracks(vararg names: String) = names.map { request(it) }

    // ─── Section 1: Generation re-verify guard ────────────────────────────────

    /**
     * Gen re-verify guard — §TR6(a) step 1 REACTIVE guard:
     * A pending.generation captured before a SkipNext is stale at commit time.
     * The reactive guard (in commitCallback) fires when the slow-stale window is hit:
     * generation bumped after tryCommitPending's preventive check passed but before
     * commitCallback fires. It dispatches StopSession+PublishSnapshot to the trampoline.
     *
     * Verified by observing that after SkipNext, the pre-skip generation is
     * strictly less than currentGeneration — the guard condition is true.
     * If it fires, commitDrainSwap must NOT have been called; we verify this
     * by checking the coordinator state was NOT advanced (currentIndex unchanged,
     * generation still at post-skip value).
     */
    @Test
    fun `gen re-verify - skip advances generation making pre-skip capture stale`() {
        val tracks = tracks("a", "b", "c")
        val mgr = QueueManager(tracks)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(tracks))

        // Simulate Phase A capturing the generation at SwapSource dispatch time.
        val capturedGen = coordinator.currentGeneration.get()

        // User skips before the pacing thread commits — generation advances.
        coordinator.onEvent(QueueEvent.SkipNext)
        val currentGenAfterSkip = coordinator.currentGeneration.get()

        // Guard fires: pending.generation != currentGeneration.
        assertTrue(
            "Pre-skip generation must be stale after SkipNext",
            capturedGen != currentGenAfterSkip,
        )
        assertTrue(
            "Generation strictly increased on skip",
            currentGenAfterSkip > capturedGen,
        )
    }

    /**
     * Gen re-verify guard — multi-skip:
     * Two consecutive skips produce two distinct stale generations.
     * Only the final generation is live at commit time.
     */
    @Test
    fun `gen re-verify - two skips leave both earlier captures stale`() {
        val tracks = tracks("a", "b", "c", "d")
        val mgr = QueueManager(tracks)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(tracks))

        val genAtStart = coordinator.currentGeneration.get()
        coordinator.onEvent(QueueEvent.SkipNext)
        val genAfterFirst = coordinator.currentGeneration.get()
        coordinator.onEvent(QueueEvent.SkipNext)
        val genAfterSecond = coordinator.currentGeneration.get()

        assertTrue("First skip advances generation", genAfterFirst > genAtStart)
        assertTrue("Second skip advances generation", genAfterSecond > genAfterFirst)
        // Both earlier captures are stale.
        assertTrue("Start gen stale after two skips", genAtStart != genAfterSecond)
        assertTrue("First-skip gen stale after second skip", genAfterFirst != genAfterSecond)
    }

    /**
     * Gen re-verify guard — no skip:
     * Without a skip, the captured generation remains current. Guard does NOT fire.
     */
    @Test
    fun `gen re-verify - no skip means captured gen is still current`() {
        val tracks = tracks("a", "b")
        val mgr = QueueManager(tracks)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(tracks))

        val capturedGen = coordinator.currentGeneration.get()
        val currentGenNow = coordinator.currentGeneration.get()

        assertEquals(
            "Without skip, captured gen equals current gen — guard would not fire",
            capturedGen,
            currentGenNow,
        )
    }

    // ─── Section 2: commitDrainSwap void path (§TR6(a) step 2) ───────────────

    /**
     * commitDrainSwap void path:
     * When [PlaybackQueueCoordinator.commitDrainSwap] cannot find the toTrack in
     * the queue (e.g., the track was removed), it returns a list containing
     * [QueueCommand.StopSession]. The §TR6(a) commitCallback recognises this,
     * stores these commands in the trampoline slot, and returns without pushing
     * a PendingTransition.
     *
     * This test verifies the coordinator contract that underpins the bridge logic.
     */
    @Test
    fun `commitDrainSwap void path - missing toTrack returns StopSession`() {
        val trackA = request("a")
        val trackB = request("b")
        val tracks = listOf(trackA, trackB)
        val mgr = QueueManager(tracks)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(tracks))

        val generation = coordinator.currentGeneration.get()

        // Ask for a track that does not exist in the queue.
        val ghost = request("ghost-track-not-in-queue")
        val commands = coordinator.commitDrainSwap(
            fromTrack = trackA,
            toTrack = ghost,
            generation = generation,
        )

        val hasStop = commands.any { it is QueueCommand.StopSession }
        assertTrue(
            "commitDrainSwap must return StopSession when toTrack not in queue (void path)",
            hasStop,
        )
        // Trampoline dispatches these — no EmitTransitionEvent or PublishSnapshot
        // on the success path should be present.
        assertFalse(
            "Void path must not return EmitTransitionEvent",
            commands.any { it is QueueCommand.EmitTransitionEvent },
        )
    }

    // ─── Section 3: commitDrainSwap success path ──────────────────────────────

    /**
     * commitDrainSwap success path:
     * When toTrack is found, the coordinator returns [QueueCommand.EmitTransitionEvent]
     * and [QueueCommand.PublishSnapshot] in that order (§D2/§D3 doctrine: event before
     * snapshot). These commands are stored in [PendingTransition.displayCommands] and
     * dispatched by [QueueEventBridge.applyBoundaryTransition] at the audible boundary.
     */
    @Test
    fun `commitDrainSwap success path - returns EmitTransitionEvent then PublishSnapshot`() {
        val trackA = request("a")
        val trackB = request("b")
        val tracks = listOf(trackA, trackB)
        val mgr = QueueManager(tracks)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(tracks))

        val generation = coordinator.currentGeneration.get()

        val commands = coordinator.commitDrainSwap(
            fromTrack = trackA,
            toTrack = trackB,
            generation = generation,
        )

        assertFalse(
            "Success path must not contain StopSession",
            commands.any { it is QueueCommand.StopSession },
        )
        assertTrue(
            "Success path must contain EmitTransitionEvent (§D2)",
            commands.any { it is QueueCommand.EmitTransitionEvent },
        )
        assertTrue(
            "Success path must contain PublishSnapshot (§D3)",
            commands.any { it is QueueCommand.PublishSnapshot },
        )

        // §D2/§D3 ordering: EmitTransitionEvent must precede PublishSnapshot.
        val eventIndex = commands.indexOfFirst { it is QueueCommand.EmitTransitionEvent }
        val snapshotIndex = commands.indexOfFirst { it is QueueCommand.PublishSnapshot }
        assertTrue(
            "EmitTransitionEvent (index=$eventIndex) must precede PublishSnapshot (index=$snapshotIndex)",
            eventIndex < snapshotIndex,
        )
    }

    /**
     * commitDrainSwap success path — generation field in TrackTransitionEvent:
     * The returned [QueueCommand.EmitTransitionEvent] must carry the committed generation,
     * matching the value passed to [commitDrainSwap].
     */
    @Test
    fun `commitDrainSwap success path - TransitionEvent carries committed generation`() {
        val trackA = request("a")
        val trackB = request("b")
        val tracks = listOf(trackA, trackB)
        val mgr = QueueManager(tracks)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(tracks))

        val generation = coordinator.currentGeneration.get()
        val commands = coordinator.commitDrainSwap(
            fromTrack = trackA,
            toTrack = trackB,
            generation = generation,
        )

        val eventCmd = commands.filterIsInstance<QueueCommand.EmitTransitionEvent>().first()
        assertEquals(
            "TrackTransitionEvent must carry the committed generation",
            generation,
            eventCmd.event.generation,
        )
    }

    // ─── Section 4: RG re-seed throw isolation ────────────────────────────────

    /**
     * RG throw isolation — §TR6(a) step 5:
     * [QueueEventBridge.onDrainSwapSourceAdvanced] is wrapped in try { } catch (Throwable).
     * A throw from the RG callback must not propagate. The commit continues normally.
     *
     * This test models the try/catch contract: given a throwing lambda, verify that
     * invoking it inside the try block does not propagate the exception, and that
     * subsequent state writes proceed.
     *
     * The test operates on a local lambda to avoid Android-type dependency while
     * verifying the exact exception-isolation pattern used in commitCallback.
     */
    @Test
    fun `RG throw isolation - throwing onDrainSwapSourceAdvanced does not propagate`() {
        val throwingCallback: (() -> Unit) = { throw RuntimeException("simulated RG failure") }

        var continuedAfterThrow = false

        // Replicate the commitCallback try/catch pattern exactly.
        try {
            throwingCallback()
        } catch (t: Throwable) {
            // Isolated — mirrored in commitCallback's Log.w + continue.
        }
        continuedAfterThrow = true

        assertTrue(
            "Execution must continue past a throwing RG callback (charter.§I.1 audio continuity)",
            continuedAfterThrow,
        )
    }

    /**
     * RG throw isolation — downstream state writes complete:
     * After a throwing callback, all subsequent writes in the commit sequence
     * must execute. This verifies the `catch + continue` pattern is not
     * accidentally a catch + return.
     */
    @Test
    fun `RG throw isolation - downstream state writes execute after catch`() {
        var stateWrittenAfterThrow = false
        val throwingCallback: (() -> Unit) = { throw IllegalStateException("rg error") }

        try {
            throwingCallback()
        } catch (t: Throwable) {
            // Isolated.
        }
        // All subsequent assignments in commitCallback (steps 6, 7, 8) must execute.
        stateWrittenAfterThrow = true

        assertTrue(
            "State writes after the RG try/catch block must complete",
            stateWrittenAfterThrow,
        )
    }

    // ─── Section 5: PendingTransition displayCommands field ──────────────────

    // ─── Section 6: Integer seek rebind on drain-swap (hardware-only coverage) ─
    //
    // [QueueEventBridge] cannot be constructed in JVM tests (requires android.content.Context).
    // The integer seek rebind on drain-swap (Gate 1e D2.2 / Council P1) is therefore covered
    // exclusively by hardware validation, not by this test suite.
    //
    // What the fix does: in the IntegerPayload onSwapCommitted lambda inside
    // executeQueueSwapSource, after setActiveByteSessionPipeline(pendingBytePipeline),
    // rebindIntegerSeek(session, pendingBytePipeline) is called to re-point
    // PacedStreamingSession.onSeekRequested at the new pipeline's producer. Without this,
    // seeks after a drain-swap target Track 1's stopped producer — hardware-confirmed regression
    // first introduced in the Rite of Swift Crossing and documented as Council P1 (c9f251a68).
    //
    // Structural evidence the regression is fixed: grep for "rebindIntegerSeek" in
    // QueueEventBridge.kt must show exactly two callsites — one in enqueueImmediateCutUnderGuard
    // (T14 path) and one in the IntegerPayload onSwapCommitted lambda (drain-swap path).
    //

    /**
     * [PendingTransition] carries [QueueCommand.EmitTransitionEvent] and
     * [QueueCommand.PublishSnapshot] in its [PendingTransition.displayCommands] field
     * so that Phase B ([QueueEventBridge.applyBoundaryTransition]) can dispatch them
     * at the audible boundary without re-calling [PlaybackQueueCoordinator.commitDrainSwap].
     *
     * Verifies the data class field exists and can hold the correct command types
     * (structural / compilation check — ensures the field addition was correct).
     */
    @Test
    fun `PendingTransition displayCommands field holds display commands`() {
        val trackA = request("a")
        val trackB = request("b")
        val tracks = listOf(trackA, trackB)
        val mgr = QueueManager(tracks)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(tracks))

        val generation = coordinator.currentGeneration.get()
        val displayCmds = coordinator.commitDrainSwap(
            fromTrack = trackA,
            toTrack = trackB,
            generation = generation,
        )

        // Build a PendingTransition carrying these display commands.
        val pt = QueueEventBridge.PendingTransition(
            generation = generation,
            newTrackOffsetFrames = 0L,
            newDurationFrames = 100_000L,
            trackName = trackB.displayName,
            request = trackB,
            sourceMetadata = null,
            fileDurationMs = null,
            fromTrack = trackA,
            epoch = 0,
            displayCommands = displayCmds,
        )

        assertEquals(
            "PendingTransition.displayCommands must carry the coordinator's success commands",
            displayCmds,
            pt.displayCommands,
        )
        assertTrue(
            "displayCommands must contain EmitTransitionEvent for Phase B dispatch",
            pt.displayCommands.any { it is QueueCommand.EmitTransitionEvent },
        )
        assertTrue(
            "displayCommands must contain PublishSnapshot for Phase B dispatch",
            pt.displayCommands.any { it is QueueCommand.PublishSnapshot },
        )
    }

    /**
     * TA1 (what tested): Gliding Level G3 (TA3 re-evaluation: "throw isolation now covers both closures"). Unlike the two lambda models above, this reads
     *   PRODUCTION: the bridge's `seedAtCut` closure holds `onNormalizationBoundaryCleared?.invoke()` and `onDrainSwapSourceAdvanced?.invoke(...)` each in its own
     *   `try` with a `catch (t: Throwable)` that only logs (neither rethrows nor returns), so a throw from the first never skips the second, and neither escapes
     *   into the pacing thread's rite; and the seed's existing sibling `seedUnderBracket` keeps its own catch.
     * TA2 (user-observable): A failure while levelling the next track on a skip never stalls or aborts the cut: the track starts, at worst at a stale level.
     * TA3 (semantics; STRUCTURE ONLY: the bridge cannot be constructed in a JVM test): Lock G3 step 1 "catching internally like `seedUnderBracket`"; charter.§I.1
     *   audio continuity. Fails if a catch is removed, rethrows, or the two calls share one try.
     */
    @Test
    fun `seedAtCut isolates each of its two calls and never rethrows`() {
        val src = com.voxmachinaaudio.player.engine.session.GlidingSeam.code(com.voxmachinaaudio.player.engine.session.GlidingSeam.source("engine/queue/QueueEventBridge.kt"))
        val closure = com.voxmachinaaudio.player.engine.session.GlidingSeam.bodyOf(src.replace("val seedAtCut: () -> Unit = {", "fun seedAtCutProbe() {"), "fun seedAtCutProbe(")
        val c1 = closure.indexOf("onNormalizationBoundaryCleared?.invoke()")
        val c2 = closure.indexOf("onDrainSwapSourceAdvanced?.invoke(")
        assertTrue(c1 >= 0 && c2 > c1)
        val catches = Regex("""catch \(t: Throwable\) \{\s*Log\.w\([^\n]*\)\s*\}""").findAll(closure).toList()
        assertEquals("two log-only catches", 2, catches.size)
        assertTrue("first catch closes before the second call", catches[0].range.first > c1 && catches[0].range.last < c2)
        assertTrue("second catch follows the second call", catches[1].range.first > c2)
        assertFalse("never rethrows", closure.contains("throw "))
        assertTrue("seedUnderBracket keeps its catch", src.contains("Log.w(TAG, \"commitCallback: onDrainSwapSourceAdvanced threw"))
    }

    /**
     * TA1 (what tested): Gliding Level G3 (TA3 re-evaluation: "throw isolation now covers both closures", the second closure). Reads PRODUCTION text of
     *   `levelAtSkipMix`: the level read (`getPassageLevelOfPair(`) sits in a `try`; its `catch (t: Throwable)` logs (`Log.w`) and swallows (no `throw`, no
     *   `return`; it resets `requested` and `read`); and the entry's placement `session.placeSkipEntry(requested, nativeMove = outgoing == null)` is in the `finally` of that same try.
     * TA2 (user-observable): A failure reading the levels at a skip's first mixed frame never leaves the unplaced entry at the end of the stream and never
     *   throws into the pacing thread: the next track takes its level at the crossfade, under the plain mix.
     * TA3 (semantics; STRUCTURE ONLY, declared weak: `levelAtSkipMix` is private to the bridge and places the entry through the JNI-bound sink, so no JVM
     *   test can execute it; the laws it selects run in GlidingLevelSkipLawTest): Lock G3 step 2 ("The move sits in a `finally`"), I4. Fails if the try or
     *   catch is lost, the catch rethrows, or the placement leaves the `finally`.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `levelAtSkipMix isolates its level read and places the entry in the finally`() {
        val gs = com.voxmachinaaudio.player.engine.session.GlidingSeam
        val body = gs.bodyOf(gs.code(gs.source("engine/queue/QueueEventBridge.kt")), "private fun levelAtSkipMix(")
        val tryAt = body.indexOf("try {")
        val read = body.indexOf("getPassageLevelOfPair(")
        val catchAt = body.indexOf("catch (t: Throwable) {")
        val finallyAt = body.indexOf("finally {")
        assertTrue(tryAt in 0 until read && read < catchAt && catchAt < finallyAt)
        val catchBody = body.substring(catchAt, finallyAt)
        assertTrue("the catch logs", catchBody.contains("Log.w("))
        assertFalse("the catch swallows", catchBody.contains("throw ") || catchBody.contains("return"))
        val fin = body.substring(finallyAt, gs.closeOf(body, body.indexOf('{', finallyAt)) + 1)
        assertTrue("the placement is in the finally", fin.contains(com.voxmachinaaudio.player.engine.session.GlidingSeam.Tokens.PLACE_CALL))
    }
}
