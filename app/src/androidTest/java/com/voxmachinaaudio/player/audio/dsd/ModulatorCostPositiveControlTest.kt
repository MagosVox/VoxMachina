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

package com.voxmachinaaudio.player.audio.dsd

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.ModulatorAdmissionDiagnostics
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TrackQueue
import com.voxmachinaaudio.player.engine.regime.AdmissionLoadWindow
import com.voxmachinaaudio.player.engine.regime.ModulatorCostPolicy
import com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict
import com.voxmachinaaudio.player.engine.regime.ModulatorWarmupBaseline
import com.voxmachinaaudio.player.engine.regime.UncertainCause
import com.voxmachinaaudio.player.engine.regime.evaluatePreAdmission
import com.voxmachinaaudio.player.engine.regime.preAdmissionDiagnostics
import com.voxmachinaaudio.player.engine.session.SessionDiagnostics
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManager
import com.voxmachinaaudio.player.engine.session.SessionSnapshot
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Shaped Bit, G4 prerequisite P-1: the POSITIVE CONTROL of the modulator-cost voice. A modulator known to
 * be saturating DOES confess (the verdict reaches `CostStarvation`), and a healthy one does not. Every other test of
 * the verdict feeds it scripted numbers; this one feeds it the REAL native unit's real wall time on the device clock,
 * so a verdict that could never fire on a phone (a unit conversion, a counter that is not what it is read as, a
 * threshold that no real load reaches) fails here.
 *
 * THE LOAD. The real native unit ([DsdModulatorFactory.Native]) is wrapped at the factory seam
 * ([DsdModulatorFactory], `DsdModulatorApi.kt`) in a [DsdModulatorApi] that busy-spins on [System.nanoTime] after each
 * real `process` / `finish` call until the call's wall time is [SATURATING_LOAD_FACTOR] times the audio that call
 * produced. Nothing sleeps; the spin is on the device clock. The negative control is the unwrapped unit at the same
 * rate, source and channels (DSD64, 44.1 kHz stereo).
 *
 * THE SEAMS DRIVEN (the highest reachable without a USB DAC):
 *  - ADMISSION: a REAL [ModulatingDsdByteReader] over a synthetic PCM source, wrapped by the production
 *    [BufferedDsdByteSourcePipeline.wrap] and started with [BufferedDsdByteSourcePipeline.Pipeline.startAndAwaitFill]
 *    exactly as the session's first fill is; its REAL fill and warm-up snapshots are mapped into the production
 *    [evaluatePreAdmission] and [preAdmissionDiagnostics]. The dispatcher's own routine
 *    (`SessionCreationDispatcher`, the "Gate 2-B, the pre-admission witness" block) is NOT callable here: it is inline in
 *    the private modulated-session build, after the USB device, connection, wake lock and orchestrator, and no
 *    extracted admission function exists; [admit] therefore re-assembles its ~12 lines of counter-to-argument mapping,
 *    and a drift between the two is the one thing this seam does not witness.
 *  - THE RUNNING WATCH: the production [SessionLifecycleManager.observeModulatorCost] (the Engine seat that feeds
 *    `ModulatorCostWatch`) with a REAL pipeline set as `activeDsdPipeline` and the REAL reader's live counters; the
 *    watch's clock is the device's [System.nanoTime], sampled at the production 100 ms cadence over 4 s. Only the
 *    transport is scripted: its silence counter advances at every snapshot (the canary's witness) and the startup
 *    and seek gates are past. The Engine's reaction (`onModulatorCostVerdict`) is a recording callback: the step-down
 *    itself needs a session and is the dispatcher/coordinator's, covered by their own tests.
 *
 * The measured loads are PRINTED (tag [TAG]) so the emulator or device run records them; no figure here is a threshold.
 *
 * Needs `libvoxmachina_secundus_transport.so`, so it lives in `androidTest/`. The emulator is x86_64: it witnesses the
 * verdict path, not an arm64 core's cost; the arm64 loads are the device leg's (runbook S9, S15).
 *
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(AndroidJUnit4::class)
class ModulatorCostPositiveControlTest {

    private val openReaders = mutableListOf<ModulatingDsdByteReader>()
    private val openPipelines = mutableListOf<BufferedDsdByteSourcePipeline.Pipeline>()
    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        openPipelines.forEach { it.stopAndJoin() }
        openReaders.forEach { it.close() }
        scopes.forEach { it.cancel() }
    }

    /**
     * TA1 (what tested): With the real native unit wrapped to spin each call to [SATURATING_LOAD_FACTOR] times the audio
     *   it produced, the first fill (production pipeline, real warm-up and fill snapshots) goes through the production
     *   `evaluatePreAdmission`, and the verdict is `CostStarvation` with a load of at least `MODULATOR_LOAD_MIN` (1.0),
     *   the exported figure's window is `STEADY_EXCLUDING_WARMUP`, and the exported verdict label is `COST_STARVATION`.
     * TA2 (user-observable): A rate the phone's modulator genuinely cannot sustain is recognised BEFORE a note plays
     *   (the verdict that steps the listener down at once, with the reason, is reached), instead of the rate starting
     *   and breaking up a minute or two later. The step-down itself is proven by the JVM tests, not here.
     * TA3 (semantics): `ModulatorCostVerdict` (the certainty gate: the Engine lowers the rate only when the evidence
     *   says the modulator is the cause; a sustained starvation on a MODULATED session is confessed, typed, whichever
     *   way the gate decides - a session that is not modulated, or that has no rate, confesses nothing, as the
     *   `ModulatorStepDown` KDoc states); campaign G2-B docket F1 (the positive control the Perf seat asked for); a
     *   verdict path with no positive control could be dead on a real device.
     */
    @Test
    fun saturatingUnitIsCondemnedAtAdmission() {
        val run = admit(spinning(SATURATING_LOAD_FACTOR))
        Log.i(TAG, "admission wrapped(f=$SATURATING_LOAD_FACTOR): verdict=${run.verdict} export=${run.export}")
        assertTrue("expected CostStarvation, was ${run.verdict}", run.verdict is ModulatorCostVerdict.CostStarvation)
        val load = (run.verdict as ModulatorCostVerdict.CostStarvation).modulatorLoad
        assertTrue("the verdict's load $load is below MODULATOR_LOAD_MIN", load >= ModulatorCostPolicy.MODULATOR_LOAD_MIN)
        assertEquals(AdmissionLoadWindow.STEADY_EXCLUDING_WARMUP.label, run.export.loadWindow)
        assertEquals("COST_STARVATION", run.export.verdict)
        val exported = run.export.modulatorLoad
        assertNotNull(exported)
        requireNotNull(exported)
        assertTrue("the exported load $exported is below MODULATOR_LOAD_MIN", exported >= ModulatorCostPolicy.MODULATOR_LOAD_MIN)
        assertEquals("the export must show the load the verdict used", load, exported, 0.0)
    }

    /**
     * TA1 (what tested): With the unwrapped real native unit (DSD64, 44.1 kHz stereo) the same fill goes through the
     *   same production `evaluatePreAdmission` and the verdict is `Healthy`, the exported load is below
     *   `MODULATOR_LOAD_MIN`, and the exported label is `HEALTHY`.
     * TA2 (user-observable): A phone whose modulator keeps up is never refused or stepped down at admission: the
     *   listener hears the rate they chose.
     * TA3 (semantics): `ModulatorCostVerdict` (no step-down without certainty; Healthy is the default); the negative
     *   half of the pair whose positive half is [saturatingUnitIsCondemnedAtAdmission], so that test can fail only on
     *   the unit's cost and never because the verdict condemns everything.
     */
    @Test
    fun healthyUnitIsAdmitted() {
        val run = admit(DsdModulatorFactory.Native)
        Log.i(TAG, "admission unwrapped: verdict=${run.verdict} export=${run.export}")
        assertEquals(ModulatorCostVerdict.Healthy, run.verdict)
        assertEquals("HEALTHY", run.export.verdict)
        val load = run.export.modulatorLoad
        assertNotNull(load)
        assertTrue("the unwrapped unit's load $load is not below MODULATOR_LOAD_MIN", load!! < ModulatorCostPolicy.MODULATOR_LOAD_MIN)
    }

    /**
     * TA1 (what tested): With the wrapped (spinning) real unit running on the production producer thread and the
     *   transport scripted to insert silence at every snapshot but the first (40 of the 41 snapshots, taken 100 ms
     *   apart on the device clock; the first is the primer, taken before the first frame; the startup and seek gates
     *   past), the production Engine seat `observeModulatorCost` hands the Engine a
     *   `CostStarvation` (exactly one, edge-triggered), judged on a window of at least 2.5 s whose modulator-busy
     *   fraction is at least `BUSY_FRACTION_MIN`.
     * TA2 (user-observable): A modulator that cannot keep a phone's DAC fed is caught within seconds of the music
     *   breaking up (the verdict that steps the rate down with the reason is handed to the Engine), instead of the
     *   music stuttering until the listener gives up. The step-down itself is proven by the JVM tests, not here, where
     *   the Engine's reaction is a recording callback.
     * TA3 (semantics): `ModulatorCostVerdict` / `evaluateModulatorCost` (certain only when the decoder never came up
     *   empty, held the producer for at most `DECODER_SHARE_MAX`, and the modulator took at least `BUSY_FRACTION_MIN`
     *   of the rest); the Engine seat's use of the reader's real counters; campaign G2-B docket F1.
     */
    @Test
    fun saturatingUnitIsConfessedByTheRunningWatch() {
        val run = watch(spinning(SATURATING_LOAD_FACTOR))
        Log.i(TAG, "watch wrapped(f=$SATURATING_LOAD_FACTOR): delivered=${run.delivered} lastFigures=${run.lastBusy} export=${run.publisher.diagnostics.value.modulatorWatch}")
        val starvation = run.delivered.filterIsInstance<ModulatorCostVerdict.CostStarvation>()
        assertEquals("expected exactly one edge-triggered CostStarvation, delivered=${run.delivered}", 1, starvation.size)
        assertTrue(
            "the verdict's busy fraction ${starvation.single().modulatorLoad} is below BUSY_FRACTION_MIN",
            starvation.single().modulatorLoad >= ModulatorCostPolicy.BUSY_FRACTION_MIN,
        )
        assertTrue("the verdict was judged on a window shorter than 2.5 s (${run.spanAtDeliveryNanos} ns)", run.spanAtDeliveryNanos >= ModulatorCostPolicy.MIN_WINDOW_SPAN_NANOS)
    }

    /**
     * TA1 (what tested): With the SAME scripted starvation (silence inserted at every snapshot) but the unwrapped real
     *   unit, the Engine seat never delivers a `CostStarvation`; it delivers `UncertainStarvation` naming
     *   `MODULATOR_NOT_SATURATED` (the unit was not the one holding the producer).
     * TA2 (user-observable): When the music starves for a reason that is NOT the modulator (a slow disk, a stalled
     *   network read), the Engine does not lower the listener's rate for it: the rate is changed only when the
     *   modulator is certainly the cause, and a sustained starvation on a modulated session is still confessed (typed,
     *   as uncertain).
     * TA3 (semantics): `ModulatorCostVerdict` certainty gate (Regent ruling 2026-10-23: step down "only if the cause can
     *   be determined with certainty"; a sustained starvation on a modulated session is confessed, typed); the negative half of
     *   [saturatingUnitIsConfessedByTheRunningWatch], proving the watch tells the two causes apart on real counters.
     */
    @Test
    fun starvationWithAHealthyUnitIsNotBlamedOnTheModulator() {
        val run = watch(DsdModulatorFactory.Native)
        Log.i(TAG, "watch unwrapped: delivered=${run.delivered} lastFigures=${run.lastBusy} export=${run.publisher.diagnostics.value.modulatorWatch}")
        assertTrue("a healthy unit was condemned: ${run.delivered}", run.delivered.none { it is ModulatorCostVerdict.CostStarvation })
        val uncertain = run.delivered.filterIsInstance<ModulatorCostVerdict.UncertainStarvation>()
        assertEquals("expected the starvation to be confessed as uncertain, delivered=${run.delivered}", 1, uncertain.size)
        assertEquals(UncertainCause.MODULATOR_NOT_SATURATED, uncertain.single().cause)
    }

    // ---- the load ----

    /** The real native unit, wrapped so each call's wall time is [load] times the audio it produced. */
    private fun spinning(load: Double): DsdModulatorFactory = DsdModulatorFactory { source, target, channels ->
        SpinningModulator(DsdModulatorFactory.Native.create(source, target, channels), target, load)
    }

    /** Delegates to the real unit, then busy-spins on [System.nanoTime] until the call has taken [load] x the audio it produced. */
    private class SpinningModulator(
        private val inner: DsdModulatorApi,
        private val targetRateHz: Int,
        private val load: Double,
    ) : DsdModulatorApi by inner {
        override fun process(pcm: FloatArray, frames: Int, out: ByteArray, outBytesPerChannel: Int): DsdModulatorBridge.ProcessResult {
            val start = System.nanoTime()
            val result = inner.process(pcm, frames, out, outBytesPerChannel)
            spinUntil(start, result.bytesPerChannel)
            return result
        }

        override fun finish(out: ByteArray, outBytesPerChannel: Int): DsdModulatorBridge.FinishResult {
            val start = System.nanoTime()
            val result = inner.finish(out, outBytesPerChannel)
            spinUntil(start, result.bytesPerChannel)
            return result
        }

        private fun spinUntil(startNanos: Long, bytesPerChannel: Int) {
            val audioNanos = bytesPerChannel.toDouble() * 8.0 * 1_000_000_000.0 / targetRateHz.toDouble()
            val deadline = startNanos + (load * audioNanos).toLong()
            while (System.nanoTime() < deadline) {
                // busy by design: the wall time of the call, on the device clock, is the load.
            }
        }
    }

    /** An endless seekable 44.1 kHz stereo 1 kHz sine at 0.5 FS: the cheapest honest decoder (its own time is negligible). */
    private class SineSource : SeekablePcmSource {
        override val sampleRateHz: Int = SOURCE_RATE_HZ
        override val channelCount: Int = 2
        override val sourceBitDepth: Int = 16
        override val isExhausted: Boolean = false
        private val period = FloatArray(SOURCE_RATE_HZ * 2) { i -> (0.5 * sin(2.0 * PI * 1000.0 * (i / 2).toDouble() / SOURCE_RATE_HZ)).toFloat() }
        private var position = 0

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            for (f in 0 until requestedFrames) {
                target[2 * f] = period[2 * position]
                target[2 * f + 1] = period[2 * position + 1]
                position = (position + 1) % SOURCE_RATE_HZ
            }
            return requestedFrames
        }

        override fun seekTo(framePosition: Long) {
            position = (framePosition % SOURCE_RATE_HZ).toInt()
        }

        override fun close() = Unit
    }

    /** A production pipeline over a real modulating reader built with [factory] (DSD64, 44.1 kHz stereo). */
    private fun pipelineOver(factory: DsdModulatorFactory): Pair<ModulatingDsdByteReader, BufferedDsdByteSourcePipeline.Pipeline> {
        val reader = ModulatingDsdByteReader(decoder = SineSource(), target = DsdRate.DSD64, modulatorFactory = factory)
        openReaders += reader
        val pipeline = BufferedDsdByteSourcePipeline.wrap(
            upstream = reader,
            channelCount = reader.channelCount,
            dsdRateHz = reader.dsdRateHz,
            dsdRate = DsdRate.DSD64,
        )
        openPipelines += pipeline
        return reader to pipeline
    }

    // ---- the admission seam ----

    private class Admission(val verdict: ModulatorCostVerdict, val export: ModulatorAdmissionDiagnostics)

    /**
     * The first fill exactly as the session reads it (`startAndAwaitFill`), then the dispatcher's counter-to-argument
     * mapping (`SessionCreationDispatcher`, "Gate 2-B, the pre-admission witness") into the production verdict.
     */
    private fun admit(factory: DsdModulatorFactory): Admission {
        val (reader, pipeline) = pipelineOver(factory)
        val fillReleased = pipeline.startAndAwaitFill(FILL_BUDGET_SECONDS, TimeUnit.SECONDS)
        assertTrue("the first fill did not release within $FILL_BUDGET_SECONDS s", fillReleased)
        val fillSnapshot = pipeline.fillSnapshot
        assertNotNull("no fill snapshot", fillSnapshot)
        val live = reader.diagnostics()
        val processNanos = fillSnapshot?.processNanos ?: live.processNanos
        val bytesProduced = fillSnapshot?.bytesProduced ?: live.bytesProduced
        val zeroReads = fillSnapshot?.decoderZeroReads ?: live.decoderZeroReads
        val producedAudioNanos = ModulatedTimeline.nanosForBytes(bytesProduced, reader.dsdRateHz)
        val warmup = if (fillSnapshot != null) {
            pipeline.warmupSnapshot?.let {
                ModulatorWarmupBaseline(
                    processNanos = it.processNanos,
                    producedAudioNanos = ModulatedTimeline.nanosForBytes(it.bytesProduced, reader.dsdRateHz),
                )
            }
        } else {
            null
        }
        assertNotNull("no warm-up baseline: the steady-state load cannot be measured", warmup)
        val verdict = evaluatePreAdmission(
            fillElapsedNanos = pipeline.fillElapsedNanos,
            timedOut = !fillReleased,
            fillAudioNanos = pipeline.fillAudioNanos,
            processNanos = processNanos,
            producedAudioNanos = producedAudioNanos,
            decoderZeroReads = zeroReads,
            warmup = warmup,
        )
        val export = preAdmissionDiagnostics(
            verdict = verdict,
            fillElapsedNanos = pipeline.fillElapsedNanos,
            timedOut = !fillReleased,
            processNanos = processNanos,
            producedAudioNanos = producedAudioNanos,
            warmup = warmup,
        )
        return Admission(verdict, export)
    }

    // ---- the running-watch seam ----

    private class Watched(
        val delivered: List<ModulatorCostVerdict>,
        val spanAtDeliveryNanos: Long,
        val lastBusy: Double?,
        val publisher: EngineDiagnosticsPublisher,
    )

    /**
     * Runs the production Engine seat over the real reader for [WATCH_TICKS] + 1 snapshots at the production 100 ms
     * cadence on the device clock. The transport is scripted: its silence counter advances at every snapshot after
     * the first, which is taken before the first frame (the production primer: the unknown-delta sample, gated).
     */
    private fun watch(factory: DsdModulatorFactory): Watched {
        val (_, pipeline) = pipelineOver(factory)
        val fillReleased = pipeline.startAndAwaitFill(FILL_BUDGET_SECONDS, TimeUnit.SECONDS)
        assertTrue("the first fill did not release within $FILL_BUDGET_SECONDS s", fillReleased)

        val delivered = mutableListOf<ModulatorCostVerdict>()
        val publisher = EngineDiagnosticsPublisher()
        val slm = lifecycleManager(publisher) { verdict -> delivered += verdict }
        slm.activeDsdPipeline = pipeline
        val watch = com.voxmachinaaudio.player.engine.regime.ModulatorCostWatch()

        var spanAtDelivery = -1L
        var starvationSilence = 0L
        val start = System.nanoTime()
        for (tick in 0..WATCH_TICKS) {
            parkUntil(start + tick * ModulatorCostPolicy.SAMPLE_INTERVAL_MS * 1_000_000L)
            val elapsedMs = GATES_PAST_ELAPSED_MS + (System.nanoTime() - start) / 1_000_000L
            val before = delivered.size
            slm.observeModulatorCost(
                watch,
                snapshot(elapsedMs, starvationSilence, firstFrameArrivalMs = if (tick == 0) null else 0L),
            )
            if (delivered.size > before && spanAtDelivery < 0L) {
                spanAtDelivery = publisher.diagnostics.value.modulatorWatch?.spanMs?.times(1_000_000L) ?: -1L
            }
            starvationSilence += STARVATION_SILENCE_FRAMES_PER_TICK
        }
        val last = publisher.diagnostics.value.modulatorWatch
        return Watched(delivered, spanAtDelivery, last?.busyFraction, publisher)
    }

    private fun parkUntil(deadlineNanos: Long) {
        while (true) {
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0L) return
            LockSupport.parkNanos(remaining)
        }
    }

    private fun snapshot(elapsedMs: Long, starvationSilence: Long, firstFrameArrivalMs: Long?) = SessionSnapshot(
        transport = TransportDiagnostics(
            reservoirFillBytes = 0,
            starvationSilenceFrames = starvationSilence,
            seekSilenceFrames = 0L,
        ),
        session = SessionDiagnostics(
            framesEmitted = 1000L, targetFrames = 200_000L, elapsedMs = elapsedMs, framesPerChunk = 512,
            driftNs = 0L, peakDriftNs = 0L, lateChunkCount = 0L,
            firstFrameArrivalMs = firstFrameArrivalMs, isReservoirStrategy = true,
        ),
    )

    /** The production Engine seat with every callback inert except the verdict hand-off ([onVerdict]); the real device clock. */
    private fun lifecycleManager(publisher: EngineDiagnosticsPublisher, onVerdict: (ModulatorCostVerdict) -> Unit): SessionLifecycleManager {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope
        return SessionLifecycleManager(
            scope = scope,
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
            getQueueSessionGeneration = { GENERATION },
            getCurrentGeneration = { GENERATION },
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
            getRgSink = { com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL },
            getNormalizationSource = { com.voxmachinaaudio.player.engine.gain.NormalizationSource.NONE },
            cancelSessionCreationJob = { },
            humanizeSessionError = { EngineError(0L, ErrorCode.TRANSPORT_ERROR, it.message ?: "test") },
            stopStagedDsdPipeline = { },
            cleanupCrossComponentFields = { },
            onModulatorCostVerdict = { verdict, _ -> onVerdict(verdict) },
            onModulatorOverload = { },
            onModulatorNonFinite = { }, onDecodeEndedAtShapeChange = { },
        )
    }

    private companion object {
        const val TAG = "ModCostPositiveControl"
        const val SOURCE_RATE_HZ = 44_100

        /** The multiple of the audio duration each wrapped call takes: well past MODULATOR_LOAD_MIN (1.0), so the verdict is not a knife-edge. */
        const val SATURATING_LOAD_FACTOR = 2.0
        const val FILL_BUDGET_SECONDS = 30L

        /**
         * 41 snapshots (tick 0..40) at 100 ms: 4.0 s, past the 3.0 s window horizon and the 2.5 s minimum span. Tick 0
         * is the primer (no silence counted); the transport starves at ticks 1..40, so 40 of the 41 snapshots starve.
         *
         * COUPLED TO THE RING. Nothing here drains the pipeline's ring, which holds 2.97 s of DSD64 stereo (the 2 MB
         * decode-buffer cap over 2 channels, at 352 800 bytes per channel per second). The wrapped unit at
         * [SATURATING_LOAD_FACTOR] produces half real time, so it needs about 5.9 s of running to fill the ring; the
         * first fill plus these 4.0 s end at about 5 s, inside that, and the producer is still working (not parked on
         * a full ring) at the last snapshot. A longer watch or a lower load factor would park the producer and change
         * the figures the watch reads.
         */
        const val WATCH_TICKS = 40

        /** Past the startup gate (2 000 ms after the first frame) from the first judged snapshot on. */
        const val GATES_PAST_ELAPSED_MS = 10_000L

        /** Inserted-silence frames the scripted transport reports per snapshot (100 ms at 44.1 kHz). */
        const val STARVATION_SILENCE_FRAMES_PER_TICK = 4_410L
        const val GENERATION = 7L
    }
}
