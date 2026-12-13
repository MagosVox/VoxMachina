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

import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader
import com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing
import com.voxmachinaaudio.player.engine.dsp.AuditoryCompConfiguration
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.dsp.EqConfiguration
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.FakeIrPeakGainMeasurer
import com.voxmachinaaudio.player.engine.dsp.IrResampleDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Held Room (HR-I3, HR-I4), retargeted by the Rite of the Founded Chain: the ViewModel MIRRORS the engine's intent and the store follows
 * write-behind. The ViewModel no longer seeds the engine, no longer awaits a seed, and no longer restores the room: the service seeds the engine
 * ([DspChainManager.seedDspSettings]) and runs the startup restore, and the write-behind starts only for an engine whose seed came from a successful
 * store read ([PlaybackEngine.roomSeedFromStore]).
 *
 * DECLARED SEAMS. A real [PlaybackViewModel] (the ErrorSurfaceWiringTest posture, `Dispatchers.Main` a [StandardTestDispatcher] so a collector's
 * delivery is a queued step the test controls), the real internal wiring [PlaybackViewModel.bindRoomIntent] with an injected fake store (save) and the
 * engine's own flows, and a REAL [DspChainManager] (real constructor, no session) behind a bare [PlaybackEngine] (Unsafe, the DynamicTruthPublisherTest idiom:
 * only its `dspChainManager` is injected; the engine's room entries are one-line delegations). The ViewModel's `roomEngine` is set reflectively to that engine
 * (the bind path's private assignment, which needs a Context for the store). `loadConvolverIr` needs a ContentResolver and a loader, which a JVM test cannot
 * supply: its entry order is pinned as source text and proven on the device.
 *
 * RETIRED (the behaviour was removed by the Founded Chain, and by its second cure round for the failure mirror; the engine tests carry the surviving intent, in `RoomStartupRestoreStateTest`):
 *  - an act waits for the seed, the seed timeout, a late store read after a timeout (x2): the ViewModel has no seed;
 *  - a rebind seeds a new engine from the previous engine's intent (x2) and a rebind to a new engine re-saves a never-saved value: the ViewModel no longer
 *    seeds (the previous engine's intent is a stated residue, F7);
 *  - the seven restore-hook cases, the pick/Clear generation-snapshot cases and the hook source pin: the hook, `roomRestoredEngine`, `generationAtBind` and the
 *    retry on rebind are gone (a pick or a Clear now REFUSES the engine's pending restore: `RoomStartupRestoreStateTest`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelHeldRoomSeedTest {

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val scopes = mutableListOf<CoroutineScope>()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain(); scopes.forEach { it.cancel() } }

    private val unsafe: Unsafe by lazy { Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe }

    private fun cfg(enabled: Boolean, uri: String? = STORED_URI, name: String? = STORED_NAME) = ConvolverConfiguration(enabled, uri, name)

    private val identity = object : IrResampleDispatcher {
        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray = samples
    }

    /** A bare engine over a REAL DspChainManager with no session (so an act reconciles to nothing and only the intent moves). [published] counts onDspStateChanged. */
    private fun engine(published: AtomicInteger = AtomicInteger(0)): PlaybackEngine {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { scopes += it }
        val dsp = DspChainManager(scope, { published.incrementAndGet() }, {}, { null }, { FidelityPolicy.WIDE }, { 2 }, EngineDiagnosticsPublisher(), identity, FakeIrPeakGainMeasurer())
        val eng = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        PlaybackEngine::class.java.getDeclaredField("dspChainManager").also { it.isAccessible = true }.set(eng, dsp)
        return eng
    }

    /** An engine the service has seeded from the store (the stored room [config], a successful read). */
    private fun seeded(config: ConvolverConfiguration, published: AtomicInteger = AtomicInteger(0)): PlaybackEngine =
        engine(published).also { it.seedDspSettings(null, null, null, config) }

    /** A fake store: [save] records its calls; [saveThrows] fails it. [save] does NOT update [stored] (a lagging store). */
    private class Store(var stored: ConvolverConfiguration) {
        var saveThrows = false
        val saves = mutableListOf<ConvolverConfiguration>()
        suspend fun save(config: ConvolverConfiguration) {
            if (saveThrows) throw IOException("store unwritable")
            saves += config
        }
    }

    private fun bind(
        vm: PlaybackViewModel, eng: PlaybackEngine, store: Store,
        roomIrFlow: kotlinx.coroutines.flow.Flow<ConvolverIr?>? = null,
        restoreFailureFlow: kotlinx.coroutines.flow.Flow<ConvolverIrLoader.LoadResult.Failure?>? = null,
    ) {
        // The bind path's order: the engine's flows and its seed record, then the repoint of `roomEngine` (the bind path's private assignment, which needs a Context for the store).
        vm.bindRoomIntent(
            intentFlow = eng.roomIntentFlow, seededFromStore = eng.roomSeedFromStore, save = { store.save(it) },
            roomIrFlow = roomIrFlow, restoreFailureFlow = restoreFailureFlow,
        )
        PlaybackViewModel::class.java.getDeclaredField("roomEngine").also { it.isAccessible = true }.set(vm, eng)
    }

    private fun setLoadError(vm: PlaybackViewModel, failure: ConvolverIrLoader.LoadResult.Failure?) {
        @Suppress("UNCHECKED_CAST")
        (PlaybackViewModel::class.java.getDeclaredField("_convolverLoadError").also { it.isAccessible = true }.get(vm)
            as MutableStateFlow<ConvolverIrLoader.LoadResult.Failure?>).value = failure
    }

    // TA1: The engine's store read FAILED at the service (nothing seeded: [PlaybackEngine.roomSeedFromStore] is null). The user taps the room switch ON, then clears the file.
    //   Asserts the act proceeds (the engine's intent is {on} with no stored file), the mirror follows, and the store received NO save: the write-behind never started for this engine.
    // TA2: a store that cannot be read is never overwritten by a guess; the switch still works.
    // TA3: HR-I4; Founded Chain Build 7 (the write-behind starts only for a successful seed). Mutant: a write-behind started regardless would save {on, null, null} over the unread store.
    @Test
    fun `a failed store read leaves the store unwritten and the acts proceed`() = runTest(dispatcher) {
        val eng = engine()
        assertNull("an unseeded engine offers no seed to the write-behind", eng.roomSeedFromStore)
        val vm = PlaybackViewModel()
        val store = Store(cfg(false))
        bind(vm, eng, store)
        advanceUntilIdle()
        assertTrue("binding an unseeded engine writes nothing", store.saves.isEmpty())

        vm.setConvolverEnabled(true)
        advanceUntilIdle()
        assertEquals("the act proceeded", ConvolverConfiguration(enabled = true), eng.convolverConfiguration)
        assertEquals(ConvolverConfiguration(enabled = true), vm.convolverConfiguration.value)
        assertEquals("a pick persists, whole; the unseeded default never did", listOf(ConvolverConfiguration(enabled = true)), store.saves)
    }

    // The write-behind never persists an unseeded default (the Fabricator's gate, observed on the real engine): the seed record is set only by a seed that TOOK.
    @Test
    fun `an act before the seed leaves no seed record, so the write-behind is never started over the store`() = runTest(dispatcher) {
        val eng = engine()
        eng.setRoomEnabled(true)                 // an act ran on the unseeded engine
        eng.seedDspSettings(null, null, null, cfg(false))                 // the late seed loses (first wins)
        assertNull(eng.roomSeedFromStore)
        val vm = PlaybackViewModel(); val store = Store(cfg(false))
        bind(vm, eng, store)
        advanceUntilIdle()
        assertTrue("the engine's initial emission (an unseeded default) is never written", store.saves.isEmpty())
        vm.setConvolverEnabled(false)
        advanceUntilIdle()
        assertEquals("a later pick or toggle persists", listOf(ConvolverConfiguration(enabled = false)), store.saves)
    }

    // TA1: Engine seeded from the store ({off, uri, name}); the app binds. The seed value is the write-behind's first skip value: binding saves NOTHING. The switch is then ON: one save of the whole
    //   intent. A SAME-ENGINE rebind (an Activity recreate) cancels the old collectors and relaunches: the new one saves the held intent on its first emission, and an act is then saved by the new collector alone.
    @Test
    fun `binding a seeded engine saves nothing, and a same-engine rebind relaunches the write-behind`() = runTest(dispatcher) {
        val vm = PlaybackViewModel()
        val store = Store(cfg(false))
        val eng = seeded(cfg(false))
        bind(vm, eng, store)
        advanceUntilIdle()
        assertEquals("the mirror shows the seed", cfg(false), vm.convolverConfiguration.value)
        assertTrue("an equal-to-seed intent is not saved", store.saves.isEmpty())
        vm.setConvolverEnabled(true)
        advanceUntilIdle()
        assertEquals(listOf(cfg(true)), store.saves)

        bind(vm, eng, store)
        advanceUntilIdle()
        assertEquals("the relaunched write-behind saved the held intent once", listOf(cfg(true), cfg(true)), store.saves)
        vm.setConvolverEnabled(false)
        advanceUntilIdle()
        assertEquals("one new save, from the new collector alone", listOf(cfg(true), cfg(true), cfg(false)), store.saves)
    }

    // TA1: A save THROWS (the store is unwritable) while the user switches the room ON. The service's engine is the SAME across an Activity recreate: the view model is REBOUND to it with the store writable again.
    //   Asserts the store receives {on, uri, name}, the current value, on the rebind's first emission, and that no save was made while the store was unwritable.
    // TA2: a settings save that failed once is not forgotten by an Activity recreate.
    // TA3: HR-I4 (the store follows the engine's intent); Held Room C5, retargeted to a same-engine rebind (the new-engine rebind was retired).
    @Test
    fun `a save that failed is made on the rebind`() = runTest(dispatcher) {
        val vm = PlaybackViewModel()
        val store = Store(cfg(false))
        val eng = seeded(cfg(false))
        bind(vm, eng, store)
        advanceUntilIdle()

        store.saveThrows = true
        vm.setConvolverEnabled(true)
        advanceUntilIdle()
        assertEquals(cfg(true), eng.convolverConfiguration)
        assertTrue("the failed save wrote nothing", store.saves.isEmpty())

        store.saveThrows = false
        bind(vm, eng, store)
        advanceUntilIdle()
        assertEquals("the current value reaches the store on the rebind", listOf(cfg(true)), store.saves)
    }

    // TA1: The seed is {off}. The user switches ON (saved: the store holds ON), then OFF, and that save THROWS (the store still holds ON; the engine is OFF, which EQUALS the seed). The view model is rebound to the same
    //   engine with the store writable. Asserts the store ends holding what the engine holds: the last save is {off}.
    // TA2: a failed save of a return to the starting value is made when the app is next opened; the next start is not left with the room on.
    // TA3: HR-I4; Held Room C5 ("the write-behind's last-known-in-store starts null so the first emission saves"). The Founded Chain's write-behind starts a rebind at the SEED value, which equals the intent here, so the
    //   first emission is skipped and the store stays ON while the engine is OFF.
    @Test
    fun `a failed save of a return to the seeded value is made on the rebind`() = runTest(dispatcher) {
        val vm = PlaybackViewModel()
        val store = Store(cfg(false))
        val eng = seeded(cfg(false))
        bind(vm, eng, store)
        advanceUntilIdle()
        vm.setConvolverEnabled(true)
        advanceUntilIdle()
        assertEquals(listOf(cfg(true)), store.saves)

        store.saveThrows = true
        vm.setConvolverEnabled(false)
        advanceUntilIdle()
        assertEquals(cfg(false), eng.convolverConfiguration)
        assertEquals("the failed save wrote nothing: the store still holds ON", listOf(cfg(true)), store.saves)

        store.saveThrows = false
        bind(vm, eng, store)
        advanceUntilIdle()
        assertEquals("the store ends holding the engine's intent", cfg(false), store.saves.last())
    }

    // TA1: The mirror LAGS the engine (Main is a queued test dispatcher): the user taps the room switch ON and, before the mirror has delivered, OFF. Both acts run in order against the ENGINE's intent (the second sees ON and
    //   sends OFF). Asserts the engine ends OFF and the mirror ends OFF.
    // TA3: HR-I1 ("nor to a stale mirror"); the acts read the ENGINE's intent for any early return, never the mirror.
    @Test
    fun `a second tap while the mirror lags still reaches the engine`() = runTest(dispatcher) {
        val eng = seeded(cfg(false))
        val vm = PlaybackViewModel()
        val store = Store(cfg(false))
        bind(vm, eng, store)
        advanceUntilIdle()
        assertFalse(vm.convolverConfiguration.value.enabled)

        vm.setConvolverEnabled(true)
        vm.setConvolverEnabled(false)
        advanceUntilIdle()
        assertFalse("the engine ends off", eng.convolverConfiguration!!.enabled)
        assertFalse("the mirror ends off", vm.convolverConfiguration.value.enabled)
    }

    // TA1: A save THROWS (the store is unwritable) after the intent changes. Asserts the act is applied, the throw does not escape, the load-error line stays null, and the NEXT change (clearing the file) is saved, whole.
    // TA3: HR-I3 ("a save failure never states a load failure").
    @Test
    fun `a save that throws is never a load error and the next change retries`() = runTest(dispatcher) {
        val eng = seeded(cfg(false))
        val vm = PlaybackViewModel()
        val store = Store(cfg(false)).also { it.saveThrows = true }
        bind(vm, eng, store)
        advanceUntilIdle()

        vm.setConvolverEnabled(true)
        advanceUntilIdle()
        assertTrue("the act applied", eng.convolverConfiguration!!.enabled)
        assertNull("no load error", vm.convolverLoadError.value)

        store.saveThrows = false
        vm.clearConvolverIr()
        advanceUntilIdle()
        assertEquals("the next change is saved, whole", listOf(ConvolverConfiguration(enabled = true, activeIrUri = null, activeIrDisplayName = null)), store.saves)
        assertNull(vm.convolverLoadError.value)
    }

    // ---- App open changes nothing (FC-I2, the room's part) ----

    // TA1: The service has seeded the engine ({on, uri, name}), armed and COMMITTED the restore (an IR is held), and published its idle state. The app opens: bindRoomIntent over that engine.
    //   Asserts nothing the engine holds moved (intent, IR identity, IR flow), onDspStateChanged was not called again (no hot-swap, no rebuild, no readout change), the store received nothing, and the mirrors show the engine's values.
    @Test
    fun `app open over a seeded engine applies nothing`() = runTest(dispatcher) {
        val published = AtomicInteger(0)
        val eng = engine(published)
        eng.seedDspSettings(EqConfiguration(mode = EqMode.GRAPHIC, bands = emptyList(), enabled = false), CrossfeedConfiguration(true, custom = CrossfeedVoicing.of(700, 60)), AuditoryCompConfiguration(true), cfg(true))
        assertTrue(eng.armRoomRestore())
        val restored = irNamed(STORED_NAME)
        assertTrue(eng.dspChainManagerForTest().restoreRoom(restored))
        val intentBefore = eng.convolverConfiguration
        val publishedBefore = published.get()
        val eqBefore = eng.eqConfigurationForTest()

        val vm = PlaybackViewModel(); val store = Store(cfg(true))
        bind(vm, eng, store, roomIrFlow = eng.roomIrFlow, restoreFailureFlow = eng.roomRestoreFailure)
        advanceUntilIdle()

        assertEquals("the intent did not move", intentBefore, eng.convolverConfiguration)
        assertSame("the held IR did not move", restored, eng.loadedConvolverIr)
        assertEquals("no act reached the engine: no publish, no hot-swap", publishedBefore, published.get())
        assertSame("the EQ the service seeded stands", eqBefore, eng.eqConfigurationForTest())
        assertTrue("nothing was written to the store", store.saves.isEmpty())
        assertEquals("the mirror shows the engine's intent", intentBefore, vm.convolverConfiguration.value)
        assertSame("the card shows the held IR", restored, vm.loadedConvolverIr.value)
        assertNull("no sentence", vm.convolverLoadError.value)
    }

    private fun PlaybackEngine.dspChainManagerForTest(): DspChainManager =
        PlaybackEngine::class.java.getDeclaredField("dspChainManager").also { it.isAccessible = true }.get(this) as DspChainManager

    private fun PlaybackEngine.eqConfigurationForTest() = dspChainManagerForTest().eqConfiguration

    private fun irNamed(name: String) = ConvolverIr(
        samples = FloatArray(4), taps = 4, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000, peakGainDb = 0f,
        displayName = name, sourceUri = STORED_URI, rawSamples = FloatArray(4),
    )

    // ---- The card's sentence is DERIVED (second cure round): `convolverLoadError` = the pick's own failure, else the bound engine's restore record ----
    //
    // RETIRED with the mirror (each behaviour no longer exists; the derived card is pinned below):
    //  - "a null first value is skipped, a later failure is mirrored, and a null clears the mirrored value": there is no collector and no skip; the live derivation
    //    is pinned by the abandon/bind and engine-side-clear cases.
    //  - "a null clears the slot only while it still holds the mirrored value" and "a bind never re-raises a restore sentence over a failed pick's own" (its null half):
    //    there is no shared slot to guard, so no ownership test; the pick-over-restore ordering is pinned by the pick-fails cases.
    //  - "a later failure never overwrites a pick's sentence, and lands in an empty slot or over its own value": the overwrite guard is gone with the slot; the
    //    precedence is pinned by the arrives-during-a-pick case.
    //  - "a rebind to a different engine clears the previous engine's mirrored sentence, but never a pick's": folded into the new-engine cases below.

    private fun failure(reason: ConvolverIrLoader.FailureReason = ConvolverIrLoader.FailureReason.UNAVAILABLE, name: String? = STORED_NAME) =
        ConvolverIrLoader.LoadResult.Failure(reason, "d", restore = true, name = name)

    private val pickSentence = ConvolverIrLoader.LoadResult.Failure(ConvolverIrLoader.FailureReason.BAD_RIFF_MAGIC, "pick's own")

    /** An engine seeded with a saved room, its restore armed, then failed with [f] (the restore's own failure record). */
    private fun failedRestore(f: ConvolverIrLoader.LoadResult.Failure = failure()): PlaybackEngine =
        seeded(cfg(true)).also { assertTrue(it.armRoomRestore()); it.dspChainManagerForTest().failRoomRestore(f) }

    /** What [PlaybackViewModel.loadConvolverIr] does on entry (it needs a ContentResolver, so it is source-pinned): clear the pick's sentence, then the restore record. */
    private fun pickStarts(vm: PlaybackViewModel, eng: PlaybackEngine) { setLoadError(vm, null); eng.clearRoomRestoreFailure() }

    @Test
    fun `a headless abandon then the bind shows NOT_OPENED_IN_TIME on the card`() = runTest(dispatcher) {
        val eng = seeded(cfg(true))
        assertTrue(eng.armRoomRestore())
        eng.dspChainManagerForTest().abandonRoomRestore()      // headless: the first play abandoned it, no app bound
        assertEquals(ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, eng.roomRestoreFailure.value!!.reason)
        val vm = PlaybackViewModel()
        bind(vm, eng, Store(cfg(true)), restoreFailureFlow = eng.roomRestoreFailure)
        advanceUntilIdle()
        assertEquals(eng.roomRestoreFailure.value, vm.convolverLoadError.value)
        assertEquals(ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, vm.convolverLoadError.value!!.reason)
        assertEquals(STORED_NAME, vm.convolverLoadError.value!!.name)
    }

    @Test
    fun `a restore failure then a failing pick shows the pick's sentence, and the restore's never returns`() = runTest(dispatcher) {
        val eng = failedRestore()
        val vm = PlaybackViewModel(); val store = Store(cfg(true))
        bind(vm, eng, store, restoreFailureFlow = eng.roomRestoreFailure)
        advanceUntilIdle()
        assertEquals("the restore's sentence shows", STORED_NAME, vm.convolverLoadError.value!!.name)
        pickStarts(vm, eng)
        advanceUntilIdle()
        assertNull("the pick's start cleared the restore's sentence", vm.convolverLoadError.value)
        setLoadError(vm, pickSentence)            // the pick failed
        advanceUntilIdle()
        assertEquals("the pick's own sentence", pickSentence, vm.convolverLoadError.value)
        bind(vm, eng, store, restoreFailureFlow = eng.roomRestoreFailure)   // an Activity-recreate rebind does not bring the restore's back
        advanceUntilIdle()
        assertEquals(pickSentence, vm.convolverLoadError.value)
        pickStarts(vm, eng)                       // the next pick's start clears the pick's sentence; the restore's is not under it
        advanceUntilIdle()
        assertNull("the restore's sentence never returns after a pick", vm.convolverLoadError.value)
    }

    @Test
    fun `a pick's own sentence outranks a restore record that is still standing`() = runTest(dispatcher) {
        val vm = PlaybackViewModel()
        val flow = MutableStateFlow<ConvolverIrLoader.LoadResult.Failure?>(failure())
        bind(vm, seeded(cfg(true)), Store(cfg(true)), restoreFailureFlow = flow)
        advanceUntilIdle()
        setLoadError(vm, pickSentence)
        advanceUntilIdle()
        assertEquals("the pick's own sentence stands over the record", pickSentence, vm.convolverLoadError.value)
        flow.value = null
        advanceUntilIdle()
        assertEquals("the record's clearing does not touch the pick's sentence", pickSentence, vm.convolverLoadError.value)
    }

    @Test
    fun `a restore failure then a pick that succeeds leaves the card empty`() = runTest(dispatcher) {
        val eng = failedRestore()
        val vm = PlaybackViewModel()
        bind(vm, eng, Store(cfg(true)), restoreFailureFlow = eng.roomRestoreFailure)
        advanceUntilIdle()
        assertEquals(STORED_NAME, vm.convolverLoadError.value!!.name)
        pickStarts(vm, eng)
        eng.loadRoom(irNamed("Pick"), "Pick", "content://pick")     // the pick's success
        advanceUntilIdle()
        assertNull(vm.convolverLoadError.value)
        assertNull(eng.roomRestoreFailure.value)
    }

    @Test
    fun `Clear clears the restore's sentence at once, before the engine act runs`() = runTest(dispatcher) {
        val eng = failedRestore()
        val vm = PlaybackViewModel()
        bind(vm, eng, Store(cfg(true)), restoreFailureFlow = eng.roomRestoreFailure)
        advanceUntilIdle()
        assertEquals(STORED_NAME, vm.convolverLoadError.value!!.name)
        vm.clearConvolverIr()
        // Synchronously, before the queued `eng.clearRoom()` runs: the engine's record is already gone (the card derives from it).
        assertNull("the record is cleared in the caller's own step", eng.roomRestoreFailure.value)
        runCurrent()
        assertNull("the card is empty", vm.convolverLoadError.value)
        advanceUntilIdle()
        assertNull(vm.convolverLoadError.value)
        assertNull("the engine's Clear ended the restore", eng.roomRestoreFailure.value)
    }

    @Test
    fun `a restore failure arriving during a pick's load shows, and a failed pick's sentence then takes over`() = runTest(dispatcher) {
        val eng = seeded(cfg(true))
        assertTrue(eng.armRoomRestore())
        val vm = PlaybackViewModel()
        bind(vm, eng, Store(cfg(true)), restoreFailureFlow = eng.roomRestoreFailure)
        advanceUntilIdle()
        pickStarts(vm, eng)                       // the pick is loading: both slots clear, the restore still pending
        advanceUntilIdle()
        assertNull(vm.convolverLoadError.value)
        eng.dspChainManagerForTest().abandonRoomRestore()      // a session starts during the load: the restore is out of time
        advanceUntilIdle()
        assertEquals("it shows while the pick loads", ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, vm.convolverLoadError.value!!.reason)
        setLoadError(vm, pickSentence)            // the pick fails
        advanceUntilIdle()
        assertEquals("the failed pick's sentence takes over", pickSentence, vm.convolverLoadError.value)
    }

    @Test
    fun `the master switch leaves the restore's sentence standing`() = runTest(dispatcher) {
        val eng = failedRestore()
        val vm = PlaybackViewModel()
        bind(vm, eng, Store(cfg(true)), restoreFailureFlow = eng.roomRestoreFailure)
        advanceUntilIdle()
        vm.setConvolverEnabled(false)
        advanceUntilIdle()
        assertFalse(eng.convolverConfiguration!!.enabled)
        assertEquals("the sentence stays across the switch off", STORED_NAME, vm.convolverLoadError.value!!.name)
        vm.setConvolverEnabled(true)
        advanceUntilIdle()
        assertEquals("and across the switch on", STORED_NAME, vm.convolverLoadError.value!!.name)
    }

    @Test
    fun `a rebind to a new engine reads the new engine's record, and the old engine's no longer reaches the card`() = runTest(dispatcher) {
        val vm = PlaybackViewModel(); val store = Store(cfg(true))
        val engA = failedRestore(failure(name = "A"))
        val engB = seeded(cfg(true))
        bind(vm, engA, store, restoreFailureFlow = engA.roomRestoreFailure)
        advanceUntilIdle()
        assertEquals("A", vm.convolverLoadError.value!!.name)
        bind(vm, engB, store, restoreFailureFlow = engB.roomRestoreFailure)
        advanceUntilIdle()
        assertNull("A's record is not engine B's: B holds none", vm.convolverLoadError.value)
        assertTrue(engB.armRoomRestore())
        engB.dspChainManagerForTest().failRoomRestore(failure(name = "B"))
        advanceUntilIdle()
        assertEquals("B's record shows", "B", vm.convolverLoadError.value!!.name)
        engA.clearRoom()                          // the old engine moving no longer matters to the card
        advanceUntilIdle()
        assertEquals("B", vm.convolverLoadError.value!!.name)
        bind(vm, engB, store, restoreFailureFlow = engB.roomRestoreFailure)   // same-engine rebind keeps B's record
        advanceUntilIdle()
        assertEquals("B", vm.convolverLoadError.value!!.name)
        engB.clearRoom()                          // an engine-side act clears the record, not through the view model
        advanceUntilIdle()
        assertNull("the card follows the record being cleared", vm.convolverLoadError.value)
    }

    @Test
    fun `a rebind to a new engine with no record leaves a pick's sentence standing`() = runTest(dispatcher) {
        val vm = PlaybackViewModel(); val store = Store(cfg(true))
        val engA = failedRestore(failure(name = "A"))
        val engB = seeded(cfg(true))
        bind(vm, engA, store, restoreFailureFlow = engA.roomRestoreFailure)
        advanceUntilIdle()
        setLoadError(vm, pickSentence)
        bind(vm, engB, store, restoreFailureFlow = engB.roomRestoreFailure)
        advanceUntilIdle()
        assertEquals(pickSentence, vm.convolverLoadError.value)
    }

    @Test
    fun `the engine's clearRoomRestoreFailure clears the record and leaves a pending restore pending`() = runTest(dispatcher) {
        // A pending restore (armed): clearing the record touches only the record; the restore can still commit.
        val eng = seeded(cfg(true))
        assertTrue(eng.armRoomRestore())
        assertTrue(eng.dspChainManagerForTest().roomRestorePendingForTest)
        eng.clearRoomRestoreFailure()
        assertTrue("still pending", eng.dspChainManagerForTest().roomRestorePendingForTest)
        assertTrue("so the restore still commits", eng.dspChainManagerForTest().restoreRoom(irNamed(STORED_NAME)))

        // A standing record (restore already failed): cleared, and the restore is not resurrected.
        val failed = failedRestore()
        assertEquals(STORED_NAME, failed.roomRestoreFailure.value!!.name)
        failed.clearRoomRestoreFailure()
        assertNull(failed.roomRestoreFailure.value)
        assertFalse("clearing a record does not re-arm the restore", failed.dspChainManagerForTest().roomRestorePendingForTest)
    }

    // ---- Source pins (the bind path needs a Context; loadConvolverIr needs a ContentResolver and a loader) ----

    private fun vmSource(): String {
        val path = "src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt"
        return listOf(File(path), File("app/$path"), File("../app/$path")).first { it.exists() }.readText().replace("\r\n", "\n")
    }

    private fun bodyOf(src: String, header: String): String {
        val start = src.indexOf(header)
        assertTrue("$header present", start >= 0)
        val end = src.indexOf("\n    }\n", start)
        assertTrue("$header closes", end > start)
        return src.substring(start, end)
    }

    private fun code(src: String): String = src.replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("//[^\\n]*"), "")

    // TA1: Reads PlaybackViewModel.kt as text (comments stripped). (a) `_convolverConfiguration.value =` is written exactly once, inside bindRoomIntent's mirror collector, launched on `Dispatchers.Main`.
    //   (b) No store `.configuration` flow is echoed to the engine, and the ViewModel reads NO store's `.configuration.first()` (it no longer seeds). (c) loadConvolverIr's load body contains no `.save(` and makes exactly one engine call,
    //   `eng.loadRoom(`; clearConvolverIr and setConvolverEnabled contain no `.save(`, no `_convolverConfiguration` read, and one engine delta act each. (d) The old engine entries are gone. (e) The mirror and write-behind are
    //   relaunched on a rebind: bindRoomIntent cancels roomIntentMirrorJob, roomIrMirrorJob and roomPersistJob (the restore failure is derived, not mirrored: see the derivation pin).
    // TA3: HR-I3, HR-I4; Founded Chain Build 7.
    @Test
    fun `the mirror has one writer, the load has no save and acts read the engine`() {
        val src = code(vmSource())
        val writes = Regex("_convolverConfiguration\\.(value\\s*=[^=]|update|emit|tryEmit)").findAll(src).toList()
        assertEquals("(a) one writer of the mirror", 1, writes.size)
        val bind = bodyOf(src, "internal fun bindRoomIntent(")
        assertTrue("(a) the one write is in bindRoomIntent", bind.contains("_convolverConfiguration.value = config"))
        val mirrorStart = bind.indexOf("roomIntentMirrorJob = viewModelScope.launch(")
        assertTrue("(a) the mirror job is launched", mirrorStart >= 0)
        assertTrue("(a) on Dispatchers.Main", bind.substring(mirrorStart).startsWith("roomIntentMirrorJob = viewModelScope.launch(Dispatchers.Main)"))
        assertFalse("(a) never Main.immediate", bind.contains("immediate"))
        assertFalse("(b) no store-to-engine echo", Regex("convolver\\w*\\.configuration\\s*\\.collect", RegexOption.IGNORE_CASE).containsMatchIn(src))
        assertEquals("(b) the ViewModel never reads the room store back", 0, Regex("[sS]tore\\.configuration\\.first\\(\\)").findAll(src).count())
        for (job in listOf("roomIntentMirrorJob", "roomIrMirrorJob", "roomPersistJob")) assertTrue("(e) $job is cancelled on a rebind", bind.contains("$job?.cancel()"))

        val load = bodyOf(src, "private suspend fun runConvolverIrLoad(")
        assertFalse("(c) the load has no save", load.contains(".save("))
        assertEquals("(c) one engine call in the load", 1, Regex("eng\\.(loadRoom|updateConvolverConfiguration|setRoomEnabled|clearRoom|seedRoom|restoreRoom)\\(").findAll(load).count())
        assertTrue("(c) and it is loadRoom", load.contains("eng.loadRoom(result.ir, displayName, uri.toString())"))
        val clear = bodyOf(src, "fun clearConvolverIr() {")
        val enable = bodyOf(src, "fun setConvolverEnabled(enabled: Boolean) {")
        for ((name, body) in listOf("clearConvolverIr" to clear, "setConvolverEnabled" to enable)) {
            assertFalse("(c) $name has no save", body.contains(".save("))
            assertFalse("(c) $name reads no mirror", body.contains("_convolverConfiguration"))
        }
        assertEquals("(c) one delta act in clear", 1, Regex("eng\\.clearRoom\\(\\)").findAll(clear).count())
        assertEquals("(c) one delta act in the switch", 1, Regex("eng\\.setRoomEnabled\\(enabled\\)").findAll(enable).count())
        assertTrue("(c) the switch's early return reads the engine", enable.contains("eng.convolverConfiguration?.enabled"))
        assertFalse("(d) no whole-config engine write remains", src.contains("updateConvolverConfiguration("))
        assertFalse("(d) no engine clearConvolverIr call remains", src.contains("engine?.clearConvolverIr()"))
    }

    // The ViewModel is no longer a seeder: the removed machinery is absent (with a mutant control per predicate).
    @Test
    fun `the ViewModel holds no seed, no restore hook and no retry (source pin with mutant controls)`() {
        val src = code(vmSource())
        val removed = listOf("roomSeedJob", "roomRestoredEngine", "generationAtBind", "ROOM_SEED_TIMEOUT_MS", "awaitRoomSeed", "fun restoreRoom(", "seed = eng::seedRoom", "restore = { restoreRoom(eng) }")
        for (needle in removed) {
            assertFalse("removed: $needle", src.contains(needle))
            assertTrue("control: the predicate sees $needle when present", (src + "\n" + needle).contains(needle))
        }
        assertFalse("the ViewModel never calls the engine's restore commit", Regex("\\.restoreRoom\\(|\\.armRoomRestore\\(|\\.abandonRoomRestore\\(").containsMatchIn(src))
    }

    // The three store collectors only MIRROR (an equal-config push would rebuild processors or flip an EQ stage). Every writer still pushes the engine itself.
    @Test
    fun `the EQ, crossfeed and auditory-comp collectors no longer push to the engine (source pin with mutant controls)`() {
        val src = code(vmSource())
        val stores = listOf("eqStore" to "updateEqConfiguration", "crossfeedStore" to "updateCrossfeedConfiguration", "auditoryCompStore" to "updateAuditoryCompConfiguration")
        for ((store, push) in stores) {
            val re = Regex("$store\\.configuration\\.collect \\{([^}]*)\\}")
            val bodies = re.findAll(src).map { it.groupValues[1] }.toList()
            assertEquals("$store: one collector", 1, bodies.size)
            assertFalse("$store: the collector does not push ($push)", bodies.single().contains(push))
            assertTrue("$store: the collector mirrors", bodies.single().contains("_") && bodies.single().contains("config"))
            val mutated = src.replace(re) { m -> "$store.configuration.collect {${m.groupValues[1]}; eng.$push(config) }" }
            assertTrue("mutant control: a pushing collector is seen", re.findAll(mutated).map { it.groupValues[1] }.single().contains(push))
            assertTrue("$store: a writer still pushes the engine itself", src.contains("$push("))
        }
    }

    // bindRoomIntentTo passes the engine's seed record, IR flow and failure flow. Mutant control: the same predicate over the body with any argument deleted must fail.
    @Test
    fun `bindRoomIntentTo passes the seed record, the engine's IR flow and its restore-failure flow (source pin with mutant control)`() {
        val body = bodyOf(code(vmSource()), "private fun bindRoomIntentTo(eng: PlaybackEngine) {")
        val args = listOf("seededFromStore = eng.roomSeedFromStore", "roomIrFlow = eng.roomIrFlow", "restoreFailureFlow = eng.roomRestoreFailure", "intentFlow = eng.roomIntentFlow")
        fun pinned(b: String) = args.all { b.contains(it) }
        assertTrue("all arguments are passed", pinned(body))
        for (a in args) assertFalse("mutant: $a deleted is caught", pinned(body.replace(a, "")))
        assertFalse("the one-shot collector call is gone", code(vmSource()).contains("launchRoomIrCollector(eng.roomIrFlow)"))
        val bind = bodyOf(code(vmSource()), "internal fun bindRoomIntent(")
        assertTrue("the IR mirror job is cancelled and relaunched per bind", bind.contains("roomIrMirrorJob?.cancel()") && bind.contains("roomIrMirrorJob = roomIrFlow?.let { launchRoomIrCollector(it) }"))
        assertTrue("the bind swaps the card's restore-failure source per engine", bind.contains("roomRestoreFailureSource.value = restoreFailureFlow ?: flowOf(null)"))
        assertFalse("mutant control: the swap deleted is caught", bind.replace("roomRestoreFailureSource.value = restoreFailureFlow ?: flowOf(null)", "").contains("roomRestoreFailureSource.value = restoreFailureFlow"))
        assertTrue("the write-behind always runs; a null seed skips the engine's initial emission", bind.contains("var skipInitial = seededFromStore == null") && !bind.contains("seededFromStore?.let"))
    }

    // The card's sentence is DERIVED, never mirrored; a pick's start and a Clear clear the engine's record in the caller's own step (source pin with mutant controls).
    @Test
    fun `convolverLoadError derives from the pick and the bound engine's record, and a pick or Clear clears the record at once (source pin)`() {
        val src = code(vmSource())
        val derive = "combine(_convolverLoadError, roomRestoreFailureSource.flatMapLatest { it }) { pick, restore -> pick ?: restore }"
        assertTrue("the derivation: the pick first, else the restore record", src.contains(derive))
        assertFalse("mutant: the order reversed is caught", src.replace(derive, derive.replace("pick ?: restore", "restore ?: pick")).contains(derive))
        assertTrue("stateIn Eagerly on viewModelScope", Regex("\\.stateIn\\(viewModelScope, SharingStarted\\.Eagerly, null\\)").containsMatchIn(src))
        val load = bodyOf(src, "fun loadConvolverIr(uri: android.net.Uri, displayName: String) {")
        val clear = bodyOf(src, "fun clearConvolverIr() {")
        val pair = Regex("_convolverLoadError\\.value = null\\n(?:\\s*val eng = roomEngine \\?: return\\n)?\\s*eng\\.clearRoomRestoreFailure\\(\\)")
        for ((name, body) in listOf("loadConvolverIr" to load, "clearConvolverIr" to clear)) {
            assertTrue("$name clears the pick's sentence then the engine's record", pair.containsMatchIn(body))
            assertTrue("$name: the clear precedes the launch", body.indexOf("eng.clearRoomRestoreFailure()") in 0 until body.indexOf("viewModelScope.launch"))
            assertFalse("mutant: $name without the record clear is caught", pair.containsMatchIn(body.replace("eng.clearRoomRestoreFailure()", "")))
        }
        // The removed mirror machinery is absent (control: the predicate sees a planted name).
        for (gone in listOf("roomFailureMirrored", "roomFailureFlowBound", "roomFailureMirrorJob", "launchRoomRestoreFailureCollector")) {
            assertFalse("removed: $gone", src.contains(gone))
            assertTrue("control: the predicate sees $gone when present", (src + "\n" + gone).contains(gone))
        }
    }

    // ---- Cure round: the IR mirror is per engine (bindRoomIntent's roomIrFlow) ----

    // (a) A rebind to a NEW engine re-points the card's IR mirror: the new engine's roomIrFlow drives loadedConvolverIr and the old engine's emissions no longer do. A same-engine rebind keeps mirroring.
    @Test
    fun `the IR mirror follows the bound engine's flow across a rebind`() = runTest(dispatcher) {
        val vm = PlaybackViewModel(); val store = Store(cfg(false))
        val flowA = MutableStateFlow<ConvolverIr?>(null)
        val flowB = MutableStateFlow<ConvolverIr?>(null)
        val eng1 = seeded(cfg(false)); val eng2 = seeded(cfg(false))
        bind(vm, eng1, store, roomIrFlow = flowA)
        advanceUntilIdle()
        val a1 = irNamed("A1"); flowA.value = a1; runCurrent()
        assertEquals("engine 1's flow drives the card", a1, vm.loadedConvolverIr.value)

        bind(vm, eng2, store, roomIrFlow = flowB)
        advanceUntilIdle()
        val b1 = irNamed("B1"); flowB.value = b1; runCurrent()
        assertEquals("after the rebind the new engine's flow drives the card", b1, vm.loadedConvolverIr.value)
        flowA.value = irNamed("A2"); runCurrent()
        assertEquals("the old engine's emissions no longer do", b1, vm.loadedConvolverIr.value)

        bind(vm, eng2, store, roomIrFlow = flowB)  // same-engine rebind
        advanceUntilIdle()
        val b2 = irNamed("B2"); flowB.value = b2; runCurrent()
        assertEquals("a same-engine rebind keeps mirroring", b2, vm.loadedConvolverIr.value)
    }
}

private const val STORED_URI = "content://room"
private const val STORED_NAME = "Stored Room"
