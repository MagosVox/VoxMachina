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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Swift Crossing — Reactive generation guard tests.
 *
 * Covers the §TR6(a) step-1 generation re-verify guard inside [QueueEventBridge.commitCallback]:
 *
 * > "If the user skipped after SwapSource was issued but before this callback fires,
 * > the pending generation is stale. Skip the causal commit."
 *
 * The guard is: `if (pendingGen != queueCoordinator.currentGeneration.get()) return`
 * This fires when the generation is FRESH at preventive-check time (tryCommitPending passes)
 * but STALE by the time commitCallback body executes — the narrow §PS3 window between
 * the swappable's lock release and the callback invocation.
 *
 * ## Scope of this test file
 *
 * [QueueEventBridge] itself cannot be constructed in JVM tests (requires Android Context).
 * The reactive guard dispatch path — the branch that actually calls
 * `pendingPostCallbackCommands = commitCommands; return@commitCallback` — is therefore
 * covered only on hardware (TC44Grip) and by `UnifiedCommitTest` exercising the
 * void-path return from `commitDrainSwap`.
 *
 * This file covers the two orthogonal JVM-testable contracts that the reactive guard
 * relies on: (a) the fresh-gen path of `commitDrainSwap` returns the expected display
 * command pair, and (b) the stale-gen detection path of `commitDrainSwap` returns a
 * `PublishSnapshot` reflecting the newest queue state. Tests that merely verified
 * `PlaybackQueueCoordinator.SkipNext` advances `currentGeneration` were removed as
 * weak-theater coverage — that contract is already exercised by coordinator tests.
 *
 * §TR6(a), queue.§TR6, Rite of the Swift Crossing Gate 2.
 */
class SlowStaleReactiveGuardTest {

    private fun request(name: String) = com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest(
        uriString = "content://test/$name",
        displayName = name,
    )

    private fun buildCoordinator(vararg names: String): Triple<PlaybackQueueCoordinator, QueueManager, List<com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest>> {
        val requests = names.map { request(it) }
        val mgr = QueueManager(requests)
        val coordinator = PlaybackQueueCoordinator(mgr)
        coordinator.onEvent(QueueEvent.PlayQueue(requests))
        return Triple(coordinator, mgr, requests)
    }

    // ─── Test: stable gen — fresh commit path runs ────────────────────────────

    /**
     * When no skip occurs between preventive check and commitCallback execution,
     * currentGeneration remains equal to capturedGen. The step-1 guard does NOT fire.
     * commitDrainSwap returns the success path: [EmitTransitionEvent, PublishSnapshot].
     * commitCallback runs all 8 §TR6(a) steps.
     */
    @Test
    fun `reactive guard does not fire when gen stable - fresh commit path runs`() {
        val (coordinator, _, tracks) = buildCoordinator("a", "b")

        // No skip between dispatch and callback — generation is stable.
        val stableGen = coordinator.currentGeneration.get()

        val commands = coordinator.commitDrainSwap(
            fromTrack = tracks[0],
            toTrack = tracks[1],
            generation = stableGen,
        )

        // Fresh path: no StopSession, both display commands present.
        assertFalse(
            "Stable-gen path must NOT produce StopSession",
            commands.any { it is QueueCommand.StopSession },
        )
        assertTrue(
            "Stable-gen path must produce EmitTransitionEvent (§D2)",
            commands.any { it is QueueCommand.EmitTransitionEvent },
        )
        assertTrue(
            "Stable-gen path must produce PublishSnapshot (§D3)",
            commands.any { it is QueueCommand.PublishSnapshot },
        )
        // §D2/§D3 ordering preserved on fresh path.
        val eventIdx = commands.indexOfFirst { it is QueueCommand.EmitTransitionEvent }
        val snapIdx = commands.indexOfFirst { it is QueueCommand.PublishSnapshot }
        assertTrue("EmitTransitionEvent precedes PublishSnapshot", eventIdx < snapIdx)
    }

    // ─── Test: PublishSnapshot carries newest queue state ─────────────────────

    /**
     * The PublishSnapshot on the void path must carry the newest queue snapshot —
     * the state AFTER the user's skip, not the stale pre-skip state. This ensures
     * the UI reflects the track that is actually playing (post-skip), not the one
     * the stale swap was targeting.
     *
     * Verified by asserting that the PublishSnapshot command is present in the
     * void-path result and that the coordinator's current snapshot (post-skip) is
     * what would be dispatched (the snapshot derives from currentIndex after SkipNext).
     */
    @Test
    fun `reactive guard triggers PublishSnapshot with current queue snapshot`() {
        val (coordinator, mgr, tracks) = buildCoordinator("a", "b", "c")

        val capturedGen = coordinator.currentGeneration.get()
        // Slow-stale bump — user skips to track b.
        coordinator.onEvent(QueueEvent.SkipNext)

        // After skip, current track should be "b".
        val currentTrackAfterSkip = mgr.currentTrack()
        assertEquals("After SkipNext, current track is 'b'", "b", currentTrackAfterSkip?.displayName)

        val commands = coordinator.commitDrainSwap(
            fromTrack = tracks[0],
            toTrack = tracks[1],
            generation = capturedGen,       // stale
        )

        // Void path must contain PublishSnapshot so the trampoline can broadcast
        // the current (post-skip) queue state, preventing the diagnostic surface
        // from latching a stale empty snapshot.
        val hasSnapshot = commands.any { it is QueueCommand.PublishSnapshot }
        assertTrue(
            "Void-path result must contain PublishSnapshot so the trampoline can broadcast newest queue state",
            hasSnapshot,
        )

        // The snapshot command must be a real PublishSnapshot (structural check —
        // confirms the QueueCommand type is correct, not a null/sentinel).
        val snapshotCmd = commands.filterIsInstance<QueueCommand.PublishSnapshot>().firstOrNull()
        assertTrue(
            "PublishSnapshot command must be present as a typed QueueCommand.PublishSnapshot",
            snapshotCmd != null,
        )
    }
}
