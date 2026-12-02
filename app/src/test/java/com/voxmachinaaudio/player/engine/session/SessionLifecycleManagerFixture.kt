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
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TrackQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Coda of the Even Interval: a REAL [SessionLifecycleManager] with inert collaborators, shared by the installer
 * test and the production-path rig (which wires the bridge's pointer lambdas to its REAL installers). The
 * constructor arguments are those of `SessionLifecycleCleanupTest.buildSLM`; DECLARED fakes (TA3): every
 * collaborator callback is a no-op, this fixture's subject is the pointer fields and installers only.
 */
internal object SessionLifecycleManagerFixture {

    fun build(onDecodeEndedAtShapeChange: () -> Unit = { }): SessionLifecycleManager = SessionLifecycleManager(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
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
        onModulatorCostVerdict = { _, _ -> },
        onModulatorOverload = { },
        onModulatorNonFinite = { }, onDecodeEndedAtShapeChange = onDecodeEndedAtShapeChange,
        cleanupCrossComponentFields = { },
    )

    /**
     * A finite stereo float source at [rateHz]: [totalFrames] frames of value 0.5, then exhausted. With
     * [emptyFirstRead] its first read returns 0 (a lawful starved read of a freshly committed producer).
     */
    class FiniteFloatSource(
        override val sampleRateHz: Int,
        private val totalFrames: Int,
        private val emptyFirstRead: Boolean = false,
    ) : PcmFloatSource {
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var served = 0
        private var starved = !emptyFirstRead
        @Volatile var closed = false
        override val isExhausted: Boolean get() = served >= totalFrames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (!starved) { starved = true; return 0 }
            val n = minOf(requestedFrames, totalFrames - served)
            if (n <= 0) return 0
            target.fill(0.5f, 0, n * 2)
            served += n
            return n
        }
        override fun close() { closed = true }
    }

    /** A float pipeline over [source] whose stop flag the test keeps (the pipeline's own is private). */
    class FloatProbe(
        val pipeline: BufferedSourcePipeline.Pipeline,
        val stopFlag: AtomicBoolean,
        val source: FiniteFloatSource,
        /** The pending-seek cell the pipeline was built over (its own is private): -1 = no seek received. */
        val seekFrame: AtomicLong = AtomicLong(-1L),
    ) {
        val stopRequested: Boolean get() = stopFlag.get()
    }

    /** A DSD-to-PCM decimator pipeline over [source] whose stop flag the test keeps. */
    class DsdPcmProbe(
        val pipeline: BufferedDsdPcmPipeline.Pipeline,
        val stopFlag: AtomicBoolean,
        val source: FiniteFloatSource,
        /** The pending-seek cell the pipeline was built over (its own is private): -1 = no seek received. */
        val seekFrame: AtomicLong = AtomicLong(-1L),
    ) {
        val stopRequested: Boolean get() = stopFlag.get()
    }

    fun floatProbe(rateHz: Int, totalFrames: Int = 1_000, emptyFirstRead: Boolean = false): FloatProbe {
        val src = FiniteFloatSource(rateHz, totalFrames, emptyFirstRead)
        val stop = AtomicBoolean(false)
        val seek = AtomicLong(-1L)
        val p = BufferedSourcePipeline.Pipeline(
            source = src, producerThread = Thread { }, format = SourceFormat(rateHz, 2, 24),
            readyLatch = CountDownLatch(1), stopFlag = stop, upstream = src, buffer = PcmFloatBuffer(2, 1024),
            pendingSeekFrame = seek,
        )
        return FloatProbe(p, stop, src, seek)
    }

    fun dsdPcmProbe(rateHz: Int, totalFrames: Int = 1_000, emptyFirstRead: Boolean = false): DsdPcmProbe {
        val src = FiniteFloatSource(rateHz, totalFrames, emptyFirstRead)
        val stop = AtomicBoolean(false)
        val seek = AtomicLong(-1L)
        val p = BufferedDsdPcmPipeline.Pipeline(
            source = src, producerThread = Thread { }, readyLatch = CountDownLatch(1), stopFlag = stop,
            upstream = src, buffer = PcmFloatBuffer(2, 1024), pendingSeekFrame = seek,
        )
        return DsdPcmProbe(p, stop, src, seek)
    }
}
