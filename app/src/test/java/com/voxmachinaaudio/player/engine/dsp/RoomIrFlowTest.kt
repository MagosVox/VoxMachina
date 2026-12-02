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

package com.voxmachinaaudio.player.engine.dsp

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Stated Room G4 (section 18.2 production 1, section 18.3 folds 1, 4, 6, 8): [DspChainManager.roomIrFlow] is the room that PLAYS (the
 * playing processor's one committed kernel), else the loaded IR, republished at every write of either input and at a flip's commit.
 *
 * DECLARED SEAMS. A bare manager from [DspChainManagerShell] (the shared helper injects the flow and its leaf lock), the real manager methods
 * ([DspChainManager.loadRoom], [DspChainManager.clearRoom], [DspChainManager.reresampleIrIfNeeded],
 * [DspChainManager.adoptSessionProcessors], the private flipConvolverKernel by reflection), a real [ConvolverProcessor] over a fake native
 * seam, and a stub IR dispatcher. No test sets either input's FIELD reflectively: every write of the IR goes through a real act ([DspChainManager.loadRoom], [DspChainManager.clearRoom], the re-fit) or, where a test needs the IR without an act's apply, the one test seam [DspChainManager.setRoomIntentForTest] (the setters are private since the Rite of the Held Room).
 * `StateFlow` conflates by [ConvolverIr.equals], a deep compare, so every ordering test uses IRs of distinct content (distinct name AND samples).
 */
class RoomIrFlowTest {

    private class FakeOps(private val db: Float = 7.5f, private val fraction: Float = 0.125f) : ConvolverNativeOps {
        private var counter = 0L
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int) = ++counter
        override fun destroy(handle: Long) {}
        override fun process(handle: Long, buffer: FloatArray, frames: Int) {}
        override fun reset(handle: Long) {}
        override fun partitionCount(handle: Long) = 4
        override fun peakIrGainDb(handle: Long) = db
        override fun peakIrFrequencyFraction(handle: Long) = fraction
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) = 0
    }

    /** Yields [frames] frames of a fixed value, so a re-fit's content is distinct from the file's. */
    private class StubDispatcher(val frames: Int, val value: Float = 0.5f) : IrResampleDispatcher {
        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray =
            FloatArray(frames * channels) { value }
    }

    private val unsafe: Unsafe by lazy { Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe }
    private fun f(name: String): Field = DspChainManager::class.java.getDeclaredField(name).also { it.isAccessible = true }
    private fun put(m: Any, name: String, v: Any?) = unsafe.putObject(m, unsafe.objectFieldOffset(f(name)), v)

    private val session: PacedStreamingSession = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
    private val scopes = mutableListOf<CoroutineScope>()

    @After fun cancelScopes() { scopes.forEach { it.cancel() } }

    /** A file at [originalRateHz] stored at [finalRateHz]; [tag] and [value] make the content and the name distinct. */
    private fun ir(tag: String, originalRateHz: Int, finalRateHz: Int, taps: Int = 64, value: Float = 0.1f, peakDb: Float = 7.5f) = ConvolverIr(
        samples = FloatArray(taps) { value }, taps = taps, channels = 1, originalRateHz = originalRateHz, finalRateHz = finalRateHz,
        peakGainDb = peakDb, displayName = tag, sourceUri = null, rawSamples = FloatArray(taps) { value }, spectrumDb = null, peakGainHz = 1f,
    )

    private fun manager(
        enabled: Boolean = false,
        dispatcher: IrResampleDispatcher = StubDispatcher(80),
        measurer: IrPeakGainMeasurer = FakeIrPeakGainMeasurer(),
    ): DspChainManager {
        val m = DspChainManagerShell.allocate()
        put(m, "convolverHotSwapLock", Any())
        put(m, "eqHotSwapLock", Any()); put(m, "crossfeedHotSwapLock", Any()); put(m, "auditoryCompHotSwapLock", Any())
        put(m, "_sessionAdopting", MutableStateFlow(false))
        put(m, "convGeneration", AtomicLong(0L))
        val cur: () -> PacedStreamingSession? = { session }
        put(m, "currentSession", cur)
        val pol: () -> FidelityPolicy = { FidelityPolicy.WIDE }
        put(m, "currentFidelityPolicy", pol)
        val ch: () -> Int = { 2 }
        put(m, "currentChannelCount", ch)
        val noop: () -> Unit = { }
        put(m, "onStructuralConfigStale", noop)
        put(m, "onDspStateChanged", noop)
        // A cancelled scope: the watchers and builds the manager launches never run, so each step is exactly the synchronous one under test.
        val dead = CoroutineScope(Job().also { it.cancel() }).also { scopes += it }
        put(m, "scope", dead)
        put(m, "irResampleDispatcher", dispatcher)
        put(m, "irPeakGainMeasurer", measurer)
        m.setRoomIntentForTest(ConvolverConfiguration(enabled = enabled, activeIrUri = "u", activeIrDisplayName = "room"), null)
        return m
    }

    /** Collects every value the flow publishes, inline on the publishing thread (Unconfined), so the list is the publication order. */
    private fun record(m: DspChainManager): MutableList<ConvolverIr?> {
        val seen = mutableListOf<ConvolverIr?>()
        val scope = CoroutineScope(Dispatchers.Unconfined).also { scopes += it }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { m.roomIrFlow.collect { seen += it } }
        return seen
    }

    private fun flipKernel(m: DspChainManager, live: ConvolverProcessor, incoming: ConvolverIr) {
        val meth = DspChainManager::class.java.declaredMethods.first { it.name == "flipConvolverKernel" }.also { it.isAccessible = true }
        meth.invoke(m, 0L, live, session, incoming)
    }

    // TA1: Through the real methods on a bare manager (room off, so the hot-swap is a no-op): load A (44,100 Hz file stored at 44,100), re-fit it to 96,000 Hz through reresampleIrIfNeeded (a stub dispatcher yields 80
    //   frames of 0.5; the result R differs from A in name, taps and samples), then clear. An inline collector records the publication order. Asserts the recorded list is exactly [null, A, R, null]: the initial
    //   null, then load, re-fit, clear, each once and in that order, and the flow's value after each step is that step's IR (by identity).
    // TA2: the box follows the engine's IR through load, the session-rate re-fit and clear, in order, never a stale one.
    // TA3: SR-I12 (one writer, derived at every write); production item 1 (the setters republish); fold 8 (distinct content). Fails before the cure: there is no flow.
    @Test
    fun `load, re-fit and clear each publish once, in order`() {
        val m = manager()
        val seen = record(m)
        val a = ir("A", 44_100, 44_100)
        m.loadRoom(a, a.displayName, "uri:${a.displayName}")
        assertSame(a, m.roomIrFlow.value)
        val r = m.reresampleIrIfNeeded(a, 96_000)!!
        assertNotEquals("distinct content, so StateFlow cannot conflate the two", a, r)
        assertSame(r, m.loadedConvolverIr)
        assertSame(r, m.roomIrFlow.value)
        m.clearRoom()
        assertNull(m.roomIrFlow.value)
        assertEquals(listOf<ConvolverIr?>(null, a, r, null), seen)
    }

    // TA1: With NO processor, a re-fit moves the flow: loaded L (44,100 Hz), reresampleIrIfNeeded to 48,000 Hz answers R, and the flow's value is R, the IR the engine holds (the card's own fallback), not L.
    // TA2: with no room built, the box states the loaded file at its last fit.
    // TA3: SR-I11 (no room built); fold 4.
    @Test
    fun `with no processor a re-fit moves the room IR`() {
        val m = manager()
        val l = ir("L", 44_100, 44_100)
        m.setRoomIntentForTest(m.convolverConfiguration, l)
        assertSame(l, m.roomIrFlow.value)
        val r = m.reresampleIrIfNeeded(l, 48_000)!!
        assertNotEquals(l, r)
        assertSame(r, m.roomIrFlow.value)
    }

    // TA1: A room PLAYS (a real ConvolverProcessor over IR P at 48,000 Hz, set through the setter) while the engine pre-warms the next track: the loaded IR L (44,100 Hz) is re-fitted to 96,000 Hz (R) through the real
    //   reresampleIrIfNeeded, which sets loadedConvolverIr. Asserts the flow stays on P (the playing kernel, by identity) after the re-fit, although loadedConvolverIr is now R; then ADOPTION of a new processor built over R
    //   (adoptSessionProcessors, the real path that destroys the old one and sets the new one) moves the flow to R.
    // TA2: during gapless prewarm the box stays with the card on the room that plays, and moves only when the next track's room takes over.
    // TA3: SR-I11, the Regent's ruling "the room that plays" (section 18.1), fold 4. Fails before the cure (the box read the engine's held IR: it moved to R at the re-fit).
    @Test
    fun `a prewarm re-fit leaves the flow on the playing kernel, adoption moves it`() {
        val m = manager(enabled = true)
        val p = ir("P", 48_000, 48_000, taps = 128, value = 0.2f)
        val l = ir("L", 44_100, 44_100)
        val playing = ConvolverProcessor(48_000, 2, 1024, p, FakeOps())
        m.setRoomIntentForTest(m.convolverConfiguration, l)
        m.activeConvolverProcessor = playing
        assertSame("the playing kernel wins over the loaded file", p, m.roomIrFlow.value)

        val r = m.reresampleIrIfNeeded(l, 96_000)!!
        assertSame("the engine's held IR is the re-fit", r, m.loadedConvolverIr)
        assertSame("the box stays on the playing kernel", p, m.roomIrFlow.value)

        val next = ConvolverProcessor(96_000, 2, 1024, r, FakeOps())
        m.adoptSessionProcessors(session, null, next, null, null)
        assertSame("adoption of the new room moves the box", r, m.roomIrFlow.value)
        next.destroy()
    }

    // TA1: A WARM FLIP: a real processor plays IR A (48,000 Hz, 128 taps) and is the manager's active processor (setter); the flow states A. flipConvolverKernel (private, reflection, the key held: gen 0, the live session)
    //   prepares and COMMITS B (48,000 Hz, 256 taps, distinct content). Neither input's setter runs in the flip, so the only thing that moves the flow is the explicit republish right after the commit. Asserts the flow is B
    //   (the committed kernel's own IR) at once, the flip is pending (isBusy), and loadedConvolverIr (set to B beforehand, as loadRoom leaves it) is untouched.
    // TA2: a warm flip moves the box with the card at the commit.
    // TA3: SR-I11, fold 4 (the flip's commit republishes). Mutation: remove republishRoomIr() after commitFlip -> the flow stays on A and this fails.
    @Test
    fun `a warm flip's commit moves the flow to the committed kernel`() {
        val m = manager(enabled = true)
        val a = ir("A", 48_000, 48_000, taps = 128, value = 0.2f)
        val b = ir("B", 48_000, 48_000, taps = 256, value = 0.3f)
        val live = ConvolverProcessor(48_000, 2, 1024, a, FakeOps())
        m.setRoomIntentForTest(m.convolverConfiguration, b)
        m.activeConvolverProcessor = live
        assertSame(a, m.roomIrFlow.value)
        flipKernel(m, live, b)
        assertTrue("the flip committed", live.isBusy)
        assertSame("the box follows the commit", b, m.roomIrFlow.value)
        assertSame(live.committedIrFacts.ir, m.roomIrFlow.value)
        assertSame(b, m.loadedConvolverIr)
        live.destroy()
    }

    // TA1: CLEAR WHILE FADING: a room plays (processor over IR A, loaded A, room on, a live session). clearRoom (real) nulls the loaded IR and the hot-swap begins the processor's fade-out; with the watcher's scope dead the
    //   room is still the active processor (it retires later, indefinitely if paused). Asserts: the engine's own loadedConvolverIr is null (what the ViewModel's irLoaded and convolverInChain read, fold 1), the processor is
    //   fading out, and the flow STILL states the fading room A. When the room retires (the processor is unlinked), the flow goes null.
    // TA2: after Clear the card and the box still state the fading room until it retires; Apply Now sees no IR loaded.
    // TA3: SR-I11 as restated (fold 4); fold 1 (readers keep their meaning: irLoaded is NOT "the flow holds something"). Fails before the cure: the box (a copy of the loaded IR) emptied at Clear.
    @Test
    fun `clear while the room fades leaves irLoaded false and the flow on the fading room`() {
        val m = manager(enabled = true)
        val a = ir("A", 48_000, 48_000, taps = 128, value = 0.2f)
        val live = ConvolverProcessor(48_000, 2, 1024, a, FakeOps())
        m.loadRoom(a, a.displayName, "uri:${a.displayName}")
        m.activeConvolverProcessor = live
        m.clearRoom()
        assertNull("irLoaded: the engine holds no IR", m.loadedConvolverIr)
        assertTrue("the room is fading out", live.isFadingOut)
        assertSame("the box still states the room that plays", a, m.roomIrFlow.value)
        m.activeConvolverProcessor = null
        assertNull("retired: the box empties", m.roomIrFlow.value)
        live.destroy()
    }

    // TA1: PEAK PARITY: the IR a re-fit publishes (reresampleIrIfNeeded, fake measurer: +7.5 dB at fraction 0.2 of the rate) and the committed facts of a real ConvolverProcessor built from it (fake native seam reporting the
    //   same dB and fraction) state one peak. Hand: 0.2f x 96,000 = 19,200 Hz (Float multiply in both: the measurer's fractionOfRate x rateHz, the processor's fraction x sampleRateHz). Asserts PeakGain(R.peakGainDb, R.peakGainHz) ==
    //   facts.peakGain == PeakGain(7.5, 19,200), so the box (the IR's figure) and the card (the facts) cannot split on the frequency.
    // TA2: the box and the card name the same Hz for the same kernel.
    // TA3: fold 6.
    @Test
    fun `a re-fit IR's peak equals the committed facts' peak for that kernel`() {
        val m = manager(measurer = FakeIrPeakGainMeasurer(figure = 7.5f, fractionOfRate = 0.2f))
        val l = ir("L", 44_100, 44_100)
        m.setRoomIntentForTest(m.convolverConfiguration, l)
        val r = m.reresampleIrIfNeeded(l, 96_000)!!
        val proc = ConvolverProcessor(96_000, 2, 1024, r, FakeOps(db = 7.5f, fraction = 0.2f))
        assertNotNull(r.peakGainHz)
        assertEquals(PeakGain(r.peakGainDb, r.peakGainHz), proc.committedIrFacts.peakGain)
        assertEquals(PeakGain(7.5f, 19_200f), proc.committedIrFacts.peakGain)
        proc.destroy()
    }

    // T3a (Scrutator P2): A room plays (real processor over P, set through the setter) while L is the loaded IR: the flow states P. The real private unlinkConvolver (reflection, session null) retires the playing processor
    //   through the real path, which nulls activeConvolverProcessor through its setter. Asserts the flow republishes to the loaded IR L, by identity.
    // TA2: when the playing room is unlinked the box falls back to the loaded file. TA3: SR-I11 (the setter republishes).
    @Test
    fun `unlinking the playing room republishes the flow to the loaded IR`() {
        val m = manager(enabled = true)
        val p = ir("P", 48_000, 48_000, taps = 128, value = 0.2f)
        val l = ir("L", 44_100, 44_100)
        val playing = ConvolverProcessor(48_000, 2, 1024, p, FakeOps())
        m.setRoomIntentForTest(m.convolverConfiguration, l)
        m.activeConvolverProcessor = playing
        assertSame(p, m.roomIrFlow.value)
        val meth = DspChainManager::class.java.declaredMethods.first { it.name == "unlinkConvolver" }.also { it.isAccessible = true }
        meth.invoke(m, playing, null)
        assertNull(m.activeConvolverProcessor)
        assertSame("the flow falls back to the loaded IR", l, m.roomIrFlow.value)
        playing.destroy()
    }

    // T3b (Scrutator P2): installNewConvolver (mid-session create) constructs its processor through the production constructor, which binds the native library, so it cannot run on the JVM; its effect on the flow is the one
    //   assignment `activeConvolverProcessor = processor` under the key, whose setter republishes (proven by every adopt and unlink test here). This test (a) drives that same assignment with a processor over the new kernel and
    //   asserts the flow moves from the loaded IR to that kernel, and (b) pins the source: installNewConvolver assigns the processor through the setter and never writes the flow or the field directly.
    // TA3: SR-I11; declared seam: the native-backed constructor.
    @Test
    fun `a mid-session create moves the flow to the new processor's kernel`() {
        val m = manager(enabled = true)
        val l = ir("L", 44_100, 44_100)
        val k = ir("K", 48_000, 48_000, taps = 256, value = 0.3f)
        m.setRoomIntentForTest(m.convolverConfiguration, l)
        assertSame(l, m.roomIrFlow.value)
        val created = ConvolverProcessor(48_000, 2, 1024, k, FakeOps())
        m.activeConvolverProcessor = created  // exactly installNewConvolver's publish step
        assertSame(k, m.roomIrFlow.value)
        created.destroy()

        val src = java.io.File("src/main/java/com/voxmachinaaudio/player/engine/dsp/DspChainManager.kt").let { if (it.exists()) it else java.io.File("app/${it.path}") }
            .readText().replace("\r\n", "\n")
        val at = src.indexOf("private fun installNewConvolver(")
        val body = src.substring(at, src.indexOf("\n    }\n", at))
        assertTrue("installNewConvolver publishes through the setter", body.contains("activeConvolverProcessor = processor"))
        assertTrue("never the flow directly", !body.contains("_roomIrFlow"))
    }
}
