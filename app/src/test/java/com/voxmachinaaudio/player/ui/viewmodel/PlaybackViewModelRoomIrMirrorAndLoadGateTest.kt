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

import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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
import java.io.File

/**
 * Rite of the Stated Room G4 (section 18.2 production 2 and the ViewModel half of production 1; section 18.3 folds 1, 2, 7): the ViewModel's
 * mirror of the engine's room-IR flow and the pure gate of a convolver load's publishes (SR-I12, SR-I13).
 *
 * DECLARED SEAMS. A real [PlaybackViewModel] (the ErrorSurfaceWiringTest posture) with an injected flow through the internal seam
 * [PlaybackViewModel.launchRoomIrCollector]; the gate [publishIfCurrentConvolverLoad] is driven directly with a mirrored counter and a
 * mirrored store (the Main hop runs on a test Main). [PlaybackViewModel.loadConvolverIr] itself needs a ContentResolver and a loader, which a JVM test
 * cannot provide: its entry order, its guarded arms and its rethrow are pinned as source text (the codebase's idiom) and proven on the device.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelRoomIrMirrorAndLoadGateTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(testDispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun ir(tag: String, value: Float, rate: Int) = ConvolverIr(
        samples = FloatArray(32) { value }, taps = 32, channels = 1, originalRateHz = rate, finalRateHz = rate, peakGainDb = 0f,
        displayName = tag, sourceUri = null, rawSamples = FloatArray(32) { value },
    )

    // TA1: A real ViewModel's collector, handed a flow that ALREADY holds an IR (a ViewModel bound after the engine holds one), is seeded with it: loadedConvolverIr reads that IR at once (by identity). Then the flow
    //   publishes a re-fit IR of distinct content (96,000 Hz) and the ViewModel's IR becomes it; then null, and it becomes null.
    // TA2: the DSP screen's box, chart and badges follow the engine's room IR, including at a session-rate re-fit, and a late-bound screen is not blank.
    // TA3: SR-I11, SR-I12; the Gate 4 test "a re-fit at a new rate changes the ViewModel's IR; a ViewModel bound later is seeded". Fails before the cure: there is no seam (the ViewModel kept its own copy, written at load only).
    @Test
    fun `the collector seeds the mirror with the current value and follows every publish`() = runTest(testDispatcher) {
        val vm = PlaybackViewModel()
        val a = ir("A", 0.1f, 44_100)
        val engineFlow = MutableStateFlow<ConvolverIr?>(a)
        vm.launchRoomIrCollector(engineFlow)
        advanceUntilIdle()
        assertSame("seeded with the value held at bind", a, vm.loadedConvolverIr.value)

        val refit = ir("A", 0.2f, 96_000)
        engineFlow.value = refit
        advanceUntilIdle()
        assertSame("a re-fit moves the mirror", refit, vm.loadedConvolverIr.value)

        engineFlow.value = null
        advanceUntilIdle()
        assertNull(vm.loadedConvolverIr.value)
    }

    // ---- the pure gate ----

    /** A mirror of the ViewModel's load state: the counter, the error line, the persisted URI, and the saves made. */
    private class LoadState {
        var generation = 0L
        var error: String? = null
        var persistedUri: String? = null
        val saves = mutableListOf<String>()
        fun enterLoad(): Long { val g = ++generation; error = null; return g }
        fun clear() { generation++; error = null; persistedUri = null }
    }

    private suspend fun LoadState.success(gen: Long, uri: String): Boolean = publishIfCurrentConvolverLoad(gen, { generation }) {
        persistedUri = uri
        saves += uri
    }

    private suspend fun LoadState.failure(gen: Long, sentence: String): Boolean = publishIfCurrentConvolverLoad(gen, { generation }) {
        error = sentence
    }

    // TA1: Load 1 starts (generation 1, slow, will fail); load 2 starts (generation 2) and SUCCEEDS first (persists "two", one save); load 1's failure then lands. The gate answers false for load 1, and the error line stays
    //   null, the persisted URI stays "two", and exactly one save was made. Control: the same failure with the CURRENT generation publishes (the gate is not inert).
    // TA2: a slow failing load landing after a newer successful load shows no error and keeps the newer room.
    // TA3: SR-I13 (stale failure after newer success).
    @Test
    fun `a stale failure after a newer success publishes nothing`() = runTest(testDispatcher) {
        val s = LoadState()
        val g1 = s.enterLoad()
        val g2 = s.enterLoad()
        assertTrue(s.success(g2, "two"))
        assertFalse("the stale load's gate refuses", s.failure(g1, "I/O exception: slow"))
        assertNull(s.error)
        assertEquals("two", s.persistedUri)
        assertEquals(listOf("two"), s.saves)
        assertTrue("control: the current generation publishes", s.failure(g2, "now"))
        assertEquals("now", s.error)
    }

    // TA1: A load starts (generation 1) and is in flight; the user clears the IR (the counter is bumped to 2); the load's success then lands. The gate answers false: no URI persisted, NO store save, no dirty mark (the
    //   success arm is one publish). Then the load's catch-arm failure for the same stale generation also publishes nothing.
    // TA2: a load in flight cannot resurrect a cleared IR, and a stale I/O failure cannot show after a clear.
    // TA3: SR-I13 (a clear outranks a load in flight); fold 2 (the catch arm goes through the same gate).
    @Test
    fun `a load landing after a clear publishes nothing and makes no store save`() = runTest(testDispatcher) {
        val s = LoadState()
        val g1 = s.enterLoad()
        s.clear()
        assertFalse(s.success(g1, "late"))
        assertNull(s.persistedUri)
        assertTrue("no store save for a cleared load", s.saves.isEmpty())
        assertFalse(s.failure(g1, "I/O exception: late"))
        assertNull(s.error)
    }

    // TA1: A failure is on the line from load 1; load 2's ENTRY (the same sequence loadConvolverIr runs on Main: bump, then clear the error) clears it before any of load 2's own result. Asserts the line is the sentence
    //   before the entry and null after it, and that load 1's own late failure (stale) cannot restore it.
    // TA2: a new load never shows the previous load's sentence.
    // TA3: SR-I13; production item 2 (error clears at entry).
    @Test
    fun `the error clears at a new load's entry`() = runTest(testDispatcher) {
        val s = LoadState()
        val g1 = s.enterLoad()
        assertTrue(s.failure(g1, "IR file could not be opened"))
        assertEquals("IR file could not be opened", s.error)
        val g2 = s.enterLoad()
        assertNull("cleared at entry", s.error)
        assertFalse(s.failure(g1, "IR file could not be opened"))
        assertNull(s.error)
        assertTrue(s.failure(g2, "its own"))
    }

    /** A fake config store: [save] records its ENQUEUE order at the call and applies in that order (as the real DataStore serializes its edits), so [persisted] is the last enqueued. */
    private class FakeStore {
        val order = mutableListOf<String?>()
        var persisted: String? = "initial"
        fun save(uri: String?) { order += uri; persisted = uri }
    }

    // T1 (Logis P1): A load passes its check (generation 1), enqueues its save, then its publish SUSPENDS (a CompletableDeferred, standing for any suspension inside the success arm). During the suspension a clear bumps
    //   the counter to 2 and enqueues ITS save (null). The load is released. Asserts: the gate answered true for the load that passed its check; the store's enqueue order is [load, clear]; the final persisted state is the
    //   clear's (null). Then a load whose check runs AFTER the bump (generation 2 entered, clear bumps again) publishes nothing and enqueues no save.
    // TA2: a clear landing inside a passed load's suspended publish still wins the persisted state; a late-checked load cannot write.
    // TA3: SR-I13 (the check-and-publish ordering against a clear, with a suspending publish).
    @Test
    fun `a clear during a suspended publish is saved after the load and wins`() = runTest(testDispatcher) {
        val s = LoadState()
        val store = FakeStore()
        val hold = CompletableDeferred<Unit>()
        val g1 = s.enterLoad()
        val answer = async {
            publishIfCurrentConvolverLoad(g1, { s.generation }) {
                store.save("load")
                hold.await()  // suspended inside the publish, after the check passed
            }
        }
        assertFalse("the load's publish is suspended", answer.isCompleted)
        assertEquals(listOf<String?>("load"), store.order)
        s.clear()  // bumps to 2 while the load's publish is suspended
        store.save(null)
        hold.complete(Unit)
        assertTrue("the gate answers true for the load that passed its check", answer.await())
        assertEquals("the load's save was enqueued before the clear's", listOf<String?>("load", null), store.order)
        assertNull("the final persisted state is the clear's", store.persisted)

        val g2 = s.enterLoad()
        s.clear()  // the bump lands before this load's check
        var ran = false
        val late = publishIfCurrentConvolverLoad(g2, { s.generation }) { ran = true; store.save("late") }
        assertFalse("a load whose check runs after the bump publishes nothing", late)
        assertFalse(ran)
        assertEquals(listOf<String?>("load", null), store.order)
    }

    // ---- source pins (loadConvolverIr needs a ContentResolver and a loader, which a JVM test cannot supply) ----

    private fun vmSource(): String {
        val path = "src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt"
        return listOf(File(path), File("app/$path"), File("../app/$path")).first { it.exists() }.readText().replace("\r\n", "\n")
    }

    /** The text of the declaration that starts at [header] up to its closing brace at the same indent (4 spaces). */
    private fun bodyOf(src: String, header: String): String {
        val start = src.indexOf(header)
        assertTrue("$header present", start >= 0)
        val end = src.indexOf("\n    }\n", start)
        assertTrue("$header closes", end > start)
        return src.substring(start, end)
    }

    /** The [start, end) ranges of every `publishIfCurrentLoad(gen) { ... }` lambda in [body], found by brace matching. */
    private fun gatedRanges(body: String): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var from = 0
        while (true) {
            val call = body.indexOf("publishIfCurrentLoad(gen)", from)
            if (call < 0) break
            val open = body.indexOf('{', call)
            var depth = 0
            var i = open
            while (i < body.length) {
                if (body[i] == '{') depth++
                if (body[i] == '}') { depth--; if (depth == 0) break }
                i++
            }
            ranges += open..i
            from = i
        }
        return ranges
    }

    /** The source with block and line comments removed, so a KDoc mention of the counter cannot count as a mutation. */
    private fun code(src: String): String = src.replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("//[^\\n]*"), "")

    // T2 (Juris P1): Two pins binding the LIVE counter to the gate. (a) `publishIfCurrentLoad` passes `{ convolverLoadGeneration }` as `current` to publishIfCurrentConvolverLoad, and is its one caller (a mutant
    //   `{ gen }`, which would compare a request with itself and never refuse, fails the text). (b) Outside comments the file mutates convolverLoadGeneration exactly twice: the `++` in loadConvolverIr and the `++` in
    //   clearConvolverIr (any other write, increment or assignment fails the count).
    // TA2: the pure gate's guarantees reach the ViewModel's real counter.
    // TA3: SR-I13. Mutation: `{ gen }` as current, a third bump, a dropped bump -> a clause fails.
    @Test
    fun `the gate is bound to the live counter and only load and clear mutate it`() {
        val src = code(vmSource())
        val at = src.indexOf("private suspend fun publishIfCurrentLoad(")
        assertTrue("publishIfCurrentLoad present", at >= 0)
        val wrapper = src.substring(at, src.indexOf("\n\n", at)).replace(Regex("\\s+"), " ")
        assertTrue("(a) current is the live counter: $wrapper", wrapper.contains("publishIfCurrentConvolverLoad(gen, { convolverLoadGeneration }, publish)"))
        val calls = Regex("publishIfCurrentConvolverLoad\\(").findAll(src).count() - Regex("fun publishIfCurrentConvolverLoad\\(").findAll(src).count()
        assertEquals("(a) one call of the pure gate in the ViewModel", 1, calls)

        val mutations = Regex("(\\+\\+|--)\\s*convolverLoadGeneration\\b|\\bconvolverLoadGeneration\\s*(\\+\\+|--|\\+=|-=|=(?!=))").findAll(src).toList()
        assertEquals("(b) exactly two mutations of the counter (the pick and the clear; the launch restore moved to the engine, Rite of the Founded Chain)", 2, mutations.size)
        val load = bodyOf(src, "fun loadConvolverIr(uri: android.net.Uri, displayName: String) {")
        val clear = bodyOf(src, "fun clearConvolverIr() {")
        assertEquals("(b) one in loadConvolverIr", 1, Regex("\\+\\+convolverLoadGeneration").findAll(load).count())
        assertEquals("(b) one in clearConvolverIr", 1, Regex("convolverLoadGeneration\\+\\+").findAll(clear).count())
    }

    // TA1: Reads PlaybackViewModel.kt as text. loadConvolverIr: (a) its entry bumps the generation and clears the error BEFORE the `viewModelScope.launch`, in that order, and captures it as a local `val gen`; (b) every
    //   `_convolverLoadError.value =` write after the entry clear, and the engine's one load act (`eng.loadRoom(`) and the dirty mark, lie INSIDE a publishIfCurrentLoad(gen) lambda, and the load contains no store save and no ViewModel configuration write at all (Rite of the Held Room, HR-I3); (c) the catch arm: a
    //   `catch (ce: ...CancellationException)` that rethrows comes BEFORE `catch (t: Throwable)`, and the Throwable arm writes only inside the gate. clearConvolverIr bumps the counter before it clears the engine.
    // TA2: the load flow's guarantees hold in the real function, not only in the gate.
    // TA3: SR-I13; folds 2 and 3. Mutation: move any publish out of its lambda, drop the rethrow, or reorder the catch arms -> a clause fails.
    @Test
    fun `loadConvolverIr publishes only through the gate and clear bumps the counter first`() {
        val src = vmSource()
        val entry = bodyOf(src, "fun loadConvolverIr(uri: android.net.Uri, displayName: String) {")
        val bump = entry.indexOf("val gen = ++convolverLoadGeneration")
        val clearErr = entry.indexOf("_convolverLoadError.value = null")
        val launch = entry.indexOf("viewModelScope.launch")
        assertTrue("(a) bump, then clear, then launch", bump in 0 until clearErr && clearErr < launch)

        // The picker publishes through the gate; the read and decode are the shared readAndDecode (Rite of the Founded Chain), which the service restore also runs.
        val load = bodyOf(src, "private suspend fun runConvolverIrLoad(")
        assertTrue("(d) the picker runs the shared decode BEFORE the gated publish, as the picker (restore = false, no stored name)",
            load.indexOf("readAndDecode(") in 0 until load.indexOf("publishIfCurrentLoad(gen)") && load.contains("restore = false") && load.contains("storedName = null"))
        assertTrue("(d) the picker's catch keeps its own words", load.contains("I/O exception: ") && load.contains("FailureReason.UNREADABLE"))
        val ranges = gatedRanges(load)
        assertEquals("two gated publishes (the result and the catch: the open, read and cap failures are now results of the shared readAndDecode)", 2, ranges.size)
        fun inGate(idx: Int) = ranges.any { idx in it }
        Regex("_convolverLoadError\\.value = ").findAll(load).map { it.range.first }
            .forEach { assertTrue("(b) an error write outside the gate at $it", inGate(it)) }
        for (needle in listOf("eng.loadRoom(", "dspApplyOrchestrator.markDirty(")) {
            val at = load.indexOf(needle)
            assertTrue("$needle present", at >= 0)
            assertTrue("(b) $needle inside the gate", inGate(at))
        }

        assertFalse("(b) the load makes no save at all (Rite of the Held Room, HR-I3: the store follows write-behind)", load.contains(".save("))
        assertFalse("(b) the load writes no ViewModel configuration of its own", load.contains("_convolverConfiguration"))

        val ce = load.lastIndexOf("catch (ce: kotlinx.coroutines.CancellationException)")
        val th = load.lastIndexOf("catch (t: Throwable)")
        assertTrue("(c) the rethrow arm precedes the Throwable arm", ce in 0 until th)
        assertTrue("(c) it rethrows", load.substring(ce, th).contains("throw ce"))
        assertTrue("(c) the Throwable arm publishes only through the gate", inGate(load.indexOf("_convolverLoadError.value =", th)))

        val clear = bodyOf(src, "fun clearConvolverIr() {")
        assertTrue("clear bumps the counter before the engine call", clear.indexOf("convolverLoadGeneration++") in 0 until clear.indexOf("eng.clearRoom()"))
    }

    // TA1: Reads PlaybackViewModel.kt as text. (a) `_loadedConvolverIr` has ONE writer: exactly one `_loadedConvolverIr.value =` (or `.update`/`.emit`) in the file, inside launchRoomIrCollector. (b) That collector launches on
    //   `Dispatchers.Main` and not `Main.immediate` (fold 7). (c) bound to the engine's flow per engine through the bind (`roomIrFlow = eng.roomIrFlow`). (d) The readers keep their meaning (fold 1): `applyConvolverNow`'s irLoaded
    //   and convolverInChain read `engine.loadedConvolverIr != null`, the engine's own getter, never the flow's value or the mirror.
    // TA2: the ViewModel holds no IR of its own; "an IR is loaded" is never read off the box.
    // TA3: SR-I12; folds 1 and 7.
    @Test
    fun `the mirror has one writer, launched on Main, and the readers read the engine's getter`() {
        val src = vmSource()
        val writes = Regex("_loadedConvolverIr\\.(value\\s*=[^=]|update|emit|tryEmit)").findAll(src).toList()
        assertEquals("one writer", 1, writes.size)
        val collector = bodyOf(src, "internal fun launchRoomIrCollector(")
        assertTrue("(a) the one write is in the collector", collector.contains("_loadedConvolverIr.value = ir"))
        assertTrue("(b) Main, the default dispatcher", collector.contains("viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main)"))
        assertFalse("(b) never Main.immediate", collector.contains("immediate"))
        assertTrue("(c) bound to the engine's flow, per engine, through the bind", src.contains("roomIrFlow = eng.roomIrFlow") && src.contains("roomIrMirrorJob = roomIrFlow?.let { launchRoomIrCollector(it) }"))
        assertTrue("(d) applyConvolverNow reads the getter", src.contains("val irLoaded = roomEng?.loadedConvolverIr != null"))
        assertTrue("(d) convolverInChain reads the getter", src.contains("roomEngine?.loadedConvolverIr != null"))
        assertFalse("(d) no reader reads the mirror's value for presence", Regex("_loadedConvolverIr\\.value\\s*!=\\s*null|loadedConvolverIr\\.value\\s*!=\\s*null").containsMatchIn(src))
    }
}
