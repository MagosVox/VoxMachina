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

import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.gain.NormalizationLimit
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.queue.TrackQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Legible Gain — Gate B seam test.
 *
 * Exercises the REAL [SessionLifecycleManager.launchSnapshotCollection] periodic-tier
 * projection — the site (~SessionLifecycleManager.kt, "Rite of the Legible Gain (Gate B
 * rework, INV-LG-B7)" comment) that populates [PacingDiagnostics.replayGainDb],
 * [PacingDiagnostics.loudnessDb], and [PacingDiagnostics.rgSink] from the
 * `getReplayGainLinear`/`getLoudnessDb`/`getRgSink`/`getNormalizationSource` lambdas
 * wired in [com.voxmachinaaudio.player.engine.PlaybackEngine]. Not a
 * formatter-against-fixture test — a real [StreamingSession.snapshots] emission is fed
 * through the SLM and the resulting [EngineDiagnosticsPublisher.diagnostics] emission is
 * captured, mirroring [SessionLifecycleCleanupTest]'s own harness shape.
 *
 * **Gate B rework (INV-LG-B7):** the first Gate B build gated `active` in the screen/
 * exporter on the DIGITAL-only `activeDigitalNormalization` — null on HARDWARE, so the
 * `Hardware · x dB` rows (Gate B's entire purpose) never rendered (P0-α). It also left
 * `replayGainDb`/`loudnessDb` ungated by source, so a stale value could survive a source
 * switch (P0-β). This suite now source-gates BOTH fields at the projection site against
 * the RAW live `normalizationSource`, on EITHER sink — the critical case being
 * HARDWARE-active rendering non-null (below), and a source switch nulling the stale field.
 *
 * **Why a side-channel collector, not `.value` at the end.** [SessionLifecycleManager
 * .cleanupSessionState] calls `diagnosticsPublisher.resetSession()` in the session's
 * `finally` block — real, correct production behavior (diagnostics don't outlive the
 * session they describe) — which races out a bare end-of-test `.value` read. This harness
 * collects [EngineDiagnosticsPublisher.diagnostics] concurrently and captures the first
 * non-null `pacing` it observes, the same value the Advanced Diagnostics screen and the
 * exporter would have observed while the session was live.
 */
class SessionLifecycleManagerLegibleGainPacingTest {

    /**
     * Session whose `snapshots` StateFlow is pre-seeded BEFORE
     * [SessionLifecycleManager.executeStartSession] runs. `start()` blocks briefly
     * (bounded wait, not a bare sleep race) so the already-launched
     * `launchSnapshotCollection` child coroutine — started on the same
     * `Dispatchers.IO` scope one line before `session.start()` in
     * `runSessionPacingLoop` — gets scheduled and processes the current StateFlow
     * value (StateFlow delivers its held value to a new collector immediately;
     * pre-seeding means there is no race on WHEN the value is written, only on
     * whether the collector coroutine got CPU time before `snapshotJob?.cancel()`
     * fires right after `start()` returns).
     */
    private class SnapshotDrivenSession : StreamingSession {
        override val state = MutableStateFlow(SessionState.IDLE)
        override val snapshots = MutableStateFlow<SessionSnapshot?>(null)
        override fun start() {
            (state as MutableStateFlow).value = SessionState.STREAMING
            // Bounded wait for the collector to observe the pre-seeded snapshot —
            // NOT asserting completion here, just yielding real wall-clock time to
            // the Dispatchers.IO thread pool before this synchronous call returns
            // and the caller cancels snapshotJob / tears down the session.
            CountDownLatch(1).await(150, TimeUnit.MILLISECONDS)
        }
        override fun stop() { (state as MutableStateFlow).value = SessionState.CANCELLED }
        override fun pause() {}
        override fun resume() {}
        override fun seekTo(framePosition: Long) {}
        override fun terminalOutcome(): SessionOutcome = SessionOutcome.COMPLETED
        override fun lastError(): String? = null
    }

    private fun minimalSnapshot(): SessionSnapshot = SessionSnapshot(
        transport = TransportDiagnostics(),
        session = SessionDiagnostics(
            framesEmitted = 1000L,
            targetFrames = 200_000L,
            elapsedMs = 20L,
            framesPerChunk = 512,
            driftNs = 0L,
            peakDriftNs = 0L,
            lateChunkCount = 0L,
        ),
    )

    private fun buildSLM(
        diagnosticsPublisher: EngineDiagnosticsPublisher,
        getLoudnessDb: () -> Float,
        getRgSink: () -> RgSink,
        getNormalizationSource: () -> NormalizationSource = { NormalizationSource.NONE },
        getReplayGainLinear: () -> Float = { 1.0f },
        limit: NormalizationLimit = NormalizationLimit.NONE,
        returnedDb: Float = 0f,
    ): SessionLifecycleManager {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return SessionLifecycleManager(
            scope = scope,
            diagnosticsPublisher = diagnosticsPublisher,
            onSessionActiveChangedCallback = { null },
            onSessionEndedCallback = { null },
            getScrobbleListener = { null },
            getActiveScrobbleMetadata = { null },
            getScrobbleEndedViaTransition = { false },
            setScrobbleEndedViaTransition = { },
            emitSessionCompleted = { },
            dispatchCoordinatorEvent = { },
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
            getCurrentSampleRateHz = { 48000 },
            getLastKnownOutputRateHz = { 48000 },
            getCurrentSpec = { null },
            getCurrentScannerResult = { null },
            getProvisionalSetCurAttempted = { false },
            getProvisionalSetCurAccepted = { false },
            getProvisionalRequestedRateHz = { 0 },
            getPendingTransitionCount = { 0 },
            getReplayGainLinear = getReplayGainLinear,
            getActiveDigitalNormalization = { null },
            getLoudnessApplied = { com.voxmachinaaudio.player.engine.gain.AppliedNormalization(getLoudnessDb(), returnedDb, limit) },
            getRgSink = getRgSink,
            getNormalizationSource = getNormalizationSource,
            cancelSessionCreationJob = { },
            humanizeSessionError = { EngineError(0L, ErrorCode.TRANSPORT_ERROR, it.message ?: "test") },
            stopStagedDsdPipeline = { },
            // Gate 2-B: the modulator seat's two hand-offs are REQUIRED constructor parameters; this test's subject is not that seat.
            onModulatorCostVerdict = { _, _ -> },
            onModulatorOverload = { },
            onModulatorNonFinite = { }, onDecodeEndedAtShapeChange = { },
            cleanupCrossComponentFields = { },
        )
    }

    /**
     * Drives one snapshot through the SLM and returns the first non-null
     * [PacingDiagnostics] observed on [EngineDiagnosticsPublisher.diagnostics] — captured
     * via a side-channel collector so the session's own end-of-life
     * `diagnosticsPublisher.resetSession()` (real production behavior) cannot race out
     * the assertion.
     */
    private fun runOneSnapshot(
        getLoudnessDb: () -> Float,
        getRgSink: () -> RgSink,
        getNormalizationSource: () -> NormalizationSource = { NormalizationSource.NONE },
        getReplayGainLinear: () -> Float = { 1.0f },
        limit: NormalizationLimit = NormalizationLimit.NONE,
        returnedDb: Float = 0f,
    ): PacingDiagnostics? {
        val diagnosticsPublisher = EngineDiagnosticsPublisher()
        val slm = buildSLM(
            diagnosticsPublisher, getLoudnessDb, getRgSink, getNormalizationSource, getReplayGainLinear, limit, returnedDb,
        )
        val session = SnapshotDrivenSession()
        // Pre-seed BEFORE start — see SnapshotDrivenSession KDoc for why ordering matters.
        (session.snapshots as MutableStateFlow).value = minimalSnapshot()

        val observedPacing = AtomicReference<PacingDiagnostics?>(null)
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val collectorJob: Job = collectorScope.launch {
            diagnosticsPublisher.diagnostics.collect { diag ->
                if (diag.pacing != null) {
                    observedPacing.compareAndSet(null, diag.pacing)
                }
            }
        }

        slm.activeSession = session
        slm.executeStartSession("legible-gain-test")
        // executeStartSession's trialJob completes the session synchronously (session.start()
        // blocks ~150ms then returns COMPLETED) — join it so both the periodic-tier
        // publish AND the finally block's resetSession() cleanup have run before we stop
        // the side-channel collector.
        slm.trialJob?.let { job ->
            var waited = 0
            while (job.isActive && waited < 2000) {
                Thread.sleep(20)
                waited += 20
            }
        }
        collectorJob.cancel()
        return observedPacing.get()
    }

    // ---- INV-LG-B7: HARDWARE-active render (the critical missing case — P0-α) ----

    @Test
    fun `LOUDNESS source plus HARDWARE sink carries non-null loudnessDb (P0-alpha fix)`() {
        val pacing = runOneSnapshot(
            getLoudnessDb = { -4.0f },
            getRgSink = { RgSink.HARDWARE },
            getNormalizationSource = { NormalizationSource.LOUDNESS },
        )
        assertNotNull("expected a periodic-tier emission with pacing populated", pacing)
        assertEquals(-4.0f, pacing?.loudnessDb)
        assertEquals(RgSink.HARDWARE, pacing?.rgSink)
        // The row's `active` gate (AdvancedDiagnosticsScreen) is `loudnessDb != null` —
        // this proves the row renders "Hardware · -4.00 dB", not "Inactive".
        assertEquals(
            "Hardware · -4.00 dB",
            com.voxmachinaaudio.player.ui.screens.formatLegibleGainRow(
                active = pacing?.loudnessDb != null,
                sink = pacing!!.rgSink,
                gainDb = pacing.loudnessDb,
            ),
        )
    }

    @Test
    fun `REPLAYGAIN source plus HARDWARE sink carries non-null replayGainDb (P0-alpha fix)`() {
        val pacing = runOneSnapshot(
            getLoudnessDb = { 0f },
            getRgSink = { RgSink.HARDWARE },
            getNormalizationSource = { NormalizationSource.REPLAYGAIN },
            getReplayGainLinear = { 0.5f },
        )
        assertNotNull("expected a periodic-tier emission with pacing populated", pacing)
        assertNotNull("replayGainDb must be non-null on REPLAYGAIN+HARDWARE", pacing?.replayGainDb)
        assertEquals(RgSink.HARDWARE, pacing?.rgSink)
        assertEquals(
            "Hardware · " + "%.2f".format(pacing!!.replayGainDb) + " dB",
            com.voxmachinaaudio.player.ui.screens.formatLegibleGainRow(
                active = pacing.replayGainDb != null,
                sink = pacing.rgSink,
                gainDb = pacing.replayGainDb,
            ),
        )
    }

    // ---- INV-LG-B7: source-switch staleness (P0-beta) ----

    @Test
    fun `switching liveSource from LOUDNESS to REPLAYGAIN nulls the stale loudnessDb`() {
        val loudnessActive = runOneSnapshot(
            getLoudnessDb = { -4.0f },
            getRgSink = { RgSink.DIGITAL },
            getNormalizationSource = { NormalizationSource.LOUDNESS },
        )
        assertNotNull(loudnessActive?.loudnessDb)
        assertNull(loudnessActive?.replayGainDb)

        val switchedToRg = runOneSnapshot(
            getLoudnessDb = { -4.0f }, // linear scalar still non-unity — must NOT leak through
            getRgSink = { RgSink.DIGITAL },
            getNormalizationSource = { NormalizationSource.REPLAYGAIN },
            getReplayGainLinear = { 0.7f },
        )
        assertNull(
            "loudnessDb must be null once liveSource switches away from LOUDNESS " +
                "(INV-LG-B7 — no cross-source contradiction / stale export)",
            switchedToRg?.loudnessDb,
        )
        assertNotNull(switchedToRg?.replayGainDb)
    }

    // ---- Idle / no-gain floor ----

    @Test
    fun `zero loudness linear (unity, no gain) yields null loudnessDb`() {
        val pacing = runOneSnapshot(
            getLoudnessDb = { 0f },
            getRgSink = { RgSink.DISABLED },
            getNormalizationSource = { NormalizationSource.NONE },
        )
        assertNotNull("expected a periodic-tier emission with pacing populated", pacing)
        assertNull(pacing?.loudnessDb)
        assertEquals(RgSink.DISABLED, pacing?.rgSink)
    }

    // ---- DIGITAL regression floor ----

    @Test
    fun `DIGITAL sink carried through when LOUDNESS is the active source`() {
        val pacing = runOneSnapshot(
            getLoudnessDb = { -2.5f },
            getRgSink = { RgSink.DIGITAL },
            getNormalizationSource = { NormalizationSource.LOUDNESS },
        )
        assertNotNull("expected a periodic-tier emission with pacing populated", pacing)
        assertEquals(-2.5f, pacing?.loudnessDb)
        assertEquals(RgSink.DIGITAL, pacing?.rgSink)
    }

    @Test
    fun `LOUDNESS linear active but source is REPLAYGAIN yields null loudnessDb (source-gate floor)`() {
        val pacing = runOneSnapshot(
            getLoudnessDb = { -2.5f },
            getRgSink = { RgSink.DIGITAL },
            getNormalizationSource = { NormalizationSource.REPLAYGAIN },
            getReplayGainLinear = { 0.8f },
        )
        assertNotNull("expected a periodic-tier emission with pacing populated", pacing)
        assertNull(pacing?.loudnessDb)
        assertNotNull(pacing?.replayGainDb)
    }

    // ---- Rite of the Returned Level (L5): the applied read carries the limit and the returned credit, source-gated with loudnessDb ----

    @Test
    fun `LOUDNESS source carries the limit and the returned credit from the one applied read`() {
        val pacing = runOneSnapshot(
            getLoudnessDb = { -3.0f },
            getRgSink = { RgSink.DIGITAL },
            getNormalizationSource = { NormalizationSource.LOUDNESS },
            limit = NormalizationLimit.PEAK_CEILING,
            returnedDb = 2.5f,
        )
        assertNotNull(pacing)
        assertEquals(-3.0f, pacing?.loudnessDb)
        assertEquals(NormalizationLimit.PEAK_CEILING, pacing?.loudnessLimit)
        assertEquals(2.5f, pacing?.loudnessReturnedDb)
    }

    @Test
    fun `a non-LOUDNESS source nulls the limit and the returned credit with loudnessDb`() {
        val pacing = runOneSnapshot(
            getLoudnessDb = { -3.0f },
            getRgSink = { RgSink.DIGITAL },
            getNormalizationSource = { NormalizationSource.REPLAYGAIN },
            getReplayGainLinear = { 0.8f },
            limit = NormalizationLimit.NO_PEAK,
            returnedDb = 2.5f,
        )
        assertNotNull(pacing)
        assertNull(pacing?.loudnessDb)
        assertNull(pacing?.loudnessLimit)
        assertNull(pacing?.loudnessReturnedDb)
    }

    @Test
    fun `C4 a zero applied level under LOUDNESS with a limit reports 0 dB and the limit, so the Legible Gain row is active with its suffix`() {
        // The level is reported at 0.00 dB when a limit held it, so the row can state why; loudnessReturnedDb is gated on the source alone.
        val pacing = runOneSnapshot(
            getLoudnessDb = { 0f },
            getRgSink = { RgSink.DIGITAL },
            getNormalizationSource = { NormalizationSource.LOUDNESS },
            limit = NormalizationLimit.NO_PEAK,
            returnedDb = 0f,
        )
        assertNotNull(pacing)
        assertEquals(0f, pacing?.loudnessDb)
        assertEquals(NormalizationLimit.NO_PEAK, pacing?.loudnessLimit)
        assertEquals(0f, pacing?.loudnessReturnedDb)
        assertEquals(
            "Digital · 0.00 dB · boost withheld, no valid peak",
            com.voxmachinaaudio.player.ui.screens.formatLegibleGainRow(
                active = pacing?.loudnessDb != null, sink = RgSink.DIGITAL, gainDb = pacing?.loudnessDb, limit = pacing?.loudnessLimit,
            ),
        )
    }

    @Test
    fun `a zero applied level under LOUDNESS with no limit is inactive (loudnessDb null), the limit NONE`() {
        val pacing = runOneSnapshot(
            getLoudnessDb = { 0f },
            getRgSink = { RgSink.DIGITAL },
            getNormalizationSource = { NormalizationSource.LOUDNESS },
            limit = NormalizationLimit.NONE,
            returnedDb = 0f,
        )
        assertNotNull(pacing)
        assertNull(pacing?.loudnessDb)
        assertEquals(NormalizationLimit.NONE, pacing?.loudnessLimit)
    }
}
