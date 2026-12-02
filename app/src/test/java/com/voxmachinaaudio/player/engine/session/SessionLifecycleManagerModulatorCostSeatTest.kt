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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorFactory
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.ModulatingDsdByteReader
import com.voxmachinaaudio.player.audio.dsd.ScriptedModulatorUnit
import com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TrackQueue
import com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict
import com.voxmachinaaudio.player.engine.regime.UncertainCause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Shaped Bit, Gate 2-B - the Engine seat of the modulator-cost verdict:
 * [SessionLifecycleManager.observeModulatorCost], the per-snapshot body of the collector in
 * `launchSnapshotCollection`. The REAL seat runs over a REAL [ModulatingDsdByteReader] (scripted unit and
 * decoder) wrapped in a REAL pipeline; time is a fake clock shared by the SLM and the reader, so every
 * figure is arithmetic: each iteration spends 86 ms inside the unit and 14 ms elsewhere (a 100 ms
 * snapshot cadence). The witness is the transport's inserted silence (`starvationSilenceFrames`
 * advancing), never the reservoir fill. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class SessionLifecycleManagerModulatorCostSeatTest {

    private val clock = AtomicLong(1_000_000_000L)
    private val verdicts = mutableListOf<ModulatorCostVerdict>()
    private val verdictGenerations = mutableListOf<Long>()
    private var currentGen = 7L
    private var sessionGen = 7L
    private var overloadConfessions = 0
    private val publisher = EngineDiagnosticsPublisher()
    private var nonFiniteConfessions = 0
    private var verdictHandlerThrows = false
    private val readers = mutableListOf<ModulatingDsdByteReader>()

    @After
    fun closeReaders() {
        readers.forEach { it.close() }
    }

    private class Rig(
        val reader: ModulatingDsdByteReader,
        val unit: ScriptedModulatorUnit,
        val decoder: ScriptedPcmSource,
        val pipeline: BufferedDsdByteSourcePipeline.Pipeline,
    )

    /** A reader whose every process call spends [processNanos] on the fake clock. */
    private fun rig(processNanos: Long = 86_000_000L): Rig {
        val unit = ScriptedModulatorUnit(channels = 2)
        unit.processHook = { clock.addAndGet(processNanos); null }
        val decoder = ScriptedPcmSource(totalFrames = 1_000_000_000L)
        val reader = ModulatingDsdByteReader(
            decoder = decoder,
            target = DsdRate.DSD64,
            modulatorFactory = DsdModulatorFactory { _, _, _ -> unit },
            nanoClock = clock::get,
        )
        readers += reader
        val pipeline = BufferedDsdByteSourcePipeline.wrap(
            upstream = reader, channelCount = 2, dsdRateHz = DsdRate.DSD64.bitRateHz, dsdRate = DsdRate.DSD64,
            bufferCapacityFrames = 4096, minReadyFrames = 512, threadName = "cost-seat-test",
        )
        return Rig(reader, unit, decoder, pipeline)
    }

    /** DSD64 native wire: 88 200 packed frames per second, stereo, 4-byte subslots. */
    private val spec = StreamSpec(
        sampleRateHz = 88_200, channelCount = 2, subslotSize = 4, bitResolution = 32,
        payloadFormat = PayloadFormat.DSD_RAW, endpointAddress = 0x07, feedbackEndpointAddress = 0x87,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    private fun snapshot(
        elapsedMs: Long,
        starvationSilence: Long,
        seekSilence: Long = 0L,
        reservoirFillBytes: Int = 0,
        firstFrameArrivalMs: Long? = 0L,
    ) = SessionSnapshot(
        transport = TransportDiagnostics(
            reservoirFillBytes = reservoirFillBytes,
            starvationSilenceFrames = starvationSilence,
            seekSilenceFrames = seekSilence,
        ),
        session = SessionDiagnostics(
            framesEmitted = 1000L, targetFrames = 200_000L, elapsedMs = elapsedMs, framesPerChunk = 512,
            driftNs = 0L, peakDriftNs = 0L, lateChunkCount = 0L,
            firstFrameArrivalMs = firstFrameArrivalMs, isReservoirStrategy = true,
        ),
    )

    private fun slm(): SessionLifecycleManager {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
            getQueueSessionGeneration = { sessionGen },
            getCurrentGeneration = { currentGen },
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
            onModulatorCostVerdict = { v, g ->
                verdicts += v
                verdictGenerations += g
                if (verdictHandlerThrows) throw IllegalStateException("the step-down handler failed")
            },
            onModulatorOverload = { overloadConfessions++ },
            onModulatorNonFinite = { nonFiniteConfessions++ }, onDecodeEndedAtShapeChange = { },
            nanoClock = clock::get,
        )
    }

    /**
     * One trace of the seat: observation k reads the reader once (86 ms in the unit + 14 ms elsewhere
     * = 100 ms) or, when [read] is false, lets 100 ms pass idle (a paused producer); the transport's
     * starvation-silence counter advances by 480 frames on a [starving] tick and stands still
     * otherwise; the session clock runs 100 ms per tick from [startElapsedMs]; the first frame arrived
     * at elapsed 0.
     */
    private inner class Trace(
        val slm: SessionLifecycleManager,
        val watch: com.voxmachinaaudio.player.engine.regime.ModulatorCostWatch,
        val rig: Rig,
        var elapsedMs: Long = 10_000L,
    ) {
        var silence = 0L
        var seek = 0L

        fun tick(starving: Boolean = true, read: Boolean = true, seekDelta: Long = 0L, reservoirFillBytes: Int = 0) {
            if (read) {
                rig.reader.readBytes(ByteArray(128), 64)
                clock.addAndGet(14_000_000L)
            } else {
                clock.addAndGet(100_000_000L)
            }
            if (starving) silence += 480L
            seek += seekDelta
            slm.observeModulatorCost(watch, snapshot(elapsedMs, silence, seek, reservoirFillBytes))
            elapsedMs += 100L
        }
    }

    private fun trace(rig: Rig, startElapsedMs: Long = 10_000L): Trace {
        val slm = slm()
        slm.activeDsdPipeline = rig.pipeline
        slm.activeSessionSpec = spec
        return Trace(slm, com.voxmachinaaudio.player.engine.regime.ModulatorCostWatch(), rig, startElapsedMs)
    }

    /**
     * TA1 (what tested): With the transport inserting silence at every snapshot, a unit that spends 86 ms
     *   of each 100 ms interval and no decoder empty read, the seat hands the Engine NOTHING for the first
     *   31 snapshots (k = 0..30: the first is the unknown-delta primer, still inside the 3.0 s horizon at
     *   k = 30) and exactly one CostStarvation at k = 31 (31 starving samples over 30 x 100 ms = 3.0 s;
     *   busy = 30 x 86 ms / 3.0 s = 0.86, hand-figured), carrying the judged generation 7; 10 further
     *   snapshots add no second call (edge-triggered).
     * TA2 (user-observable): A modulator that certainly cannot keep up is acted on once, about three
     *   seconds in, not repeatedly every tenth of a second.
     * TA3 (semantics): The Engine seat in `launchSnapshotCollection`: the live reader is re-resolved
     *   from the active pipeline; the witness is the silence delta; the verdict is the pure watch.
     */
    @Test
    fun `a saturated modulator under inserted silence is handed to the Engine once`() {
        val t = trace(rig())
        repeat(31) { t.tick() }
        assertTrue("nothing before a full window", verdicts.isEmpty())
        t.tick()
        assertEquals(1, verdicts.size)
        val v = verdicts.single()
        assertTrue(v is ModulatorCostVerdict.CostStarvation)
        assertEquals(0.86, (v as ModulatorCostVerdict.CostStarvation).modulatorLoad, 1e-9)
        assertEquals(listOf(7L), verdictGenerations)
        repeat(10) { t.tick() }
        assertEquals(1, verdicts.size)
    }

    /**
     * TA1 (what tested): The same busy unit over a transport that inserts NO silence produces no verdict
     *   across 60 snapshots, whether the reservoir reads empty (0 bytes) or full (100 000 bytes).
     * TA2 (user-observable): A busy modulator on a transport that is NOT starving is left alone; a low
     *   reservoir is not a fault.
     * TA3 (semantics): False-positive discipline: busy alone is not evidence, and the reservoir fill is
     *   not the witness (the audible fact, inserted silence, is).
     */
    @Test
    fun `a busy modulator with no silence inserted is healthy whatever the reservoir reads`() {
        val low = trace(rig())
        repeat(60) { low.tick(starving = false, reservoirFillBytes = 0) }
        val high = trace(rig())
        repeat(60) { high.tick(starving = false, reservoirFillBytes = 100_000) }
        assertTrue(verdicts.isEmpty())
    }

    /**
     * TA1 (what tested): STARTUP REFILL. A track whose first 1.5 s (15 ticks from elapsed 0, inside the
     *   2 000 ms startup window) insert silence while the reservoir fills, then runs fed for 80 ticks,
     *   produces no verdict and no bubble. The complement: a track that goes on starving past the startup
     *   window yields its first verdict at k = 45 (the first ungated observation is k = 20, elapsed
     *   2 000 ms, starving; k = 20..45 is 26 samples over 25 x 100 ms = 2.5 s, the minimum span, with no
     *   primer sample), not before.
     * TA2 (user-observable): The refill ramp at the start of a track never steps the rate down; a fault
     *   that outlasts it still does.
     * TA3 (semantics): The canary's startup gate (2 000 ms), reused (Juris P1-3 trace 1 of 3).
     */
    @Test
    fun `the startup refill ramp is not evidence`() {
        val ramp = trace(rig(), startElapsedMs = 0L)
        repeat(15) { ramp.tick() }
        repeat(80) { ramp.tick(starving = false) }
        assertTrue(verdicts.isEmpty())

        val outlasting = trace(rig(), startElapsedMs = 0L)
        repeat(45) { outlasting.tick() }
        assertTrue("k = 0..44: nothing yet", verdicts.isEmpty())
        outlasting.tick()
        assertEquals(1, verdicts.size)
    }

    /**
     * TA1 (what tested): POST-SEEK RAMP. After 10 fed ticks a seek inserts silence (seek-silence delta
     *   9 600 frames) and the transport goes on inserting starvation silence for 14 further ticks (1.5 s,
     *   inside the 2 000 ms seek window) while the reservoir refills; it then runs fed with the
     *   reservoir at f = 0.5 (50 000 of a 100 000-byte fixture) for 80 ticks: no verdict, no bubble.
     * TA2 (user-observable): The silence a seek inserts and the ramp after it never step the rate down.
     * TA3 (semantics): The canary's seek gate (2 000 ms), reused (Juris P1-3 trace 2 of 3).
     */
    @Test
    fun `the post-seek ramp is not evidence`() {
        val t = trace(rig())
        repeat(10) { t.tick(starving = false) }
        t.tick(starving = true, seekDelta = 9_600L)
        repeat(14) { t.tick(starving = true) }
        repeat(80) { t.tick(starving = false, reservoirFillBytes = 50_000) }
        assertTrue(verdicts.isEmpty())
    }

    /**
     * TA1 (what tested): PAUSE. Over 60 ticks of 100 ms the producer is idle (the reader is not read, no
     *   process time), the reservoir sits at 0 bytes and the transport reports no silence delta. The
     *   seat's two outputs are asserted: it hands the Engine NO verdict (`verdicts` is empty) and it
     *   never calls the loop-overload hook (`overloadConfessions` is 0). The premise that a pause adds no
     *   silence delta is the native transport's classification: this test feeds that fact (the
     *   `starving = false` snapshots) and does not exercise the classification itself.
     * TA2 (user-observable): Given a transport that reports no silence delta while paused (TA1's fed
     *   premise; the classification itself is the native transport's, not proven here), pausing a
     *   modulated track does not step the rate down at this seat; since the starvation and overload
     *   bubbles are raised only from those two outputs, a pause raises neither.
     * TA3 (semantics): The audible fact, not the reservoir, is the witness (Juris P1-3 trace 3 of 3; the
     *   brief's PAUSE trace for the E40 confessions).
     */
    @Test
    fun `a paused producer with an empty reservoir and no silence delta is not starvation`() {
        val t = trace(rig())
        repeat(60) { t.tick(starving = false, read = false, reservoirFillBytes = 0) }
        assertTrue(verdicts.isEmpty())
        assertEquals(0, overloadConfessions)
    }

    /**
     * TA1 (what tested): COST, then HEALTHY, then COST. After the first CostStarvation (k = 31) one
     *   snapshot with no silence delta turns the verdict Healthy (no call to the Engine); the renewed
     *   fault hands the Engine a SECOND CostStarvation (2 calls in all), and not before the clock has
     *   passed 3.0 s beyond the recovered snapshot (the instant it leaves the window; the fake clock
     *   is read because a reader call that needs two unit calls makes a tick longer than 100 ms).
     * TA2 (user-observable): A fault that recovers and then returns steps down again; one that persists
     *   steps down once.
     * TA3 (semantics): Edge state follows the verdict kind including Healthy (Logis P2-6).
     */
    @Test
    fun `cost then healthy then cost hands the engine a second verdict`() {
        val t = trace(rig())
        repeat(32) { t.tick() }
        assertEquals(1, verdicts.size)
        t.tick(starving = false)
        val recoveredAt = clock.get()
        var ticks = 0
        while (verdicts.size < 2 && ticks < 80) {
            t.tick()
            ticks++
        }
        assertEquals("the renewed fault must fire a second edge", 2, verdicts.size)
        assertTrue(
            "not before the recovered sample left the 3.0 s window",
            clock.get() - recoveredAt > com.voxmachinaaudio.player.engine.regime.ModulatorCostPolicy.WINDOW_NANOS,
        )
        assertTrue(verdicts.all { it is ModulatorCostVerdict.CostStarvation })
    }

    /**
     * TA1 (what tested): A decoder empty read in the middle of an otherwise certain window (a seek of the
     *   reader at snapshot 15 re-arms the decoder, which serves one zero read; that interval's 86 ms
     *   process is lost, so 29 x 86 ms over 3.0 s = 0.831 stays above 0.80) yields exactly one
     *   UncertainStarvation(DECODER_ZERO_READS) and never a CostStarvation.
     * TA2 (user-observable): A track whose input stalled is not blamed on the modulator: the rate is
     *   left where the listener put it (the Engine confesses the uncertain starvation, typed).
     * TA3 (semantics): The decoder-empty conjunct of the certainty gate, end to end through the real
     *   reader counters (`decoderZeroReads`).
     */
    @Test
    fun `a decoder empty read in the window makes the verdict uncertain`() {
        val t = trace(rig())
        repeat(32) { i ->
            if (i == 15) {
                t.rig.decoder.zeroReadsToServe = 1
                t.rig.reader.seekTo(0L)
            }
            t.tick()
        }
        assertEquals(
            listOf<ModulatorCostVerdict>(ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_ZERO_READS)),
            verdicts,
        )
    }

    /**
     * TA1 (what tested): After 20 starving snapshots on reader A (no verdict yet), the active pipeline is
     *   replaced by one over reader B (a drain-swap installing the next track's reader); 25 more
     *   snapshots (B0..B24) produce NO verdict, and the 26th snapshot on reader B (B25: 26 starving
     *   samples over 25 x 100 ms = 2.5 s on B alone; B0 is starving because the transport's silence
     *   counter is session-scoped and advanced) produces exactly one. Had the window not been keyed to
     *   the reader, A's 20 samples (up to 4.5 s of unbroken starvation by k = 45) would have fired earlier.
     * TA2 (user-observable): A fresh track after a boundary is judged on its own three seconds, not on
     *   the previous track's tail.
     * TA3 (semantics): The seat re-resolves the reader on every snapshot and the watch's window is keyed
     *   to the reader's identity (never cached across tracks).
     */
    @Test
    fun `a replaced reader restarts the window`() {
        val a = rig()
        val t = trace(a)
        repeat(20) { t.tick() }
        val b = rig()
        t.slm.activeDsdPipeline = b.pipeline
        val tb = Trace(t.slm, t.watch, b, t.elapsedMs).also { it.silence = t.silence }
        repeat(25) { tb.tick() }
        assertTrue("45 snapshots across two readers are not one window", verdicts.isEmpty())
        tb.tick()
        assertEquals(1, verdicts.size)
    }

    /**
     * TA1 (what tested): GENERATION GUARD AT THE SEAT. A verdict whose judgement finds the session
     *   generation moved (the queue's session generation 8 against the coordinator's current 7) is DROPPED
     *   before it reaches the Engine: with the same 32 starving ticks as the first test, the Engine hook
     *   is never called; with the generations equal it is called once with generation 7.
     * TA2 (user-observable): A verdict about a session that has since been replaced (a skip or a stop
     *   landed between the snapshot and the judgement) never restarts the new session.
     * TA3 (semantics): The sibling of the PacingUpdate generation guard (Gate 2-B fixup item 15b).
     */
    @Test
    fun `a verdict judged under a moved generation is dropped at the seat`() {
        sessionGen = 8L
        val moved = trace(rig())
        repeat(40) { moved.tick() }
        assertTrue(verdicts.isEmpty())

        sessionGen = 7L
        val steady = trace(rig())
        repeat(40) { steady.tick() }
        assertEquals(1, verdicts.size)
        assertEquals(listOf(7L), verdictGenerations)
    }

    /**
     * TA1 (what tested): A unit that reports 3 loop overloads from its first call makes the seat confess
     *   once on the first snapshot (the Engine's overload hook is called once); across 20 more snapshots
     *   with no new overloads no second confession is made.
     * TA2 (user-observable): Overloads are mentioned once, not at snapshot cadence.
     * TA3 (semantics): The confession cooldown of `ModulatorCostWatch` reaching the Engine's hook.
     */
    @Test
    fun `loop overloads are confessed once through the engine hook`() {
        val rig = rig()
        rig.unit.overloads = 3L
        val t = trace(rig)
        repeat(21) { t.tick(starving = false, reservoirFillBytes = 100_000) }
        assertEquals(1, overloadConfessions)
    }

    /**
     * TA1 (what tested): A unit that reports 1 non-finite sample from its first call makes the seat call
     *   the NON-FINITE hook once on the first snapshot (and not the overload hook); across 20 more
     *   snapshots with no new events it is not called again.
     * TA2 (user-observable): A non-number the unit replaced with zero reaches the listener's error
     *   bubble, once, not at snapshot cadence.
     * TA3 (semantics): F-AD (a) as narrowed by the Coda of the Shaped Bit: the E41 non-finite hook beside
     *   E19, on its own cursor of `ModulatorCostWatch`.
     */
    @Test
    fun `a non-finite sample is confessed once through its own hook`() {
        val rig = rig()
        rig.unit.nonFinite = 1L
        val t = trace(rig)
        repeat(21) { t.tick(starving = false, reservoirFillBytes = 100_000) }
        assertEquals(1, nonFiniteConfessions)
        assertEquals(0, overloadConfessions)
    }

    /**
     * TA1 (what tested): A unit that reports 2 clamped steps from its first call; after 39 further
     *   snapshots (3.9 s of fake clock after the first, past the 3.0 s cooldown) its clamped-step count is set to
     *   5 and 2 more snapshots run; across all 42 snapshots the seat calls NO listener hook at all
     *   (neither overload nor non-finite; no verdict edge); the clamped-step total still reaches the
     *   diagnostics publisher's `modulatorWatch.clips`, reading 2 after the first snapshot and 5 after
     *   the last.
     * TA2 (user-observable): A loop step held at the input clamp asks nothing of the listener: no error
     *   bubble, however many steps or however long the track; the count is kept in the diagnostics
     *   export (`modulatorClips`).
     * TA3 (semantics): The Coda of the Shaped Bit, the Counted Clamp (the Regent, 2026-10-25): the E41 clip
     *   arm is removed from the listener's surface; the count keeps its truth surfaces (the
     *   `updateModulatorWatch(clips=...)` publish).
     */
    @Test
    fun `clamped steps raise no listener error and their total still reaches the diagnostics`() {
        val rig = rig()
        rig.unit.clips = 2L
        val t = trace(rig)
        t.tick(starving = false, reservoirFillBytes = 100_000)
        assertEquals(2L, publisher.diagnostics.value.modulatorWatch!!.clips)
        repeat(39) { t.tick(starving = false, reservoirFillBytes = 100_000) }
        rig.unit.clips = 5L
        repeat(2) { t.tick(starving = false, reservoirFillBytes = 100_000) }
        assertEquals(5L, publisher.diagnostics.value.modulatorWatch!!.clips)
        assertEquals(listOf(0, 0), listOf(overloadConfessions, nonFiniteConfessions))
        assertTrue("a clamp is no verdict", verdicts.isEmpty())
    }

    /**
     * TA1 (what tested): On the very snapshot that yields the CostStarvation edge (k = 31) the two loop
     *   confessions are also due (each cursor's 3.0 s cooldown has elapsed since the first confession at
     *   k = 0: 3.1 s of fake clock; counters raised from 3/1 to 5/3; the clamped steps, 2 to 4, are only
     *   counted). With the step-down handler THROWING,
     *   the seat still delivers both confessions (each counter 1 -> 2), the handler was invoked once
     *   (it recorded the verdict before throwing), and the failure is not swallowed: the call rethrows the
     *   handler's own exception.
     * TA2 (user-observable): A failing step-down never costs the listener the loop-event bubbles whose
     *   cursors the watch had already consumed; a failure stays as loud as before.
     * TA3 (semantics): the delivery-cannot-be-lost cure (native fixup item 10): `ModulatorCostWatch.observe`
     *   consumes the cursors before delivery, so the two confessions are delivered independently of, and
     *   before, the verdict callback. Mutation mf8 (the verdict delivered first and unguarded again) -> the
     *   confession counts stay 1 and this test fails.
     */
    @Test
    fun `a throwing step-down handler cannot cost the loop confessions already consumed`() {
        val rig = rig()
        rig.unit.overloads = 3L
        rig.unit.clips = 2L
        rig.unit.nonFinite = 1L
        val t = trace(rig)
        repeat(31) { t.tick() }
        assertEquals(listOf(1, 1), listOf(overloadConfessions, nonFiniteConfessions))
        assertTrue("the edge is not yet due", verdicts.isEmpty())
        rig.unit.overloads = 5L
        rig.unit.clips = 4L
        rig.unit.nonFinite = 3L
        verdictHandlerThrows = true
        val thrown = try {
            t.tick()
            null
        } catch (e: IllegalStateException) {
            e
        }
        assertNotNull("the handler's failure must still surface", thrown)
        assertEquals("the step-down handler failed", thrown!!.message)
        assertEquals(1, verdicts.size)
        assertEquals(listOf(2, 2), listOf(overloadConfessions, nonFiniteConfessions))
    }

    /**
     * TA1 (what tested): Reader A reports 3 overloads, 2 clamped steps and 1 non-finite sample and the
     *   seat confesses the overload and the non-finite sample once each; A then gains 2 more of each
     *   inside the 3.0 s cooldown; the drain-swap installs reader B (a fresh unit whose counters restart
     *   at 0). Over the next 35 snapshots (3.5 s) each confessed hook has been called exactly TWICE in
     *   all: the second time is the 2 events A gained after its confession, confessed once the cooldown
     *   elapsed on B. (Before the cure a reader change zeroed the confessed baseline and the cooldown
     *   clock: B's 0 against a baseline of 0 left those 2 events unreported for ever.) The clamped-step
     *   total published to the diagnostics reads 4 (A's final value) after the swap, not 0.
     * TA2 (user-observable): An event counted just before a track change is still reported; the change
     *   of track does not erase it, nor the clip count in the diagnostics export.
     * TA3 (semantics): The cursors are session-cumulative (`ConfessionCursor`): a reader change moves the
     *   window, never a cursor, and the clip total keeps that accumulation without a confession (Coda of
     *   the Shaped Bit). Seat E P1 F3.
     */
    @Test
    fun `an unconfessed delta survives the drain-swap to a fresh reader`() {
        val a = rig()
        a.unit.overloads = 3L; a.unit.clips = 2L; a.unit.nonFinite = 1L
        val ta = trace(a)
        ta.tick(starving = false)
        assertEquals(listOf(1, 1), listOf(overloadConfessions, nonFiniteConfessions))
        a.unit.overloads = 5L; a.unit.clips = 4L; a.unit.nonFinite = 3L
        ta.tick(starving = false)
        assertEquals("inside the cooldown: nothing yet", listOf(1, 1), listOf(overloadConfessions, nonFiniteConfessions))

        val b = rig()
        ta.slm.activeDsdPipeline = b.pipeline
        val tb = Trace(ta.slm, ta.watch, b, ta.elapsedMs)
        repeat(35) { tb.tick(starving = false) }
        assertEquals(listOf(2, 2), listOf(overloadConfessions, nonFiniteConfessions))
        assertEquals(4L, publisher.diagnostics.value.modulatorWatch!!.clips)
    }

    /**
     * TA1 (what tested): With the session generation moved (the queue's 8 against the coordinator's 7)
     *   a unit reporting 3 overloads, 2 clamped steps and 1 non-finite sample produces NO confession over
     *   5 snapshots; when the generations agree again the SAME overload and non-finite events are
     *   confessed once each over the next 3 snapshots, because the dropped snapshots did not consume the
     *   cursors.
     * TA2 (user-observable): A stop or skip landing at the instant of a confession cannot swallow it.
     * TA3 (semantics): The generation gate runs BEFORE `ModulatorCostWatch.observe` (which consumes a
     *   cursor the moment it reports a delta); seat E P1 F3 (the gate after `observe` lost the delta).
     */
    @Test
    fun `a snapshot dropped by a moved generation does not consume a confession`() {
        val rig = rig()
        rig.unit.overloads = 3L; rig.unit.clips = 2L; rig.unit.nonFinite = 1L
        val t = trace(rig)
        sessionGen = 8L
        repeat(5) { t.tick(starving = false) }
        assertEquals(listOf(0, 0), listOf(overloadConfessions, nonFiniteConfessions))
        sessionGen = 7L
        repeat(3) { t.tick(starving = false) }
        assertEquals(listOf(1, 1), listOf(overloadConfessions, nonFiniteConfessions))
    }

    private class NonModulatingReader : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = DsdRate.DSD64.bitRateHz
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isSeekable = false
        override val isExhausted = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int) = 0
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() {}
    }

    /**
     * TA1 (what tested): With no active DSD pipeline, or an active pipeline whose upstream is NOT a
     *   modulating reader (a native or DoP DSD reader), `observeModulatorCost` returns without calling any
     *   hook across 80 starving snapshots; and `launchSnapshotCollection` calls the seat only behind
     *   `if (modulated)` inside a try (source pin: exactly one
     *   `observeModulatorCost(modulatorCostWatch, snap)` call, guarded and isolated).
     * TA2 (user-observable): Bit Perfect, DoP and every native DSD session are never watched for
     *   modulator cost.
     * TA3 (semantics): The seat is the creed's alone; a non-modulated session cannot be stepped down
     *   (Logis P2-7).
     */
    @Test
    fun `the seat does nothing without a modulating reader and is guarded by the session family`() {
        val slm = slm()
        val watch = com.voxmachinaaudio.player.engine.regime.ModulatorCostWatch()
        slm.activeSessionSpec = spec
        var silence = 0L
        repeat(40) { i -> silence += 480L; slm.observeModulatorCost(watch, snapshot(10_000L + i * 100L, silence)) }

        val native = BufferedDsdByteSourcePipeline.wrap(
            upstream = NonModulatingReader(), channelCount = 2, dsdRateHz = DsdRate.DSD64.bitRateHz,
            dsdRate = DsdRate.DSD64, bufferCapacityFrames = 4096, minReadyFrames = 512, threadName = "cost-seat-native",
        )
        slm.activeDsdPipeline = native
        repeat(80) { i -> silence += 480L; slm.observeModulatorCost(watch, snapshot(20_000L + i * 100L, silence)) }
        assertTrue(verdicts.isEmpty())
        assertEquals(0, overloadConfessions)

        val code = ShapedBitSources.code(ShapedBitSources.source("engine/session/SessionLifecycleManager.kt"))
        assertEquals(1, Regex("""observeModulatorCost\(modulatorCostWatch, snap\)""").findAll(code).count())
        assertTrue(
            "the seat call is guarded by the session family and isolated by a try",
            Regex("""if \(modulated\) \{\s*try \{\s*observeModulatorCost\(modulatorCostWatch, snap\)""").containsMatchIn(code),
        )
    }
}
