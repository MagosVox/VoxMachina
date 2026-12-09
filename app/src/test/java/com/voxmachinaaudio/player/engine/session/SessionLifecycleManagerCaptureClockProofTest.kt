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

import com.voxmachinaaudio.player.audio.AnsweringCause
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.gain.AppliedNormalization
import com.voxmachinaaudio.player.engine.gain.NormalizationLimit
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TrackQueue
import com.voxmachinaaudio.player.engine.regime.ClockProofEvidence
import com.voxmachinaaudio.player.engine.regime.RateSwitchState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The clock verdict the periodic collector publishes when a session's trusted feedback rate was read from
 * the device's capture stream rather than from a feedback endpoint. The REAL [SessionLifecycleManager]
 * collector runs over a fake session whose snapshot carries the transport's feedback fields; the verdict is
 * read from the published pacing diagnostics. The session rate differs from the scan rate and no readback
 * exists, so feedback is the only evidence available.
 */
class SessionLifecycleManagerCaptureClockProofTest {

    private class HeldSession(snapshot: SessionSnapshot) : StreamingSession {
        override val state = MutableStateFlow(SessionState.IDLE)
        private val backing = MutableStateFlow<SessionSnapshot?>(snapshot)
        override val snapshots: StateFlow<SessionSnapshot?> = backing
        val gate = CountDownLatch(1)
        override fun start() {
            (state as MutableStateFlow).value = SessionState.STREAMING
            gate.await(10, TimeUnit.SECONDS)
        }
        override fun stop() { (state as MutableStateFlow).value = SessionState.CANCELLED }
        override fun pause() {}
        override fun resume() {}
        override fun seekTo(framePosition: Long) {}
        override fun terminalOutcome(): SessionOutcome = SessionOutcome.COMPLETED
        override fun lastError(): String? = null
    }

    private val spec = StreamSpec(
        sampleRateHz = 96_000, channelCount = 2, subslotSize = 4, bitResolution = 32,
        payloadFormat = PayloadFormat.S32_LE, endpointAddress = 0x01, feedbackEndpointAddress = -1,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    private fun slm(publisher: EngineDiagnosticsPublisher) = SessionLifecycleManager(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        diagnosticsPublisher = publisher,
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
        getQueueSnapshot = { TrackQueue(emptyList(), 0, RepeatMode.OFF, ShuffleMode.OFF, null) },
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
        getCurrentSpec = { null },
        getCurrentScannerResult = { null },
        getProvisionalSetCurAttempted = { false },
        getProvisionalSetCurAccepted = { false },
        getProvisionalRequestedRateHz = { 0 },
        getPendingTransitionCount = { 0 },
        getReplayGainLinear = { 1.0f },
        getActiveDigitalNormalization = { null },
        getLoudnessApplied = { AppliedNormalization(0f, 0f, NormalizationLimit.NONE) },
        getRgSink = { RgSink.DISABLED },
        getNormalizationSource = { NormalizationSource.NONE },
        cancelSessionCreationJob = { },
        humanizeSessionError = { EngineError(0L, ErrorCode.TRANSPORT_ERROR, it.message ?: "test") },
        stopStagedDsdPipeline = { },
        onModulatorCostVerdict = { _, _ -> },
        onModulatorOverload = { },
        onModulatorNonFinite = { }, onDecodeEndedAtShapeChange = { },
        cleanupCrossComponentFields = { },
    )

    private fun publishedVerdict(
        trusted: Boolean, deviationPpm: Int, capture: Boolean,
    ): Pair<RateSwitchState?, ClockProofEvidence?> {
        val publisher = EngineDiagnosticsPublisher()
        val snapshot = SessionSnapshot(
            transport = TransportDiagnostics(
                feedbackTrusted = trusted, feedbackRateDeviationPpm = deviationPpm,
                answeringCause = if (capture) AnsweringCause.ARMED else AnsweringCause.OFF,
            ),
            session = SessionDiagnostics(
                framesEmitted = 0L, targetFrames = 200_000L, elapsedMs = 0L, framesPerChunk = 512,
                driftNs = 0L, peakDriftNs = 0L, lateChunkCount = 0L,
            ),
        )
        val session = HeldSession(snapshot)
        val slm = slm(publisher)
        slm.activeSession = session
        slm.activeSessionSpec = spec
        slm.executeStartSession("capture-clock-proof-test")
        try {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (publisher.diagnostics.value.pacing == null && System.nanoTime() < deadline) Thread.sleep(10)
            val pacing = publisher.diagnostics.value.pacing
            assertNotNull("the collector published pacing while the session ran", pacing)
            return pacing!!.clockProofState to pacing.clockProofEvidence
        } finally {
            session.gate.countDown()
        }
    }

    // TA1 (what tested): trusted feedback within 2 percent, read from an explicit endpoint, is FEEDBACK_MATCH.
    // TA2 (user-observable): a DAC with a feedback endpoint still earns the confirmed-rate verdict as before.
    // TA3: the explicit path is functionally untouched.
    @Test
    fun `an explicit trusted rate within the band earns the feedback match`() {
        val (state, evidence) = publishedVerdict(trusted = true, deviationPpm = 150, capture = false)
        assertEquals(RateSwitchState.DIGITALLY_CONFIRMED, state)
        assertEquals(ClockProofEvidence.FEEDBACK_MATCH, evidence)
    }

    // TA1: an explicit trusted rate more than 2 percent off is still FEEDBACK_MISMATCH and PROVEN_LOCKED.
    // TA3: same as above.
    @Test
    fun `an explicit trusted rate outside the band still earns the feedback mismatch`() {
        val (state, evidence) = publishedVerdict(trusted = true, deviationPpm = 30_000, capture = false)
        assertEquals(RateSwitchState.PROVEN_LOCKED, state)
        assertEquals(ClockProofEvidence.FEEDBACK_MISMATCH, evidence)
    }

    // TA1: the same trusted, in-band figures read from the capture stream give no evidence at all.
    // TA2: the app never claims the DAC confirmed the rate on the strength of a capture clock that may be
    //   another clock; the Rate Switch line stays unproven.
    // TA3: clock-proof withholding (SessionLifecycleManager passes feedbackTrusted && !feedbackSourceCapture).
    @Test
    fun `a capture-sourced trusted rate never earns the feedback match`() {
        val (state, evidence) = publishedVerdict(trusted = true, deviationPpm = 150, capture = true)
        assertEquals(RateSwitchState.UNPROVEN, state)
        assertEquals(ClockProofEvidence.NONE, evidence)
    }

    // TA1: a capture-sourced trusted rate far from nominal earns neither a match nor a mismatch.
    @Test
    fun `a capture-sourced trusted rate outside the band earns no mismatch either`() {
        val (state, evidence) = publishedVerdict(trusted = true, deviationPpm = 30_000, capture = true)
        assertEquals(RateSwitchState.UNPROVEN, state)
        assertEquals(ClockProofEvidence.NONE, evidence)
    }
}
