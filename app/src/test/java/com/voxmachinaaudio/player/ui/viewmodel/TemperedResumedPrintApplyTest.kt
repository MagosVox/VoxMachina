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

package com.voxmachinaaudio.player.ui.viewmodel

import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.dsp.DspApplyOrchestrator
import com.voxmachinaaudio.player.engine.dsp.DspApplyStage
import com.voxmachinaaudio.player.engine.queue.QueueEvent
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe

/**
 * Rite of the Resumed Print, item A (I1, I2): one BassPrint apply on a playing DSD track sends ONE restart.
 *
 * Harness: a real [PlaybackViewModel] under Robolectric (the [HereticalG4FinalShapeDwellTest] plumbing), with Main set to
 * [UnconfinedTestDispatcher] so `viewModelScope` (Main.immediate) resumes a collector inline exactly as Main.immediate does on
 * the main thread when no coroutine event loop is running (a Compose click). Its engine is the real [PlaybackEngine],
 * Unsafe-allocated with only the fields `applyTemperedNow`'s DSD arm and the real `requestRegimeRebuild` /
 * `restartCurrentColdAt` read (the [com.voxmachinaaudio.player.engine.ModulatedDsdEngineAdmissionTest] shape). The apply is
 * called straight from the test body: never from inside `runTest`, a launched coroutine or a collector (any of which would
 * queue the resume and hide the fault, as `StandardTestDispatcher` does).
 *
 * DECLARED fakes (TA3): the engine's `queueEventTap` stands for the bridge dispatch. It records the event and then makes the
 * dispatch's first REAL publish, the engine's own `EngineDiagnosticsPublisher.clearSourceRenderForTransition()` (the StopSession's
 * clear, `QueueEventBridge` stop-session entry), synchronously inside the dispatch as the bridge does. The retry collector is
 * launched on the view model's own `viewModelScope` with the production body of the engine-lane retry collector in
 * `bindService` (`shouldRetryTemperedApply(dirty = isDirty(TEMPERED), hasPacing = diag.pacing != null)` → `applyTemperedNow()`);
 * `bindService` itself needs the whole service graph, so the body's production shape is source-pinned below.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TemperedResumedPrintApplyTest {

    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val unsafe: Unsafe by lazy { Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe }
    private fun <T> bare(c: Class<T>): T { @Suppress("UNCHECKED_CAST") return unsafe.allocateInstance(c) as T }
    private fun setField(target: Any, name: String, value: Any?) {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            try { c.getDeclaredField(name).also { it.isAccessible = true }.set(target, value); return } catch (_: NoSuchFieldException) { c = c.superclass }
        }
        throw NoSuchFieldException("$name on ${target.javaClass}")
    }
    private fun getField(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            try { return c.getDeclaredField(name).also { it.isAccessible = true }.get(target) } catch (_: NoSuchFieldException) { c = c.superclass }
        }
        throw NoSuchFieldException("$name on ${target.javaClass}")
    }

    private val wireSpec = StreamSpec(
        sampleRateHz = 176_400, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.DOP_24,
        endpointAddress = 0x01, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 512,
    )
    private val dsfMeta = SourceMetadata(
        codec = "DSF", codecClass = CodecClass.UNCOMPRESSED, sampleRateHz = 2_822_400, bitDepth = null, channelCount = 2,
        durationMs = 300_000, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    private class Rig(
        val vm: PlaybackViewModel,
        val orchestrator: DspApplyOrchestrator,
        val restarts: MutableList<QueueEvent>,
        /** Times the retry collector's body ran while a dispatch was on the stack (the re-entry window). */
        val collectorRunsInsideDispatch: IntArray,
        /** Publishes a new diagnostics snapshot carrying [PacingDiagnostics] (the next pacing publish of the session). */
        val publish: (PacingDiagnostics?) -> Unit,
    )

    /**
     * A pacing snapshot whose audible track position is [trackDeployedFrames] and whose first frame arrived at
     * [firstFrameArrivalMs] (null: no frame has flowed yet, the session parked before its seek gate).
     */
    private fun pacingAt(trackDeployedFrames: Long, firstFrameArrivalMs: Long?, reservoir: Boolean = false): PacingDiagnostics =
        bare(PacingDiagnostics::class.java).also {
            setField(it, "trackDeployedFrames", trackDeployedFrames)
            setField(it, "firstFrameArrivalMs", firstFrameArrivalMs)
            setField(it, "isReservoirStrategy", reservoir)
        }

    /**
     * A view model playing a DSD track under Source Matching (native-DSD render, a DSD source), its engine holding an active
     * session spec ([withSpec]) and the pacing snapshot [pacing] (by default one whose frames have flowed, at position 0), the
     * retry collector running, and the TEMPERED stage dirty (the toggle's
     * commit, `setTemperedSlider` → `markDirty(TEMPERED)`). With [edge] the collector first runs the reservoir-edge block of the
     * same production collector (`markAllClean()` on the false-to-true edge, then the G5 re-mark, [G5ReMarkCopy]) over the engine's
     * session regime notch [regimeNotch] and live slider [liveNotch].
     */
    private fun rig(
        withSpec: Boolean = true,
        pacing: PacingDiagnostics? = pacingAt(0L, firstFrameArrivalMs = 1L),
        edge: Boolean = false,
        regimeNotch: Int? = null,
        liveNotch: Int = 0,
    ): Rig {
        val vm = PlaybackViewModel()
        val engine = bare(PlaybackEngine::class.java)
        val publisher = EngineDiagnosticsPublisher()
        setField(engine, "diagnosticsPublisher", publisher)
        setField(engine, "playbackDiagnostics", publisher.diagnostics)
        // A playing session: a pacing snapshot and a source on the card (so the StopSession's clear is a real, distinct publish).
        @Suppress("UNCHECKED_CAST")
        val diagnostics = getField(publisher, "_diagnostics") as MutableStateFlow<PlaybackDiagnostics>
        diagnostics.value = PlaybackDiagnostics(source = dsfMeta, pacing = pacing)
        setField(engine, "activeDsdStreamInfo", bare(com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo::class.java))
        val slm = bare(SessionLifecycleManager::class.java)
        setField(slm, "stopStagedDsdPipeline", { })
        val paused = MutableStateFlow(false)
        setField(slm, "_sessionPaused", paused)
        setField(slm, "sessionPaused", paused)
        if (withSpec) slm.activeSessionSpec = wireSpec
        setField(engine, "sessionLifecycleManager", slm)
        setField(engine, "sessionTemperedRegimeNotch", regimeNotch)
        setField(engine, "temperedSlider", liveNotch)
        val bridge = bare(QueueEventBridge::class.java)
        setField(bridge, "pendingTransitionCount", java.util.concurrent.atomic.AtomicInteger(0))
        setField(engine, "queueEventBridge", bridge)

        val restarts = mutableListOf<QueueEvent>()
        var depth = 0
        val insideDispatch = IntArray(1)
        engine.queueEventTap = { event ->
            restarts += event
            depth++
            try { publisher.clearSourceRenderForTransition() } finally { depth-- }
        }
        setField(vm, "engine", engine)
        // The session as the view model sees it: active, native DSD on the wire, not bit-perfect.
        @Suppress("UNCHECKED_CAST")
        (getField(vm, "_staticDiagnostics") as MutableStateFlow<PlaybackViewModel.StaticDiagnostics>).value =
            PlaybackViewModel.StaticDiagnostics(render = bare(RenderTruth.DsdRender::class.java))
        val orchestrator = getField(vm, "dspApplyOrchestrator") as DspApplyOrchestrator
        // The retry collector, the production body (see the class KDoc and the source pin below).
        var reservoir = false
        vm.viewModelScope.launch {
            engine.playbackDiagnostics.collect { diag ->
                if (depth > 0) insideDispatch[0]++
                if (edge) {
                    val wasReservoir = reservoir
                    reservoir = diag.pacing?.isReservoirStrategy ?: false
                    if (!wasReservoir && reservoir) {
                        orchestrator.markAllClean()
                        G5ReMarkCopy.reMark(orchestrator, engine.sessionTemperedRegimeNotch, diag.pacing?.temperedDisplay?.notch, engine.temperedSlider)
                    }
                }
                if (shouldRetryTemperedApply(dirty = orchestrator.isDirty(DspApplyStage.TEMPERED), hasPacing = diag.pacing != null)) {
                    vm.applyTemperedNow()
                }
            }
        }
        orchestrator.markDirty(DspApplyStage.TEMPERED)
        return Rig(vm, orchestrator, restarts, insideDispatch) { p -> diagnostics.value = PlaybackDiagnostics(source = dsfMeta, pacing = p) }
    }

    /**
     * TA1 (what tested): on a view model playing a DSD track (Source Matching, a native-DSD render, a pacing snapshot whose first
     *   frame has arrived, so the three cures' L1 guard passes and the arm really dispatches) with the TEMPERED stage dirty, `applyTemperedNow()` is called from the test body (no coroutine event loop running). The route is
     *   DSD_REGIME_REBUILD; the real `requestRegimeRebuild` dispatches `RestartCurrentAtPositionMs`, inside which the StopSession's
     *   real `clearSourceRenderForTransition()` publish resumes the retry collector inline. Asserts that the collector DID run
     *   inside the dispatch (the window is real, not vacuous), that exactly ONE `RestartCurrentAtPositionMs` was dispatched, and
     *   that the stage ends clean. On the pre-cure arm (markClean after the dispatch) the collector sees the stage still dirty and
     *   sends a nested second restart: two events, as the field log shows ("dispatching ... twice").
     * TA2 (user-observable): turning BassPrint on (or off) while a DSD track plays under Source Matching or Wide gives a short pause
     *   and the track resumes about half a second before where it was; it never stops dead (the nested restart superseded the
     *   outer one, whose start then discarded itself as stale, and nothing played).
     * TA3 (semantics): campaign `campaign_rite_of_the_resumed_print.md` §3 A.2 and invariant I1 (one apply sends at most one
     *   restart, whatever the retry collectors do during its dispatch); the inline Main.immediate resume is the field interleaving
     *   of §1 "The stop". DECLARED fakes: the dispatch tap and the test-launched collector (class KDoc).
     */
    @Test
    fun `one apply on a playing DSD track sends exactly one restart, whatever the retry collector does inside it`() {
        val r = rig()
        r.vm.applyTemperedNow()
        assertTrue("the retry collector ran inside the dispatch (the re-entry window is exercised)", r.collectorRunsInsideDispatch[0] >= 1)
        assertEquals("one apply, one restart: ${r.restarts}", listOf<QueueEvent>(QueueEvent.RestartCurrentAtPositionMs(0L)), r.restarts.toList())
        assertEquals("the apply that dispatched leaves the stage clean", false, r.orchestrator.isDirty(DspApplyStage.TEMPERED))
    }

    /**
     * TA1 (what tested): the same view model, but its engine holds NO active session spec. `applyTemperedNow()` routes to
     *   DSD_REGIME_REBUILD; the real `requestRegimeRebuild` exits at its spec guard and dispatches nothing. Asserts zero events and
     *   that the TEMPERED stage is still dirty afterwards.
     * TA2 (user-observable): a BassPrint change made in the instant no session can take it is not lost: the next diagnostics
     *   snapshot re-attempts it, so the track still ends up with BassPrint as the toggle shows, and the "Taking effect" state never
     *   claims a restart that was never sent.
     * TA3 (semantics): campaign §3 A.1 and A.2 (the arm re-marks dirty when nothing was dispatched) and invariant I2; the heretical
     *   arm's B6 rule (clean only when a dispatch was made), named by the Antecessor as the precedent (§2).
     */
    @Test
    fun `an apply refused for no session spec leaves the stage dirty and sends nothing`() {
        val r = rig(withSpec = false)
        r.vm.applyTemperedNow()
        assertTrue("nothing was dispatched: ${r.restarts}", r.restarts.isEmpty())
        assertEquals("the undispatched apply stays dirty, for the retry", true, r.orchestrator.isDirty(DspApplyStage.TEMPERED))
    }

    // ---- Rite of the Resumed Print, three cures, L1 (I1): no restart from a position the session does not yet hold ----

    /** Ten seconds into the track at the wire rate (176.4 kHz); the restart lands 500 ms back, at 9,500 ms. */
    private val tenSecondsFrames = 176_400L * 10

    /**
     * TA1 (what tested): the DSD arm with NO pacing snapshot (the window before a new session's first snapshot): the apply sends no
     *   restart and leaves TEMPERED dirty. The session's first snapshot with frames, published next, resumes the retry collector,
     *   which applies it: exactly one `RestartCurrentAtPositionMs(9500)`, the position the snapshot holds less the 500 ms backtrack,
     *   and the stage ends clean. On 213d7b1b8 the apply restarts at once at 0 (`requestRegimeRebuild`'s null-pacing fallback).
     * TA2 (user-observable): a second BassPrint tap right after the first resumes where the track was, about half a second back,
     *   after one more short gap; it no longer restarts the track from 0:00.
     * TA3 (semantics): `campaign_rite_of_the_resumed_print_three_cures.md` §3 L1 and invariant I1. DECLARED fakes: class KDoc.
     */
    @Test
    fun `an apply before the session's first snapshot waits dirty, then restarts once at the snapshot's position`() {
        val r = rig(pacing = null)
        r.vm.applyTemperedNow()
        assertTrue("no restart without a position: ${r.restarts}", r.restarts.isEmpty())
        assertEquals("the stage stays dirty for the retry", true, r.orchestrator.isDirty(DspApplyStage.TEMPERED))
        r.publish(pacingAt(tenSecondsFrames, firstFrameArrivalMs = 40L))
        assertEquals("one restart, at the real position: ${r.restarts}",
            listOf<QueueEvent>(QueueEvent.RestartCurrentAtPositionMs(9_500L)), r.restarts.toList())
        assertEquals(false, r.orchestrator.isDirty(DspApplyStage.TEMPERED))
    }

    /**
     * TA1 (what tested): the DSD arm with a pacing snapshot whose `firstFrameArrivalMs` is null (a just-restarted session parked
     *   paused before its seek gate: its snapshots carry position 0): no restart, TEMPERED dirty, and a second snapshot still
     *   without frames applies nothing either. The first snapshot with frames applies it once, at its position (9,500 ms). On
     *   213d7b1b8 the apply restarts at once at position 0.
     * TA2 (user-observable): a BassPrint tap while a just-restarted DSD track is still paused takes effect when play resumes, at
     *   the real position; it no longer restarts the track from 0:00.
     * TA3 (semantics): campaign §3 L1 ("the paused restart") and I1. DECLARED fakes: class KDoc.
     */
    @Test
    fun `an apply on a paused restarted session with no frame yet waits dirty, then restarts once when frames flow`() {
        val r = rig(pacing = pacingAt(0L, firstFrameArrivalMs = null))
        r.vm.applyTemperedNow()
        assertTrue("no restart from a position not yet held: ${r.restarts}", r.restarts.isEmpty())
        assertEquals("the stage stays dirty for the retry", true, r.orchestrator.isDirty(DspApplyStage.TEMPERED))
        r.publish(pacingAt(0L, firstFrameArrivalMs = null).also { setField(it, "pipelineDepthFrames", 1L) })
        assertTrue("a pause-loop snapshot still applies nothing: ${r.restarts}", r.restarts.isEmpty())
        r.publish(pacingAt(tenSecondsFrames, firstFrameArrivalMs = 40L))
        assertEquals("one restart, at the real position: ${r.restarts}",
            listOf<QueueEvent>(QueueEvent.RestartCurrentAtPositionMs(9_500L)), r.restarts.toList())
        assertEquals(false, r.orchestrator.isDirty(DspApplyStage.TEMPERED))
    }

    /**
     * TA1 (what tested): the second tap of a double toggle through the reservoir edge of the restarted session. The first tap's
     *   restart built the session with its regime decided at 5; the second tap (slider to 0) lands before its first snapshot (no
     *   pacing): the arm waits, dirty. The first snapshot raises the reservoir edge (false to true) with no frame yet: the edge's
     *   `markAllClean()` wipes the flag and the G5 re-mark (decided 5, live 0) restores it, and the arm still waits (no frame).
     *   The snapshot with frames restarts once, at 9,500 ms. Control: with the slider still at 5 (decided 5, live 5) the edge wipes
     *   the flag and nothing re-marks it: no restart. So the flag survives the edge only through the G5 re-mark.
     * TA2 (user-observable): BassPrint turned on then straight off on a playing DSD track ends native, resumed where it was, about
     *   half a second back; it is neither lost at the new session's start nor restarted from 0:00.
     * TA3 (semantics): campaign §3 L1 and I1 with the G5 re-mark (L3, I3), Reductor and Logis P2. LIMIT, declared: the edge block
     *   and the retry are test copies of the `bindService` collector (no JVM test drives `bindService`); the edge's G5 re-mark is
     *   checked against production by [G5ReMarkCopy.assertG5CopyMatchesProduction], the retry body by the source pin below, and
     *   the DSD arm (`applyTemperedNow`) is the real one.
     */
    @Test
    fun `a second tap before the restarted session's first snapshot survives the reservoir edge through G5 and restarts at the real position`() {
        G5ReMarkCopy.assertG5CopyMatchesProduction()
        val r = rig(pacing = null, edge = true, regimeNotch = 5, liveNotch = 0)
        r.vm.applyTemperedNow()
        assertTrue("no restart before the first snapshot: ${r.restarts}", r.restarts.isEmpty())
        r.publish(pacingAt(0L, firstFrameArrivalMs = null, reservoir = true))
        assertEquals("the edge's clean-up was undone by the G5 re-mark", true, r.orchestrator.isDirty(DspApplyStage.TEMPERED))
        assertTrue("and no frame yet: still no restart: ${r.restarts}", r.restarts.isEmpty())
        r.publish(pacingAt(tenSecondsFrames, firstFrameArrivalMs = 40L, reservoir = true))
        assertEquals("one restart, at the real position: ${r.restarts}",
            listOf<QueueEvent>(QueueEvent.RestartCurrentAtPositionMs(9_500L)), r.restarts.toList())
        assertEquals(false, r.orchestrator.isDirty(DspApplyStage.TEMPERED))

        val control = rig(pacing = null, edge = true, regimeNotch = 5, liveNotch = 5)
        control.publish(pacingAt(0L, firstFrameArrivalMs = null, reservoir = true))
        assertEquals("control: the edge wipes a flag G5 does not restore", false, control.orchestrator.isDirty(DspApplyStage.TEMPERED))
        control.publish(pacingAt(tenSecondsFrames, firstFrameArrivalMs = 40L, reservoir = true))
        assertTrue("control: no restart: ${control.restarts}", control.restarts.isEmpty())
    }

    /**
     * TA1 (what tested): source pin on `PlaybackViewModel.kt`: the engine-lane diagnostics collector in `bindService` collects
     *   `eng.playbackDiagnostics` and, after its session clean-up, calls `applyTemperedNow()` under
     *   `shouldRetryTemperedApply(dirty = dspApplyOrchestrator.isDirty(DspApplyStage.TEMPERED), hasPacing = diag.pacing != null)`;
     *   that is the body the behavioural tests above launch. And the DSD arm cleans the stage BEFORE it calls `requestRegimeRebuild`.
     * TA2 (user-observable): the one-restart guarantee above is the guarantee of the shipping collector, not of a test copy: a
     *   BassPrint change on a DSD track resumes the track.
     * TA3 (semantics): campaign §3 A.2 and I1; ties the declared collector fake to production.
     */
    @Test
    fun `source pin - the production retry collector has the body the rig runs, and the DSD arm cleans before it dispatches`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")
        // The one collector of `eng.playbackDiagnostics` that retries the tempered apply.
        val collector = Regex("""eng\.playbackDiagnostics\.collect \{ diag ->""").findAll(src)
            .map { src.substring(it.range.first).substringBefore("\n        }\n") }
            .single { it.contains("shouldRetryTemperedApply(") }
        val retryBody = Regex(
            """if \(shouldRetryTemperedApply\(\s*dirty = dspApplyOrchestrator\.isDirty\(DspApplyStage\.TEMPERED\),\s*hasPacing = diag\.pacing != null,\s*\)\s*\)\s*\{\s*applyTemperedNow\(\)\s*\}""",
        )
        assertEquals("the collector's retry is exactly the body the rig runs", 1, retryBody.findAll(collector).count())
        val arm = src.substring(src.indexOf("ApplyTemperedRoute.DSD_REGIME_REBUILD -> {"))
            .substringBefore("ApplyTemperedRoute.ORCHESTRATOR_APPLY ->")
        val clean = arm.indexOf("dspApplyOrchestrator.markClean(DspApplyStage.TEMPERED)")
        val dispatch = arm.indexOf("requestRegimeRebuild(")
        assertTrue("the arm cleans and dispatches", clean >= 0 && dispatch >= 0)
        assertTrue("the stage is cleaned before the restart is sent", clean < dispatch)
    }

    private fun file(rel: String): java.io.File {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) if (f.exists()) return f
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    private fun readCode(rel: String): String = file(rel).readText().replace("\r\n", "\n").lineSequence()
        .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")
}
