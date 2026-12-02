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

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.dsp.DspApplyOrchestrator
import com.voxmachinaaudio.player.engine.dsp.DspApplyStage
import com.voxmachinaaudio.player.engine.tempered.StageStress
import com.voxmachinaaudio.player.engine.tempered.TemperedStageTestBase
import com.voxmachinaaudio.player.heretical.dsp.HereticalTemperedResolution
import com.voxmachinaaudio.player.heretical.session.HereticalDspChainBuilder
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Basshead's Benediction G4, two of the Regent's rulings (2026-11-15), through the real ViewModel and the real heretical resampler lane:
 *
 * - "Limit resampler changes to 1 per second. Grey shit out.": `PlaybackViewModel.setResampleFilterMode` ignores a change while the 1000 ms window is shut
 *   (`RESAMPLER_CHANGE_DWELL_MS`, `_resamplerChangeWindowOpen`) or while policy changes are locked, and `resamplerModeChangeEnabled` is the flow the chips grey on;
 * - "Keep stage first; no margin": a filter-mode change while the stage runs goes through the lane's live hot swap (`offerFilterMode`), with no rebuild, no seek and no restart.
 *
 * ## How time is driven (read this)
 * The window is read from `System.nanoTime()` directly (`:7192` stamp, `:1206` derivation): there is no clock seam. These tests do NOT sleep. The window's CLOSE is exercised in real time (the
 * calls inside it run microseconds apart, nowhere near 1000 ms); its REOPENING is driven by rewinding the ViewModel's private `lastResamplerChangeAtMs` stamp past 1000 ms and then invoking the private
 * `recomputeResamplerDivergence` (the very function the 500 ms tick calls, and the pattern of `PlaybackViewModelResamplerRealignTest`). The 500 ms loop itself is NOT exercised (it needs the store,
 * which is bound at attach); only its body is. No test asserts the 999 ms edge, which would race real time.
 *
 * ## Store
 * A real `PlaybackStateStore` is planted. Writes are ordered by the DataStore's own transaction queue, so a no-op `edit {}` awaited AFTER a call is a barrier behind any write that call launched; the
 * key is read after it.
 *
 * TA1: each test names its kind. The greyed chips and the screen wiring are PINS (a Compose screen is not driven here; `BenedictionPenitentComposeTest` is the house for that).
 * TA2: a listener who taps a filter twice in a second gets one change and a greyed picker; one who taps a filter with BassPrint on hears no restart.
 * TA3: `PlaybackViewModel.setResampleFilterMode`, `resamplerModeChangeEnabled`, `ResamplerSubSection.modeChangeEnabled`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HereticalG4FinalShapeDwellTest : TemperedStageTestBase() {

    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    // ------------------------------------------------------------------------------------------------------------------------------ plumbing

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

    private class Manual : Executor {
        val tasks = ArrayList<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun runAll() { val t = ArrayList(tasks); tasks.clear(); t.forEach { it.run() } }
    }

    private class HPcm(override val sampleRateHz: Int) : PcmFloatSource {
        override val channelCount = 2; override val sourceBitDepth = 24; override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int { target.fill(0.1f, 0, requestedFrames * 2); return requestedFrames }
        override fun close() = Unit
    }
    private class HKernel(val up: PcmFloatSource, val out: Int) : PcmFloatSource by up {
        override val sampleRateHz get() = out
    }
    private fun lane(inner: PcmFloatSource, preferred: ResamplerFilterMode, ex: Executor) = HotSwappableResamplerSource(
        inner = inner, inputRateHz = 44_100, outputRateHz = 48_000, filterMode = preferred,
        resamplerFactory = { up, plan -> HKernel(up, plan.targetRateHz) },
        resamplerCeilingExceeded = { _, _, _, _ -> false }, // every offer is admissible: a refusal path needs a diagnostics snapshot the shell lacks
        replayWindow = { _, _, _, _ -> 1_000 }, stageExecutor = ex,
    )

    private class Rig(val vm: PlaybackViewModel, val service: Any, val lifecycle: Any, val hot: HotSwappableResamplerSource, val ex: Manual, val restarts: AtomicInteger)

    /** A ViewModel under HERETICAL whose service shell owns the output, its AAudio session holding [hot] over [inner], with the store planted. */
    private fun rig(inner: PcmFloatSource = HPcm(44_100), chosen: String = "MATHEMATICAL"): Rig {
        val vm = PlaybackViewModel()
        (getField(vm, "_resampleFilterMode") as MutableStateFlow<String>).value = chosen
        (getField(vm, "_fidelityPolicy") as MutableStateFlow<FidelityPolicy>).value = FidelityPolicy.HERETICAL
        val store = PlaybackStateStore(RuntimeEnvironment.getApplication())
        setField(vm, "stateStore", store)
        // the DataStore is a process-wide singleton under Robolectric: seed the key so no earlier test's write is read as this one's
        runBlocking { store.setResampleFilterMode(chosen) }
        val ex = Manual()
        val hot = lane(inner, ResamplerFilterMode.MATHEMATICAL, ex)
        val restarts = AtomicInteger()
        val service = bare(com.voxmachinaaudio.player.service.PlaybackService::class.java)
        val owner = Class.forName("com.voxmachinaaudio.player.service.PlaybackService\$OutputOwner\$Heretical").getField("INSTANCE").get(null)
        setField(service, "outputOwner", owner)
        // A tripwire: a restart or a seek reaching the service would pass this gate and meet the shell's null `_activePipeline`, throwing.
        setField(service, "fullyInitialized", true)
        val session = bare(com.voxmachinaaudio.player.heretical.session.HereticalAAudioStreamingSession::class.java)
        setField(session, "resampler", hot)
        val lifecycle = bare(com.voxmachinaaudio.player.heretical.HereticalLifecycleManager::class.java)
        setField(lifecycle, "activeAAudioSession", session)
        setField(lifecycle, "onSeekRestart", { _: Long -> restarts.incrementAndGet(); Unit })
        val pipeline = bare(com.voxmachinaaudio.player.heretical.HereticalPipeline::class.java)
        setField(pipeline, "lifecycleManager", lifecycle)
        val flow = MutableStateFlow<com.voxmachinaaudio.player.common.ResamplerRefusalRecord?>(null)
        setField(pipeline, "_resamplerRefusal", flow)
        setField(pipeline, "resamplerRefusal", flow)
        setField(service, "hereticalPipeline", pipeline)
        setField(vm, "playbackService", service)
        return Rig(vm, service, lifecycle, hot, ex, restarts)
    }

    /** What the 500 ms tick runs. */
    private fun tick(vm: PlaybackViewModel) {
        PlaybackViewModel::class.java.getDeclaredMethod("recomputeResamplerDivergence").also { it.isAccessible = true }.invoke(vm)
    }

    private fun nowMs() = System.nanoTime() / 1_000_000L
    private fun stamp(vm: PlaybackViewModel): Long? = getField(vm, "lastResamplerChangeAtMs") as Long?

    /** Rewinds the window's stamp [agoMs] into the past: the only clock the code reads is `System.nanoTime()`, so the past is what is moved. */
    private fun rewindStamp(vm: PlaybackViewModel, agoMs: Long) = setField(vm, "lastResamplerChangeAtMs", nowMs() - agoMs)

    private fun setPolicyChangeEnabled(vm: PlaybackViewModel, v: Boolean) { (getField(vm, "_policyChangeEnabled") as MutableStateFlow<Boolean>).value = v }

    @Suppress("UNCHECKED_CAST")
    private fun rawStore(): DataStore<Preferences> {
        val m = Class.forName("com.voxmachinaaudio.player.persistence.PlaybackStateStoreKt").declaredMethods.first {
            DataStore::class.java.isAssignableFrom(it.returnType) && it.parameterTypes.contentEquals(arrayOf<Class<*>>(android.content.Context::class.java))
        }
        m.isAccessible = true
        return m.invoke(null, RuntimeEnvironment.getApplication()) as DataStore<Preferences>
    }

    /** The persisted mode, read after a no-op transaction queued behind every write already launched (the DataStore serialises transactions). */
    private fun persisted(vm: PlaybackViewModel): String = runBlocking {
        rawStore().edit { }
        (getField(vm, "stateStore") as PlaybackStateStore).resampleFilterMode.first()
    }

    private fun drain(r: Rig) { r.ex.runAll(); r.hot.readInterleaved(FloatArray(16), 8) }

    // ------------------------------------------------------------------------------------------------------------------------------ item 1: the dwell

    /**
     * TA1 (behavioural): the window. A change is taken: the enabled flow is false at once, on return (before any tick), the chosen mode, the shown mode and the persisted key are the new one and the lane holds
     *   one pending offer. A second change inside the window is IGNORED: the mode (chosen, shown, lane, store) is unchanged, no second offer is staged, the stamp has not moved (an ignored tap does not extend
     *   the window), and a tick inside the window does not reopen it. After the stamp is rewound past 1000 ms and the tick runs, the flow is true and a change is taken again, and the flow closes again at once.
     * TA2: one resampler change per second, none overtaking another.
     * TA3: `setResampleFilterMode`; `resamplerModeChangeEnabled`; `RESAMPLER_CHANGE_DWELL_MS`. Time: rewound stamp, see the class note.
     */
    @Test
    fun `a second filter change inside the window is ignored and one after it reopens is taken`() {
        val r = rig()
        val vm = r.vm
        assertTrue("open before any change", vm.resamplerModeChangeEnabled.value)
        assertNull(stamp(vm))

        vm.setResampleFilterMode("BRICKWALL")
        assertFalse("shut on return, before any tick", vm.resamplerModeChangeEnabled.value)
        assertNotNull(stamp(vm))
        assertEquals("BRICKWALL", vm.resampleFilterMode.value)
        assertTrue("the offer is staged on the lane", r.hot.isFilterModeOfferPending)
        assertEquals("BRICKWALL", persisted(vm))
        val firstStamp = stamp(vm)
        drain(r)
        assertEquals(ResamplerFilterMode.BRICKWALL, r.hot.filterMode)

        vm.setResampleFilterMode("APODIZING") // inside the window
        assertEquals("the chosen/shown mode is unchanged", "BRICKWALL", vm.resampleFilterMode.value)
        assertFalse("no second offer is staged", r.hot.isFilterModeOfferPending)
        assertTrue("no task was handed to the stage executor", r.ex.tasks.isEmpty())
        assertEquals("the lane's mode is unchanged", ResamplerFilterMode.BRICKWALL, r.hot.filterMode)
        assertEquals("an ignored tap does not move the stamp", firstStamp, stamp(vm))
        assertEquals("the store is unchanged", "BRICKWALL", persisted(vm))
        tick(vm)
        assertFalse("a tick inside the window does not reopen it", vm.resamplerModeChangeEnabled.value)
        assertEquals("BRICKWALL", vm.resampleFilterMode.value)

        rewindStamp(vm, 1_001)
        tick(vm)
        assertTrue("reopened once the window has passed", vm.resamplerModeChangeEnabled.value)
        vm.setResampleFilterMode("APODIZING")
        assertEquals("the change after the window is taken", "APODIZING", vm.resampleFilterMode.value)
        assertFalse("and the window shuts again at once", vm.resamplerModeChangeEnabled.value)
        assertTrue(r.hot.isFilterModeOfferPending)
        assertEquals("APODIZING", persisted(vm))
        drain(r)
        assertEquals(ResamplerFilterMode.APODIZING, r.hot.filterMode)
    }

    /**
     * TA1 (behavioural): while `policyChangeEnabled` is false (prewarm, a flip, a Preparing heretical state) a change is ignored and the enabled flow is false, WITHOUT a window having opened or shut: the stamp stays
     *   null, so the lock cannot leave a stale dwell behind, nothing is staged, and the chosen mode and the store are unchanged. The flow is the conjunction (window AND policy): open window and locked policy is
     *   false; shut window and unlocked policy is false; true only when both hold. When the lock lifts the change is taken.
     * TA2: a picker greyed by a policy flip stays dead until the flip ends, and then works at once.
     * TA3: `resamplerModeChangeEnabled = combine(window, policy)`.
     */
    @Test
    fun `while policy changes are locked a change is ignored and no dwell begins`() {
        val r = rig()
        val vm = r.vm
        setPolicyChangeEnabled(vm, false)
        assertFalse("locked: the chips are greyed", vm.resamplerModeChangeEnabled.value)
        vm.setResampleFilterMode("BRICKWALL")
        assertEquals("MATHEMATICAL", vm.resampleFilterMode.value)
        assertNull("no dwell began for an ignored change", stamp(vm))
        assertFalse(r.hot.isFilterModeOfferPending)
        assertTrue(r.ex.tasks.isEmpty())
        assertEquals("MATHEMATICAL", persisted(vm))
        tick(vm)
        assertFalse("a tick while locked does not enable", vm.resamplerModeChangeEnabled.value)

        setPolicyChangeEnabled(vm, true)
        assertTrue("unlocked and open: enabled", vm.resamplerModeChangeEnabled.value)
        vm.setResampleFilterMode("BRICKWALL")
        assertEquals("BRICKWALL", vm.resampleFilterMode.value)
        assertFalse(vm.resamplerModeChangeEnabled.value)
        // shut window AND unlocked policy: false; shut window AND locked policy: false; reopening the window while locked: still false
        setPolicyChangeEnabled(vm, false)
        rewindStamp(vm, 1_001)
        tick(vm)
        assertFalse("window open but policy locked: false", vm.resamplerModeChangeEnabled.value)
        setPolicyChangeEnabled(vm, true)
        assertTrue("window open and policy unlocked: true", vm.resamplerModeChangeEnabled.value)
    }

    /**
     * TA1 (PIN, source text; a Compose screen is not driven here): the greying and the guard are wired as the ruling reads. `RESAMPLER_CHANGE_DWELL_MS` is 1_000; `setResampleFilterMode` opens with the early
     *   return on `!_resamplerChangeWindowOpen.value || !_policyChangeEnabled.value`, stamps, and shuts the window synchronously BEFORE the lane's offer; `resamplerModeChangeEnabled` is the conjunction; the
     *   window is DERIVED on the tick from the stamp (never latched on a callback); `ResamplerSubSection` takes `modeChangeEnabled` and gates both the tap and the cards on it; `MainActivity` feeds it from
     *   `resamplerModeChangeEnabled`.
     * TA2: the chips grey for a second after a change; a tap on a greyed chip does nothing.
     * TA3: `PlaybackViewModel`, `ResamplerSubSection`, `MainActivity`.
     */
    @Test
    fun `source pin - the dwell constant, the guard order and the greying wiring`() {
        val vmSrc = code("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")
        assertTrue(vmSrc.contains("private const val RESAMPLER_CHANGE_DWELL_MS = 1_000L"))
        val body = vmSrc.substringAfter("fun setResampleFilterMode(mode: String) {").substringBefore("\n    }\n")
        val guard = body.indexOf("if (!_resamplerChangeWindowOpen.value || !_policyChangeEnabled.value) return")
        val stampAt = body.indexOf("lastResamplerChangeAtMs = System.nanoTime() / 1_000_000L")
        val shut = body.indexOf("_resamplerChangeWindowOpen.value = false")
        val offer = body.indexOf("commitHereticalResamplerFilterMode(")
        assertTrue("guard, then stamp, then shut, then the offer", guard in 0 until stampAt && stampAt < shut && shut < offer)
        assertTrue(vmSrc.contains("combine(_resamplerChangeWindowOpen, _policyChangeEnabled) { open, policy -> open && policy }"))
        assertTrue(vmSrc.contains("val dwelling = lastResamplerChangeAtMs?.let { System.nanoTime() / 1_000_000L - it < RESAMPLER_CHANGE_DWELL_MS } == true"))
        assertTrue(vmSrc.contains("_resamplerChangeWindowOpen.value = !dwelling"))
        val ui = code("src/main/java/com/voxmachinaaudio/player/ui/screens/dsp/ResamplerSubSection.kt")
        assertTrue(ui.contains("modeChangeEnabled: Boolean = true,"))
        assertTrue(ui.contains("if (dspMutationEnabled && modeChangeEnabled) {"))
        assertEquals("both card layouts grey on it", 3, Regex("""dspMutationEnabled = dspMutationEnabled && modeChangeEnabled""").findAll(ui).count())
        val main = code("src/main/java/com/voxmachinaaudio/player/MainActivity.kt")
        assertTrue(main.contains("val modeChangeEnabled by viewModel.resamplerModeChangeEnabled.collectAsStateWithLifecycle()"))
        assertTrue(main.contains("modeChangeEnabled = modeChangeEnabled,"))
    }

    // ------------------------------------------------------------------------------------------------------------------------------ the engine (USB) lane under the dwell

    /** A ViewModel under BIT_PERFECT (the engine / USB lane, not heretical): no service, no engine; the store planted and seeded. */
    private fun engineVm(chosen: String = "MATHEMATICAL"): PlaybackViewModel {
        val vm = PlaybackViewModel()
        (getField(vm, "_resampleFilterMode") as MutableStateFlow<String>).value = chosen
        (getField(vm, "_fidelityPolicy") as MutableStateFlow<FidelityPolicy>).value = FidelityPolicy.BIT_PERFECT
        val store = PlaybackStateStore(RuntimeEnvironment.getApplication())
        setField(vm, "stateStore", store)
        runBlocking { store.setResampleFilterMode(chosen) }
        return vm
    }

    private fun resamplerDirty(vm: PlaybackViewModel) = (getField(vm, "dspApplyOrchestrator") as DspApplyOrchestrator).isDirty(DspApplyStage.RESAMPLER)

    /**
     * TA1 (behavioural): the dwell is the lane-independent guard. Under the ENGINE lane (BIT_PERFECT, not heretical) a first change is taken (chosen mode, store, and the RESAMPLER stage is marked dirty), the window
     *   shuts at once; a second change inside the window is IGNORED: the chosen mode and the store are unchanged, no `markDirty` (the mark is cleared first, so a second one would show), the stamp has not
     *   moved. After the stamp is rewound past 1000 ms and the tick runs, a change is taken again (dirty marked, store written). Mirrors the heretical-lane window test above.
     * TA2: the USB listener who taps two filters inside a second gets one change and no second pending Apply Now.
     * TA3: `setResampleFilterMode` engine arm (`dspApplyOrchestrator.markDirty(DspApplyStage.RESAMPLER)`).
     */
    @Test
    fun `engine lane - a second filter change inside the window is ignored and one after it reopens is taken`() {
        val vm = engineVm()
        assertTrue(vm.resamplerModeChangeEnabled.value)
        assertFalse(resamplerDirty(vm))

        vm.setResampleFilterMode("BRICKWALL")
        assertFalse("shut on return", vm.resamplerModeChangeEnabled.value)
        assertEquals("BRICKWALL", vm.resampleFilterMode.value)
        assertTrue("the change marked the stage dirty", resamplerDirty(vm))
        assertEquals("BRICKWALL", persisted(vm))
        val firstStamp = stamp(vm)
        assertNotNull(firstStamp)

        // clear the mark so a second markDirty would be visible
        (getField(vm, "dspApplyOrchestrator") as DspApplyOrchestrator).markClean(DspApplyStage.RESAMPLER)
        assertFalse(resamplerDirty(vm))

        vm.setResampleFilterMode("APODIZING") // inside the window
        assertEquals("the chosen mode is unchanged", "BRICKWALL", vm.resampleFilterMode.value)
        assertFalse("no markDirty for an ignored change", resamplerDirty(vm))
        assertEquals("no store write for an ignored change", "BRICKWALL", persisted(vm))
        assertEquals("the stamp did not move", firstStamp, stamp(vm))
        tick(vm)
        assertFalse("a tick inside the window does not reopen it", vm.resamplerModeChangeEnabled.value)

        rewindStamp(vm, 1_001)
        tick(vm)
        assertTrue("reopened", vm.resamplerModeChangeEnabled.value)
        vm.setResampleFilterMode("APODIZING")
        assertEquals("APODIZING", vm.resampleFilterMode.value)
        assertTrue("taken: marked dirty", resamplerDirty(vm))
        assertEquals("APODIZING", persisted(vm))
        assertFalse("and shut again at once", vm.resamplerModeChangeEnabled.value)
    }

    // ------------------------------------------------------------------------------------------------------------------------------ C3: the window re-derives before anything that can throw

    /**
     * TA1 (behavioural): `recomputeResamplerDivergence` re-derives the window FIRST. The rest of the recompute is made to throw (HERETICAL policy, a service shell that owns the output whose pipeline has no
     *   lifecycle manager, so `hereticalResamplerOfferPending()` raises a NullPointerException); the window is shut and the stamp rewound past 1000 ms; the recompute throws, and the window has still reopened.
     *   A control with the stamp still fresh: the same throw, the window stays shut (the derivation ran, and found a dwell).
     * TA2: a throwing tick can never strand the chips greyed.
     * TA3: `recomputeResamplerDivergence` (cure C3).
     */
    @Test
    fun `a throwing recompute still reopens the window`() {
        fun throwingVm(): PlaybackViewModel {
            val vm = PlaybackViewModel()
            (getField(vm, "_fidelityPolicy") as MutableStateFlow<FidelityPolicy>).value = FidelityPolicy.HERETICAL
            val service = bare(com.voxmachinaaudio.player.service.PlaybackService::class.java)
            setField(service, "outputOwner", Class.forName("com.voxmachinaaudio.player.service.PlaybackService\$OutputOwner\$Heretical").getField("INSTANCE").get(null))
            setField(service, "hereticalPipeline", bare(com.voxmachinaaudio.player.heretical.HereticalPipeline::class.java)) // lifecycleManager is null: the first read throws
            setField(vm, "playbackService", service)
            return vm
        }
        fun tickThrows(vm: PlaybackViewModel): Boolean = try { tick(vm); false } catch (e: java.lang.reflect.InvocationTargetException) { true }
        fun window(vm: PlaybackViewModel) = getField(vm, "_resamplerChangeWindowOpen") as MutableStateFlow<Boolean>

        val vm = throwingVm()
        window(vm).value = false
        rewindStamp(vm, 1_001)
        assertTrue("the rest of the recompute throws", tickThrows(vm))
        assertTrue("and the window reopened all the same", window(vm).value)

        val fresh = throwingVm()
        window(fresh).value = false
        rewindStamp(fresh, 5)
        assertTrue(tickThrows(fresh))
        assertFalse("control: inside the dwell the window stays shut", window(fresh).value)
    }

    /**
     * TA1 (PIN, source text): the window derivation is the first statements of `recomputeResamplerDivergence`: the first two code lines of the body are the `dwelling` derivation and
     *   `_resamplerChangeWindowOpen.value = !dwelling`, ahead of every read of the service, the engine or the chosen mode. Disclosed: the behavioural case above drives the throw; this pins the order.
     * TA3: cure C3.
     */
    @Test
    fun `source pin - the window derivation opens recomputeResamplerDivergence`() {
        val vmSrc = code("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")
        val body = vmSrc.substringAfter("private fun recomputeResamplerDivergence() {").substringBefore("\n    }\n")
        val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals("val dwelling = lastResamplerChangeAtMs?.let { System.nanoTime() / 1_000_000L - it < RESAMPLER_CHANGE_DWELL_MS } == true", lines[0])
        assertEquals("_resamplerChangeWindowOpen.value = !dwelling", lines[1])
        val derived = body.indexOf("_resamplerChangeWindowOpen.value = !dwelling")
        for (read in listOf("playbackService", "engine?.", "_resampleFilterMode.value", "_fidelityPolicy.value")) {
            assertTrue("$read is read only after the derivation", body.indexOf(read) > derived)
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ item 4: hot swap with the stage running

    /**
     * TA1 (behavioural, with one PIN): with BassPrint held, a filter-mode change goes through the lane's hot-swap offer and nothing restarts. The resampler lane wraps a REAL chain whose tempered stage is
     *   built and active; the ViewModel (HERETICAL) takes the change. Observed: the offer is pending on the SAME resampler instance of the SAME session (neither replaced); after the drain the lane runs
     *   the new mode; the chain's stage is the same instance and still active (not rebuilt, not reset away); the lifecycle's seek-restart callback was called 0 times; the RESAMPLER stage was not marked
     *   dirty (no Apply Now); and a tripwire held: the service shell reports `fullyInitialized`, so a `requestSeekTo` / `requestSeekToFrame` / restart reaching it would meet the shell's absent
     *   pipeline and throw, and nothing threw. PIN: the heretical branch of `setResampleFilterMode` names `commitHereticalResamplerFilterMode` and none of `requestSeekTo`, `requestSeekToFrame`, `markDirty`.
     * TA2: a listener who changes the filter with BassPrint on hears the new filter within a read, with no restart, no seek and no lost position.
     * TA3: `setResampleFilterMode` heretical arm; `HereticalLifecycleManager.offerResamplerFilterMode`; `HotSwappableResamplerSource.offerFilterMode`.
     */
    @Test
    fun `with the stage held a filter change is a hot swap offer and requests no seek or restart`() {
        val fs = 44_100
        val x = stress(StageStress.KICKS, fs, 1.0, 80.0)
        val res = stressResolution(peaks(x, fs, 80.0), 2.0, 2.0, 80.0, fs)
        val level = HereticalTemperedResolution(res.shelfGain, res.headroomLinear, res.sigma, res.shapingGain, res.synthesisCornerHz, upperGain = res.upperGain)
        val chain = HereticalDspChainBuilder.build(
            baseSource = HPcm(fs), sourceSampleRateHz = fs,
            getEqConfiguration = { null }, getConvolverConfiguration = { null }, getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null }, getAuditoryCompConfiguration = { null },
            temperedBuild = com.voxmachinaaudio.player.heretical.session.HereticalTemperedBuild(level, fromRest = true, trackFrame = 0L),
        )
        assertTrue("the stage is held", chain.third.temperedActive)
        val stage = chain.first.temperedStage
        assertNotNull(stage)
        val r = rig(inner = chain.first)
        val sessionBefore = getField(r.lifecycle, "activeAAudioSession")
        val resamplerBefore = getField(sessionBefore!!, "resampler")
        assertSame(r.hot, resamplerBefore)
        val dirtyBefore = (getField(r.vm, "dspApplyOrchestrator") as DspApplyOrchestrator).isDirty(DspApplyStage.RESAMPLER)
        assertFalse(dirtyBefore)

        r.vm.setResampleFilterMode("BRICKWALL") // would throw on the shell if a seek or restart were requested

        assertTrue("the offer is pending", r.hot.isFilterModeOfferPending)
        assertSame("the same session", sessionBefore, getField(r.lifecycle, "activeAAudioSession"))
        assertSame("the same resampler", resamplerBefore, getField(sessionBefore, "resampler"))
        drain(r)
        assertEquals("the lane runs the new mode", ResamplerFilterMode.BRICKWALL, r.hot.filterMode)
        assertSame("the stage is the same instance (no rebuild)", stage, chain.first.temperedStage)
        assertTrue("and still active", stage!!.isActive)
        assertEquals("no seek-restart was requested", 0, r.restarts.get())
        assertFalse("no Apply Now was staged", (getField(r.vm, "dspApplyOrchestrator") as DspApplyOrchestrator).isDirty(DspApplyStage.RESAMPLER))

        val vmSrc = code("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")
        val branch = vmSrc.substringAfter("fun setResampleFilterMode(mode: String) {").substringAfter("if (_fidelityPolicy.value.isHeretical()) {").substringBefore("} else {")
        assertTrue("PIN: the heretical arm offers on the lane", branch.contains("playbackService?.commitHereticalResamplerFilterMode(engineMode)"))
        for (call in listOf("requestSeekTo", "requestSeekToFrame", "markDirty", "applyResamplerNow", "seekTo(")) assertFalse("PIN: the heretical arm never calls $call", branch.contains(call))
    }

    // ------------------------------------------------------------------------------------------------------------------------------

    private fun code(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (file in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) {
                if (file.exists()) {
                    return file.readText().replace("\r\n", "\n").lineSequence()
                        .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")
                }
            }
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }
}
