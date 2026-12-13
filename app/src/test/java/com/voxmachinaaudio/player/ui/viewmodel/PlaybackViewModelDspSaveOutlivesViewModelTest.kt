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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.engine.dsp.AuditoryCompConfiguration
import com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.engine.dsp.EqConfiguration
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.persistence.AuditoryCompConfigStore
import com.voxmachinaaudio.player.persistence.CrossfeedConfigStore
import com.voxmachinaaudio.player.persistence.EqConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections

/**
 * Rite of the Founded Chain, Errant cure: the EQ, crossfeed and auditory-comp STORE saves run on the process-wide `dspSaveScope`, not `viewModelScope`,
 * so a ViewModel cleared inside the 275 ms EQ debounce (or before an immediate save starts) does not leave the store behind the engine.
 *
 * DECLARED SEAMS. A REAL [PlaybackViewModel], cleared by a REAL [ViewModelStore.clear] (so `onCleared` and the `viewModelScope` cancel both run); REAL
 * DataStore-backed stores (final classes over a Context; a Robolectric application supplies it) injected into the ViewModel's private store fields
 * (the bind path's private assignment needs a service). `Dispatchers.Main` is a [StandardTestDispatcher], so the debounce delay is virtual and every
 * launched step is one the test runs. The DataStore write itself is real I/O, so a read-back POLLS (<= 5 s real time) while pumping the scheduler.
 * The stores persist across tests in one process, so every test writes values no other test writes, and the ordering tests observe the store's change
 * stream to see which values were EVER written (an overwritten debounced write is thus visible as a write, not just as a final value).
 *
 * ISOLATION. The scope is process-global: each test drains its own work (virtual time past every delay, then the pump) before it ends, and the
 * teardown drains once more, so no pending save can carry into a later test.
 *
 * CONTROL. The control test runs the OLD shape (a save launched on `viewModelScope`) and shows the store stays unwritten after a clear. Reverting the
 * production launches to `viewModelScope` makes the clear-survival tests fail the same way (the polled read times out on the old value). Not run as a
 * mutant: production is not edited by this seat.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackViewModelDspSaveOutlivesViewModelTest {

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val observers = mutableListOf<CoroutineScope>()
    private val viewModelStores = mutableListOf<ViewModelStore>()

    private lateinit var eqStore: EqConfigStore
    private lateinit var crossfeedStore: CrossfeedConfigStore
    private lateinit var auditoryStore: AuditoryCompConfigStore

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val ctx = RuntimeEnvironment.getApplication()
        eqStore = EqConfigStore(ctx)
        crossfeedStore = CrossfeedConfigStore(ctx)
        auditoryStore = AuditoryCompConfigStore(ctx)
    }

    @After
    fun tearDown() {
        drain(untilMs = 2_000) // nothing pending may reach a later test's stores
        sharedDebounceJob()?.cancel() // the debounce job is one companion-wide field: leave it empty for the next test
        setSharedDebounceJob(null)
        viewModelStores.forEach { it.clear() }
        observers.forEach { it.cancel() }
        Dispatchers.resetMain()
    }

    // ---- harness ----

    /** A ViewModel held by its own store (so a clear is a real clear), with the three real stores injected. */
    private fun newVm(): Pair<PlaybackViewModel, ViewModelStore> {
        val vmStore = ViewModelStore().also { viewModelStores += it }
        val vm = ViewModelProvider(vmStore, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = PlaybackViewModel() as T
        })[PlaybackViewModel::class.java]
        setField(vm, "eqConfigStore", eqStore)
        setField(vm, "crossfeedConfigStore", crossfeedStore)
        setField(vm, "auditoryCompConfigStore", auditoryStore)
        return vm to vmStore
    }

    /** The companion-held (static) debounce job of the EQ save, shared by every ViewModel. */
    private fun debounceField() = PlaybackViewModel::class.java.getDeclaredField("eqConfigSaveDebounceJob").also { it.isAccessible = true }
    private fun sharedDebounceJob(): kotlinx.coroutines.Job? = debounceField().get(null) as kotlinx.coroutines.Job?
    private fun setSharedDebounceJob(job: kotlinx.coroutines.Job?) = debounceField().set(null, job)

    private fun setField(vm: PlaybackViewModel, name: String, value: Any) {
        PlaybackViewModel::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(vm, value)
    }

    /** Pump virtual time to [untilMs] and the scheduler, with a short real pause so DataStore's I/O thread can hand back to Main. */
    private fun drain(untilMs: Long) {
        scheduler.advanceTimeBy(untilMs)
        repeat(5) { scheduler.runCurrent(); Thread.sleep(20) }
        scheduler.advanceUntilIdle()
    }

    /** Pump until [read] equals [expected] (<= 5 s real time); returns the last value read. */
    private fun <T> awaitValue(expected: T, read: () -> T): T {
        val deadline = System.nanoTime() + 5_000_000_000L
        var v = read()
        while (v != expected && System.nanoTime() < deadline) {
            scheduler.advanceUntilIdle(); scheduler.runCurrent(); Thread.sleep(20)
            v = read()
        }
        return v
    }

    private fun eqNow(): EqConfiguration = runBlocking { eqStore.configuration.first() }
    private fun crossfeedNow(): CrossfeedConfiguration = runBlocking { crossfeedStore.configuration.first() }
    private fun auditoryNow(): AuditoryCompConfiguration = runBlocking { auditoryStore.configuration.first() }

    /** Every EQ preamp the store holds from now on (its change stream; DataStore emits only distinct writes). */
    private fun observeEqPreamps(): MutableList<Float> {
        val seen = Collections.synchronizedList(mutableListOf<Float>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { observers += it }
        scope.launch { eqStore.configuration.collect { seen += it.preampDb } }
        return seen
    }

    private fun eq(preamp: Float, enabled: Boolean = true) = EqConfiguration(EqMode.GRAPHIC, emptyList(), enabled, preampDb = preamp)

    // ---- 1. a debounced save survives a clear ----

    @Test
    fun `a debounced EQ save made before the ViewModel is cleared still reaches the store`() {
        val (vm, vmStore) = newVm()
        vm.updateEqConfiguration(eq(preamp = 1.25f), immediate = false)
        scheduler.runCurrent()
        vmStore.clear() // inside the 275 ms window
        drain(untilMs = 1_000) // past the debounce
        assertEquals("the store holds the config the engine was handed", 1.25f, awaitValue(1.25f) { eqNow().preampDb }, 0f)
        assertTrue(eqNow().enabled)
    }

    // The control: the old shape. A save on viewModelScope is cancelled by the clear, and the store stays where it was.
    @Test
    fun `control the harness can tell viewModelScope from dspSaveScope`() {
        val (vm, vmStore) = newVm()
        vm.viewModelScope.launch { delay(275L); eqStore.save(eq(preamp = 2.5f)) }
        scheduler.runCurrent()
        vmStore.clear()
        drain(untilMs = 1_000)
        Thread.sleep(300)
        scheduler.advanceUntilIdle()
        assertNotEquals("a save on viewModelScope dies with the ViewModel: this is what the cure removed", 2.5f, eqNow().preampDb)
    }

    // An immediate save launched, and the ViewModel cleared before the launched step ever runs.
    @Test
    fun `an immediate EQ save made just before the clear still reaches the store`() {
        val (vm, vmStore) = newVm()
        vm.updateEqConfiguration(eq(preamp = 3.5f), immediate = true)
        vmStore.clear() // before the test dispatcher runs the launched save
        drain(untilMs = 100)
        assertEquals(3.5f, awaitValue(3.5f) { eqNow().preampDb }, 0f)
    }

    // ---- 2. ordering ----

    @Test
    fun `a debounced edit then an immediate edit leaves the immediate one, and the debounced one is never written`() {
        val seen = observeEqPreamps()
        val (vm, _) = newVm()
        vm.updateEqConfiguration(eq(preamp = 4.25f), immediate = false) // A
        scheduler.runCurrent()
        vm.updateEqConfiguration(eq(preamp = 4.75f), immediate = true) // B cancels A's debounce
        drain(untilMs = 1_000)
        assertEquals(4.75f, awaitValue(4.75f) { eqNow().preampDb }, 0f)
        drain(untilMs = 2_000)
        Thread.sleep(200)
        assertFalse("the cancelled debounce must never write A", seen.contains(4.25f))
        assertEquals("the final value is B", 4.75f, eqNow().preampDb, 0f)
    }

    @Test
    fun `two debounced edits inside the window make one write, the later one`() {
        val seen = observeEqPreamps()
        val (vm, _) = newVm()
        vm.updateEqConfiguration(eq(preamp = 5.25f), immediate = false) // A
        scheduler.advanceTimeBy(100); scheduler.runCurrent()
        vm.updateEqConfiguration(eq(preamp = 5.75f), immediate = false) // B, 100 ms later: A's debounce is replaced
        drain(untilMs = 1_000)
        assertEquals(5.75f, awaitValue(5.75f) { eqNow().preampDb }, 0f)
        drain(untilMs = 2_000)
        Thread.sleep(200)
        assertFalse("A was coalesced away", seen.contains(5.25f))
        assertEquals(5.75f, eqNow().preampDb, 0f)
    }

    // The debounce still delays: nothing is written before 275 ms.
    @Test
    fun `a debounced EQ save is not written before the window ends`() {
        val (vm, _) = newVm()
        vm.updateEqConfiguration(eq(preamp = 6.25f), immediate = false)
        scheduler.advanceTimeBy(200)
        scheduler.runCurrent()
        Thread.sleep(150)
        scheduler.runCurrent()
        assertNotEquals("inside the 275 ms window the store is unwritten", 6.25f, eqNow().preampDb)
        drain(untilMs = 500)
        assertEquals(6.25f, awaitValue(6.25f) { eqNow().preampDb }, 0f)
    }

    // ---- 2b. the debounce job is shared: a newer save from ANY ViewModel cancels an older, cleared ViewModel's pending save ----

    @Test
    fun `a cleared ViewModel debounced edit is replaced by an immediate edit from a new ViewModel`() {
        val seen = observeEqPreamps()
        val (vm1, store1) = newVm()
        vm1.updateEqConfiguration(eq(preamp = 7.25f), immediate = false) // A
        scheduler.runCurrent()
        store1.clear()
        val (vm2, _) = newVm()
        scheduler.advanceTimeBy(100); scheduler.runCurrent()
        vm2.updateEqConfiguration(eq(preamp = 7.75f), immediate = true) // B, inside A's window
        drain(untilMs = 1_000)
        assertEquals(7.75f, awaitValue(7.75f) { eqNow().preampDb }, 0f)
        drain(untilMs = 2_000)
        Thread.sleep(200)
        assertFalse("the older ViewModel's debounce must not write A after B", seen.contains(7.25f))
        assertEquals(7.75f, eqNow().preampDb, 0f)
    }

    @Test
    fun `a cleared ViewModel debounced edit and a new ViewModel debounced edit make one write, the newer`() {
        val seen = observeEqPreamps()
        val (vm1, store1) = newVm()
        vm1.updateEqConfiguration(eq(preamp = 8.25f), immediate = false) // A
        scheduler.runCurrent()
        store1.clear()
        val (vm2, _) = newVm()
        scheduler.advanceTimeBy(100); scheduler.runCurrent()
        vm2.updateEqConfiguration(eq(preamp = 8.75f), immediate = false) // B replaces A's debounce
        drain(untilMs = 1_000)
        assertEquals(8.75f, awaitValue(8.75f) { eqNow().preampDb }, 0f)
        drain(untilMs = 2_000)
        Thread.sleep(200)
        assertFalse("A was coalesced away across ViewModels", seen.contains(8.25f))
        assertEquals(8.75f, eqNow().preampDb, 0f)
    }

    @Test
    fun `the shared debounce job is finished after a drained save so nothing crosses into the next test`() {
        val (vm, _) = newVm()
        vm.updateEqConfiguration(eq(preamp = 9.25f), immediate = false)
        drain(untilMs = 1_000)
        assertEquals(9.25f, awaitValue(9.25f) { eqNow().preampDb }, 0f)
        assertTrue("a finished debounce leaves a completed job", sharedDebounceJob()?.isCompleted ?: true)
    }

    // ---- 3. crossfeed and auditory compensation ----

    @Test
    fun `crossfeed enable then an immediate clear reaches the store`() {
        val (vm, vmStore) = newVm()
        vm.setCrossfeedEnabled(true)
        vmStore.clear()
        drain(untilMs = 100)
        assertTrue(awaitValue(true) { crossfeedNow().enabled })
    }

    @Test
    fun `crossfeed disable then an immediate clear reaches the store`() {
        val (vm, vmStore) = newVm()
        vm.setCrossfeedEnabled(true)
        drain(untilMs = 100)
        assertTrue(awaitValue(true) { crossfeedNow().enabled })
        vm.setCrossfeedEnabled(false)
        vmStore.clear()
        drain(untilMs = 100)
        assertFalse(awaitValue(false) { crossfeedNow().enabled })
    }

    @Test
    fun `auditory compensation enable then an immediate clear reaches the store`() {
        val (vm, vmStore) = newVm()
        vm.setAuditoryCompEnabled(true)
        vmStore.clear()
        drain(untilMs = 100)
        assertTrue(awaitValue(true) { auditoryNow().enabled })
    }

    @Test
    fun `auditory compensation disable then an immediate clear reaches the store`() {
        val (vm, vmStore) = newVm()
        vm.setAuditoryCompEnabled(true)
        drain(untilMs = 100)
        assertTrue(awaitValue(true) { auditoryNow().enabled })
        vm.setAuditoryCompEnabled(false)
        vmStore.clear()
        drain(untilMs = 100)
        assertFalse(awaitValue(false) { auditoryNow().enabled })
    }

    // ---- 4. source pins ----

    private fun source(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        throw IllegalStateException("$rel not found")
    }

    private fun slice(src: String, from: String, to: String): String {
        val a = src.indexOf(from)
        assertTrue("`$from` not found", a >= 0)
        val b = src.indexOf(to, a + from.length)
        assertTrue("`$to` not found after `$from`", b > a)
        return src.substring(a, b)
    }

    /**
     * TA1 (what tested): Reads PlaybackViewModel.kt's source; slices the bodies of the EQ saves and of
     *   setCrossfeedEnabled, setCrossfeedPreset, setCrossfeedCustomVoicing, setAuditoryCompEnabled and
     *   setAuditoryCompReferenceLevel; asserts each launches its store save on dspSaveScope with the updated
     *   value and none on viewModelScope; and asserts setCrossfeedCustomVoicing also pushes the update to
     *   the engine and marks the crossfeed stage dirty.
     *
     * TA2 (user-observable): A Custom cut or separation the listener sets, then leaves the screen, is still
     *   there after a restart; a slider move is never lost to the screen closing, and it reaches Apply Now.
     *
     * TA3 (semantics): Preserves the saves-outlive-the-ViewModel rule for the store writes and the setter's
     *   parity with setCrossfeedPreset (the same five-line shape).
     */
    @Test
    fun `the seven store saves launch on dspSaveScope and none on viewModelScope`() {
        val src = source()
        val eq = slice(src, "val store = eqConfigStore", "\n    }\n")
        assertEquals("both EQ saves (debounced and immediate)", 2, Regex("dspSaveScope\\.launch").findAll(eq).count())
        assertFalse("no EQ save on viewModelScope", eq.contains("viewModelScope"))
        for ((fn, field) in listOf(
            "fun setCrossfeedEnabled" to "crossfeedConfigStore",
            "fun setCrossfeedPreset" to "crossfeedConfigStore",
            "fun setCrossfeedCustomVoicing" to "crossfeedConfigStore",
            "fun setAuditoryCompEnabled" to "auditoryCompConfigStore",
            "fun setAuditoryCompReferenceLevel" to "auditoryCompConfigStore",
        )) {
            val body = slice(src, fn, "\n    }\n")
            assertTrue("$fn saves on dspSaveScope", body.contains("dspSaveScope.launch { $field?.save(updated) }"))
            assertFalse("$fn must not save on viewModelScope", body.contains("viewModelScope"))
        }
        val voicingSetter = slice(src, "fun setCrossfeedCustomVoicing", "\n    }\n")
        assertTrue("the voicing setter pushes the update to the engine", voicingSetter.contains("engine?.updateCrossfeedConfiguration(updated)"))
        assertTrue("the voicing setter marks the crossfeed stage dirty", voicingSetter.contains("dspApplyOrchestrator.markDirty(DspApplyStage.CROSSFEED)"))
        assertFalse(
            "no save of the three stores is launched on viewModelScope anywhere",
            Regex("viewModelScope\\.launch\\s*\\{[^}]*(eqConfigStore|crossfeedConfigStore|auditoryCompConfigStore)\\??\\.save").containsMatchIn(src),
        )
        assertFalse("the process-wide scope is never cancelled", src.contains("dspSaveScope.cancel"))
        // The declaration is `by lazy { CoroutineScope(...) }`; the slice ends at the lazy block's own 8-space close.
        val scope = slice(src, "private val dspSaveScope", "\n        }")
        assertTrue("the scope is created lazily, so loading the class touches no dispatcher", scope.contains("by lazy"))
        assertTrue("the scope is SupervisorJob + Main.immediate", scope.contains("SupervisorJob()") && scope.contains("Dispatchers.Main.immediate"))
        assertTrue("the slice is the declaration alone, not the code after it", scope.count { it == '\n' } <= 6)
    }

    @Test
    fun `the EQ debounce job is declared in the companion beside dspSaveScope and onCleared never touches it`() {
        val src = source()
        val decl = "private var eqConfigSaveDebounceJob: Job? = null"
        val at = src.indexOf(decl)
        assertTrue("the declaration exists", at >= 0)
        assertEquals("declared exactly once", at, src.lastIndexOf(decl))
        val scopeAt = src.indexOf("private val dspSaveScope")
        val endAt = src.indexOf("RESAMPLER_CHANGE_DWELL_MS =", scopeAt)
        assertTrue("it sits in the companion, after dspSaveScope and before the companion's next constants", at in scopeAt..endAt)
        val companionAt = src.lastIndexOf("companion object {", scopeAt)
        assertTrue("dspSaveScope is in the companion", companionAt >= 0 && src.substring(companionAt, scopeAt).count { it == '\n' } < 12)
        val onCleared = slice(src, "override fun onCleared()", "\n    }\n")
        assertFalse("nothing cancels the shared job on clear", onCleared.contains("eqConfigSaveDebounceJob"))
    }

    @Test
    fun `the bind path only mirrors the three stores and pushes nothing from them to the engine`() {
        val src = source()
        val bind = slice(src, "val eqStore = com.voxmachinaaudio.player.persistence.EqConfigStore(context)", "val scanner = com.voxmachinaaudio.player.data.BitPerfectScanner(context, eng)")
        assertTrue(bind.contains("eqStore.configuration.collect { config -> _eqConfiguration.value = config }"))
        assertTrue(bind.contains("crossfeedStore.configuration.collect { config -> _crossfeedConfiguration.value = config }"))
        assertTrue(bind.contains("auditoryCompStore.configuration.collect { config -> _auditoryCompConfiguration.value = config }"))
        for (push in listOf(".updateEqConfiguration(", ".updateCrossfeedConfiguration(", ".updateAuditoryCompConfiguration(", "seedDspSettings", "applyEqNow", "dspSaveScope")) {
            assertFalse("the bind path must not call `$push`", bind.contains(push))
        }
    }
}
