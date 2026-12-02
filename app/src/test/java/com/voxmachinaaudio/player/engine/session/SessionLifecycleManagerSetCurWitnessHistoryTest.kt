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

import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportConfig
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.UsbSpeedClass
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.SET_CUR_WITNESS_HISTORY_MAX
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.SessionCompletionEvent
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.SetCurRefusalCopy
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.queue.TrackQueue
import com.voxmachinaaudio.player.ui.screens.rateWitnessRowFor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.EmptyCoroutineContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Rite of the Reported Rate — G1 seam test: the witness is retained past its session's end, and
 * the periodic collector carries it while the session runs.
 *
 * The E06 dossier is exported AFTER the refused session has ended, and
 * [SessionLifecycleManager.cleanupSessionState] → [EngineDiagnosticsPublisher.resetSession]
 * nulls `pacing` (correct: session-tier diagnostics do not outlive their session). The
 * periodic collector drops snapshots once teardown begins, so the only surviving carrier
 * is the one the SLM appends in the pacing loop's `finally` from the session's OWN
 * terminal snapshot: [com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
 * .setCurWitnessHistory], which `resetSession()` preserves.
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md` (the INV-RR ids in
 * the TA3 lines are its §6 invariants). `charter.E4` (SET_CUR explicit and logged) is cited by id.
 *
 * Teardown is awaited on the trial job's own completion (the job completes only after its
 * children, the periodic collector among them), never on `pacing == null`. The fake session's
 * `start()` returns only after the collector has delivered the one pre-seeded snapshot, so in
 * this harness no publish can follow `resetSession()`: the check-then-act window of
 * `memory/known-issues/defect_slm_collector_republishes_pacing_after_reset.md` is closed by
 * construction here, not raced.
 *
 * Harness shape mirrors [SessionLifecycleManagerLegibleGainPacingTest] — a fake
 * [StreamingSession] whose snapshot is pre-seeded, driven through the REAL SLM. Unlike that
 * suite, this one deliberately reads `diagnostics.value` AFTER the session has fully torn
 * down: surviving teardown IS the property under test. The mid-session test is the one
 * exception: it holds `start()` open and reads `diagnostics.value` while the collector runs.
 *
 * The refused case is the dominant race shape. In production a UAC1 refusal is thrown inside
 * `PacedStreamingSession.start()` and absorbed by its own `catch`, so `start()` RETURNS with
 * `terminalOutcome() == ERROR` and `lastError()` set (the string carries the exception-class
 * prefix); the SLM sees it through `handleSessionSuccess`, never `handleSessionError`. The
 * returning-fake test therefore also pins the error join: the `error` of the coordinator's
 * `SessionTerminated` is the session's `lastError()`, built here with the production
 * [SetCurRefusalCopy.rawMessage].
 *
 * The last test pins the second declared defect,
 * `memory/known-issues/defect_slm_cleanup_phases_unguarded_skip_reset_session.md`. The first,
 * the collector race `memory/known-issues/defect_slm_collector_republishes_pacing_after_reset.md`,
 * is closed by construction in this harness (see above) and is pinned through the real publisher
 * in `AdvancedDiagnosticsScreenRateWitnessRowChainTest`.
 */
class SessionLifecycleManagerSetCurWitnessHistoryTest {

    /**
     * The fake session's snapshot flow, built so that the two reads the SLM makes of it can be
     * told apart. The SLM's retention append reads exactly `session.snapshots.value`; the
     * periodic collector uses `collect`.
     *  - [valueReadThrows]: `.value` throws, injecting a failure into the append itself without
     *    touching the final [EngineDiagnosticsPublisher].
     *  - [collectDropsWitness]: `collect` yields the snapshot with its witness removed while
     *    `.value` still returns the witness-bearing snapshot, so a retained record can have come
     *    only from the `.value` read -- an append that read a collected snapshot would find none.
     *  - [delivered] counts down once the collector's lambda has returned for a snapshot, i.e.
     *    after its publish to the diagnostics publisher completed.
     */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class SnapshotReadFlow(
        private val inner: MutableStateFlow<SessionSnapshot?>,
        private val valueReadThrows: Boolean,
        private val collectDropsWitness: Boolean,
        private val delivered: CountDownLatch,
    ) : StateFlow<SessionSnapshot?> {
        override val replayCache: List<SessionSnapshot?> get() = inner.replayCache
        override val value: SessionSnapshot?
            get() = if (valueReadThrows) throw IllegalStateException("snapshot read failed (test)") else inner.value
        override suspend fun collect(collector: FlowCollector<SessionSnapshot?>): Nothing =
            inner.collect { snap ->
                collector.emit(if (collectDropsWitness) snap?.copy(session = snap.session.copy(setCurWitness = null)) else snap)
                delivered.countDown()
            }
    }

    private class SnapshotDrivenSession(
        private val outcome: SessionOutcome,
        private val valueReadThrows: Boolean = false,
        /** true = `collect` yields the snapshot without its witness while `.value` keeps it.
         *  No default: every construction states it (the one construction site passes it from
         *  [runToTeardown], whose own default is the only one). */
        collectDropsWitness: Boolean,
        /** false = a RETURNING fake: `start()` returns normally and the ERROR is carried by
         *  [terminalOutcome] / [lastError] alone (the PSS-absorbed-failure shape, which reaches the
         *  SLM through `handleSessionSuccess`, not `handleSessionError`). */
        private val startThrowsOnError: Boolean = true,
        /** Non-null = `start()` blocks (bounded) until the test releases it, so the test can
         *  observe the published diagnostics WHILE the session runs. */
        private val holdOpen: CountDownLatch? = null,
    ) : StreamingSession {
        override val state = MutableStateFlow(SessionState.IDLE)
        val backing = MutableStateFlow<SessionSnapshot?>(null)
        /** Opened by the test once it holds the trial job, so `start()` cannot finish first. */
        val startGate = CountDownLatch(1)
        private val delivered = CountDownLatch(1)
        override val snapshots: StateFlow<SessionSnapshot?> = SnapshotReadFlow(
            inner = backing,
            valueReadThrows = valueReadThrows,
            collectDropsWitness = collectDropsWitness,
            delivered = delivered,
        )

        /** Whether each bounded latch wait in [start] was released rather than timed out; asserted
         *  by [runToTeardown] once the trial job has completed (an `assertTrue` inside `start()`
         *  would run on the session's own thread, where an `AssertionError` is not reported). */
        @Volatile var startGateReleased = false
        @Volatile var holdReleased = false

        override fun start() {
            startGateReleased = startGate.await(5_000L, TimeUnit.MILLISECONDS)
            (state as MutableStateFlow).value = SessionState.STREAMING
            // Without holdOpen: wait (bounded) for the collector's one delivery to finish, so the
            // session ends only after every publish the collector will ever make has landed.
            holdReleased = (holdOpen ?: delivered).await(5_000L, TimeUnit.MILLISECONDS)
            if (outcome == SessionOutcome.ERROR && startThrowsOnError) {
                throw IllegalStateException(REFUSAL_RAW)
            }
        }
        override fun stop() { (state as MutableStateFlow).value = SessionState.CANCELLED }
        override fun pause() {}
        override fun resume() {}
        override fun seekTo(framePosition: Long) {}
        override fun terminalOutcome(): SessionOutcome = outcome
        /** Production-shaped: `PacedStreamingSession.lastError()` is `"<class>: <message>"`. */
        override fun lastError(): String? =
            if (outcome == SessionOutcome.ERROR) "IllegalStateException: $REFUSAL_RAW" else null
    }

    private fun transportConfig() = TransportConfig(
        alternateSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0,
        usbSpeedClass = UsbSpeedClass.HIGH,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 388,
        bytesPerFrame = 8,
        endpointInterval = 1,
        packetRateHz = 8000,
        nominalPacketLengthBytes = 384,
    )

    private fun refusedWitness(requested: Int = 44_100) = SetCurWitness(
        requestedRateHz = requested,
        setCurRc = 3,
        setCurElapsedMs = 2L,
        settleMs = 50L,
        budgetMs = SetCurWitness.READ_SERIES_BUDGET_MS,
        intervalMs = SetCurWitness.READ_SERIES_INTERVAL_MS,
        reads = listOf(SetCurWitnessRead(rawHz = 48_000, elapsedMs = 1L, atMs = 0L)),
        verdict = SetCurWitnessVerdict.Refused(SetCurRefusalKind.REPORTED_DIFFERENT_RATE, 48_000),
    )

    private fun snapshotWith(witness: SetCurWitness?): SessionSnapshot = SessionSnapshot(
        transport = TransportDiagnostics(),
        session = SessionDiagnostics(
            framesEmitted = 0L,
            targetFrames = 200_000L,
            elapsedMs = 0L,
            framesPerChunk = 512,
            driftNs = 0L,
            peakDriftNs = 0L,
            lateChunkCount = 0L,
            setCurWitness = witness,
        ),
    )

    private fun buildSLM(
        diagnosticsPublisher: EngineDiagnosticsPublisher,
        emitSessionCompleted: (SessionCompletionEvent) -> Unit = { },
        cleanupCrossComponentFields: (com.voxmachinaaudio.player.audio.StreamSpec?) -> Unit = { },
        dispatchCoordinatorEvent: (CoordinatorEvent) -> Unit = { },
        launchTerminalGate: ((SessionOutcome, String?) -> Unit)? = null,
        exceptionHandler: CoroutineExceptionHandler? = null,
    ): SessionLifecycleManager {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + (exceptionHandler ?: EmptyCoroutineContext))
        return SessionLifecycleManager(
            scope = scope,
            diagnosticsPublisher = diagnosticsPublisher,
            onSessionActiveChangedCallback = { null },
            onSessionEndedCallback = { null },
            getScrobbleListener = { null },
            getActiveScrobbleMetadata = { null },
            getScrobbleEndedViaTransition = { false },
            setScrobbleEndedViaTransition = { },
            emitSessionCompleted = emitSessionCompleted,
            dispatchCoordinatorEvent = dispatchCoordinatorEvent,
            updateCoordinatorSessionSnapshot = { },
            publishCoordinatorSnapshot = { },
            addCoordinatorError = { },
            dispatchQueueEvent = { },
            getQueueMode = { false },
            getQueueSessionGeneration = { -1L },
            getCurrentGeneration = { -1L },
            getQueueSnapshot = {
                TrackQueue(
                    emptyList(), 0,
                    com.voxmachinaaudio.player.engine.queue.RepeatMode.OFF,
                    com.voxmachinaaudio.player.engine.queue.ShuffleMode.OFF, null,
                )
            },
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
            getCurrentSampleRateHz = { 44100 },
            getLastKnownOutputRateHz = { 44100 },
            currentLaunchTerminalGate = { launchTerminalGate },
            getCurrentSpec = { null },
            getCurrentScannerResult = { null },
            getProvisionalSetCurAttempted = { false },
            getProvisionalSetCurAccepted = { false },
            getProvisionalRequestedRateHz = { 0 },
            getPendingTransitionCount = { 0 },
            getReplayGainLinear = { 1.0f },
            getActiveDigitalNormalization = { null },
            getLoudnessApplied = { com.voxmachinaaudio.player.engine.gain.AppliedNormalization(0f, 0f, com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NONE) },
            getRgSink = { RgSink.DISABLED },
            getNormalizationSource = { NormalizationSource.NONE },
            cancelSessionCreationJob = { },
            humanizeSessionError = { EngineError(0L, ErrorCode.TRANSPORT_ERROR, it.message ?: "test") },
            stopStagedDsdPipeline = { },
            // Gate 2-B: the modulator seat's two hand-offs are REQUIRED constructor parameters; this test's subject is not that seat.
            onModulatorCostVerdict = { _, _ -> },
            onModulatorOverload = { },
            onModulatorNonFinite = { }, onDecodeEndedAtShapeChange = { },
            cleanupCrossComponentFields = cleanupCrossComponentFields,
        )
    }

    /**
     * Runs one session through the REAL SLM to full teardown and returns its trial job, which
     * has completed (children included) by the time this returns. Parameter defaults:
     * [collectDropsWitness] is `true` here and nowhere else (so every retention test proves the
     * append read `.value`); the mid-session test passes `false` explicitly.
     */
    private fun runToTeardown(
        diagnosticsPublisher: EngineDiagnosticsPublisher,
        witness: SetCurWitness?,
        outcome: SessionOutcome,
        valueReadThrows: Boolean = false,
        collectDropsWitness: Boolean = true,
        startThrowsOnError: Boolean = true,
        emitSessionCompleted: (SessionCompletionEvent) -> Unit = { },
        cleanupCrossComponentFields: (com.voxmachinaaudio.player.audio.StreamSpec?) -> Unit = { },
        dispatchCoordinatorEvent: (CoordinatorEvent) -> Unit = { },
        holdOpen: CountDownLatch? = null,
        midSession: () -> Unit = { },
        launchTerminalGate: ((SessionOutcome, String?) -> Unit)? = null,
        exceptionHandler: CoroutineExceptionHandler? = null,
    ): Job {
        val slm = buildSLM(
            diagnosticsPublisher, emitSessionCompleted, cleanupCrossComponentFields, dispatchCoordinatorEvent,
            launchTerminalGate, exceptionHandler,
        )
        val session = SnapshotDrivenSession(
            outcome = outcome,
            valueReadThrows = valueReadThrows,
            collectDropsWitness = collectDropsWitness,
            startThrowsOnError = startThrowsOnError,
            holdOpen = holdOpen,
        )
        // The REFUSED path in production: PSS's catch emits its error-path snapshot (carrying the
        // witness) and then terminates the session as ERROR. Pre-seeding models that terminal snapshot.
        session.backing.value = snapshotWith(witness)
        slm.activeSession = session
        slm.executeStartSession("reported-rate-history-test")
        // The body nulls `slm.trialJob` inside its own finally, so the job is taken here, and
        // `start()` is held at its gate until it is.
        val job = checkNotNull(slm.trialJob) { "executeStartSession must launch the trial job" }
        session.startGate.countDown()
        try {
            midSession()
        } finally {
            holdOpen?.countDown()
        }
        assertTrue("session trial must have completed", awaitCondition { job.isCompleted })
        assertTrue("start() was released by the test before its 5 s bound", session.startGateReleased)
        assertTrue("start() was released by the collector's delivery (or the test's hold) before its 5 s bound", session.holdReleased)
        return job
    }

    /** Polls [condition] every 10 ms up to [timeoutMs]; returns whether it held. Bounded, never blind. */
    private fun awaitCondition(timeoutMs: Long = 3_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    /**
     * TA1: holds a fake session's `start()` open, awaits (bounded 3 s) the first published
     *   `pacing != null` from the REAL periodic collector, and asserts
     *   `diagnostics.value.pacing?.setCurWitness` equals the witness in the session's snapshot
     *   BEFORE teardown.
     * TA2: while a UAC1 DAC session is playing, the Advanced Diagnostics "Rate Witness" line and
     *   the exported report's clock section show what this session's sample-rate request did --
     *   the record is not lost between the session and the screen.
     * TA3: `diag.T2` / `diag.U1` (the live record `pacing.setCurWitness` rides `PacingDiagnostics`,
     *   the periodic tier, and is cleared with its session) and campaign INV-RR-1.2 (the record
     *   is published, never elided).
     */
    @Test
    fun `the periodic collector publishes the session's witness as pacing setCurWitness while the session runs`() {
        val publisher = EngineDiagnosticsPublisher()
        val witness = refusedWitness()
        var published = false
        var observed: SetCurWitness? = null
        runToTeardown(
            publisher, witness, SessionOutcome.COMPLETED,
            collectDropsWitness = false,
            holdOpen = CountDownLatch(1),
            midSession = {
                published = awaitCondition { publisher.diagnostics.value.pacing != null }
                observed = publisher.diagnostics.value.pacing?.setCurWitness
            },
        )
        assertTrue("the periodic collector published a pacing snapshot while start() was held open", published)
        assertEquals("pacing.setCurWitness carries the session snapshot's record mid-session", witness, observed)
    }

    /**
     * TA1: runs a fake ERROR session through the real SLM to full teardown with a terminal
     *   snapshot carrying a REFUSED witness, in a fake whose `collect` yields that snapshot
     *   WITHOUT the witness while `.value` returns it (so the retained record can have come only
     *   from the append's `.value` read); once the trial job has completed (the wait is
     *   `runToTeardown`'s, keyed on the job), asserts `pacing` is null and
     *   `setCurWitnessHistory == [witness]`, and that the screen's adapter (`rateWitnessRowFor`)
     *   yields "Last Witness" with that record.
     * TA2: after a DAC refuses the sample rate and the E06 banner appears, the refusal record is
     *   still readable in the exported report's list of past rate-request records and on the
     *   Advanced Diagnostics line as "Last Witness" -- it does not vanish with the failed session.
     * TA3: `diag.T3` / `diag.U1` (`setCurWitnessHistory` is Event-tier, process-lifetime,
     *   preserved by `resetSession()`) and `charter.E4`.
     */
    @Test
    fun `a REFUSED witness in the terminal snapshot survives resetSession in setCurWitnessHistory while pacing is nulled`() {
        val publisher = EngineDiagnosticsPublisher()
        val witness = refusedWitness()
        runToTeardown(publisher, witness, SessionOutcome.ERROR)

        val after = publisher.diagnostics.value
        assertNull("session-tier pacing is cleared by resetSession - the LIVE record is cleared with its session", after.pacing)
        assertEquals("the terminal snapshot's witness is retained past teardown", listOf(witness), after.setCurWitnessHistory)
        assertEquals(
            "the screen's adapter shows the retained record under the retained label",
            "Last Witness" to witness,
            rateWitnessRowFor(after),
        )
    }

    /**
     * TA1: runs a COMPLETED session whose terminal snapshot carries no witness (UAC2 / D0-clear)
     *   through teardown; asserts `setCurWitnessHistory` is empty.
     * TA2: a listener whose DAC never received a UAC1 rate request sees no "Last Witness" line
     *   and no invented record in the dossier.
     * TA3: `diag.X1` (Silence Is Data: no record is fabricated; this test asserts only
     *   `history.isEmpty()` -- the exporter's `records: (none)` sentinel for an empty history is
     *   pinned in `DiagnosticsTextExporterTest`) and `diag.T3` (history appended only from a real
     *   terminal record).
     */
    @Test
    fun `a session with no witness appends nothing - history stays empty`() {
        val publisher = EngineDiagnosticsPublisher()
        runToTeardown(publisher, null, SessionOutcome.COMPLETED)
        assertTrue(publisher.diagnostics.value.setCurWitnessHistory.isEmpty())
    }

    /**
     * TA1: runs SET_CUR_WITNESS_HISTORY_MAX + 2 sessions, each with a distinct witness, and
     *   asserts the history holds exactly the newest MAX records in order, newest LAST.
     * TA2: across a listening day the dossier carries the last several sample-rate outcomes in
     *   order, never growing without bound and never dropping the newest.
     * TA3: `diag.T3` (process-lifetime Event-tier history, bounded ring of
     *   `SET_CUR_WITNESS_HISTORY_MAX`) and `diag.U1`.
     */
    @Test
    fun `records accumulate across sessions newest last and the ring is bounded`() {
        val publisher = EngineDiagnosticsPublisher()
        val n = SET_CUR_WITNESS_HISTORY_MAX + 2
        val witnesses = (1..n).map { refusedWitness(requested = 44_100 + it) }
        witnesses.forEach { runToTeardown(publisher, it, SessionOutcome.COMPLETED) }

        val history = publisher.diagnostics.value.setCurWitnessHistory
        assertEquals(SET_CUR_WITNESS_HISTORY_MAX, history.size)
        assertEquals("the oldest two fell off; the newest is last", witnesses.takeLast(SET_CUR_WITNESS_HISTORY_MAX), history)
    }

    // ─── The retention append's seat in the pacing loop's finally ───

    /**
     * TA1: runs an ERROR session capturing `emitSessionCompleted`; asserts exactly one event and
     *   that its `playbackDiagnostics.setCurWitnessHistory` already equals `[witness]`.
     * TA2: the E06 dossier a listener exports from the refusal banner already contains the
     *   refusal record -- it is never captured one instant before the record lands.
     * TA3: `diag.T3` (append in the pacing loop's `finally`, BEFORE `dispatchTerminalEventOnce`)
     *   and `charter.E4`.
     */
    @Test
    fun `the witness is retained BEFORE the terminal event is emitted - the event's own diagnostics already carry it`() {
        val publisher = EngineDiagnosticsPublisher()
        val witness = refusedWitness()
        val emitted = mutableListOf<SessionCompletionEvent>()
        runToTeardown(publisher, witness, SessionOutcome.ERROR, emitSessionCompleted = { emitted += it })

        assertEquals("the terminal event fires exactly once", 1, emitted.size)
        assertEquals(
            "dispatchTerminalEventOnce snapshots diagnostics.value - the append must already have landed",
            listOf(witness), emitted.single().playbackDiagnostics.setCurWitnessHistory,
        )
    }

    /**
     * TA1: runs a fake whose `start()` RETURNS normally while `terminalOutcome()` is ERROR (the
     *   PSS-absorbed refusal shape, taken through `handleSessionSuccess`); captures
     *   `emitSessionCompleted` and `dispatchCoordinatorEvent`; asserts one terminal event
     *   carrying the witness, that the dispatched coordinator event is exactly one
     *   `SessionTerminated` whose outcome is ERROR and whose `error` equals the session's
     *   `lastError()` (the fake's production-shaped `"IllegalStateException: "` plus
     *   `SetCurRefusalCopy.rawMessage`, built once as `REFUSAL_RAW`),
     *   that cleanup ran, `pacing` is null (read once the trial job has completed; see the
     *   class KDoc) and the history survives. This SLM is built with no launch terminal gate, so
     *   the coordinator terminal leaves through the SLM's direct-dispatch arm; the gate arm is
     *   not exercised here.
     * TA2: when the DAC refuses the rate and the session ends without an exception, the
     *   listener still gets the E06 banner, and the refusal record remains readable on the
     *   Advanced Diagnostics line and in the dossier after the failed track.
     * TA3: `charter.E4`; `diag.T3` (append before the terminal event); the Rite of the Single
     *   Lifecycle INV-11 (one coordinator terminal per launch; this test shows only that the
     *   direct-dispatch arm emits exactly one `SessionTerminated`, and carries the session's
     *   error with it; `memory/completed/campaign_rite_of_the_single_lifecycle.md`); and, for the one
     *   `SessionCompletionEvent`, the Rite of the Sealed Terminal's preserved Invariant 1 (the
     *   three terminal arms -- cancellation, error, success -- each yield exactly one emission
     *   at `dispatchTerminalEventOnce`; `memory/completed/campaign_rite_of_the_sealed_terminal.md`).
     */
    @Test
    fun `a returning fake that terminates ERROR (handleSessionSuccess arm) retains the witness - the event carries it and cleanup runs`() {
        val publisher = EngineDiagnosticsPublisher()
        val witness = refusedWitness()
        val emitted = mutableListOf<SessionCompletionEvent>()
        val coordinatorEvents = mutableListOf<CoordinatorEvent>()
        var cleaned = false
        runToTeardown(
            publisher, witness, SessionOutcome.ERROR,
            startThrowsOnError = false,
            emitSessionCompleted = { emitted += it },
            cleanupCrossComponentFields = { cleaned = true },
            dispatchCoordinatorEvent = { coordinatorEvents += it },
        )

        val terminated = coordinatorEvents.filterIsInstance<CoordinatorEvent.SessionTerminated>()
        assertEquals("exactly one SessionTerminated reaches the coordinator (the direct-dispatch arm)", 1, terminated.size)
        assertEquals("and it carries the ERROR outcome", SessionOutcome.ERROR, terminated.single().outcome)
        val expectedError = "IllegalStateException: $REFUSAL_RAW"
        assertEquals("the terminal event carries the session's error, not null and not a rewrite",
            expectedError, terminated.single().error)
        assertTrue("and that error is the refusal copy, production-shaped",
            terminated.single().error?.contains(SetCurRefusalCopy.RAW_FRAGMENT) == true)

        assertEquals("the terminal event fires exactly once", 1, emitted.size)
        assertEquals("the event reports the ERROR outcome (start() returned; the outcome was absorbed)",
            SessionOutcome.ERROR, emitted.single().outcome)
        assertEquals("the event's own diagnostics already carry the witness",
            listOf(witness), emitted.single().playbackDiagnostics.setCurWitnessHistory)
        assertTrue("cleanup ran", cleaned)
        val after = publisher.diagnostics.value
        assertNull("the live record is cleared with its session", after.pacing)
        assertEquals("the witness survives teardown", listOf(witness), after.setCurWitnessHistory)
    }

    /**
     * TA1: runs the same returning fake that terminates ERROR (`start()` returns, `lastError()`
     *   set) through the real SLM built WITH a recording launch terminal gate (the arm
     *   `SessionCreationDispatcher.currentLaunchTerminalGate` binds in production, consumed at the
     *   pacing loop's `finally`); asserts the gate received exactly one call, `(ERROR, the
     *   session's lastError())` -- the fake's `"IllegalStateException: "` plus
     *   `SetCurRefusalCopy.rawMessage`, not null and not a rewrite -- and that the direct-dispatch
     *   arm did NOT fire: no `SessionTerminated` reached `dispatchCoordinatorEvent`.
     * TA2: when the DAC answers the rate request with a different rate, the Engine's single
     *   end-of-track report for that track carries that answer, so the listener sees the
     *   "reported a different sample rate than requested" banner with its explanation, and
     *   sees it once.
     * TA3: the part of the Rite of the Single Lifecycle INV-11 this test exercises
     *   (`memory/completed/campaign_rite_of_the_single_lifecycle.md` :95): the coordinator terminal
     *   passes the launch's gate once, carrying `(ERROR, lastError)`. The first-wins rule is not
     *   exercised here.
     */
    @Test
    fun `a returning fake that terminates ERROR reaches the launch terminal gate with the session's error - the direct arm stays silent`() {
        val publisher = EngineDiagnosticsPublisher()
        val gateCalls = CopyOnWriteArrayList<Pair<SessionOutcome, String?>>()
        val coordinatorEvents = CopyOnWriteArrayList<CoordinatorEvent>()
        runToTeardown(
            publisher, refusedWitness(), SessionOutcome.ERROR,
            startThrowsOnError = false,
            dispatchCoordinatorEvent = { coordinatorEvents += it },
            launchTerminalGate = { outcome, detail -> gateCalls += outcome to detail },
        )

        assertEquals(
            "the launch's gate received the one terminal, with the session's error",
            listOf(SessionOutcome.ERROR to "IllegalStateException: $REFUSAL_RAW"),
            gateCalls.toList(),
        )
        assertTrue(
            "the direct-dispatch arm did not fire: ${coordinatorEvents.toList()}",
            coordinatorEvents.filterIsInstance<CoordinatorEvent.SessionTerminated>().isEmpty(),
        )
    }

    /**
     * TA1: injects a snapshot flow whose `.value` throws into an ERROR session; asserts exactly
     *   one terminal event still fires, cleanup still runs, and nothing was retained.
     * TA2: a diagnostics failure while recording the refusal never leaves the listener with a
     *   hung or half-torn-down session: the banner and the next track still work.
     * TA3: `diag.T3` (the append is diagnostic and must never gate the terminal dispatch) and
     *   the Rite of the Sealed Terminal's preserved Invariant 1 (each terminal arm yields exactly
     *   one `SessionCompletionEvent`; `memory/completed/campaign_rite_of_the_sealed_terminal.md`).
     */
    @Test
    fun `a failing append is swallowed - the terminal event still fires and cleanup still runs`() {
        val publisher = EngineDiagnosticsPublisher()
        val emitted = mutableListOf<SessionCompletionEvent>()
        var cleaned = false
        runToTeardown(
            publisher, refusedWitness(), SessionOutcome.ERROR,
            valueReadThrows = true,
            emitSessionCompleted = { emitted += it },
            cleanupCrossComponentFields = { cleaned = true },
        )

        assertEquals("a diagnostic append must never skip the terminal dispatch", 1, emitted.size)
        assertTrue("nor the cleanup below it", cleaned)
        assertTrue("nothing was retained - the read failed", publisher.diagnostics.value.setCurWitnessHistory.isEmpty())
    }

    // ─── The declared cleanup defect, pinned as it is ───

    /**
     * TA1: publishes a real transport configuration (the session's adoption), then runs an ERROR
     *   session carrying a REFUSED witness, whose periodic collector publishes `pacing` with that
     *   witness, through the real SLM with a cleanup hook (`cleanupCrossComponentFields`, Phase 3b
     *   of `cleanupSessionState`) that throws. Asserts: the throw left the trial coroutine (the
     *   scope's recording exception handler received exactly that exception); the terminal event
     *   had already been emitted once; no `SessionTerminated` reached the coordinator; and, in the
     *   diagnostics read after the trial job completed, `transportConfig` and `pacing` are STILL
     *   published (`resetSession()` never ran), the history holds the record, and the screen's
     *   adapter returns "Rate Witness" with that record. This test PINS the defect as the
     *   production code has it today (`cleanupSessionState` has no `try` around Phases 2-3, filed at
     *   `memory/known-issues/defect_slm_cleanup_phases_unguarded_skip_reset_session.md`). It fails
     *   if Phases 2-3 are guarded so that `resetSession()` always runs (the cure shape), first at
     *   `resetSession was skipped: the ended session's transport configuration is still published`.
     *   The rite that cures the defect deletes this test by name. In production the throw reaches
     *   the service's coroutine exception handler (`PlaybackService.exceptionHandler`), which logs
     *   it and posts an "Internal error" banner; this harness's scope carries a recording
     *   CoroutineExceptionHandler, in the manner of `PlaybackService.exceptionHandler`.
     * TA2: After a rare internal failure at the end of a track, the diagnostics line can keep
     *   showing that ended track's record under the label "Rate Witness" as though the track
     *   were still playing, and the Engine is never told the track has ended, so it refuses to
     *   start the next track until the USB device is unplugged and plugged in again or the app is
     *   restarted (read from the code, not witnessed on a device).
     * TA3: the second of the two declared exceptions to the Rate Witness row gate (`diag.T3` /
     *   `diag.U1`, the `setCurWitnessHistory` entry in `diagnostic_surface_charter_decisions.md`),
     *   filed at the known-issue path above; the Rite of the Single Lifecycle's teardown
     *   ordering is untouched, which is why the cure owes its own Veritas.
     */
    @Test
    fun `a throw in cleanup skips resetSession - the ended session stays published under the live label (declared defect, pinned as it is)`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.setStaticTier(
            source = null,
            render = null,
            device = null,
            resamplerConfig = null,
            transportConfig = transportConfig(),
        )
        val witness = refusedWitness()
        val emitted = mutableListOf<SessionCompletionEvent>()
        val coordinatorEvents = mutableListOf<CoordinatorEvent>()
        val uncaught = CopyOnWriteArrayList<Throwable>()
        runToTeardown(
            publisher, witness, SessionOutcome.ERROR,
            collectDropsWitness = false,
            emitSessionCompleted = { emitted += it },
            cleanupCrossComponentFields = { throw IllegalStateException("cleanup hook failed (test)") },
            dispatchCoordinatorEvent = { coordinatorEvents += it },
            exceptionHandler = CoroutineExceptionHandler { _, throwable -> uncaught += throwable },
        )

        assertEquals("the cleanup throw left the trial coroutine", 1, uncaught.size)
        assertEquals("cleanup hook failed (test)", uncaught.single().message)
        assertEquals("the terminal event was emitted before cleanup began", 1, emitted.size)
        assertTrue("no SessionTerminated reached the coordinator", coordinatorEvents.isEmpty())

        val after = publisher.diagnostics.value
        assertNotNull(
            "resetSession was skipped: the ended session's transport configuration is still published",
            after.transportConfig,
        )
        assertEquals("the ended session's pacing is still published", witness, after.pacing?.setCurWitness)
        assertEquals("the history still carries the record", listOf(witness), after.setCurWitnessHistory)
        assertEquals(
            "the ended session's record shows under the live label",
            "Rate Witness" to witness,
            rateWitnessRowFor(after),
        )
    }
}

/** The raw refusal message `PacedStreamingSession` throws on a REPORTED_DIFFERENT_RATE refusal. */
private val REFUSAL_RAW: String = SetCurRefusalCopy.rawMessage(
    kind = SetCurRefusalKind.REPORTED_DIFFERENT_RATE,
    requestedRateHz = 44_100,
    reportedRateHz = 48_000,
    where = "endpoint=0x01 rc=3 (test)",
)
