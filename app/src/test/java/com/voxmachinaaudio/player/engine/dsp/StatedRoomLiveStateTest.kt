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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Rite of the Stated Room G2, cure round (Logis P1-1 / P1-2, Scrutator P1-1): the path from a re-fit IR to the stated cut
 * ([DspChainManager.reresampleIrIfNeeded] into [keptRoom]) and the live dynamic state's single-kernel truth
 * ([DspChainManager.buildLiveConvolverDynamicState] over the real [ConvolverProcessor] with a fake native seam).
 */
class StatedRoomLiveStateTest {

    private class StubDispatcher(val frames: Int) : IrResampleDispatcher {
        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray =
            FloatArray(frames) { 0.25f }
    }

    private class FakeOps : ConvolverNativeOps {
        private var counter = 0L
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int) = ++counter
        override fun destroy(handle: Long) {}
        override fun process(handle: Long, buffer: FloatArray, frames: Int) {}
        override fun reset(handle: Long) {}
        override fun partitionCount(handle: Long) = 4
        override fun peakIrGainDb(handle: Long) = 0f
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) = 0
    }

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun field(name: String): Field =
        DspChainManager::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private fun bareManager(dispatcher: IrResampleDispatcher = StubDispatcher(1), loaded: ConvolverIr? = null): DspChainManager {
        val m = DspChainManagerShell.allocate()
        unsafe.putObject(m, unsafe.objectFieldOffset(field("convolverHotSwapLock")), Any())
        unsafe.putObject(m, unsafe.objectFieldOffset(field("irResampleDispatcher")), dispatcher)
        unsafe.putObject(m, unsafe.objectFieldOffset(field("irPeakGainMeasurer")), FakeIrPeakGainMeasurer())
        field("loadedConvolverIr").set(m, loaded)
        return m
    }

    private fun reresample(m: DspChainManager, ir: ConvolverIr, rate: Int): ConvolverIr? {
        val method = DspChainManager::class.java.getDeclaredMethod(
            "reresampleIrIfNeeded", ConvolverIr::class.java, Int::class.javaPrimitiveType,
        ).also { it.isAccessible = true }
        return method.invoke(m, ir, rate) as? ConvolverIr
    }

    /** A mono file of [fileFrames] frames at [originalRateHz], stored at [finalRateHz] with [taps] taps. */
    private fun ir(name: String, fileFrames: Int, originalRateHz: Int, finalRateHz: Int, taps: Int) = ConvolverIr(
        samples = FloatArray(taps) { 0.1f }, taps = taps, channels = 1, originalRateHz = originalRateHz, finalRateHz = finalRateHz,
        peakGainDb = 0f, displayName = name, sourceUri = null, rawSamples = FloatArray(fileFrames) { 0.1f }, spectrumDb = null,
    )

    // TA1: Drives the real reresampleIrIfNeeded (fake dispatcher, fake measurer) for a 44,100 Hz mono file re-fit to a 48,000 Hz session and reads ir.keptRoom() on the result. The yield is
    //   ceil(frames * 160 / 147), hand-figured; the ceiling at 48 kHz is 131,072: 4,096 frames -> 4,459 (655,360 / 147 = 4,458.2); 120,422 frames -> 131,072 (19,267,520 / 147 = 131,071.9), exactly the ceiling; 120,423 frames
    //   -> 131,073 (19,267,680 / 147 = 131,072.7), one past it; 150,000 frames -> 163,266 (24,000,000 / 147 = 163,265.3). The dispatcher returns each full yield. Asserts: 4,096 -> 4,459 taps, cut false;
    //   120,422 -> 131,072 taps, cut false (the boundary kept whole); 120,423 -> 131,072 taps, cut true; 150,000 -> 131,072 taps, cut true with "2731 ms of 3401 ms" (131,072 / 48,000 = 2.73067 s;
    //   150,000 / 44,100 = 3.40136 s).
    // TA2: A room one frame beyond the cap states its cut, a room that exactly fits states none, and a plainly short room states none.
    // TA3: SR-I5 path-level (re-fit -> keptRoom); campaign section 6, Logis P1-2.
    @Test
    fun `a re-fit IR states a cut only when the cap removed part of the file`() {
        fun refit(fileFrames: Int, yield: Int): ConvolverIr {
            val file = ir("r", fileFrames, 44_100, 44_100, minOf(fileFrames, 131_072))
            return reresample(bareManager(StubDispatcher(yield), file), file, 48_000)!!
        }
        val short = refit(4_096, 4_459)
        assertEquals(4_459, short.taps)
        assertFalse(short.keptRoom()!!.cut)

        val exact = refit(120_422, 131_072)
        assertEquals(131_072, exact.taps)
        assertFalse("a yield of exactly the cap is kept whole", exact.keptRoom()!!.cut)

        val over = refit(120_423, 131_073)
        assertEquals(131_072, over.taps)
        assertTrue("one frame past the cap is a stated cut", over.keptRoom()!!.cut)

        val long = refit(150_000, 163_266)
        assertEquals(131_072, long.taps)
        val room = long.keptRoom()!!
        assertTrue(room.cut)
        assertEquals("2731 ms of 3401 ms", room.keptOfFileLabel())
    }

    /** A fake native seam whose figures differ PER HANDLE (handle 1 = the processor's own, handle 2 = the flip's incoming): partitions, dB and frequency fraction. */
    private class PerHandleOps : ConvolverNativeOps {
        private var counter = 0L
        val partitions = mapOf(1L to 2, 2L to 128)
        val db = mapOf(1L to 3f, 2L to 9f)
        val fraction = mapOf(1L to 0.125f, 2L to 0.25f)
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int) = ++counter
        override fun destroy(handle: Long) {}
        override fun process(handle: Long, buffer: FloatArray, frames: Int) {}
        override fun reset(handle: Long) {}
        override fun partitionCount(handle: Long) = partitions.getValue(handle)
        override fun peakIrGainDb(handle: Long) = db.getValue(handle)
        override fun peakIrFrequencyFraction(handle: Long) = fraction.getValue(handle)
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) = 0
    }

    // TA1: A WARM FLIP from room A (2,048 taps) to room B (131,072 taps) through the real ConvolverProcessor and a fake native seam whose figures differ per handle (A: 2 partitions, +3.0 dB, fraction 0.125; B: 128 partitions, +9.0 dB, fraction 0.25).
    //   Hand: 2,048 / 1,024 = 2 and 131,072 / 1,024 = 128 partitions at block 1,024 (seg_len = max(2048,1024) - 1024 = 1,024); Hz = fraction x the processor's rate 48,000: 0.125 x 48,000 = 6,000 and 0.25 x 48,000 = 12,000. The IRs carry SENTINEL
    //   figures (peakGainDb 123, peakGainHz 777) the processor must not read. Before the flip the committed facts and the live dynamic state are A's whole (taps 2,048, partitions 2, +3 dB, 6,000 Hz). AFTER commitFlip (the pacing thread has not promoted the
    //   incoming state, so the LIVE handle is still A's) every fact is B's together: taps 131,072, partitions 128, +9 dB, 12,000 Hz, in the snapshot (committedIrFacts.peakGain) and in buildLiveConvolverDynamicState.
    // TA2: the card never pairs B's taps with A's partitions or peak across a flip.
    // TA3: SR-I7; production item 2 (partitions + peak ride the snapshot, carried from native). Fails before the cure: the dynamic state read the LIVE handle's partitions (2 while B's taps are 131,072).
    @Test
    fun `a warm flip publishes the new room's taps, partitions and peak together`() {
        val a = ir("A", 2_048, 48_000, 48_000, 2_048).copy(peakGainDb = 123f, peakGainHz = 777f)
        val b = ir("B", 150_000, 44_100, 48_000, 131_072).copy(peakGainDb = 123f, peakGainHz = 777f)
        val ops = PerHandleOps()
        val proc = ConvolverProcessor(48_000, 2, 1024, a, ops)
        val m = bareManager(loaded = b)
        field("activeConvolverProcessor").set(m, proc)

        assertEquals(2, proc.committedIrFacts.partitions)
        assertEquals(PeakGain(3f, 6_000f), proc.committedIrFacts.peakGain)
        val before = m.buildLiveConvolverDynamicState()
        assertEquals(Triple(2_048, 2, 3f), Triple(before.activeIrTaps, before.activeIrPartitions, before.activeIrPeakGainDb))
        assertEquals(6_000f, before.activeIrPeakGainHz)

        val prepared = proc.prepareFlip(b)!!
        assertTrue(proc.commitFlip(prepared))
        val facts = proc.committedIrFacts
        assertEquals(131_072, facts.taps)
        assertEquals("B's partitions, not the live handle's 2", 128, facts.partitions)
        assertEquals(PeakGain(9f, 12_000f), facts.peakGain)
        assertEquals(9f, proc.committedIrFacts.peakGain.db)
        assertEquals(12_000f, proc.committedIrFacts.peakGain.hz)
        assertEquals("the live handle is still A's", 2, proc.partitionCount())
        val after = m.buildLiveConvolverDynamicState()
        assertEquals(Triple(131_072, 128, 9f), Triple(after.activeIrTaps, after.activeIrPartitions, after.activeIrPeakGainDb))
        assertEquals(12_000f, after.activeIrPeakGainHz)
        proc.destroy()
    }

    // TA1: A SILENT kernel: the handle reads dB -infinity and a NaN fraction; the committed peak is PeakGain(-infinity, null) (hz null exactly when the dB is not finite), and a handle that reports a finite dB but NaN fraction (not measured) carries a null Hz.
    // TA3: the PeakGain contract, production item 1.
    @Test
    fun `a silent or unmeasured kernel carries no frequency`() {
        class Ops(val dbV: Float, val frV: Float) : ConvolverNativeOps {
            override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int) = 1L
            override fun destroy(handle: Long) {}
            override fun process(handle: Long, buffer: FloatArray, frames: Int) {}
            override fun reset(handle: Long) {}
            override fun partitionCount(handle: Long) = 4
            override fun peakIrGainDb(handle: Long) = dbV
            override fun peakIrFrequencyFraction(handle: Long) = frV
            override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) = 0
        }
        val silent = ConvolverProcessor(48_000, 2, 1024, ir("S", 64, 48_000, 48_000, 64), Ops(Float.NEGATIVE_INFINITY, Float.NaN))
        assertEquals(PeakGain(Float.NEGATIVE_INFINITY, null), silent.committedIrFacts.peakGain)
        assertNull(silent.committedIrFacts.peakGain.hz)
        silent.destroy()
        val unmeasured = ConvolverProcessor(48_000, 2, 1024, ir("U", 64, 48_000, 48_000, 64), Ops(2f, Float.NaN))
        assertNull(unmeasured.committedIrFacts.peakGain.hz)
        unmeasured.destroy()
    }

    // TA1: Builds the real ConvolverProcessor (fake native ops) over committed room A (48,000 Hz file of 4,096 frames, 4,096 taps, session 48,000, uncut), puts a DIFFERENT room B (44,100 Hz file of 4,096
    //   frames, stored at 44,100 Hz, 4,096 taps) in loadedConvolverIr as loadConvolverIr does before the flip commits, and reads buildLiveConvolverDynamicState. Asserts every kernel fact is A's (name, source
    //   48,000, final 48,000, taps 4,096, file frames 4,096) and the kept-room derivation over them is A's (no cut); then commits B's flip and asserts every fact is B's. With no processor the loaded
    //   IR fills the state.
    // TA2: Before a new room commits, the card states the room that is playing, whole; the loaded-but-uncommitted file's rates are never paired with the playing kernel's length.
    // TA3: SR-I5, Logis counterexample (committed A = 48k x 4096, loaded B = 44.1k x 4096 -> no Kept line before commit). Mutation: take the rates from loadedConvolverIr -> source 44,100 / final 44,100 and the
    //   kernel facts diverge from A's -> the assertions fail.
    @Test
    fun `the live dynamic state is one kernel's facts, the committed one, until the flip commits`() {
        val a = ir("A", 4_096, 48_000, 48_000, 4_096)
        val b = ir("B", 4_096, 44_100, 44_100, 4_096)
        val proc = ConvolverProcessor(48_000, 2, 1024, a, FakeOps())
        val m = bareManager(loaded = b)
        field("activeConvolverProcessor").set(m, proc)

        val before = m.buildLiveConvolverDynamicState()
        assertEquals("A", before.loadedIrName)
        assertEquals(48_000, before.loadedIrSourceSampleRateHz)
        assertEquals(48_000, before.activeIrSampleRateHz)
        assertEquals(4_096, before.activeIrTaps)
        assertEquals(4_096, before.activeIrFileFrames)
        val roomBefore = irKeptRoom(before.activeIrFileFrames!!, before.loadedIrSourceSampleRateHz!!, before.activeIrTaps!!, before.activeIrSampleRateHz!!)
        assertNotNull(roomBefore)
        assertFalse("no Kept line before the flip commits", roomBefore!!.cut)

        // C7: a flip is prepared only with a kernel fitted to the processor's rate (48,000); the LOADED b above stays the unfitted file (stored at 44,100), as loadConvolverIr leaves it.
        val bFit = ir("B", 4_096, 44_100, 48_000, 4_096)
        val prepared = proc.prepareFlip(bFit)!!
        assertTrue(proc.commitFlip(prepared))
        val after = m.buildLiveConvolverDynamicState()
        assertEquals("B", after.loadedIrName)
        assertEquals(44_100, after.loadedIrSourceSampleRateHz)
        assertEquals(48_000, after.activeIrSampleRateHz)
        assertEquals(4_096, after.activeIrTaps)
        assertEquals(4_096, after.activeIrFileFrames)

        field("activeConvolverProcessor").set(m, null)
        val none = m.buildLiveConvolverDynamicState()
        assertFalse(none.masterEnabled)
        assertEquals("B", none.loadedIrName)
        assertNull(none.activeIrPartitions)
        proc.destroy()
    }
}
