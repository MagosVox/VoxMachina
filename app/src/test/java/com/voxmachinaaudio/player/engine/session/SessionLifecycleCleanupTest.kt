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

import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.SessionCompletionEvent
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.queue.QueueEvent
import com.voxmachinaaudio.player.engine.queue.TrackQueue
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Proof artifact for the Rite of Single Ownership CAS gate.
 *
 * Exercises the full path: executeStartSession → trialJob → session.start() →
 * session completes → finally block → cleanupOwnerClaimed CAS → cleanupSessionState →
 * cleanupCrossComponentFields → dispatchCoordinatorEvent(SessionTerminated).
 *
 * Veritas P0-1 resolution.
 */
class SessionLifecycleCleanupTest {

    /** Minimal mock session that completes immediately on start(). */
    private class ImmediateSession(
        private val outcome: SessionOutcome = SessionOutcome.COMPLETED,
    ) : StreamingSession {
        override val state = MutableStateFlow(SessionState.IDLE)
        override val snapshots = MutableStateFlow<SessionSnapshot?>(null)
        override fun start() {
            (state as MutableStateFlow).value = SessionState.STREAMING
            // Simulate immediate completion
            (state as MutableStateFlow).value = SessionState.COMPLETED
        }
        override fun stop() { (state as MutableStateFlow).value = SessionState.CANCELLED }
        override fun pause() {}
        override fun resume() {}
        override fun seekTo(framePosition: Long) {}
        override fun terminalOutcome(): SessionOutcome = outcome
        override fun lastError(): String? = null
    }

    private fun buildSLM(
        cleanupCalled: AtomicBoolean = AtomicBoolean(false),
        terminatedEvents: MutableList<CoordinatorEvent> = mutableListOf(),
        onSessionActiveChangedLog: MutableList<Boolean> = mutableListOf(),
        onSessionEndedLog: MutableList<Boolean> = mutableListOf(),
    ): SessionLifecycleManager {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return SessionLifecycleManager(
            scope = scope,
            diagnosticsPublisher = EngineDiagnosticsPublisher(),
            onSessionActiveChangedCallback = { { active -> onSessionActiveChangedLog.add(active) } },
            onSessionEndedCallback = { { userInit -> onSessionEndedLog.add(userInit) } },
            getScrobbleListener = { null },
            getActiveScrobbleMetadata = { null },
            getScrobbleEndedViaTransition = { false },
            setScrobbleEndedViaTransition = { },
            emitSessionCompleted = { },
            dispatchCoordinatorEvent = { event ->
                synchronized(terminatedEvents) { terminatedEvents.add(event) }
            },
            updateCoordinatorSessionSnapshot = { },
            publishCoordinatorSnapshot = { },
            addCoordinatorError = { },
            dispatchQueueEvent = { },
            getQueueMode = { false },
            getQueueSessionGeneration = { -1L },
            getCurrentGeneration = { -1L },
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
            cancelSessionCreationJob = { },
            humanizeSessionError = { EngineError(0L, ErrorCode.TRANSPORT_ERROR, it.message ?: "test") },
            stopStagedDsdPipeline = { },
            // Gate 2-B: the modulator seat's two hand-offs are REQUIRED constructor parameters; this test's subject is not that seat.
            onModulatorCostVerdict = { _, _ -> },
            onModulatorOverload = { },
            onModulatorNonFinite = { }, onDecodeEndedAtShapeChange = { },
            cleanupCrossComponentFields = { cleanupCalled.set(true) },
        )
    }

    @Test
    fun `CAS gate cleanup runs exactly once on normal completion`() {
        val cleanupCalled = AtomicBoolean(false)
        val terminatedEvents = mutableListOf<CoordinatorEvent>()
        val activeChangedLog = mutableListOf<Boolean>()
        val endedLog = mutableListOf<Boolean>()

        val slm = buildSLM(cleanupCalled, terminatedEvents, activeChangedLog, endedLog)
        slm.activeSession = ImmediateSession()

        slm.executeStartSession("test-trial")

        // Veritas Round 2 fix: capture Job ref BEFORE it can be nulled by
        // the finally block (SLM:472 nulls trialJob before dispatching).
        val job = slm.trialJob
        runBlocking { job?.join() }

        assertTrue("cleanupCrossComponentFields must be called", cleanupCalled.get())
        // Allow IO dispatch to complete after join (trialJob = null happens
        // before dispatchCoordinatorEvent in the finally block).
        Thread.sleep(50)
        assertEquals("SessionTerminated dispatched exactly once", 1,
            synchronized(terminatedEvents) {
                terminatedEvents.count { it is CoordinatorEvent.SessionTerminated }
            })
        // Session deactivated
        assertFalse("sessionActive must be false after cleanup", slm.sessionActive.value)
        assertFalse("sessionPaused must be false after cleanup", slm.sessionPaused.value)
        // Callbacks fired: active(true) at start, active(false) at cleanup
        assertTrue("onSessionActiveChanged(true) at start", activeChangedLog.contains(true))
        assertTrue("onSessionActiveChanged(false) at cleanup", activeChangedLog.contains(false))
        assertTrue("onSessionEnded called", endedLog.isNotEmpty())
    }

    @Test
    fun `CAS gate cleanup runs exactly once on invalidation with null trialJob`() {
        val cleanupCalled = AtomicBoolean(false)
        val terminatedEvents = mutableListOf<CoordinatorEvent>()
        val slm = buildSLM(cleanupCalled, terminatedEvents)

        // No session active, no trialJob — the fallback path fires
        slm.executeInvalidateSession()

        assertTrue("cleanupCrossComponentFields must be called via fallback CAS",
            cleanupCalled.get())
        assertFalse("sessionActive must be false", slm.sessionActive.value)
    }

    @Test
    fun `CAS gate prevents double cleanup from concurrent invalidation`() {
        val cleanupCount = AtomicInteger(0)
        val slm = buildSLM(cleanupCalled = AtomicBoolean(false)).let { base ->
            // Rebuild with a counting cleanup callback
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            SessionLifecycleManager(
                scope = scope,
                diagnosticsPublisher = EngineDiagnosticsPublisher(),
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
                cancelSessionCreationJob = { },
                humanizeSessionError = { EngineError(0L, ErrorCode.TRANSPORT_ERROR, "test") },
                stopStagedDsdPipeline = { },
                // Gate 2-B: the modulator seat's two hand-offs are REQUIRED constructor parameters; this test's subject is not that seat.
                onModulatorCostVerdict = { _, _ -> },
                onModulatorOverload = { },
                onModulatorNonFinite = { }, onDecodeEndedAtShapeChange = { },
                cleanupCrossComponentFields = { cleanupCount.incrementAndGet() },
            )
        }

        // Slow session that blocks start() briefly
        val session = object : StreamingSession {
            override val state = MutableStateFlow(SessionState.IDLE)
            override val snapshots = MutableStateFlow<SessionSnapshot?>(null)
            override fun start() {
                (state as MutableStateFlow).value = SessionState.STREAMING
                Thread.sleep(100) // Give invalidation time to race
                (state as MutableStateFlow).value = SessionState.COMPLETED
            }
            override fun stop() { (state as MutableStateFlow).value = SessionState.CANCELLED }
            override fun pause() {}
            override fun resume() {}
            override fun seekTo(framePosition: Long) {}
            override fun terminalOutcome(): SessionOutcome = SessionOutcome.COMPLETED
            override fun lastError(): String? = null
        }

        slm.activeSession = session
        slm.executeStartSession("race-test")

        // Capture Job ref before it can be nulled
        val job = slm.trialJob

        // Immediately invalidate from "Main" while trialJob is running on IO
        Thread.sleep(20) // Let trialJob launch
        slm.executeInvalidateSession()

        // Wait for trialJob to complete
        runBlocking { job?.join() }

        assertEquals("cleanupCrossComponentFields called exactly once despite race",
            1, cleanupCount.get())
    }

    @Test
    fun `pipeline fields nulled after cleanup`() {
        val cleanupCalled = AtomicBoolean(false)
        val slm = buildSLM(cleanupCalled)
        slm.activeSession = ImmediateSession()
        slm.activeRenderMetadata = null // just verify it's accessible
        slm.activeTransportRegime = null

        slm.executeStartSession("pipeline-test")
        val job = slm.trialJob
        runBlocking { job?.join() }

        assertNull("activeSession nulled", slm.activeSession)
        assertNull("activeSessionPipeline nulled", slm.activeSessionPipeline)
        assertNull("activeByteSessionPipeline nulled", slm.activeByteSessionPipeline)
        assertNull("activeDsdPipeline nulled", slm.activeDsdPipeline)
        assertNull("activeSwappableSource nulled", slm.activeSwappableSource)
        assertEquals("trackOffsetFrames reset", 0L, slm.trackOffsetFrames)
        assertEquals("currentTrackDurationFrames reset", 0L, slm.currentTrackDurationFrames)
    }
}
