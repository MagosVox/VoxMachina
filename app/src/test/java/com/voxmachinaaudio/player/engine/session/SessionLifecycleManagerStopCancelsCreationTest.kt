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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.queue.QueueEvent
import com.voxmachinaaudio.player.engine.queue.TrackQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Rite of the Single Lifecycle — A3 (StopSession cancels, then stops) and the nuclear
 * fold's N1 (start ownership).
 *
 * `executeStopSession` must (1) invoke the dispatcher's `cancelSessionCreationJob`
 * BEFORE `activeSession?.stop()`, unconditionally; (2) decide "no owner" by the
 * start-ownership claim, never by `trialJob`: a session that never started is cleaned
 * here exactly once (`startOwner` null → NO_OWNER_CLEANUP, `userInitiated = true`),
 * while a STARTED session (START_PATH) is left to its pacing loop's `finally`;
 * (3) dispatch NO coordinator terminal of its own — the launch's one-terminal gate
 * (`SessionCreationDispatcher.publishTerminal`) reports for a launch a stop interrupts,
 * and the pacing loop's `finally` reports, through that same gate, for a session that
 * ran.
 *
 * `executeStartSession` must claim START_PATH as its FIRST act — before any field is
 * written — and refuse a start whose adoption a stop already cleaned
 * (NO_OWNER_CLEANUP), writing nothing. The claim is reset only by
 * `publishAdoptedSession`, the installer's adoption write.
 *
 * Real threads where the seam is an interleaving (W1); ordering is made deterministic
 * by latches; every join is bounded (≤ 5 s). Built against the same constructor shape
 * as [SessionLifecycleCleanupTest]; no reflection into private fields — the stale
 * cleanup CAS of the steady state is reached by driving a first session through its
 * real `finally`.
 */
class SessionLifecycleManagerStopCancelsCreationTest {

    private companion object {
        const val BOUND_MS = 5_000L
    }

    /**
     * A session that records the order of stop() relative to the cancel lambda. When a
     * [startGate] is given, `start()` signals [startEntered] and then blocks on the gate
     * — the pacing loop is then LIVE and observable from the test thread.
     */
    private class RecordingSession(
        private val log: MutableList<String>,
        private val startGate: CountDownLatch? = null,
        val startEntered: CountDownLatch = CountDownLatch(1),
    ) : StreamingSession {
        override val state = MutableStateFlow(SessionState.IDLE)
        override val snapshots = MutableStateFlow<SessionSnapshot?>(null)
        override fun start() {
            startEntered.countDown()
            startGate?.await(BOUND_MS, TimeUnit.MILLISECONDS)
            state.value = SessionState.STREAMING
        }
        override fun stop() { synchronized(log) { log.add("stop") }; state.value = SessionState.CANCELLED }
        override fun pause() {}
        override fun resume() {}
        override fun seekTo(framePosition: Long) {}
        override fun terminalOutcome(): SessionOutcome = SessionOutcome.CANCELLED
        override fun lastError(): String? = null
    }

    /** Every observable the fixture records, so a test names only what it asserts. */
    private class Witness {
        val log = mutableListOf<String>()
        val coordinatorEvents = mutableListOf<CoordinatorEvent>()
        val queueEvents = mutableListOf<QueueEvent>()
        val cleanupCount = AtomicInteger(0)
        val cleanupThreadNames = mutableListOf<String>()
        /** How many times the `currentLaunchTerminalGate` LAMBDA was read (the capture). */
        val gateReads = AtomicInteger(0)
        /** How many times the captured gate was invoked (the terminal publication). */
        val gateInvocations = AtomicInteger(0)
        val activeChangedCalls = AtomicInteger(0)
        /**
         * Honest Vigil terminal emissions (nuclear fold N1-fixup PF4): the outcome and
         * the emitting thread's name, captured in order, for [emitSessionCompleted].
         */
        val completionOutcomes = mutableListOf<SessionOutcome>()
        val completionThreadNames = mutableListOf<String>()
    }

    private fun buildSLM(
        w: Witness,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        queueMode: Boolean = false,
        onSessionActiveChanged: ((Boolean) -> Unit)? = null,
    ): SessionLifecycleManager = SessionLifecycleManager(
        scope = scope,
        diagnosticsPublisher = EngineDiagnosticsPublisher(),
        onSessionActiveChangedCallback = {
            { active: Boolean ->
                if (active) w.activeChangedCalls.incrementAndGet()
                onSessionActiveChanged?.invoke(active)
            }
        },
        onSessionEndedCallback = { null },
        getScrobbleListener = { null },
        getActiveScrobbleMetadata = { null },
        getScrobbleEndedViaTransition = { false },
        setScrobbleEndedViaTransition = { },
        emitSessionCompleted = { event ->
            synchronized(w.completionOutcomes) {
                w.completionOutcomes.add(event.outcome)
                w.completionThreadNames.add(Thread.currentThread().name)
            }
        },
        dispatchCoordinatorEvent = { event -> synchronized(w.coordinatorEvents) { w.coordinatorEvents.add(event) } },
        updateCoordinatorSessionSnapshot = { },
        publishCoordinatorSnapshot = { },
        addCoordinatorError = { },
        dispatchQueueEvent = { event -> synchronized(w.queueEvents) { w.queueEvents.add(event) } },
        getQueueMode = { queueMode },
        getQueueSessionGeneration = { 7L },
        getCurrentGeneration = { 7L },
        getQueueSnapshot = { TrackQueue(emptyList(), 0,
            com.voxmachinaaudio.player.engine.queue.RepeatMode.OFF,
            com.voxmachinaaudio.player.engine.queue.ShuffleMode.OFF, null) },
        getFileMode = { false },
        setFileMode = { },
        getOrchestrator = { null },
        publishWorkflowSnapshot = { },
        getRecoveryBookmark = { null },
        setRecoveryBookmark = { },
        getPendingRecoverySeekMs = { null },
        setPendingRecoverySeekMs = { },
        getPendingStartSeekFrame = { null },
        setPendingStartSeekFrame = { },
        getPendingStartSeekPositionMs = { null },
        setPendingStartSeekPositionMs = { },
        getPendingStartPaused = { false },
        setPendingStartPaused = { },
        seekTo = { },
        getCurrentSampleRateHz = { 48000 },
        getLastKnownOutputRateHz = { 48000 },
        getCurrentSpec = { null },
        getCurrentScannerResult = { null },
        getProvisionalSetCurAttempted = { false },
        getProvisionalSetCurAccepted = { false },
        getProvisionalRequestedRateHz = { 0 },
        getPendingTransitionCount = { 0 },
        getReplayGainLinear = { 1.0f },
        getActiveDigitalNormalization = { null },
        getLoudnessApplied = { com.voxmachinaaudio.player.engine.gain.AppliedNormalization(0f, 0f, com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NONE) },
        getRgSink = { com.voxmachinaaudio.player.engine.gain.RgSink.DISABLED },
        getNormalizationSource = { com.voxmachinaaudio.player.engine.gain.NormalizationSource.NONE },
        cancelSessionCreationJob = { synchronized(w.log) { w.log.add("cancel") } },
        // The launch's one-terminal gate: the READ is counted (the start's capture), the
        // INVOCATION is counted (the finally's publication) — so a refused start is
        // proven to capture nothing, and a completed loop to publish exactly once.
        currentLaunchTerminalGate = {
            w.gateReads.incrementAndGet()
            val gate: (SessionOutcome, String?) -> Unit = { _, _ -> w.gateInvocations.incrementAndGet() }
            gate
        },
        humanizeSessionError = { EngineError(0L, ErrorCode.TRANSPORT_ERROR, it.message ?: "test") },
        stopStagedDsdPipeline = { },
        // Gate 2-B: the modulator seat's two hand-offs are REQUIRED constructor parameters; this test's subject is not that seat.
        onModulatorCostVerdict = { _, _ -> },
        onModulatorOverload = { },
        onModulatorNonFinite = { }, onDecodeEndedAtShapeChange = { },
        cleanupCrossComponentFields = {
            w.cleanupCount.incrementAndGet()
            synchronized(w.cleanupThreadNames) { w.cleanupThreadNames.add(Thread.currentThread().name) }
        },
    )

    /** Join every coroutine the SLM launched into [scope] (the trial job and its snapshot child), bounded. */
    private fun awaitScopeQuiescent(scope: CoroutineScope) {
        val parent = scope.coroutineContext[Job] ?: return
        val done = CountDownLatch(1)
        thread(name = "quiescence-waiter") {
            runBlocking { parent.children.toList().forEach { it.join() } }
            done.countDown()
        }
        assertTrue("the SLM's coroutines must finish within ${BOUND_MS} ms", done.await(BOUND_MS, TimeUnit.MILLISECONDS))
    }

    /** Drive one session through `executeStartSession` and its real pacing-loop `finally`. */
    private fun runSessionToCompletion(slm: SessionLifecycleManager, scope: CoroutineScope, session: RecordingSession, label: String) {
        slm.publishAdoptedSession(session)
        slm.executeStartSession(label)
        awaitScopeQuiescent(scope)
    }

    /**
     * TA1 (what tested): With a never-started session adopted and no trial job,
     *   `executeStopSession` invokes the cancel lambda, THEN `session.stop()`.
     *
     * TA2 (user-observable): A stop that reached `session.stop()` before the cancel
     *   would let an in-flight launch publish AFTER the stop — the very race this rite
     *   closes (a second session for a track the listener left).
     *
     * TA3 (semantics): Campaign doc A3 — cancel under the dispatcher's lock BEFORE the
     *   stop; INV-9.
     */
    @Test
    fun `A3 - the creation cancel is invoked before the session stop`() {
        val w = Witness()
        val slm = buildSLM(w)
        slm.publishAdoptedSession(RecordingSession(w.log))
        slm.trialJob = null

        slm.executeStopSession()

        assertEquals(listOf("cancel", "stop"), w.log)
    }

    /**
     * TA1 (what tested): For a never-started adoption (owner null), the stop wins the
     *   start-ownership claim and runs `cleanupSessionState` once; a second
     *   `executeStopSession` finds the claim taken (NO_OWNER_CLEANUP), runs no second
     *   cleanup, and still invokes the cancel unconditionally.
     *
     * TA2 (user-observable): Without the claim a never-started build's domain — its
     *   pipelines, swappables, resampler and the never-played track's Pipeline Card —
     *   would survive a stop until the next launch (W2); with two admissions the
     *   pipelines would be joined twice.
     *
     * TA3 (semantics): Campaign doc A3 as amended by the nuclear fold N1.4 (the
     *   no-owner branch is keyed by `startOwner`, not `trialJob`); INV-3.
     */
    @Test
    fun `A3-N1 - a never-started adoption is cleaned by the stop exactly once and the cancel is unconditional`() {
        val w = Witness()
        val slm = buildSLM(w)
        slm.publishAdoptedSession(RecordingSession(w.log))
        slm.trialJob = null

        slm.executeStopSession()
        assertEquals("cleanup claimed by the no-owner branch", 1, w.cleanupCount.get())
        assertEquals(SessionLifecycleManager.StartOwner.NO_OWNER_CLEANUP, slm.sessionStartOwner())

        slm.executeStopSession()
        assertEquals("the claim admits one cleanup", 1, w.cleanupCount.get())
        assertEquals("the cancel is unconditional", 2, w.log.count { it == "cancel" })
    }

    /**
     * TA1 (what tested): With a LIVE pacing loop — a real `executeStartSession` whose
     *   session blocks inside `start()` — the stop cancels and stops but does NOT
     *   clean (the owner is START_PATH); once the session's `start()` returns, the
     *   loop's `finally` cleans exactly once.
     *
     * TA2 (user-observable): A stop that cleaned a RUNNING session's fields from the
     *   stop thread would tear the pipelines out from under the pacing loop (a
     *   foreign-thread close of the decoder while the loop still reads it).
     *
     * TA3 (semantics): Campaign doc A3 — a started session is the loop's; nuclear
     *   fold N1.4 (the key is the owner, not `trialJob`); INV-3.
     */
    @Test
    fun `A3-N1 - with a live pacing loop the stop leaves cleanup to the loop's finally`() {
        val w = Witness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val slm = buildSLM(w, scope)
        val startGate = CountDownLatch(1)
        val session = RecordingSession(w.log, startGate)
        slm.publishAdoptedSession(session)
        slm.executeStartSession("live")
        try {
            assertTrue("the loop must reach session.start()", session.startEntered.await(BOUND_MS, TimeUnit.MILLISECONDS))
            assertEquals(SessionLifecycleManager.StartOwner.START_PATH, slm.sessionStartOwner())

            slm.executeStopSession()
            assertEquals(listOf("cancel", "stop"), w.log)
            assertEquals("a live pacing loop owns cleanup", 0, w.cleanupCount.get())
        } finally {
            startGate.countDown()
        }
        awaitScopeQuiescent(scope)
        assertEquals("the loop's finally cleans exactly once", 1, w.cleanupCount.get())
        assertNull(slm.trialJob)
    }

    /**
     * TA1 (what tested): `executeStopSession` dispatches NO `CoordinatorEvent` of its
     *   own — in particular no `SessionTerminated` — on either branch.
     *
     * TA2 (user-observable): An SLM-side terminal here would be a SECOND terminal for
     *   a launch the dispatcher's gate already reported (or will report), carrying the
     *   FSM out of STOPPING twice and issuing a held successor's `CreateSession` twice.
     *
     * TA3 (semantics): Campaign doc A3 ("The SLM dispatches no coordinator terminal
     *   here — the launch does"), A4 (INV-11, one terminal per launch).
     */
    @Test
    fun `A3 - the stop dispatches no coordinator terminal of its own`() {
        val w = Witness()
        val slm = buildSLM(w)
        slm.publishAdoptedSession(RecordingSession(w.log))
        slm.trialJob = null

        slm.executeStopSession()
        slm.executeStopSession()

        assertTrue("no coordinator event may leave executeStopSession, got ${w.coordinatorEvents}", w.coordinatorEvents.isEmpty())
        assertFalse(w.coordinatorEvents.any { it is CoordinatorEvent.SessionTerminated })
        assertEquals("no gate invocation either", 0, w.gateInvocations.get())
    }

    /**
     * TA1 (what tested): STEADY STATE (Errant CC-B). A first session runs to completion
     *   through the real pacing-loop `finally` (leaving the cleanup CAS claimed, the
     *   trial job null, and the gate invoked once); a second session is then adopted
     *   via `publishAdoptedSession` and stopped before any start → `cleanupSessionState`
     *   runs exactly once more, from the stop, and the SLM dispatches no coordinator
     *   terminal and invokes the gate no second time.
     *
     * TA2 (user-observable): This is W2 on the daily path — every session after the
     *   first. The retired `cleanupOwnerClaimed` key was stale-true here, so a tap
     *   stopped before its start left a never-played track's pipelines and Pipeline
     *   Card published until the next launch.
     *
     * TA3 (semantics): Campaign doc §2 A3 (the stop claims cleanup when no trial owns
     *   the session), A4 (the SLM publishes no terminal for a never-started session);
     *   INV-3, INV-11; nuclear fold N1.4.
     *
     * Does NOT prove: that the installer's section 5 reports CANCELLED for the second
     *   adoption (a dispatcher seam, pinned by source in SingleLifecycleSourceGrepTest
     *   (p)); nor the concurrent interleave — see the W1 test below.
     */
    @Test
    fun `N1 steady state - after a completed session a second never-started adoption is cleaned by the stop exactly once with no SLM terminal`() {
        val w = Witness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val slm = buildSLM(w, scope)

        runSessionToCompletion(slm, scope, RecordingSession(w.log), "first")
        assertEquals("the first session's finally cleaned once", 1, w.cleanupCount.get())
        assertNull("the finally nulls the trial job", slm.trialJob)
        assertEquals("the finally published once through the gate", 1, w.gateInvocations.get())
        assertTrue("the gate replaces the direct dispatch", w.coordinatorEvents.isEmpty())

        slm.publishAdoptedSession(RecordingSession(w.log))
        assertNull("adoption resets the claim", slm.sessionStartOwner())
        slm.executeStopSession()

        assertEquals("the stop cleaned the never-started second adoption exactly once", 2, w.cleanupCount.get())
        assertEquals("the SLM invoked no gate for the second adoption", 1, w.gateInvocations.get())
        assertTrue("the SLM dispatched no coordinator terminal, got ${w.coordinatorEvents}", w.coordinatorEvents.isEmpty())
        slm.executeStopSession()
        assertEquals("a second stop cleans nothing further", 2, w.cleanupCount.get())
    }

    /**
     * TA1 (what tested): INTERLEAVE (W1). `executeStartSession` runs on thread A and
     *   blocks inside `onSessionActiveChanged` — after the claim and after the CAS reset,
     *   before `trialJob` is assigned. `executeStopSession` runs on thread B while A is
     *   blocked. After release: `cleanupSessionState` ran EXACTLY ONCE, on neither A nor
     *   B (the loop's `finally`, on the IO dispatcher); the launch gate was invoked
     *   exactly once; `trialJob` is null; the queue-side `SessionTerminated` was
     *   dispatched (queue mode on, generations matching).
     *
     * TA2 (user-observable): A skip or stop within the first ~0–2 s of a cold start.
     *   Under the retired `trialJob` key the stop saw the PREVIOUS session's completed
     *   job, cleaned from the stop thread concurrently with the start, and the loop's
     *   finally then lost its CAS: no `trialJob = null`, no gate call, no queue-side
     *   terminal — the queue's bookkeeping stranded, the next advance unreliable.
     *
     * TA3 (semantics): Campaign doc §2 A3/A4 (one owner of cleanup; the finally is the
     *   post-start publisher through the gate); INV-3, INV-11; nuclear fold N1.3/N1.4.
     *
     * Does NOT prove: the dispatcher's section-5 arm (b) for this interleave (source
     *   pin (p) in SingleLifecycleSourceGrepTest); nor the reverse race in which the
     *   stop's claim wins first — see the stop-then-start test.
     */
    @Test
    fun `N1 interleave - a stop inside the start window leaves cleanup and the terminal to the pacing loop's finally`() {
        val w = Witness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val startReached = CountDownLatch(1)
        val startRelease = CountDownLatch(1)
        val slm = buildSLM(w, scope, queueMode = true, onSessionActiveChanged = { active ->
            if (active) {
                startReached.countDown()
                startRelease.await(BOUND_MS, TimeUnit.MILLISECONDS)
            }
        })
        slm.publishAdoptedSession(RecordingSession(w.log))

        val threadA = thread(name = "start-thread") { slm.executeStartSession("interleave") }
        assertTrue("the start must reach its active callback", startReached.await(BOUND_MS, TimeUnit.MILLISECONDS))
        assertEquals("the claim precedes the callback", SessionLifecycleManager.StartOwner.START_PATH, slm.sessionStartOwner())

        val threadB = thread(name = "stop-thread") { slm.executeStopSession() }
        threadB.join(BOUND_MS)
        assertFalse("the stop must not block on the start", threadB.isAlive)
        assertEquals("the stop must not clean a claimed start", 0, w.cleanupCount.get())
        assertEquals(listOf("cancel", "stop"), synchronized(w.log) { w.log.toList() })

        startRelease.countDown()
        threadA.join(BOUND_MS)
        assertFalse("the start must complete", threadA.isAlive)
        awaitScopeQuiescent(scope)

        assertEquals("cleanup ran exactly once", 1, w.cleanupCount.get())
        val cleanupThread = synchronized(w.cleanupThreadNames) { w.cleanupThreadNames.single() }
        assertTrue("cleanup ran from the loop's finally, not the stop thread: $cleanupThread",
            cleanupThread != "stop-thread" && cleanupThread != "start-thread")
        assertEquals("the launch gate was invoked exactly once", 1, w.gateInvocations.get())
        assertNull("the finally nulled the trial job", slm.trialJob)
        assertEquals("the queue-side terminal was dispatched", 1,
            synchronized(w.queueEvents) { w.queueEvents.count { it is QueueEvent.SessionTerminated } })
        assertTrue("no direct coordinator dispatch", w.coordinatorEvents.isEmpty())
    }

    /**
     * TA1 (what tested): STOP-THEN-START (the W2/W3 shape). A session is adopted, the
     *   stop wins the claim (NO_OWNER_CLEANUP) and cleans once; the session reference
     *   is then restored directly — modelling the instant before the stop thread's
     *   cleanup nulls `activeSession` — and `executeStartSession` is REFUSED: `trialJob`
     *   unchanged (null), `sessionActive` and `sessionPaused` false, the terminal-gate
     *   lambda never read, `onSessionActiveChanged` never invoked, no further cleanup.
     *
     * TA2 (user-observable): A start that proceeded after the stop's cleanup would
     *   arm a session the listener already stopped — audio from a track they left, or
     *   a pacing loop over pipelines being torn down on another thread.
     *
     * TA3 (semantics): Campaign doc §2 A3 (a stopped, never-started session has no
     *   owner but the stop), A6 (the FSM filter; this is the SLM-side twin of that
     *   filter); INV-3; nuclear fold N1.3 (claim → resets → gate capture; a refused
     *   claim writes no field).
     *
     * Does NOT prove: the concurrent lost-CAS variant (two threads racing the claim
     *   itself); the atomic CAS is the argument there.
     */
    @Test
    fun `N1 stop-then-start - a start whose adoption a stop already cleaned is refused without writing a field`() {
        val w = Witness()
        val slm = buildSLM(w)
        val session = RecordingSession(w.log)
        slm.publishAdoptedSession(session)

        slm.executeStopSession()
        assertEquals(1, w.cleanupCount.get())
        assertEquals(SessionLifecycleManager.StartOwner.NO_OWNER_CLEANUP, slm.sessionStartOwner())

        // The instant before the stop thread's cleanupSessionState nulls the field.
        slm.activeSession = session
        slm.executeStartSession("refused")

        assertNull("no trial job may be launched", slm.trialJob)
        assertFalse("sessionActive must stay false", slm.sessionActive.value)
        assertFalse("sessionPaused must not be written", slm.sessionPaused.value)
        assertEquals("the terminal gate lambda must not be read", 0, w.gateReads.get())
        assertEquals("the active callback must not fire", 0, w.activeChangedCalls.get())
        assertEquals("no further cleanup", 1, w.cleanupCount.get())
        assertEquals("the claim stands", SessionLifecycleManager.StartOwner.NO_OWNER_CLEANUP, slm.sessionStartOwner())
    }

    /**
     * TA1 (what tested): INVALIDATE of a never-started adoption behind a stale cleanup
     *   CAS (N1.5). A first session runs to completion (the CAS is left claimed); a
     *   second session is adopted and never started; `executeInvalidateSession` cleans
     *   it exactly once (the owner claim admits it), and a second invalidate cleans
     *   nothing further.
     *
     * TA2 (user-observable): A DAC detach after a tap whose start never ran would
     *   otherwise leave that build's pipelines and Pipeline Card published (the stale
     *   CAS alone refused the cleanup).
     *
     * TA3 (semantics): Campaign doc §2 A3 (the no-owner branch mirrors invalidate's);
     *   INV-3; nuclear fold N1.5 as retrued by the nuclear fold N1-fixup F1 — the
     *   owner claim ALONE admits (the CAS fallback that raced a live start, W5, is
     *   retired).
     *
     * Does NOT prove: invalidate of a STARTED session contending with its finally —
     *   that is the CAS's pre-rite contract, held by SessionLifecycleCleanupTest.
     */
    @Test
    fun `N1-5 invalidate - a never-started adoption behind a stale cleanup CAS is cleaned once`() {
        val w = Witness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val slm = buildSLM(w, scope)

        runSessionToCompletion(slm, scope, RecordingSession(w.log), "first")
        assertEquals(1, w.cleanupCount.get())
        assertNull(slm.trialJob)

        slm.publishAdoptedSession(RecordingSession(w.log))
        slm.executeInvalidateSession()
        assertEquals("the invalidate cleaned the never-started adoption", 2, w.cleanupCount.get())
        assertEquals(SessionLifecycleManager.StartOwner.NO_OWNER_CLEANUP, slm.sessionStartOwner())

        slm.executeInvalidateSession()
        assertEquals("a second invalidate cleans nothing further", 2, w.cleanupCount.get())
    }

    /**
     * TA1 (what tested): INTERLEAVE (nuclear fold N1-fixup F1), the invalidate twin of
     *   the stop interleave test above. `executeStartSession` runs on thread A and
     *   blocks inside `onSessionActiveChanged` — after the claim, before `trialJob` is
     *   assigned. `executeInvalidateSession` runs on thread B while A is blocked: F1's
     *   claim (`startOwner.compareAndSet(null, NO_OWNER_CLEANUP)`) FAILS (the owner is
     *   already START_PATH), so the invalidate thread cleans nothing and emits no
     *   completion event of its own. `sessionInvalidated` and `completionHandled` ARE
     *   written true by the invalidate thread before it returns — fields F1's claim
     *   does not gate, and PRE-EXISTING to this fixup. When thread A resumes, its
     *   loop's own `handleSessionSuccess` sees `sessionInvalidated == true` and returns
     *   null (its own early-return, unmodified here); the loop's `finally` still runs
     *   exactly once (`cleanupOwnerClaimed`) and still emits exactly one Honest Vigil
     *   terminal (CANCELLED, synthesized from `sessionInvalidated`) — but its
     *   post-start bookkeeping (nulling `trialJob`, invoking the launch's terminal
     *   gate, dispatching the queue-side terminal) is gated on
     *   `terminalLocals != null` and does NOT run, because `handleSessionSuccess`
     *   returned null.
     *
     * TA2 (user-observable): A detach landing in this exact window is cleaned exactly
     *   once and the listener sees one CANCELLED completion row, but the coordinator
     *   FSM and the queue never hear about it from this path (no gate invocation, no
     *   `QueueEvent.SessionTerminated`, `trialJob` left non-null) — a PRE-EXISTING gap
     *   in `handleSessionSuccess`'s invalidation suppression, orthogonal to F1/F2/F3
     *   and NOT remedied by this fixup (none of F1-F6 touch `handleSessionSuccess` or
     *   the finally's `terminalLocals != null` gate).
     *
     * TA3 (semantics): Nuclear fold N1-fixup F1 (the claim fails under a live start,
     *   so the invalidate thread admits nothing and emits nothing); campaign doc
     *   INV-3. `handleSessionSuccess`'s own `sessionInvalidated`/`completionHandled`
     *   early-return predates this fixup and is unmodified by it.
     *
     * Does NOT prove: that a detach reaching this window is fully attested end-to-end.
     *   The coordinator/queue silence this test observes is a pre-existing gap, not
     *   asserted as correct — only pinned so a future change cannot silently widen or
     *   narrow it without this test moving. Nor does it prove the Witness observed
     *   every emission the production `emitSessionCompleted` wiring could produce —
     *   only what this fixture's lambda captured.
     */
    @Test
    fun `N1 interleave (invalidate) - a detach inside the start window leaves cleanup and the terminal to the pacing loop's finally`() {
        val w = Witness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val startReached = CountDownLatch(1)
        val startRelease = CountDownLatch(1)
        val slm = buildSLM(w, scope, queueMode = true, onSessionActiveChanged = { active ->
            if (active) {
                startReached.countDown()
                startRelease.await(BOUND_MS, TimeUnit.MILLISECONDS)
            }
        })
        slm.publishAdoptedSession(RecordingSession(w.log))

        val threadA = thread(name = "start-thread") { slm.executeStartSession("interleave-invalidate") }
        assertTrue("the start must reach its active callback", startReached.await(BOUND_MS, TimeUnit.MILLISECONDS))
        assertEquals("the claim precedes the callback", SessionLifecycleManager.StartOwner.START_PATH, slm.sessionStartOwner())

        val threadB = thread(name = "invalidate-thread") { slm.executeInvalidateSession() }
        threadB.join(BOUND_MS)
        assertFalse("the invalidate must not block on the start", threadB.isAlive)
        assertEquals("the invalidate must not clean a claimed start", 0, w.cleanupCount.get())
        assertTrue("the invalidate thread emitted no completion event",
            synchronized(w.completionOutcomes) { w.completionOutcomes.isEmpty() })

        startRelease.countDown()
        threadA.join(BOUND_MS)
        assertFalse("the start must complete", threadA.isAlive)
        awaitScopeQuiescent(scope)

        assertEquals("cleanup ran exactly once, from the loop's finally", 1, w.cleanupCount.get())
        val cleanupThread = synchronized(w.cleanupThreadNames) { w.cleanupThreadNames.single() }
        assertTrue("cleanup ran from the loop's finally, not the invalidate/start thread: $cleanupThread",
            cleanupThread != "invalidate-thread" && cleanupThread != "start-thread")

        val outcomes = synchronized(w.completionOutcomes) { w.completionOutcomes.toList() }
        assertEquals("exactly one Honest Vigil terminal, CANCELLED", listOf(SessionOutcome.CANCELLED), outcomes)
        val completionThread = synchronized(w.completionThreadNames) { w.completionThreadNames.single() }
        assertTrue("the CANCELLED terminal was emitted from the loop's finally, not the invalidate/start thread: $completionThread",
            completionThread != "invalidate-thread" && completionThread != "start-thread")
    }

    /**
     * TA1 (what tested): THROW PATH (nuclear fold N1-fixup F2). A `Witness`-backed
     *   `onSessionActiveChanged` throws on its FIRST invocation only. `executeStartSession`
     *   rethrows to the caller; the start path's own catch cleans the adoption it
     *   claimed exactly once (`cleanupOwnerClaimed`), keeps the START_PATH claim
     *   (does NOT release it), emits exactly one ERROR Honest Vigil terminal, leaves
     *   `trialJob` null and `sessionActive`/`sessionPaused` false. A subsequent
     *   `executeStopSession` finds the claim already taken and cleans nothing further.
     *   A subsequent `publishAdoptedSession` resets the claim to null, and a start on
     *   that fresh adoption proceeds normally (`trialJob` non-null).
     *
     * TA2 (user-observable): Before F2, every throw site past the callback except the
     *   callback's own left the START_PATH claim stranded with no releaser and no
     *   listener-visible terminal — a session whose native pre-warm or scrobble
     *   listener throws would silently strand the SLM domain until process death.
     *
     * TA3 (semantics): Nuclear fold N1-fixup F2 (the start path cleans its own
     *   aborted start under the claim it keeps); PF2 (the ERROR Honest Vigil terminal,
     *   emitted OUTSIDE the `cleanupOwnerClaimed` gate, mirroring the finally's own
     *   ordering); campaign doc INV-3.
     *
     * Does NOT prove: every throw SITE in the enclosed try (only the active-callback
     *   site is exercised here — the shape of the catch is identical regardless of
     *   which statement inside the try throws, per F2's KDoc); nor a concurrent
     *   stop/invalidate racing this catch (the catch runs synchronously on the start's
     *   own thread before any other thread can observe the claim).
     */
    @Test
    fun `N1 throw path - a start that throws after its claim cleans its own adoption once and keeps the claim`() {
        val w = Witness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val activeCallCount = AtomicInteger(0)
        val slm = buildSLM(w, scope, onSessionActiveChanged = { active ->
            if (active && activeCallCount.getAndIncrement() == 0) {
                throw RuntimeException("boom — first active callback throws")
            }
        })
        slm.publishAdoptedSession(RecordingSession(w.log))

        var thrown: Throwable? = null
        try {
            slm.executeStartSession("throws")
        } catch (e: Throwable) {
            thrown = e
        }
        assertNotNull("executeStartSession must rethrow", thrown)
        assertEquals("cleanup ran exactly once", 1, w.cleanupCount.get())
        assertEquals("the owner stays START_PATH", SessionLifecycleManager.StartOwner.START_PATH, slm.sessionStartOwner())
        assertNull("no trial job was launched", slm.trialJob)
        assertFalse("sessionActive must be false", slm.sessionActive.value)
        assertFalse("sessionPaused must be false", slm.sessionPaused.value)
        val outcomes = synchronized(w.completionOutcomes) { w.completionOutcomes.toList() }
        assertEquals("exactly one ERROR completion event", listOf(SessionOutcome.ERROR), outcomes)

        // A subsequent stop finds the claim already taken (START_PATH) — no further cleanup.
        slm.executeStopSession()
        assertEquals("a subsequent stop cleans nothing further", 1, w.cleanupCount.get())

        // A fresh adoption resets the owner; a start on it proceeds.
        slm.publishAdoptedSession(RecordingSession(w.log))
        assertNull("re-adoption resets the claim", slm.sessionStartOwner())
        slm.executeStartSession("proceeds")
        assertNotNull("the fresh adoption's start launched the loop", slm.trialJob)

        awaitScopeQuiescent(scope)
    }

    /**
     * TA1 (what tested): `sessionStartOwner()` is null after adoption, START_PATH after
     *   a start (and stays so through the loop's finally), and null again after a
     *   re-adoption via `publishAdoptedSession`.
     *
     * TA2 (user-observable): The claim is what the installer's section 5 reads to
     *   decide whether the pacing loop or the launch reports a stopped build; a claim
     *   that did not reset at adoption would let one session's ownership leak onto the
     *   next (a build whose terminal nobody publishes, or two publishers).
     *
     * TA3 (semantics): Nuclear fold N1.1/N1.2 (reset at adoption only); campaign doc
     *   INV-11 (one publisher per launch, decided by the owner).
     *
     * Does NOT prove: the installer's read of the claim (source pin (p)).
     */
    @Test
    fun `N1 owner transitions - null at adoption, START_PATH after start, null again at re-adoption`() {
        val w = Witness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val slm = buildSLM(w, scope)
        assertNull("unowned before any adoption", slm.sessionStartOwner())

        slm.publishAdoptedSession(RecordingSession(w.log))
        assertNull("null at adoption", slm.sessionStartOwner())

        slm.executeStartSession("owned")
        assertEquals("START_PATH after the start", SessionLifecycleManager.StartOwner.START_PATH, slm.sessionStartOwner())
        assertNotNull("the start launched the loop", slm.trialJob.also { awaitScopeQuiescent(scope) })
        assertEquals("the finally does not reset the claim", SessionLifecycleManager.StartOwner.START_PATH, slm.sessionStartOwner())

        slm.publishAdoptedSession(RecordingSession(w.log))
        assertNull("null again at re-adoption", slm.sessionStartOwner())
    }
}
