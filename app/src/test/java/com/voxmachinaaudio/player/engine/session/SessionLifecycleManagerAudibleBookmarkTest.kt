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
import com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.RecoveryBookmark
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TrackQueue
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Woven Passage G1c fold round 2 (CII-9b): the recovery bookmark readers of [SessionLifecycleManager] record the
 * AUDIBLE track's queue index, from the `getAudibleQueueIndex` seam, and A's deployed frame from the pacing
 * snapshot. Three readers are driven for real: the detach reader (`executeInvalidateSession`), the crash reader
 * (`handleSessionError`), and the terminal reader (`handleSessionSuccess`'s non-user-initiated block, reached by a
 * session that ends with outcome ERROR). The fourth reader, PlaybackEngine.prepareUsbHandoff, needs the full engine
 * and stays a declared source pin in `QueueEventBridgePassagePointerReturnTest`.
 *
 * RIG: the REAL manager over inert collaborators (the sibling `SealedTerminalEmissionTest` idiom); DECLARED fakes
 * (TA3): every collaborator callback is a no-op except the queue snapshot (pointer on B at index 2 of [Z, A, B,
 * C]), `getQueueMode` (true), `setRecoveryBookmark` (captured), the publisher's pacing (deployed 96000 frames at
 * 48000 Hz = 2000 ms, A-relative), and three stub sessions. The audible-index seam is a lambda standing for the
 * bridge's resolver; the resolver itself is proven in `QueueEventBridgePassagePointerReturnTest`.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class SessionLifecycleManagerAudibleBookmarkTest {

    private val deployed = 96_000L
    private fun track(n: String) = OneFilePlaybackRequest(uriString = "content://t/$n", displayName = n)
    private val queue = TrackQueue(listOf(track("z"), track("a"), track("b"), track("c")), 2, RepeatMode.OFF, ShuffleMode.OFF, null)

    private fun pacing() = PacingDiagnostics(
        framesEmitted = 500_000L, targetFrames = 1_000_000L, elapsedMs = 0L,
        framesPerChunk = 0, driftNs = 0L, peakDriftNs = 0L,
        peakPositiveDriftNs = 0L, positiveDriftOver250usCount = 0L,
        positiveDriftOver500usCount = 0L, positiveDriftOver1msCount = 0L,
        positiveDriftOver2msCount = 0L, lateChunkCount = 0L,
        emptyReadCount = 0L, firstFrameArrivalMs = null, preRollFrames = 0L,
        sessionThreadPriority = 0, wakeLockHeld = false,
        trackDeployedFrames = deployed,
    )

    private fun publish(p: EngineDiagnosticsPublisher) = p.updatePeriodicTier(null, pacing())

    /** Blocks in start() until released: lets the detach reader run with the session active. */
    private class BlockingSession(private val latch: CountDownLatch = CountDownLatch(1)) : StreamingSession {
        val started = AtomicBoolean(false)
        override val state = MutableStateFlow(SessionState.IDLE)
        override val snapshots = MutableStateFlow<SessionSnapshot?>(null)
        override fun start() {
            started.set(true); state.value = SessionState.STREAMING
            latch.await(2, TimeUnit.SECONDS); state.value = SessionState.COMPLETED
        }
        override fun stop() { state.value = SessionState.CANCELLED }
        override fun pause() {}
        override fun resume() {}
        override fun seekTo(framePosition: Long) {}
        override fun terminalOutcome(): SessionOutcome = SessionOutcome.COMPLETED
        override fun lastError(): String? = null
        fun release() = latch.countDown()
    }

    /** Publishes the pacing, then fails (the crash reader) or ends with outcome ERROR (the terminal reader). */
    private class EndingSession(
        private val publisher: EngineDiagnosticsPublisher,
        private val pacing: PacingDiagnostics,
        private val throwFromStart: Boolean,
    ) : StreamingSession {
        override val state = MutableStateFlow(SessionState.IDLE)
        override val snapshots = MutableStateFlow<SessionSnapshot?>(null)
        override fun start() {
            state.value = SessionState.STREAMING
            publisher.updatePeriodicTier(null, pacing)
            if (throwFromStart) throw RuntimeException("Simulated crash")
            state.value = SessionState.COMPLETED
        }
        override fun stop() { state.value = SessionState.CANCELLED }
        override fun pause() {}
        override fun resume() {}
        override fun seekTo(framePosition: Long) {}
        override fun terminalOutcome(): SessionOutcome = SessionOutcome.ERROR
        override fun lastError(): String? = "Simulated error"
    }

    /** [audible] null: the constructor's DEFAULT is used (the argument is omitted). */
    private fun build(
        publisher: EngineDiagnosticsPublisher,
        bookmarks: CopyOnWriteArrayList<RecoveryBookmark?>,
        audible: (() -> Int)?,
    ): SessionLifecycleManager {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return if (audible != null) SessionLifecycleManager(
            scope = scope, diagnosticsPublisher = publisher,
            onSessionActiveChangedCallback = { { } }, onSessionEndedCallback = { { } },
            getScrobbleListener = { null }, getActiveScrobbleMetadata = { null },
            getScrobbleEndedViaTransition = { false }, setScrobbleEndedViaTransition = { },
            emitSessionCompleted = { }, dispatchCoordinatorEvent = { }, updateCoordinatorSessionSnapshot = { },
            publishCoordinatorSnapshot = { }, addCoordinatorError = { }, dispatchQueueEvent = { },
            getQueueMode = { true }, getQueueSessionGeneration = { -1L }, getCurrentGeneration = { -1L },
            getQueueSnapshot = { queue }, getAudibleQueueIndex = audible,
            getFileMode = { false }, setFileMode = { }, getOrchestrator = { null }, publishWorkflowSnapshot = { },
            getRecoveryBookmark = { null }, setRecoveryBookmark = { bookmarks.add(it) },
            getPendingRecoverySeekMs = { null }, setPendingRecoverySeekMs = { },
            getPendingStartSeekFrame = { null }, setPendingStartSeekFrame = { },
            getPendingStartSeekPositionMs = { null }, setPendingStartSeekPositionMs = { },
            getPendingStartPaused = { false }, setPendingStartPaused = { }, seekTo = { },
            getCurrentSampleRateHz = { 48000 }, getLastKnownOutputRateHz = { 48000 },
            getCurrentSpec = { null }, getCurrentScannerResult = { null },
            getProvisionalSetCurAttempted = { false }, getProvisionalSetCurAccepted = { false },
            getProvisionalRequestedRateHz = { 0 }, getPendingTransitionCount = { 0 },
            getReplayGainLinear = { 1.0f }, getActiveDigitalNormalization = { null }, getLoudnessApplied = { com.voxmachinaaudio.player.engine.gain.AppliedNormalization(0f, 0f, com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NONE) },
            getRgSink = { com.voxmachinaaudio.player.engine.gain.RgSink.DISABLED },
            getNormalizationSource = { com.voxmachinaaudio.player.engine.gain.NormalizationSource.NONE },
            cancelSessionCreationJob = { },
            humanizeSessionError = { EngineError(0L, ErrorCode.TRANSPORT_ERROR, it.message ?: "test") },
            stopStagedDsdPipeline = { }, onModulatorCostVerdict = { _, _ -> }, onModulatorOverload = { },
            onModulatorNonFinite = { }, onDecodeEndedAtShapeChange = { }, cleanupCrossComponentFields = { },
        ) else SessionLifecycleManager(
            scope = scope, diagnosticsPublisher = publisher,
            onSessionActiveChangedCallback = { { } }, onSessionEndedCallback = { { } },
            getScrobbleListener = { null }, getActiveScrobbleMetadata = { null },
            getScrobbleEndedViaTransition = { false }, setScrobbleEndedViaTransition = { },
            emitSessionCompleted = { }, dispatchCoordinatorEvent = { }, updateCoordinatorSessionSnapshot = { },
            publishCoordinatorSnapshot = { }, addCoordinatorError = { }, dispatchQueueEvent = { },
            getQueueMode = { true }, getQueueSessionGeneration = { -1L }, getCurrentGeneration = { -1L },
            getQueueSnapshot = { queue },
            getFileMode = { false }, setFileMode = { }, getOrchestrator = { null }, publishWorkflowSnapshot = { },
            getRecoveryBookmark = { null }, setRecoveryBookmark = { bookmarks.add(it) },
            getPendingRecoverySeekMs = { null }, setPendingRecoverySeekMs = { },
            getPendingStartSeekFrame = { null }, setPendingStartSeekFrame = { },
            getPendingStartSeekPositionMs = { null }, setPendingStartSeekPositionMs = { },
            getPendingStartPaused = { false }, setPendingStartPaused = { }, seekTo = { },
            getCurrentSampleRateHz = { 48000 }, getLastKnownOutputRateHz = { 48000 },
            getCurrentSpec = { null }, getCurrentScannerResult = { null },
            getProvisionalSetCurAttempted = { false }, getProvisionalSetCurAccepted = { false },
            getProvisionalRequestedRateHz = { 0 }, getPendingTransitionCount = { 0 },
            getReplayGainLinear = { 1.0f }, getActiveDigitalNormalization = { null }, getLoudnessApplied = { com.voxmachinaaudio.player.engine.gain.AppliedNormalization(0f, 0f, com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NONE) },
            getRgSink = { com.voxmachinaaudio.player.engine.gain.RgSink.DISABLED },
            getNormalizationSource = { com.voxmachinaaudio.player.engine.gain.NormalizationSource.NONE },
            cancelSessionCreationJob = { },
            humanizeSessionError = { EngineError(0L, ErrorCode.TRANSPORT_ERROR, it.message ?: "test") },
            stopStagedDsdPipeline = { }, onModulatorCostVerdict = { _, _ -> }, onModulatorOverload = { },
            onModulatorNonFinite = { }, onDecodeEndedAtShapeChange = { }, cleanupCrossComponentFields = { },
        )
    }

    private fun detachBookmark(audible: (() -> Int)?): RecoveryBookmark {
        val publisher = EngineDiagnosticsPublisher()
        val bookmarks = CopyOnWriteArrayList<RecoveryBookmark?>()
        val slm = build(publisher, bookmarks, audible)
        val session = BlockingSession()
        slm.activeSession = session
        slm.executeStartSession("detach")
        val t0 = System.currentTimeMillis()
        while (!session.started.get() && System.currentTimeMillis() - t0 < 2000) Thread.sleep(10)
        publish(publisher)
        val job = slm.trialJob
        slm.executeInvalidateSession()
        session.release()
        runBlocking { job?.join() }
        return bookmarks.filterNotNull().first { it.cause.startsWith("Session invalidated") }
    }

    private fun endingBookmark(audible: (() -> Int)?, throwFromStart: Boolean): RecoveryBookmark {
        val publisher = EngineDiagnosticsPublisher()
        val bookmarks = CopyOnWriteArrayList<RecoveryBookmark?>()
        val slm = build(publisher, bookmarks, audible)
        slm.activeSession = EndingSession(publisher, pacing(), throwFromStart)
        slm.executeStartSession("ending")
        runBlocking { slm.trialJob?.join() }
        Thread.sleep(50)
        return bookmarks.filterNotNull().first()
    }

    /**
     * TA1 (what tested): With the audible-index seam answering 1 (A's raw index) while the queue snapshot's pointer
     *   is 2 (B), and the pacing's deployed frame 96000 at 48000 Hz: (1) the detach reader, driven by a real
     *   `executeInvalidateSession` on a started queue-mode session, records queueIndex 1 and positionMs 2000;
     *   (2) the crash reader, driven by a session whose `start()` throws, records queueIndex 1 and positionMs 2000;
     *   (3) the terminal reader, driven by a session that ends with outcome ERROR, records queueIndex 1 (the
     *   position is left to the pacing the terminal block reads from its final diagnostics and is asserted
     *   non-negative only). LIMITS (declared): the fourth reader, prepareUsbHandoff, is a source pin elsewhere.
     *
     * TA2 (user-observable): A listener whose DAC is unplugged, or whose session fails, in the last seconds of a
     *   crossfade (while the old track still sounds and the queue pointer already names the next) finds playback
     *   resume in the track they were hearing, at the place they were hearing.
     *
     * TA3 (semantics): Preserves CII-9b ("each of the four bookmark readers records A and A's deployed frame").
     *   Fails if a reader still takes the snapshot's pointer index, or the position leaves A's deployed frames.
     */
    @Test
    fun `the detach, crash and terminal readers record the audible track and its deployed frame`() {
        val d = detachBookmark(audible = { 1 })
        assertEquals("detach: A's index", 1, d.queueIndex)
        assertEquals("detach: A's deployed position", 2000L, d.positionMs)
        val c = endingBookmark(audible = { 1 }, throwFromStart = true)
        assertEquals("crash: A's index", 1, c.queueIndex)
        assertEquals("crash: A's deployed position", 2000L, c.positionMs)
        val t = endingBookmark(audible = { 1 }, throwFromStart = false)
        assertEquals("terminal: A's index", 1, t.queueIndex)
        assertTrue("terminal: a lawful position", t.positionMs >= 0L)
    }

    /**
     * TA1 (what tested): The constructor DEFAULT (the argument omitted): each of the same three readers records
     *   the snapshot's `currentIndex` (2), byte-identical to the pre-fold behaviour, with the same position rule.
     *
     * TA2 (user-observable): Off a Passage (any other policy, or no crossfade), a recovery after a detach or crash
     *   resumes where it always did.
     *
     * TA3 (semantics): Preserves CII-0 and CII-9b's "byte-identical to today when the flag is not set". Fails if the
     *   default seam is anything but the snapshot's pointer index.
     */
    @Test
    fun `without the seam every reader records the snapshot pointer index as today`() {
        val d = detachBookmark(audible = null)
        assertEquals(2, d.queueIndex); assertEquals(2000L, d.positionMs)
        val c = endingBookmark(audible = null, throwFromStart = true)
        assertEquals(2, c.queueIndex); assertEquals(2000L, c.positionMs)
        val t = endingBookmark(audible = null, throwFromStart = false)
        assertEquals(2, t.queueIndex)
    }
}
