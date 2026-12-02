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

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.ResamplerRefusalKind
import com.voxmachinaaudio.player.common.ResamplerRefusalRecord
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.engine.policy.AdmissionReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.util.concurrent.Executor

/**
 * Rite of the Even Interval G2: the divergence between what the listener CHOSE and what RUNS is DERIVED from live lane state, never latched
 * (`PlaybackViewModel.recomputeResamplerDivergence`): the lane's running mode against the chosen one, the lane's last refusal record, and whether an
 * accepted offer is still PENDING. Driven here against REAL lane objects (the hot-swappable resampler of each lane, with a fake kernel) planted into
 * Unsafe-allocated engine / service / pipeline / session shells (the pattern of `DynamicTruthPublisherTest`), then the private recompute is invoked.
 * Robolectric only for the ViewModel's construction.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackViewModelResamplerRealignTest {

    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    // ---- reflection plumbing ----
    private val unsafe: Unsafe by lazy { Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe }
    private fun <T> bare(c: Class<T>): T { @Suppress("UNCHECKED_CAST") return unsafe.allocateInstance(c) as T }
    private fun setField(target: Any, name: String, value: Any?) {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            try { c.getDeclaredField(name).also { it.isAccessible = true }.set(target, value); return } catch (_: NoSuchFieldException) { c = c.superclass }
        }
        throw NoSuchFieldException("$name on ${target.javaClass}")
    }

    private class Manual : Executor {
        val tasks = ArrayList<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun runAll() { val t = ArrayList(tasks); tasks.clear(); t.forEach { it.run() } }
    }

    // engine-lane resampler (real class, fake kernel)
    private class EPcm(override val sampleRateHz: Int) : com.voxmachinaaudio.player.audio.PcmFloatSource {
        override val channelCount = 2; override val sourceBitDepth = 24; override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int { target.fill(0.1f, 0, requestedFrames * 2); return requestedFrames }
        override fun close() = Unit
    }
    private class EKernel(val up: com.voxmachinaaudio.player.audio.PcmFloatSource, val out: Int) : com.voxmachinaaudio.player.audio.PcmFloatSource by up {
        override val sampleRateHz get() = out
    }
    private fun engineResampler(preferred: ResamplerFilterMode, fitsBrickwall: Boolean, ex: Executor) =
        com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource(
            inner = EPcm(44_100), inputRateHz = 44_100, outputRateHz = 48_000, filterMode = preferred,
            resamplerFactory = { up, plan -> EKernel(up, plan.targetRateHz) },
            resamplerCeilingExceeded = { _, _, _, m -> !fitsBrickwall && m == ResamplerFilterMode.BRICKWALL.nativeValue },
            replayWindow = { _, _, _, _ -> 1_000 }, stageExecutor = ex,
        )

    // heretical-lane resampler
    private class HPcm(override val sampleRateHz: Int) : com.voxmachinaaudio.player.heretical.source.PcmFloatSource {
        override val channelCount = 2; override val sourceBitDepth = 24; override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int { target.fill(0.1f, 0, requestedFrames * 2); return requestedFrames }
        override fun close() = Unit
    }
    private class HKernel(val up: com.voxmachinaaudio.player.heretical.source.PcmFloatSource, val out: Int) : com.voxmachinaaudio.player.heretical.source.PcmFloatSource by up {
        override val sampleRateHz get() = out
    }
    private fun hereticalResampler(preferred: com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode, fitsBrickwall: Boolean, ex: Executor) =
        com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource(
            inner = HPcm(44_100), inputRateHz = 44_100, outputRateHz = 48_000, filterMode = preferred,
            resamplerFactory = { up, plan -> HKernel(up, plan.targetRateHz) },
            resamplerCeilingExceeded = { _, _, _, m -> !fitsBrickwall && m == 3 },
            replayWindow = { _, _, _, _ -> 1_000 }, stageExecutor = ex,
        )

    private fun newVm(chosen: String, policy: FidelityPolicy): PlaybackViewModel {
        val vm = PlaybackViewModel()
        (PlaybackViewModel::class.java.getDeclaredField("_resampleFilterMode").also { it.isAccessible = true }.get(vm) as MutableStateFlow<String>).value = chosen
        (PlaybackViewModel::class.java.getDeclaredField("_fidelityPolicy").also { it.isAccessible = true }.get(vm) as MutableStateFlow<FidelityPolicy>).value = policy
        return vm
    }
    @Suppress("UNCHECKED_CAST")
    private fun MutableStateFlow<*>.asMutable() = this as MutableStateFlow<Any?>

    private fun recompute(vm: PlaybackViewModel) {
        PlaybackViewModel::class.java.getDeclaredMethod("recomputeResamplerDivergence").also { it.isAccessible = true }.invoke(vm)
    }

    /** An engine shell whose session resampler is [hot], with [record] as its last refusal. */
    private fun plantEngine(vm: PlaybackViewModel, hot: com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource, record: ResamplerRefusalRecord?) {
        val engine = bare(com.voxmachinaaudio.player.engine.PlaybackEngine::class.java)
        val dispatcher = bare(com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher::class.java)
        dispatcher.sessionResampler = hot
        setField(engine, "sessionCreationDispatcher\$delegate", lazyOf(dispatcher))
        val flow = MutableStateFlow(record)
        setField(engine, "_resamplerRefusal", flow)
        setField(engine, "resamplerRefusal", flow)
        // the session spec the engine reads its output rate from (48 kHz)
        val lifecycle = bare(com.voxmachinaaudio.player.engine.session.SessionLifecycleManager::class.java)
        lifecycle.activeSessionSpec = com.voxmachinaaudio.player.audio.StreamSpec(
            sampleRateHz = 48_000, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = com.voxmachinaaudio.player.audio.PayloadFormat.S24_3LE,
            endpointAddress = 1, feedbackEndpointAddress = 0, syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS, maxPacketSize = 576,
        )
        setField(engine, "sessionLifecycleManager", lifecycle)
        setField(vm, "engine", engine)
    }

    /** A service shell owning the output for the heretical lane, its AAudio session holding [hot], [record] as the pipeline's last refusal. */
    private fun plantService(vm: PlaybackViewModel, hot: com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource, record: ResamplerRefusalRecord?) {
        val service = bare(com.voxmachinaaudio.player.service.PlaybackService::class.java)
        val owner = Class.forName("com.voxmachinaaudio.player.service.PlaybackService\$OutputOwner\$Heretical").getField("INSTANCE").get(null)
        setField(service, "outputOwner", owner)
        val session = bare(com.voxmachinaaudio.player.heretical.session.HereticalAAudioStreamingSession::class.java)
        setField(session, "resampler", hot)
        val lifecycle = bare(com.voxmachinaaudio.player.heretical.HereticalLifecycleManager::class.java)
        setField(lifecycle, "activeAAudioSession", session)
        val pipeline = bare(com.voxmachinaaudio.player.heretical.HereticalPipeline::class.java)
        setField(pipeline, "lifecycleManager", lifecycle)
        val flow = MutableStateFlow(record)
        setField(pipeline, "_resamplerRefusal", flow)
        setField(pipeline, "resamplerRefusal", flow)
        setField(service, "hereticalPipeline", pipeline)
        setField(vm, "playbackService", service)
    }

    private val pairRecord = ResamplerRefusalRecord("BRICKWALL", ResamplerRefusalKind.MEMORY_CEILING, 44_100, 48_000)

    // TA1: ENGINE LANE. (a) The listener chose BRICKWALL; the pair fits only MATHEMATICAL, so the resampler was built under MATHEMATICAL (fit-first) and the lane's record names BRICKWALL for 44.1 -> 48: the divergence is
    //   published as DATA -- ResamplerModeDivergence(running MATHEMATICAL, refused BRICKWALL, MEMORY_CEILING, pair 44100 -> 48000) -- and the picker SHOWS the running mode (resampleFilterMode "MATHEMATICAL"). (b) A running mode
    //   that differs with NO record naming the chosen mode is no divergence on the engine lane (the apply is a choice in flight). (c) A BUILD_FAILED record yields the BUILD_FAILED reason. (d) Derived, never latched: when the record
    //   goes (or the running mode becomes the chosen one) the next recompute clears it and the picker shows the choice again.
    // TA2: the picker never shows a filter that is not playing, and the reason travels as typed data for the surface to word; the next pair that admits the preference ends the divergence by itself.
    // TA3: PlaybackViewModel.recomputeResamplerDivergence / resamplerModeDivergence / resampleFilterMode (campaign section 2.3, Ergonomicus cure).
    @Test
    fun `the engine lane derives the divergence from the running mode and the refusal record, and clears it by itself`() {
        val vm = newVm("BRICKWALL", FidelityPolicy.WIDE)
        val hot = engineResampler(ResamplerFilterMode.BRICKWALL, fitsBrickwall = false, ex = Manual())
        assertEquals(ResamplerFilterMode.MATHEMATICAL, hot.filterMode)
        plantEngine(vm, hot, pairRecord)
        recompute(vm)
        assertEquals(
            PlaybackViewModel.ResamplerModeDivergence(ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL, AdmissionReason.RESAMPLER_MEMORY_CEILING, 44_100 to 48_000),
            vm.resamplerModeDivergence.value,
        )
        assertEquals("MATHEMATICAL", vm.resampleFilterMode.value)

        plantEngine(vm, hot, null)
        recompute(vm)
        assertNull("no record names the chosen mode: no divergence on the engine lane", vm.resamplerModeDivergence.value)
        assertEquals("BRICKWALL", vm.resampleFilterMode.value)

        plantEngine(vm, hot, ResamplerRefusalRecord("BRICKWALL", ResamplerRefusalKind.BUILD_FAILED, 44_100, 48_000))
        recompute(vm)
        assertEquals(AdmissionReason.RESAMPLER_BUILD_FAILED, vm.resamplerModeDivergence.value!!.reason)

        val admitting = engineResampler(ResamplerFilterMode.BRICKWALL, fitsBrickwall = true, ex = Manual())
        plantEngine(vm, admitting, pairRecord)
        recompute(vm)
        assertNull("the running mode IS the chosen one: the old record no longer diverges", vm.resamplerModeDivergence.value)
        assertEquals("BRICKWALL", vm.resampleFilterMode.value)
    }

    // TA1: F2, ENGINE LANE: a SUCCESSFUL toggle publishes no divergence at any point. The listener's BRICKWALL offer is accepted (the pair fits): while the offer is PENDING (staged, not yet drained) isFilterModeOfferPending is true and
    //   the recompute publishes none even with a (stale) record naming BRICKWALL; after the pacing read installs it the running mode equals the chosen one and the recompute publishes none, the picker showing BRICKWALL throughout.
    // TA2: choosing a filter and having it apply must never flash a "the Engine kept ..." confession in between.
    // TA3: recomputeResamplerDivergence offerPending guard; isFilterModeOfferPending.
    @Test
    fun `a successful engine toggle publishes no divergence while pending or after it applies`() {
        val vm = newVm("BRICKWALL", FidelityPolicy.WIDE)
        val ex = Manual()
        val hot = engineResampler(ResamplerFilterMode.MATHEMATICAL, fitsBrickwall = true, ex = ex)
        plantEngine(vm, hot, pairRecord)  // a stale record from an earlier pair that did not admit BRICKWALL
        assertNull(hot.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        assertTrue(hot.isFilterModeOfferPending)
        recompute(vm)
        assertNull("pending: a choice in flight, not a divergence", vm.resamplerModeDivergence.value)
        assertEquals("BRICKWALL", vm.resampleFilterMode.value)

        ex.runAll()
        hot.readInterleaved(FloatArray(16), 8)
        assertEquals(ResamplerFilterMode.BRICKWALL, hot.filterMode)
        recompute(vm)
        assertNull("applied: running equals chosen", vm.resamplerModeDivergence.value)
        assertEquals("BRICKWALL", vm.resampleFilterMode.value)
    }

    // TA1: F2, HERETICAL LANE (real heretical resampler in a session shell): a successful live toggle publishes NO divergence while the offer is pending and none after the drain applies it. And the lane's contrasting cases: a
    //   running mode that differs from the chosen one with no offer pending IS a divergence (offers apply live; a differing mode means the pair did not admit the choice) -- reason from the record (MEMORY_CEILING here) -- and the picker
    //   shows the running mode; once the running mode equals the chosen one the divergence is gone.
    // TA2: the heretical listener who changes the filter sees it apply without any "kept" line.
    // TA3: PlaybackViewModel.recomputeResamplerDivergence heretical branch; HereticalLifecycleManager.resamplerOfferPending / runningResamplerFilterMode.
    @Test
    fun `a successful heretical toggle publishes no divergence, and a differing settled mode does`() {
        val vm = newVm("BRICKWALL", FidelityPolicy.HERETICAL)
        val ex = Manual()
        val hot = hereticalResampler(com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode.MATHEMATICAL, fitsBrickwall = true, ex = ex)
        plantService(vm, hot, null)
        assertNull(hot.offerFilterMode(com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode.BRICKWALL))
        recompute(vm)
        assertNull("pending: none", vm.resamplerModeDivergence.value)
        assertEquals("BRICKWALL", vm.resampleFilterMode.value)
        ex.runAll()
        hot.readInterleaved(FloatArray(16), 8)
        recompute(vm)
        assertNull("applied: none", vm.resamplerModeDivergence.value)
        assertEquals("BRICKWALL", vm.resampleFilterMode.value)

        val refused = hereticalResampler(com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode.BRICKWALL, fitsBrickwall = false, ex = Manual())
        plantService(vm, refused, pairRecord)
        recompute(vm)
        assertEquals(
            PlaybackViewModel.ResamplerModeDivergence(ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL, AdmissionReason.RESAMPLER_MEMORY_CEILING, 44_100 to 48_000),
            vm.resamplerModeDivergence.value,
        )
        assertEquals("MATHEMATICAL", vm.resampleFilterMode.value)
    }

    private fun applyOrchestrator(vm: PlaybackViewModel) =
        PlaybackViewModel::class.java.getDeclaredField("dspApplyOrchestrator").also { it.isAccessible = true }.get(vm) as com.voxmachinaaudio.player.engine.dsp.DspApplyOrchestrator
    private fun engineOf(vm: PlaybackViewModel) =
        PlaybackViewModel::class.java.getDeclaredField("engine").also { it.isAccessible = true }.get(vm) as com.voxmachinaaudio.player.engine.PlaybackEngine
    private fun resamplerStageDirty(vm: PlaybackViewModel) =
        applyOrchestrator(vm).isDirty(com.voxmachinaaudio.player.engine.dsp.DspApplyStage.RESAMPLER)

    // TA1: APPLY NOW PROBES BEFORE IT REWINDS (engine lane): the listener's BRICKWALL choice is staged for Apply Now (the stage is dirty); the running pair cannot take BRICKWALL (the ceiling probe answers exceeded for mode 3).
    //   applyResamplerNow() returns with NOTHING MOVED: no rewind or seek (reaching the rewind would read the diagnostics the engine shell does not have), the stage is marked CLEAN, the refusal is RECORDED (BRICKWALL, MEMORY_CEILING, the
    //   pair 44100 -> 48000) and the divergence is derived at once (running MATHEMATICAL, refused BRICKWALL, the pair), the picker showing MATHEMATICAL. THE CONTROL: with a pair that admits BRICKWALL the same call goes PAST the probe
    //   (it reaches the diagnostics read and fails on the shell with a NullPointerException: the proof that the flow continued toward the rewind), leaves the stage dirty and records no refusal.
    // TA2: a listener who taps Apply Now for a filter the pair cannot take loses no half second of audio to a rewind that cannot end in the change.
    // TA3: PlaybackViewModel.applyResamplerNow probe-before-rewind; PlaybackEngine.probeResamplerOffer / recordResamplerRefusal.
    @Test
    fun `apply now asks the ceiling before the rewind and a refusal moves nothing`() {
        val vm = newVm("BRICKWALL", FidelityPolicy.WIDE)
        plantEngine(vm, engineResampler(ResamplerFilterMode.MATHEMATICAL, fitsBrickwall = false, ex = Manual()), null)
        applyOrchestrator(vm).markDirty(com.voxmachinaaudio.player.engine.dsp.DspApplyStage.RESAMPLER)
        assertTrue(resamplerStageDirty(vm))
        vm.applyResamplerNow()
        assertTrue("the stage is marked clean: the choice was refused, not pending", !resamplerStageDirty(vm))
        assertEquals(ResamplerRefusalRecord("BRICKWALL", ResamplerRefusalKind.MEMORY_CEILING, 44_100, 48_000), engineOf(vm).resamplerRefusal.value)
        assertEquals(
            PlaybackViewModel.ResamplerModeDivergence(ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL, AdmissionReason.RESAMPLER_MEMORY_CEILING, 44_100 to 48_000),
            vm.resamplerModeDivergence.value,
        )
        assertEquals("MATHEMATICAL", vm.resampleFilterMode.value)

        val vm2 = newVm("BRICKWALL", FidelityPolicy.WIDE)
        plantEngine(vm2, engineResampler(ResamplerFilterMode.MATHEMATICAL, fitsBrickwall = true, ex = Manual()), null)
        applyOrchestrator(vm2).markDirty(com.voxmachinaaudio.player.engine.dsp.DspApplyStage.RESAMPLER)
        val thrown = runCatching { vm2.applyResamplerNow() }.exceptionOrNull()
        assertTrue("the accepted flow went on toward the rewind (the shell has no diagnostics): $thrown", thrown is NullPointerException)
        assertTrue("still dirty: nothing was applied", resamplerStageDirty(vm2))
        assertNull(engineOf(vm2).resamplerRefusal.value)
    }

    // TA1: nothing has been read from the store and no lane is bound: persistedModeFallback and resamplerModeDivergence start null.
    // TA2/TA3: F-RS-F initial state.
    @Test
    fun `the confessions start absent`() {
        val vm = PlaybackViewModel()
        assertNull(vm.persistedModeFallback.value)
        assertNull(vm.resamplerModeDivergence.value)
    }
}
