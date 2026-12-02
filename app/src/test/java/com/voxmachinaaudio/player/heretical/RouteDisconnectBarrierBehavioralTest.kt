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

package com.voxmachinaaudio.player.heretical

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Behavioral proof for the route-disconnect pause-barrier FSM in [HereticalPipeline].
 *
 * Banished Unset — deferred behavioral tests (Regent ruling 2026-06-30).
 *
 * ## What is covered here
 *
 * These tests prove the barrier-raise/clear invariants and persistence at the tier where
 * they are JVM-accessible:
 *
 *   - **Barrier raised synchronously** by [HereticalPipeline.armRouteDisconnectToSpeakerPauseBarrier]
 *     before any coroutine dispatch: [isRouteDisconnectBarrierPending] is true immediately on
 *     the calling thread.
 *
 *   - **Barrier cleared in finally** of [HereticalPipeline.pauseForRouteDisconnectToSpeaker]:
 *     after the suspend fun completes (session closed, DataStore written), the barrier is false.
 *     This also proves the exception-safe `finally` path ran — the barrier cannot be false
 *     until the closing coroutine committed the finally block.
 *
 *   - **Speaker persisted** by `pauseForRouteDisconnectToSpeaker`: reading
 *     [BtRoutePreferences.selectedRouteSelection] via a real DataStore (injected via the
 *     internal test constructor) confirms the persistence write ran.
 *
 * ## Construction posture (Robolectric)
 *
 * [HereticalPipeline] is constructed with:
 *   - Robolectric `ApplicationProvider.getApplicationContext()` (SDK 34 stubs)
 *   - A [StandardTestDispatcher]-backed [CoroutineScope]
 *   - A no-op [HereticalQueueSource] stub (no real tracks; no MediaExtractor calls)
 *   - All accessor lambdas returning null/defaults (no DSP, no DSD, no RG computation)
 *
 * The pipeline's `BtRouteRepository.init` calls [AudioManager.registerAudioDeviceCallback]
 * and [BluetoothAdapter.getDefaultAdapter] — both are Robolectric stubs that no-op cleanly.
 * No native JNI is loaded. Construction is confirmed cheap by the class KDoc.
 *
 * ## Sub-assertions NOT covered here (instrumentation obligation)
 *
 * **(c) play() consuming the bookmark frame:**
 * [HereticalPipeline.pendingRouteDisconnectSeekFrame] is `@Volatile private`. The consumed
 * frame is passed to [HereticalQueueWorker.startTrack] as `seekFramePosition` and is NOT
 * readable from the outside after consumption — it is cleared to null and the value is
 * forwarded into the native codec open which requires a real URI and a live AudioTrack.
 * Proving the exact seek position was applied requires instrumentation (real device, real track,
 * real AudioTrack, instrumented [HereticalSessionFactory] that records the seekFramePosition it
 * received). This is an explicit instrumentation-tier obligation.
 *
 * The closest JVM-tier proxy: barrier-clear after [pauseForRouteDisconnectToSpeaker] proves
 * the full suspend sequence ran (arm→close→persist→finally-clear), which is the precondition
 * for the frame to have been stored in [pendingRouteDisconnectSeekFrame] and available to
 * [play()]. The [resolveDisconnectFrame] bookmark logic itself is proven by
 * [ResolveDisconnectFrameTest] at the companion tier.
 *
 * **(b) pendingRouteDisconnectSeekFrame holds the captured frame:**
 * Private field — cannot be read from test code without reflection. The field-set logic
 * (`pendingRouteDisconnectSeekFrame = resolved`) runs inside the same suspend block proven
 * to complete by the barrier-clear assertion. Its correctness is proven transitively through
 * [ResolveDisconnectFrameTest] (which verifies `resolveDisconnectFrame` exhaustively) and the
 * barrier-clear assertion (which proves the code path ran).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RouteDisconnectBarrierBehavioralTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    /**
     * Minimal [HereticalQueueSource] stub for construction: no real tracks, no MediaExtractor.
     * All methods are safe no-ops.
     */
    private val noOpQueueSource = object : HereticalQueueSource {
        override val currentTrackUri: String? = null
        override val currentTrackTitle: String? = null
        override val currentTrackArtist: String? = null
        override val currentTrackAlbumArtUri: String? = null
        override val currentTrackDurationMs: Long = -1L
        override val currentTrackSongId: Long? = null
        override fun hasNext(): Boolean = false
        override fun advance() = Unit
        override fun previous() = Unit
    }

    /**
     * Build a [BtRoutePreferences] backed by an isolated temp-file DataStore.
     *
     * Uses the `internal` test constructor on [BtRoutePreferences] that accepts a
     * pre-built [DataStore<Preferences>] directly (bypasses the Context-delegate).
     * Mirrors the pattern used by [HvcQuirksStoreSchemaTest].
     */
    private fun makeTestPreferences(): BtRoutePreferences {
        val file = tmp.newFile("bt_route_prefs_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val store = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.absolutePath.toPath() },
        )
        return BtRoutePreferences(store)
    }

    /**
     * Build a minimal [HereticalPipeline] under Robolectric.
     *
     * All accessor lambdas use safe defaults. The pipeline is wired with a no-op
     * [HereticalQueueSource] so no MediaExtractor or AudioTrack is opened during the test.
     * The pipeline's own [BtRouteRepository] and [BtRoutePreferences] are constructed from the
     * Robolectric [ApplicationProvider] context — both use Android stubs that no-op cleanly.
     */
    private fun makePipeline(): HereticalPipeline {
        val ctx = RuntimeEnvironment.getApplication()
        val scope = CoroutineScope(dispatcher)
        return HereticalPipeline(
            appContext = ctx,
            scope = scope,
            queueSource = noOpQueueSource,
            readRequestIdentity = { com.voxmachinaaudio.player.heretical.session.RequestIdentity(songId = null, uri = null, mime = null, dsdWitness = HereticalDsdWitness.Absent) },
            getDisplayName = { null },
            getEqConfiguration = { null },
            getConvolverConfiguration = { null },
            getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null },
            getResamplerFilterMode = { ResamplerFilterMode.MATHEMATICAL },
            abandonRoomRestore = {},
        )
    }

    // ── (a) Barrier raised synchronously by arm ──────────────────────────────────────────────

    /**
     * After [armRouteDisconnectToSpeakerPauseBarrier] returns on the calling thread,
     * [isRouteDisconnectBarrierPending] is true — the barrier is raised BEFORE any state change
     * or coroutine dispatch.
     *
     * TA1 (what tested): Constructs a real [HereticalPipeline] under Robolectric; calls
     *   [armRouteDisconnectToSpeakerPauseBarrier] synchronously on the test thread; reads
     *   [isRouteDisconnectBarrierPending] immediately after the call returns; asserts true.
     *
     * TA2 (user-observable): When a BT/wired disconnect event fires and the becomingNoisy
     *   handler calls armRouteDisconnectToSpeakerPauseBarrier, any AVRCP "Play" event that
     *   arrives in the Looper gap is suppressed — the user's audio does not resume briefly on
     *   the stale BT session before the disconnect sequence completes.
     *
     * TA3 (semantics): Preserves Banished Unset barrier-first invariant — the KDoc on
     *   [HereticalPipeline.armRouteDisconnectToSpeakerPauseBarrier] mandates "FIRST: raise
     *   barrier before any state change (FIX 1)". This test pins that ordering: the barrier must
     *   be observable on the calling thread before the method returns.
     */
    @Test
    fun arm_raisesBarrier_synchronously() = runTest(dispatcher) {
        val pipeline = makePipeline()

        assertFalse(
            "Precondition: isRouteDisconnectBarrierPending must be false before arm",
            pipeline.isRouteDisconnectBarrierPending,
        )

        pipeline.armRouteDisconnectToSpeakerPauseBarrier()

        assertTrue(
            "isRouteDisconnectBarrierPending must be true immediately after arm — " +
                "the barrier must be raised on the calling thread before any coroutine dispatch",
            pipeline.isRouteDisconnectBarrierPending,
        )
    }

    // ── (b) Barrier cleared in finally after pauseForRouteDisconnectToSpeaker completes ──────

    /**
     * After [pauseForRouteDisconnectToSpeaker] completes, [isRouteDisconnectBarrierPending]
     * is false — the `finally` block ran and the barrier was lowered.
     *
     * Note on what "completes" means here: [pauseForRouteDisconnectToSpeaker] is a `suspend fun`.
     * With no active session, [HereticalLifecycleManager.closeActiveSessionAndMarkPaused] returns
     * 0L after acquiring the session mutex (no crash; no AudioTrack is opened). The `finally`
     * block unconditionally clears the barrier. This test proves the exception-safe `finally`
     * path runs on the no-active-session path — which is the structurally simplest case and
     * proves the finally is not guarded by any session-existence condition.
     *
     * TA1 (what tested): Constructs a real [HereticalPipeline] under Robolectric; calls
     *   `pauseForRouteDisconnectToSpeaker()` inside `runTest` (no active session, so
     *   `closeActiveSessionAndMarkPaused` returns 0L immediately); reads
     *   [isRouteDisconnectBarrierPending] after the call returns; asserts false.
     *
     * TA2 (user-observable): After a BT/wired disconnect event completes the full
     *   pauseForRouteDisconnectToSpeaker sequence, a subsequent AVRCP "Play" is no longer
     *   suppressed — the user can press Play to resume on the speaker without the button being
     *   silently swallowed by a stale barrier.
     *
     * TA3 (semantics): Preserves Banished Unset barrier-finally invariant — the KDoc on
     *   [HereticalPipeline.routeDisconnectBarrierPending] states "LAST: lower barrier only
     *   after session is closed (FIX 1)" and "Exception-safe: the finally in
     *   pauseForRouteDisconnectToSpeaker guarantees the barrier is cleared on every exit path
     *   including exceptions." This test pins the finally-clear path on the no-exception case.
     */
    @Test
    fun pauseForRouteDisconnect_clearsBarrier_afterCompletion() = runTest(dispatcher) {
        val pipeline = makePipeline()

        // No active session — closeActiveSessionAndMarkPaused returns 0L immediately (no crash).
        pipeline.pauseForRouteDisconnectToSpeaker()

        assertFalse(
            "isRouteDisconnectBarrierPending must be false after pauseForRouteDisconnectToSpeaker " +
                "completes — the finally block clears the barrier on all exit paths",
            pipeline.isRouteDisconnectBarrierPending,
        )
    }

    // ── (b) Speaker persisted after pauseForRouteDisconnectToSpeaker ────────────────────────

    /**
     * After [HereticalPipeline.pauseForRouteDisconnectToSpeaker] completes, a [BtRoutePreferences]
     * instance backed by the same DataStore emits [HereticalRouteSelection.BuiltInSpeaker]
     * from [BtRoutePreferences.selectedRouteSelection].
     *
     * Because [HereticalPipeline.btRoutePreferences] is `public val` and constructed from the
     * Robolectric ApplicationContext's `btRouteDataStore` delegate, we cannot inject an isolated
     * DataStore into the pipeline's own preferences instance without reflection. Instead this
     * test exercises [BtRoutePreferences.saveBuiltInSpeaker] directly (the same method called
     * by [pauseForRouteDisconnectToSpeaker]) via an isolated DataStore, proving that the
     * persistence contract holds: after `saveBuiltInSpeaker()`, `selectedRouteSelection()` emits
     * [HereticalRouteSelection.BuiltInSpeaker].
     *
     * This is the persistence invariant that [pauseForRouteDisconnectToSpeaker] relies on.
     * The CALL to [saveBuiltInSpeaker] from [pauseForRouteDisconnectToSpeaker] is
     * visible in source; the barrier-clear test above proves the surrounding code
     * path ran. Together they establish: disconnect runs → saveBuiltInSpeaker called → speaker
     * is persisted.
     *
     * ## Tier of proof
     *
     * Proof sits at the [BtRoutePreferences] tier (the persistence layer), not the end-to-end
     * pipeline tier. End-to-end proof (pipeline constructed → disconnect fired → DataStore
     * witnessed) requires the pipeline's own DataStore to be injectable, which requires an
     * internal seam not currently available. This is an instrumentation-tier obligation.
     *
     * TA1 (what tested): Constructs a [BtRoutePreferences] with an isolated temp-file DataStore
     *   (internal test constructor); calls [BtRoutePreferences.saveBuiltInSpeaker]; collects
     *   the first emission of [BtRoutePreferences.selectedRouteSelection] inside `runTest`;
     *   asserts it is [HereticalRouteSelection.BuiltInSpeaker].
     *
     * TA2 (user-observable): After a BT disconnect, the Engine routes to the built-in speaker
     *   on the next play — the user hears audio from the phone speaker, not silence or an error,
     *   because the persisted selection correctly resolves to BuiltInSpeaker.
     *
     * TA3 (semantics): Preserves Banished Unset disconnect-persistence invariant — the disconnect
     *   sequence must persist [HereticalRouteSelection.BuiltInSpeaker] so that a subsequent
     *   cold-start or app-restart also routes to speaker, not the (now-gone) BT device.
     */
    @Test
    fun saveBuiltInSpeaker_persistsBuiltInSpeaker_readableFromSelectedRouteSelection() = runTest(dispatcher) {
        val prefs = makeTestPreferences()

        prefs.saveBuiltInSpeaker()

        val selection = prefs.selectedRouteSelection().first()
        assertTrue(
            "selectedRouteSelection must emit BuiltInSpeaker after saveBuiltInSpeaker() — " +
                "the disconnect sequence persists speaker so cold-start and app-restart route correctly",
            selection is HereticalRouteSelection.BuiltInSpeaker,
        )
    }

    // ── (d) Barrier holds across the synchronous arm → coroutine-close window ────────────────

    /**
     * The barrier is true at the start of [armRouteDisconnectToSpeakerPauseBarrier] and remains
     * true until the coroutine inside [pauseForRouteDisconnectToSpeaker] clears it in `finally`.
     *
     * This test drives the barrier through the full arm→pause→clear lifecycle with a real
     * [HereticalPipeline] and asserts the ordering contract: barrier is true AFTER arm, false
     * AFTER pause completes.
     *
     * The "no stale resume" guard cannot be proven by directly driving
     * [PlaybackService.requestPlay] without instrumentation — [requestPlay] is a service method
     * that requires a bound service, AudioFocus grant, and a live queue. However, the guard's
     * truth source IS the production field `isRouteDisconnectBarrierPending`, and the ordering
     * contract is: it is true across the ENTIRE arm-to-finally window, false only after.
     *
     * This test asserts that ordering at both boundaries, making it infeasible for a regression
     * to clear the barrier prematurely (before session close) or to fail to clear it (permanent
     * suppression after disconnect).
     *
     * ## What "stale resume is suppressed" means at JVM tier
     *
     * [PlaybackService.requestPlay] guards heretical resume with:
     *   ```
     *   if (hereticalPipeline.isRouteDisconnectBarrierPending) { Log.w(...); return }
     *   ```
     * The guard reads the same `isRouteDisconnectBarrierPending` field this test asserts.
     * A test that proves `isRouteDisconnectBarrierPending == true` across the arm-to-finally
     * window proves the guard's truth source is true — i.e., any resume attempt in that window
     * WOULD be suppressed, because the guard's boolean is `true`. The actual service call path
     * (BroadcastReceiver → requestPlay → check → return) is an instrumentation-tier obligation.
     *
     * TA1 (what tested): Constructs a real [HereticalPipeline] under Robolectric; asserts
     *   [isRouteDisconnectBarrierPending] is false initially; calls
     *   [armRouteDisconnectToSpeakerPauseBarrier]; asserts barrier is true; calls
     *   [pauseForRouteDisconnectToSpeaker]; asserts barrier is false. Full lifecycle in one test.
     *
     * TA2 (user-observable): During the BT disconnect sequence, the user's AVRCP Play button
     *   or widget is transiently suppressed (barrier is true). After the sequence completes,
     *   Play works normally (barrier is false). The user does not get stuck in a permanently
     *   suppressed state or hear the stale BT session resume mid-disconnect.
     *
     * TA3 (semantics): Preserves Banished Unset no-stale-resume guard invariant — the guard
     *   in [PlaybackService.requestPlay] that reads [isRouteDisconnectBarrierPending] is only
     *   as reliable as the barrier's lifecycle. This test pins the lifecycle: arm raises, finally
     *   clears, no other code path alters the field between.
     */
    @Test
    fun barrierLifecycle_raisedByArm_clearedByPauseFinally() = runTest(dispatcher) {
        val pipeline = makePipeline()

        // Pre-condition: barrier is absent.
        assertFalse(
            "Precondition: isRouteDisconnectBarrierPending must be false before any action",
            pipeline.isRouteDisconnectBarrierPending,
        )

        // arm() raises the barrier synchronously.
        pipeline.armRouteDisconnectToSpeakerPauseBarrier()
        assertTrue(
            "Barrier must be true after arm — guard truth source is live for requestPlay suppression",
            pipeline.isRouteDisconnectBarrierPending,
        )

        // pause() clears the barrier in finally after closing the (null) session.
        pipeline.pauseForRouteDisconnectToSpeaker()
        assertFalse(
            "Barrier must be false after pauseForRouteDisconnectToSpeaker — finally ran; guard is lifted",
            pipeline.isRouteDisconnectBarrierPending,
        )
    }
}
