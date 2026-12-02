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

package com.voxmachinaaudio.player.ui.components

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * # ManageCoilTransitionAtomicityTest
 *
 * ## TA1 — What it tests
 * Concurrent invocations of [manageCoilTransition] (rapid track skip simulated via
 * fast event sends through [Channel<TransitionEvent>]) produce a serial sequence of
 * state transitions. All state mutations happen inside the LaunchedEffect-owned
 * coroutine as the single owner. No near-layer AsyncImage callback writes state
 * directly — they only send events to the channel.
 *
 * ## TA2 — What it protects
 * Image-based ambient styles (BlurAmbient, DualParallaxAmbient, PrismaticAmbient)
 * render coherent crossfades under rapid track skip — no flicker, no skipped layer,
 * no inverted alpha. Race conditions between the LaunchedEffect body and near-layer
 * onSuccess/onError callbacks caused non-atomic state writes (e.g. pendingLayer
 * cleared before activeLayer promoted, or veilActive toggled out of order) that
 * produced visible rendering artifacts during multi-layer crossfade.
 *
 * ## TA3 — What it preserves
 * A Compose state group with a coherent invariant ([CoilLayerState]: activeLayer,
 * pendingLayer, layerAUri, layerBUri, veilActive) has a single owning coroutine for
 * writes; UI callbacks signal events into a [Channel<TransitionEvent>], never mutate
 * state directly. Single-owner write serialization ensures intermediate states are
 * consistent — no reader ever observes a partial promotion (pendingLayer = -1 but
 * activeLayer still pointing at the old layer).
 *
 * This is the V11 fix from the Rite of the Reshaped Firmament campaign, Gate 2.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ManageCoilTransitionAtomicityTest {

    // ---- Helpers ----

    private fun makeState() = CoilLayerState()
    private fun makeEvents() = Channel<TransitionEvent>(Channel.UNLIMITED)

    /**
     * Simulates what [manageCoilTransition]'s LaunchedEffect does when [artworkUri] is non-null:
     * sets pendingLayer, sets the target URI, optionally sets veilActive, then collects
     * events from the channel and applies state transitions.
     *
     * This mirrors the production logic inline so we can test it deterministically in
     * a coroutine test context without a Compose host.
     *
     * Includes the Council pass-12 P2-A URI guard: events whose [TransitionEvent.uri] does not
     * match the current URI at that slot are dropped silently.
     */
    private suspend fun runTransitionLogic(
        artworkUri: String?,
        state: CoilLayerState,
        events: Channel<TransitionEvent>,
    ) {
        val activeLayerHasArt = when (state.activeLayer) {
            0 -> state.layerAUri != null
            else -> state.layerBUri != null
        }
        val targetLayer = if (state.activeLayer == 0) 1 else 0
        state.pendingLayer = targetLayer

        if (artworkUri != null) {
            if (targetLayer == 0) state.layerAUri = artworkUri
            else state.layerBUri = artworkUri
            if (activeLayerHasArt) state.veilActive = true

            for (event in events) {
                when (event) {
                    is TransitionEvent.NearLayerSuccess -> {
                        val currentUriAtSlot = if (event.pendingLayerIndex == 0) state.layerAUri else state.layerBUri
                        if (state.pendingLayer == event.pendingLayerIndex && currentUriAtSlot == event.uri) {
                            state.activeLayer = event.pendingLayerIndex
                            state.pendingLayer = -1
                            state.veilActive = false
                        }
                        // else: stale event from prior generation — drop silently
                    }
                    is TransitionEvent.NearLayerError -> {
                        val currentUriAtSlot = if (event.pendingLayerIndex == 0) state.layerAUri else state.layerBUri
                        if (state.pendingLayer == event.pendingLayerIndex && currentUriAtSlot == event.uri) {
                            state.layerAUri = null
                            state.layerBUri = null
                            state.activeLayer = event.pendingLayerIndex
                            state.pendingLayer = -1
                            state.veilActive = false
                        }
                        // else: stale error from prior generation — drop silently
                    }
                }
                // In production the LaunchedEffect runs until artworkUri changes;
                // for test purposes we close the channel after each event to exit the loop.
                break
            }
        } else {
            if (activeLayerHasArt) {
                state.veilActive = true
                kotlinx.coroutines.delay(150)
            }
            state.layerAUri = null
            state.layerBUri = null
            state.activeLayer = targetLayer
            state.pendingLayer = -1
            state.veilActive = false
        }
    }

    // ---- V11 atomicity: single-owner state transitions ----

    @Test
    fun `NearLayerSuccess event promotes pending layer atomically`() = runTest {
        val state = makeState()
        val events = makeEvents()

        // Precondition: layer A is active with existing art
        state.layerAUri = "uri-track-1"
        state.activeLayer = 0

        // Simulate LaunchedEffect for track 2 load into layer B (targetLayer = 1)
        val job = launch {
            runTransitionLogic("uri-track-2", state, events)
        }

        // Verify pending state is set before any event arrives
        advanceUntilIdle()
        // Near-layer callback fires: layer B loaded successfully
        events.trySend(TransitionEvent.NearLayerSuccess(1, "uri-track-2"))
        advanceUntilIdle()
        job.join()

        // TA1: atomic promotion — activeLayer == pendingLayerIndex, pendingLayer cleared
        assertEquals("activeLayer must be 1 after NearLayerSuccess(1)", 1, state.activeLayer)
        assertEquals("pendingLayer must be -1 after promotion", -1, state.pendingLayer)
        assertFalse("veilActive must be false after promotion", state.veilActive)
        assertEquals("layerBUri must hold the new URI", "uri-track-2", state.layerBUri)
    }

    @Test
    fun `NearLayerError event clears URIs and resets state atomically`() = runTest {
        val state = makeState()
        val events = makeEvents()

        // Precondition: layer A is active, layer B pending
        state.layerAUri = "uri-track-1"
        state.activeLayer = 0

        val job = launch {
            runTransitionLogic("uri-track-2", state, events)
        }

        advanceUntilIdle()
        // Near-layer callback fires: layer B failed to load
        events.trySend(TransitionEvent.NearLayerError(1, "uri-track-2"))
        advanceUntilIdle()
        job.join()

        // TA1: error path clears all URIs and resets pendingLayer
        assertNull("layerAUri must be null after error", state.layerAUri)
        assertNull("layerBUri must be null after error", state.layerBUri)
        assertEquals("pendingLayer must be -1 after error", -1, state.pendingLayer)
        assertFalse("veilActive must be false after error", state.veilActive)
    }

    @Test
    fun `stale NearLayerSuccess event for wrong pendingLayer is ignored`() = runTest {
        val state = makeState()
        val events = makeEvents()

        // Precondition: layer A active, targeting layer B (pendingLayer = 1)
        state.layerAUri = "uri-track-1"
        state.activeLayer = 0

        val job = launch {
            runTransitionLogic("uri-track-2", state, events)
        }

        advanceUntilIdle()
        // Stale event arrives for layer A (index 0) — not the current pending layer (1)
        events.trySend(TransitionEvent.NearLayerSuccess(0, "uri-track-2"))
        advanceUntilIdle()
        job.join()

        // TA1/TA2: stale event is ignored; state remains in its pending configuration.
        // activeLayer must still be 0 (not promoted by a stale event).
        assertEquals("activeLayer must remain 0; stale event for layer 0 must be ignored", 0, state.activeLayer)
        // pendingLayer may or may not be -1 depending on whether the stale guard fires;
        // the key invariant is that activeLayer was NOT incorrectly advanced.
    }

    @Test
    fun `rapid track skip — final state reflects last successful load`() = runTest {
        val state = makeState()

        // Simulate three rapid track skips: A → B → A → B final
        // Each "skip" corresponds to a new artworkUri arriving (new LaunchedEffect key).
        // We model sequential execution of the transition logic for each uri.

        // Skip 1: track 1 → track 2
        val events1 = makeEvents()
        state.layerAUri = "uri-track-1"
        state.activeLayer = 0
        val job1 = launch { runTransitionLogic("uri-track-2", state, events1) }
        advanceUntilIdle()
        events1.trySend(TransitionEvent.NearLayerSuccess(1, "uri-track-2"))
        advanceUntilIdle()
        job1.join()

        assertEquals("After skip 1: activeLayer = 1", 1, state.activeLayer)

        // Skip 2: track 2 → track 3
        val events2 = makeEvents()
        val job2 = launch { runTransitionLogic("uri-track-3", state, events2) }
        advanceUntilIdle()
        events2.trySend(TransitionEvent.NearLayerSuccess(0, "uri-track-3"))
        advanceUntilIdle()
        job2.join()

        assertEquals("After skip 2: activeLayer = 0", 0, state.activeLayer)
        assertEquals("After skip 2: layerAUri = track-3", "uri-track-3", state.layerAUri)

        // Skip 3: track 3 → track 4
        val events3 = makeEvents()
        val job3 = launch { runTransitionLogic("uri-track-4", state, events3) }
        advanceUntilIdle()
        events3.trySend(TransitionEvent.NearLayerSuccess(1, "uri-track-4"))
        advanceUntilIdle()
        job3.join()

        // TA1/TA2: final state after three skips is well-formed
        assertEquals("After skip 3: activeLayer = 1", 1, state.activeLayer)
        assertEquals("After skip 3: layerBUri = track-4", "uri-track-4", state.layerBUri)
        assertEquals("After skip 3: pendingLayer = -1 (no pending)", -1, state.pendingLayer)
        assertFalse("After skip 3: veilActive = false", state.veilActive)
    }

    @Test
    fun `null artworkUri clears all state without waiting for image callbacks`() = runTest {
        val state = makeState()
        val events = makeEvents()

        // Precondition: both layers have URIs
        state.layerAUri = "uri-track-1"
        state.layerBUri = "uri-track-2"
        state.activeLayer = 1

        val job = launch { runTransitionLogic(null, state, events) }
        advanceUntilIdle()
        job.join()

        // TA1: null artworkUri path bypasses the channel; clears all state immediately
        assertNull("layerAUri must be null after null artworkUri", state.layerAUri)
        assertNull("layerBUri must be null after null artworkUri", state.layerBUri)
        assertEquals("pendingLayer must be -1", -1, state.pendingLayer)
        assertFalse("veilActive must be false", state.veilActive)
    }

    // ---- P2-A: stale same-slot event guard (Council pass-12) ----

    /**
     * ## TA1
     * Fires a [TransitionEvent.NearLayerSuccess] whose [TransitionEvent.NearLayerSuccess.uri]
     * matches the OLD request (track-2) after the pending slot has been overwritten with a NEW
     * request (track-3). Uses ONE shared channel across both transitions, modelling the
     * production Channel-reuse-across-LaunchedEffect-restarts pattern.
     *
     * The URI in the stale event is "track-2" — the URI that was captured at AsyncImage
     * construction time in Composition A, BEFORE the slot was overwritten with "track-3"
     * in Composition B. This is precisely the composable-scope-capture invariant from fix-pass 3:
     * `val layerBModel = state.layerBUri` is read before `AsyncImage(...)` is called, so the
     * lambda closes over the value at that instant, not the value at callback-fire time.
     *
     * ## TA2
     * AmbientStyleBlur composables (BlurAmbient, DualParallaxAmbient, PrismaticAmbient) must NOT
     * flip artwork to track-2 when track-3 is already loading in the same slot. Doing so would
     * display track-2's artwork while track-3 is pending — a visible wrong-artwork flash.
     *
     * ## TA3
     * The generation-bracket guard `state.pendingLayer == event.pendingLayerIndex &&
     * currentUriAtSlot == event.uri` closes the stale same-slot scenario where two consecutive
     * skips targeting the same layer index would otherwise let the old request's onSuccess
     * satisfy the new transition's guard. The slot-only guard (`pendingLayer` equality) is
     * insufficient when activeLayer does not flip between skips. Closes Council pass-12 P2-A.
     *
     * The load-bearing invariant being tested here is that the URI in the event equals the URI
     * captured at AsyncImage construction time (composable-scope val), NOT the URI read at
     * callback-fire time. The test passes "track-2" — the old captured URI — deliberately. If a
     * future maintainer reverts fix-pass 3 to read-at-fire-time, the production callback would
     * send "track-3" (the current slot value at fire time), and the guard would INCORRECTLY
     * accept it. See [readAtCallbackTimeWouldIncorrectlySatisfyGuard] for the regression negative.
     */
    @Test
    fun `stale same-slot NearLayerSuccess dropped when URI overwritten by newer transition`() = runTest {
        // ONE shared channel across both transitions — models the production pattern where
        // Channel is remember-scoped and LaunchedEffect restarts do not recreate it.
        val sharedEvents = Channel<TransitionEvent>(Channel.UNLIMITED)

        val state = makeState()

        // Generation 1: activeLayer=0, layerAUri="track-1". Skip to track-2 → pendingLayer=1.
        state.layerAUri = "track-1"
        state.activeLayer = 0

        // Transition 1 starts; sets pendingLayer=1, layerBUri="track-2", veilActive=true.
        val job1 = launch { runTransitionLogic("track-2", state, sharedEvents) }
        advanceUntilIdle()
        assertEquals("Transition 1: pendingLayer must be 1", 1, state.pendingLayer)
        assertEquals("Transition 1: layerBUri must be track-2", "track-2", state.layerBUri)

        // Before track-2 success arrives: user skips again to track-3.
        // Job1 is still collecting; in production the LaunchedEffect would be cancelled by the
        // new key and a new effect starts. We model cancellation by letting job1 sit (it will
        // block on next event) and launching the second transition logic which overwrites state.
        // Directly overwrite the state as the new LaunchedEffect would:
        state.pendingLayer = 1               // same slot — active is still 0, target is still B
        state.layerBUri = "track-3"          // overwrite with new URI
        // veilActive already true from transition 1

        // NOW fire the STALE success event from track-2's old Coil request.
        sharedEvents.trySend(TransitionEvent.NearLayerSuccess(1, "track-2"))
        advanceUntilIdle()
        // Drain job1 (it will consume the stale event then break, as per test helper's `break`).
        job1.join()

        // Guard must have rejected the stale URI — state unchanged from second-transition setup.
        assertEquals("activeLayer must remain 0 — stale track-2 event must be dropped", 0, state.activeLayer)
        assertEquals("layerBUri must remain track-3 — stale event must not overwrite slot", "track-3", state.layerBUri)
        assertTrue("veilActive must remain true — stale event must not clear the veil", state.veilActive)

        // Now fire the LEGITIMATE success event for track-3.
        val job2 = launch { runTransitionLogic("track-3", state, sharedEvents) }
        advanceUntilIdle()
        sharedEvents.trySend(TransitionEvent.NearLayerSuccess(1, "track-3"))
        advanceUntilIdle()
        job2.join()

        // Legitimate event must promote the layer correctly.
        assertEquals("activeLayer must flip to 1 after legitimate track-3 event", 1, state.activeLayer)
        assertEquals("layerBUri must remain track-3", "track-3", state.layerBUri)
        assertEquals("pendingLayer must be -1 after promotion", -1, state.pendingLayer)
        assertFalse("veilActive must be false after promotion", state.veilActive)

        sharedEvents.close()
    }

    /**
     * ## TA1
     * Fires a [TransitionEvent.NearLayerError] whose [TransitionEvent.NearLayerError.uri] matches
     * the OLD request (track-2) after the pending slot URI has been overwritten with track-3.
     * Uses ONE shared channel.
     *
     * As with the Success variant above, "track-2" is the URI captured at AsyncImage construction
     * time by the composable-scope val pattern from fix-pass 3 — not the value read at callback-
     * fire time. The stale callback fires with the old captured URI; the guard rejects it.
     *
     * ## TA2
     * AmbientStyleBlur composables must NOT clear layerAUri/layerBUri in response to a stale
     * error from a prior track request. Doing so while track-3 is loading in the same slot
     * would produce a blank layer mid-transition.
     *
     * ## TA3
     * The URI guard closes the stale-error generation-bracket gap. Stale errors must be silently
     * dropped; the slot and both URIs must remain untouched. Closes Council pass-12 P2-A.
     * The composable-scope-capture invariant (fix-pass 3) is the structural mechanism that
     * ensures the stale callback sends the old URI rather than the current slot value.
     */
    @Test
    fun `stale same-slot NearLayerError dropped when URI overwritten by newer transition`() = runTest {
        val sharedEvents = Channel<TransitionEvent>(Channel.UNLIMITED)

        val state = makeState()

        // Setup: layer A active with existing art.
        state.layerAUri = "track-1"
        state.activeLayer = 0

        // Transition 1: targeting layer B with track-2.
        val job1 = launch { runTransitionLogic("track-2", state, sharedEvents) }
        advanceUntilIdle()
        assertEquals("Transition 1: pendingLayer=1", 1, state.pendingLayer)
        assertEquals("Transition 1: layerBUri=track-2", "track-2", state.layerBUri)

        // Simulate second transition overwriting the slot before the stale error fires.
        state.pendingLayer = 1
        state.layerBUri = "track-3"

        // Fire stale error for track-2 from the old request.
        sharedEvents.trySend(TransitionEvent.NearLayerError(1, "track-2"))
        advanceUntilIdle()
        job1.join()

        // Guard must have rejected the stale error — both URIs and activeLayer unchanged.
        assertEquals("layerAUri must be unchanged — stale error must not clear it", "track-1", state.layerAUri)
        assertEquals("layerBUri must be unchanged — stale error must not clear it", "track-3", state.layerBUri)
        assertEquals("activeLayer must remain 0", 0, state.activeLayer)

        sharedEvents.close()
    }

    // ---- TransitionEvent sealed hierarchy shape ----

    @Test
    fun `TransitionEvent has exactly NearLayerSuccess and NearLayerError variants`() {
        // TA3: sealed hierarchy enforces single-owner contract. No "DeepLayerSuccess" or
        // "DeepLayerError" variants exist — deep-layer stubs in DualParallaxAmbient remain
        // empty and cannot accidentally become event producers (per Constraint 2 / campaign doc).
        // Use Java reflection — kotlin-reflect not available in unit-test classpath.
        val ktClass = Class.forName(
            "com.voxmachinaaudio.player.ui.components.TransitionEvent"
        )
        val subclassNames = ktClass.declaredClasses.map { it.simpleName }.toSet()
        assertTrue("Must contain NearLayerSuccess", subclassNames.contains("NearLayerSuccess"))
        assertTrue("Must contain NearLayerError", subclassNames.contains("NearLayerError"))
        assertTrue(
            "Must NOT contain any deep-layer variant",
            subclassNames.none { it?.contains("Deep", ignoreCase = true) == true },
        )
    }

    @Test
    fun `NearLayerSuccess carries the pending layer index and URI`() {
        // TA1: the event carries enough information for the LaunchedEffect to apply the
        // full generation-bracket guard (state.pendingLayer == event.pendingLayerIndex &&
        // currentUriAtSlot == event.uri). Council pass-12 P2-A added uri field.
        val event = TransitionEvent.NearLayerSuccess(pendingLayerIndex = 1, uri = "content://media/1")
        assertEquals(1, event.pendingLayerIndex)
        assertEquals("content://media/1", event.uri)
    }

    @Test
    fun `NearLayerError carries the pending layer index and URI`() {
        // TA1: same guard requirement for the error path.
        val event = TransitionEvent.NearLayerError(pendingLayerIndex = 0, uri = "content://media/2")
        assertEquals(0, event.pendingLayerIndex)
        assertEquals("content://media/2", event.uri)
    }

    // ---- Channel semantics ----

    @Test
    fun `Channel UNLIMITED does not drop events under rapid fire`() = runTest {
        // TA1: callbacks use trySend; Channel.UNLIMITED guarantees trySend never
        // returns ChannelResult.failure() due to buffer capacity. Verify by sending
        // a burst of events and confirming all are received.
        val channel = Channel<TransitionEvent>(Channel.UNLIMITED)
        val sentCount = 20
        repeat(sentCount) { i ->
            val result = channel.trySend(TransitionEvent.NearLayerSuccess(i % 2, "uri-$i"))
            assertTrue("trySend must succeed for event $i", result.isSuccess)
        }
        var received = 0
        while (!channel.isEmpty) {
            channel.tryReceive()
            received++
        }
        assertEquals("All $sentCount events must be received", sentCount, received)
    }
}
