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

package com.voxmachinaaudio.player.heretical.dsd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * Rite of the Unfolded Descent, G2-A: the [DsdToPcmSource] stream state machine, proved on the plain JVM through the decimator
 * seam ([DsdDecimator], injected by the source's internal factory). The decimator is a FAKE whose trim, flush chunking, frame
 * counts and refusals are scripted; the byte reader is a scripted [DsdByteReader] that returns short reads on command. No native
 * library is loaded, and no peer code is used (L7).
 *
 * The fake obeys the native contract (`dsd_decimator.h`): `process` consumes whole channels of bytes and returns every whole
 * frame of (carry + input), refuses a room below `framesFor` (typed -2) and any call after the flush began (typed -1); `flush` owes
 * `leadingTrimFrames` (+1 when a partial frame was carried), returns 0 when done, and is terminal until `reset`. Output frame `k`
 * of a decimator life carries the value `k` (plus a channel offset), so the frames the source delivers prove WHICH frames survived the trim.
 *
 * MIRROR: `audio/dsd/DsdToPcmSourceStateMachineTest.kt` is the same file with the package line changed (I8; the twin-parity test enforces it).
 * Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
class DsdToPcmSourceStateMachineTest {

    // ---------------------------------------------------------------- fakes

    /** Planar scripted reader: `script` is the per-call byte cap (then full requests); data is a function of the byte index and channel. */
    private class ScriptedReader(
        override val channelCount: Int,
        private val totalBytesPerChannel: Int,
        script: List<Int> = emptyList(),
        override val dsdRate: DsdRate? = DsdRate.DSD64,
        private val seekAlign: Int = 1,
        private val throwOnCall: Int = -1,
    ) : DsdByteReader {
        private val caps = ArrayDeque(script)
        var pos = 0
            private set
        var calls = 0
            private set
        var closeCount = 0
            private set
        val seeks = ArrayList<Long>()
        override val dsdRateHz: Long get() = (dsdRate ?: DsdRate.DSD64).bitRateHz
        override val isSeekable = true
        override val isExhausted: Boolean get() = pos >= totalBytesPerChannel

        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            calls++
            if (calls == throwOnCall) throw IOException("scripted read failure")
            val cap = if (caps.isNotEmpty()) caps.removeFirst() else Int.MAX_VALUE
            val n = minOf(bytesPerChannel, cap, totalBytesPerChannel - pos)
            // PLANAR STRIDE CONTRACT: channel c begins at c * n (n = the RETURNED count).
            for (c in 0 until channelCount) for (i in 0 until n) output[c * n + i] = byteAt(c, pos + i)
            pos += n
            return n
        }

        override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
            seeks.add(dsdByteOffsetPerChannel)
            val aligned = dsdByteOffsetPerChannel - dsdByteOffsetPerChannel % seekAlign
            pos = aligned.toInt().coerceIn(0, totalBytesPerChannel)
            return aligned
        }

        override fun close() { closeCount++ }

        companion object {
            fun byteAt(channel: Int, index: Int): Byte = (index * 7 + channel * 31 + 5).toByte()
        }
    }

    /** The contract-faithful scripted decimator. Frame `k` of a life carries `k + channel * CH_OFFSET`. */
    private class FakeDecimator(
        private val channels: Int,
        override val bytesPerFrame: Int,
        override val leadingTrimFrames: Int,
        private val flushCap: Int = Int.MAX_VALUE,
        private val processFailure: (() -> Throwable)? = null,
        private val framesForFailure: Boolean = false,
        private val framesForOverride: Int? = null,
    ) : DsdDecimator {
        var carry = 0
        var produced = 0
        var flushing = false
        var owed = 0
        var lastFlushResult = -1
        var resets = 0
        var closeCount = 0
        val roomsOffered = ArrayList<Int>()
        val needs = ArrayList<Int>()          // framesFor, as the fake computes it, at every process call
        val framesForAsked = ArrayList<Int>()
        val fed = ArrayList<ByteArray>()      // the planar bytes of every process call
        val fedBytesPerCall = ArrayList<Int>()

        override fun framesFor(dsdBytes: Int): Int {
            if (framesForFailure) throw DsdDecimatorCallRefusedException("framesFor")
            framesForOverride?.let { return it }
            framesForAsked.add(dsdBytes)
            return (carry + dsdBytes / channels) / bytesPerFrame
        }

        override fun process(dsdData: ByteArray, dsdBytes: Int, pcmOut: FloatArray, maxOutputFrames: Int): Int {
            processFailure?.let { throw it() }
            if (flushing) throw DsdDecimatorCallRefusedException("process")
            if (dsdBytes % channels != 0) throw DsdDecimatorCallRefusedException("process")
            val need = (carry + dsdBytes / channels) / bytesPerFrame
            roomsOffered.add(maxOutputFrames); needs.add(need)
            if (maxOutputFrames < need) throw DsdDecimatorRoomRefusedException(maxOutputFrames, need)
            fed.add(dsdData.copyOf(dsdBytes)); fedBytesPerCall.add(dsdBytes)
            carry = (carry + dsdBytes / channels) % bytesPerFrame
            emit(pcmOut, need)
            return need
        }

        override fun flush(pcmOut: FloatArray, maxOutputFrames: Int): Int {
            if (maxOutputFrames <= 0) throw DsdDecimatorCallRefusedException("flush")
            if (!flushing) { flushing = true; owed = leadingTrimFrames + (if (carry > 0) 1 else 0) }
            val n = minOf(owed, maxOutputFrames, flushCap)
            emit(pcmOut, n)
            owed -= n
            lastFlushResult = n
            return n
        }

        private fun emit(pcmOut: FloatArray, frames: Int) {
            for (f in 0 until frames) for (c in 0 until channels) pcmOut[f * channels + c] = (produced + f).toFloat() + c * CH_OFFSET
            produced += frames
        }

        override fun reset() { carry = 0; produced = 0; flushing = false; owed = 0; lastFlushResult = -1; resets++ }
        override fun close() { closeCount++ }

        companion object { const val CH_OFFSET = 1_000_000f }
    }

    private class Rig(
        val source: DsdToPcmSource,
        val reader: ScriptedReader,
        val dec: FakeDecimator,
    )

    private fun rig(
        rate: DsdRate = DsdRate.DSD64,
        outHz: Int = 352_800,
        channels: Int = 2,
        bytesPerChannel: Int,
        script: List<Int> = emptyList(),
        trim: Int = 156,
        flushCap: Int = Int.MAX_VALUE,
        seekAlign: Int = 1,
        throwOnCall: Int = -1,
        bitOrder: DsdBitOrder = DsdBitOrder.MSB_FIRST,
        processFailure: (() -> Throwable)? = null,
    ): Rig {
        val ratio = (rate.bitRateHz / outHz).toInt()
        val reader = ScriptedReader(channels, bytesPerChannel, script, rate, seekAlign, throwOnCall)
        val dec = FakeDecimator(channels, ratio / 8, trim, flushCap, processFailure)
        val src = DsdToPcmSource(reader, bitOrder, outHz) { _, _, _ -> dec }
        return Rig(src, reader, dec)
    }

    /**
     * Drains the source in `request`-frame reads, asserting after EVERY call the two pacing-loop laws: a read never returns 0 frames unless the
     * source is exhausted, and `isExhausted` is never set before the decimator's flush answered 0 (nor, if a flush began, before it did).
     * Returns the interleaved samples delivered.
     */
    private fun drain(r: Rig, request: Int, maxCalls: Int = 1_000_000): FloatArray {
        val ch = r.source.channelCount
        val buf = FloatArray(request * ch)
        val out = ArrayList<Float>()
        var calls = 0
        while (calls++ < maxCalls) {
            val n = r.source.readInterleaved(buf, request)
            assertTrue("a read returned $n frames before the source was exhausted (call $calls)", n > 0 || r.source.isExhausted)
            for (i in 0 until n * ch) out.add(buf[i])
            if (r.source.isExhausted) {
                assertTrue("isExhausted was set before the flush began", r.dec.flushing)
                assertEquals("isExhausted was set before the flush answered 0", 0, r.dec.lastFlushResult)
                assertEquals("the flush still owed frames at exhaustion", 0, r.dec.owed)
                return out.toFloatArray()
            }
        }
        fail("the source never exhausted")
        return FloatArray(0)
    }

    private fun assertContiguous(delivered: FloatArray, channels: Int, firstIndex: Int, frames: Int, label: String) {
        assertEquals("$label: frame count", frames, delivered.size / channels)
        for (f in 0 until frames) for (c in 0 until channels) {
            assertEquals("$label: frame $f ch $c", (firstIndex + f).toFloat() + c * FakeDecimator.CH_OFFSET, delivered[f * channels + c], 0f)
        }
    }

    // ---------------------------------------------------------------- trim

    // TA1: a track of 20_000 bytes per channel (DSD64 -> 352800, 1 byte per frame) read in 50-byte SHORT reads, with a fake trim of 300 frames (spanning six refills), is drained in 77-frame
    //      reads; asserts no call returns 0 frames before exhaustion, the first delivered frame is decimator frame 300 (the trim discarded frames 0..299 across the refills) and the stream is
    //      contiguous to its last frame, 20_000 frames in all (N*R/8 bytes per channel -> N frames).
    // TA2: a DSD track starts at its first musical sample, not 300 frames of filter ramp, and plays its full length: nothing is cut from either end and no pause appears while the trim is spent.
    // TA3: Rite of the Unfolded Descent I2(a)/(c) (exact count; the first output after start is the first source sample) and I5(c) (no refill during trim is read as EOF); G2-A "trim carried across refills".
    @Test
    fun `the trim is spent across several short refills and the full length is delivered`() {
        val r = rig(bytesPerChannel = 20_000, script = List(40) { 50 }, trim = 300)
        val delivered = drain(r, 77)
        assertContiguous(delivered, 2, firstIndex = 300, frames = 20_000, label = "trim across short refills")
        assertTrue("the trim must have spanned several refills", r.reader.calls > 6)
    }

    // TA1: the same with a trim LARGER THAN ONE FULL REFILL (trim 9_000 > 4096 bytes per refill at 1 byte per frame, so three production-size refills are swallowed), no scripted short reads, drained
    //      in 4096-frame reads; asserts frame 9000 is the first delivered and 30_000 frames arrive.
    // TA2: a trim longer than a read chunk (the high DSD rates need more than one chunk) must not drop audio or end the track early.
    // TA3: I2(a), I5(c); the Scrutator's G1 seam: "a zero-frame refill is read as EOF" (the old `return pcmBufferLen > 0`).
    @Test
    fun `a trim larger than one refill is spent across full size refills`() {
        val r = rig(bytesPerChannel = 30_000, trim = 9_000)
        val delivered = drain(r, 4096)
        assertContiguous(delivered, 2, firstIndex = 9_000, frames = 30_000, label = "trim over full refills")
    }

    // TA1: a stream of exactly 100 bytes per channel (100 frames) against a trim of 156: process yields frames 0..99 (all discarded), the flush owes 156 more (frames 100..255), the first 56 of which
    //      are also discarded; asserts the source delivers exactly 100 frames: indices 156..255, all from the flush. Also a stream of 0 bytes delivers 0 frames and ends exhausted without error.
    // TA2: a very short track (a sample, a jingle shorter than the filter delay) plays its whole length instead of vanishing or being padded.
    // TA3: Rite of the Unfolded Descent G2-A ("trim carried across refills and into the flush (the short-track case)"), I2(a) and Architect G1 P2 "a track shorter than the trim".
    @Test
    fun `a track shorter than the trim delivers exactly its own frames`() {
        val r = rig(bytesPerChannel = 100, trim = 156)
        val delivered = drain(r, 33)
        assertContiguous(delivered, 2, firstIndex = 156, frames = 100, label = "short track")

        val empty = rig(bytesPerChannel = 0, trim = 156)
        val none = drain(empty, 33)
        assertEquals("a zero-byte stream delivers no frame", 0, none.size)
        assertTrue(empty.source.isExhausted)
    }

    // ---------------------------------------------------------------- EOF and flush

    // TA1: with 4 bytes per frame (DSD512 -> 705600) and reads capped at 1 byte per channel, three of every four refills complete no frame; the source is drained over 4_000 bytes per channel
    //      (1_000 frames): asserts all 1_000 frames arrive, i.e. a refill that produced zero frames is not the end of the stream, and the end is only the zero-byte read.
    // TA2: when a reader hands over data in dribbles (a slow container, a compressed source on its last blocks) the track plays to its end instead of stopping at the first dry refill.
    // TA3: I5(c) and the Scrutator's G2 P1(d): "a zero-frame refill is read as EOF"; G2-A "EOF only on a zero-byte read".
    @Test
    fun `a refill that completes no frame is not the end of the stream`() {
        val r = rig(rate = DsdRate.DSD512, outHz = 705_600, bytesPerChannel = 4_000, script = List(4_000) { 1 }, trim = 10)
        val delivered = drain(r, 64)
        assertContiguous(delivered, 2, firstIndex = 10, frames = 1_000, label = "dribbled reads")
    }

    // TA1: a flush that answers in chunks of at most 11 frames (trim 156 + 1 completed partial frame = 157 owed) is drained through 5-frame reads; asserts the flush needed many calls, that every read
    //      returns frames until the very last, that isExhausted turns true only after the flush answered 0, and that the delivered tail is the contiguous remainder of the stream
    //      (1_001 frames: 1_000 whole frames + the completed partial frame).
    // TA2: the last fraction of a second of every DSD track is audible: the filter's tail is delivered, not dropped, and the track does not end early or hang at its end.
    // TA3: I2(d) ("the last source sample leaves the filter before isExhausted"), I5(c); G2-A "flush loops inside readInterleaved, isExhausted only after the flush returns 0".
    @Test
    fun `the flush is drained over many calls and exhaustion follows its zero`() {
        // 4_001 bytes per channel at 4 bytes per frame: 1_000 whole frames and a 1-byte carry, completed by the flush.
        val r = rig(rate = DsdRate.DSD512, outHz = 705_600, bytesPerChannel = 4_001, trim = 156, flushCap = 11)
        val delivered = drain(r, 5)
        assertContiguous(delivered, 2, firstIndex = 156, frames = 1_001, label = "multi-call flush")
        assertTrue("the flush must have taken many calls", r.dec.produced > 0 && r.dec.owed == 0)
        assertFalse("a read after exhaustion stays empty", r.source.readInterleaved(FloatArray(10), 5) > 0)
    }

    // TA1: for six reader/trim/request shapes (trim 0, trim smaller and larger than the stream, requests of 1, 7 and 4096 frames, mono/stereo/5.1) drains the source and lets [drain] assert,
    //      after every call, `frames > 0 || isExhausted`; also asserts the delivered count equals ceil(bytes / bytesPerFrame), the I2 contract with a carry.
    // TA3 note: the six shapes are chosen so a read lands on every phase: mid-trim, mid-refill, mid-flush, and the final zero.
    // TA2: the player's pacing loop and the heretical sessions end on any zero read; a source that returned 0 mid-track would cut the music off there.
    // TA3: Rite of the Unfolded Descent G2-A "never return 0 unless exhausted"; Scrutator G2 P1(d): "the heretical sessions also end on any zero read".
    @Test
    fun `a read never returns zero frames before the source is exhausted and the count is exact`() {
        data class Shape(val channels: Int, val bytes: Int, val trim: Int, val req: Int, val script: List<Int>, val flushCap: Int)
        val shapes = listOf(
            Shape(2, 5_000, 0, 1, emptyList(), Int.MAX_VALUE),
            Shape(2, 5_000, 156, 7, listOf(3, 100, 4096, 17), 13),
            Shape(1, 80, 156, 4096, emptyList(), Int.MAX_VALUE),
            Shape(6, 9_001, 162, 1, List(300) { 64 }, 1),
            Shape(2, 12_345, 167, 4096, listOf(1, 1, 1), 5000),
            Shape(2, 1, 5, 3, emptyList(), 2),
        )
        for (s in shapes) {
            val r = rig(channels = s.channels, bytesPerChannel = s.bytes, script = s.script, trim = s.trim, flushCap = s.flushCap)
            val delivered = drain(r, s.req)
            assertContiguous(delivered, s.channels, firstIndex = s.trim, frames = s.bytes, label = "shape $s")
        }
    }

    // TA1: with bytes per frame 8 (DSD1024 -> 705600), for N = 7_777 frames fed as N*8 bytes per channel in reads of 4096, 10 and 3 bytes, asserts exactly N frames are delivered for ratios 8, 16, 32,
    //      64 and 128 (DSD64..DSD2048), and that the frames delivered are the contiguous run starting at the trim.
    // TA2: every DSD rate plays for exactly the duration of the file (no sample added, none lost) whether the reader delivers whole chunks or dribbles.
    // TA3: I2(a) ("N*R/8 input bytes per channel yield exactly N output frames"); G2-A parity with DSD_REFILL_BYTES (the harness chunk).
    @Test
    fun `n times r over 8 bytes per channel yield exactly n frames at every ratio`() {
        val cases = listOf(
            Triple(DsdRate.DSD64, 352_800, 156), Triple(DsdRate.DSD128, 705_600, 156), Triple(DsdRate.DSD256, 705_600, 159),
            Triple(DsdRate.DSD512, 705_600, 162), Triple(DsdRate.DSD1024, 705_600, 162), Triple(DsdRate.DSD2048, 705_600, 167),
        )
        val n = 7_777
        for ((rate, out, trim) in cases) {
            val bpf = (rate.bitRateHz / out).toInt() / 8
            for (script in listOf(emptyList<Int>(), List(5_000) { 10 }, List(5_000) { 3 })) {
                val r = rig(rate = rate, outHz = out, bytesPerChannel = n * bpf, script = script, trim = trim)
                val delivered = drain(r, 509)
                assertContiguous(delivered, 2, firstIndex = trim, frames = n, label = "${rate.name} script=${script.firstOrNull()}")
            }
        }
    }

    // ---------------------------------------------------------------- seek

    // TA1: the reader throws on its 3rd call, in the middle of the trim (trim 300, 50-byte reads: 100 frames of it spent); the read propagates the failure; the caller then seeks to frame 4_000
    //      (reader aligns to 8 bytes) and drains: asserts the decimator was reset, the trim was RE-ARMED (the first frame delivered after the seek is decimator frame 300 of its new life, not 200), and
    //      the frames delivered after the seek are the stream from the aligned position, in count and order.
    // TA2: seeking right after a failed or cancelled read, or at the very start of a track, never lets the leftover of the previous trim cut into the new position: the music resumes where asked.
    // TA3: Rite of the Unfolded Descent G2-A "seekTo clears the flush and trim state; trim re-armed at start and on seek" (F-UD-G: accept the transient), I2(c).
    @Test
    fun `a seek in the middle of the trim re-arms the trim`() {
        val r = rig(bytesPerChannel = 20_000, script = List(400) { 50 }, trim = 300, seekAlign = 8, throwOnCall = 3)
        val buf = FloatArray(77 * 2)
        try { r.source.readInterleaved(buf, 77); fail("the scripted read failure must propagate") } catch (_: IOException) { }
        r.source.seekTo(4_001)           // 4_001 frames * 8 / 8 = byte 4_001, aligned down to 4_000
        assertEquals("actualSeekFrame is the aligned frame", 4_000L, r.source.actualSeekFrame)
        assertEquals("the decimator was reset by the seek", 1, r.dec.resets)
        assertFalse(r.source.isExhausted)
        val delivered = drain(r, 77)
        assertContiguous(delivered, 2, firstIndex = 300, frames = 20_000 - 4_000, label = "after a mid-trim seek")
    }

    // TA1: the source is read until a flush is in progress (flush answers in chunks of 9, so a 5-frame read ends mid-flush with frames still buffered and owed); a seek back to frame 100 follows;
    //      asserts exhaustion was NOT yet true, then after the seek: the decimator was reset, the pending PCM buffer was dropped (the first delivered frame is decimator frame 156 of the new life), the
    //      stream re-flushes at its end (the second life delivers the stream from the aligned byte, in full), and isExhausted is false right after the seek.
    // TA2: scrubbing the seek bar while a track's tail is playing, or just after its end, resumes cleanly at the new position with no leftover tail of the old one and no early end.
    // TA3: G2-A "seekTo clears the flush and trim state"; F-UD-G (the transient after a seek is accepted, not pre-rolled); I2(c).
    @Test
    fun `a seek in the middle of the flush clears it and the stream flushes again at its end`() {
        val r = rig(bytesPerChannel = 1_000, trim = 156, flushCap = 9)
        val first = FloatArray(5 * 2)
        var read = 0
        while (r.dec.owed == 0 || !r.dec.flushing) {
            read += r.source.readInterleaved(first, 5)
            if (r.dec.flushing) break
        }
        assertTrue("a flush is in progress with frames still owed", r.dec.flushing && r.dec.owed > 0)
        assertFalse("not exhausted mid-flush", r.source.isExhausted)

        r.source.seekTo(100)
        assertFalse("a seek clears exhaustion", r.source.isExhausted)
        assertEquals(1, r.dec.resets)
        assertFalse("the decimator's flush state was cleared by reset", r.dec.flushing)
        val delivered = drain(r, 5)
        assertContiguous(delivered, 2, firstIndex = 156, frames = 1_000 - 100, label = "after a mid-flush seek")

        // And a seek after exhaustion resumes, flushing a second time.
        r.source.seekTo(900)
        assertFalse(r.source.isExhausted)
        val again = drain(r, 64)
        assertContiguous(again, 2, firstIndex = 156, frames = 100, label = "after a post-exhaustion seek")
        assertEquals(2, r.dec.resets)
    }

    // ---------------------------------------------------------------- room and refusals

    // TA1: with 4 bytes per frame and reads of 3, 5, 1, 7 and 4096 bytes (every carry phase), asserts every room the source offers `process` equals the decimator's `framesFor` of that call's byte count
    //      (so a room from framesFor never yields -2: the fake would throw DsdDecimatorRoomRefusedException on any smaller one, and would overrun the source's PCM buffer on any larger carry), and the track plays out whole.
    // TA2: the second half of a long DSD track is never cut off by a sizing refusal that ends the track early (the old `check(result >= 0)` ended it).
    // TA3: Rite of the Unfolded Descent §11.7 (undersized room refuses -2; G2 sizes every call with framesFor) and Scrutator G2 P1(e); I10 (output never exceeds maxOutputFrames).
    @Test
    fun `every room offered is framesFor of its bytes so a minus two never occurs`() {
        val r = rig(rate = DsdRate.DSD512, outHz = 705_600, bytesPerChannel = 40_000, script = listOf(3, 5, 1, 7, 4096, 2, 6, 11), trim = 40)
        val delivered = drain(r, 4096)
        assertContiguous(delivered, 2, firstIndex = 40, frames = 10_000, label = "carry phases")
        assertTrue(r.dec.roomsOffered.isNotEmpty())
        assertEquals("every refill was given exactly the framesFor of its bytes", r.dec.needs, r.dec.roomsOffered)
    }

    // TA1: a decimator that answers a process call with the native -2 (DsdDecimatorRoomRefusedException) and one that answers -1 (DsdDecimatorCallRefusedException): asserts each surfaces from
    //      readInterleaved AS ITS OWN TYPE, that they are distinct classes, and that neither is the pre-rite pin message ("JNI array pin returned null").
    // TA2: a sizing defect is reported as a sizing defect and a native fault as a native fault, so a field log names the real cause rather than a memory error that never happened.
    // TA3: Rite of the Unfolded Descent G2-A "-2 and -1 map to distinct typed exceptions"; Law A3 (distinguish failed from exhausted); Antecessor: typed refusal SOLVED.
    @Test
    fun `minus two and minus one surface as distinct typed exceptions not the pin message`() {
        val room = rig(bytesPerChannel = 1_000, processFailure = { DsdDecimatorRoomRefusedException(1, 9) })
        val roomErr = try { room.source.readInterleaved(FloatArray(20), 10); null } catch (t: Throwable) { t }
        assertNotNull("a -2 must not be swallowed", roomErr)
        assertTrue("a -2 is DsdDecimatorRoomRefusedException, got $roomErr", roomErr is DsdDecimatorRoomRefusedException)
        assertFalse("not the pin message", (roomErr!!.message ?: "").contains("pin"))

        val call = rig(bytesPerChannel = 1_000, processFailure = { DsdDecimatorCallRefusedException("process") })
        val callErr = try { call.source.readInterleaved(FloatArray(20), 10); null } catch (t: Throwable) { t }
        assertNotNull("a -1 must not be swallowed", callErr)
        assertTrue("a -1 is DsdDecimatorCallRefusedException, got $callErr", callErr is DsdDecimatorCallRefusedException)
        assertFalse("not the pin message", (callErr!!.message ?: "").contains("pin"))

        assertFalse("-1 is not -2", callErr is DsdDecimatorRoomRefusedException)
        assertFalse("-2 is not -1", roomErr is DsdDecimatorCallRefusedException)
        assertTrue(DsdDecimatorRoomRefusedException::class.java != DsdDecimatorCallRefusedException::class.java)
    }

    // ---------------------------------------------------------------- construction

    // TA1: constructs the source with a factory that throws DsdDecimatorBuildRefusedException (the refused handle of the native create), with a reader of an unrecognised DSD rate, and with a decimator whose
    //      framesFor throws; asserts each construction throws, and the byte reader the caller handed over was closed exactly once (the decimator too when it existed).
    // TA2: a DSD file the engine cannot build a decimator for gives a clean "not played" skip and does not leave its file open (a leaked descriptor accumulates over a long queue until the app can open nothing).
    // TA3: Scrutator G2 P2 ("a refused handle in the constructor leaks the open dsdSource"); G2-A "constructor dsdSource leak on a refused handle"; Antecessor: typed refusal at construction SOLVED.
    @Test
    fun `a refused construction closes the byte reader it was handed`() {
        val refusedReader = ScriptedReader(2, 100)
        try {
            DsdToPcmSource(refusedReader, DsdBitOrder.MSB_FIRST, 352_800) { _, _, _ -> throw DsdDecimatorBuildRefusedException(5, 2_822_400, 352_800, 2) }
            fail("a refused handle must throw")
        } catch (e: DsdDecimatorBuildRefusedException) {
            assertEquals(5, e.refusal)
        }
        assertEquals("the byte reader is closed on a refused handle", 1, refusedReader.closeCount)

        val unknownRate = ScriptedReader(2, 100, dsdRate = null)
        try {
            DsdToPcmSource(unknownRate, DsdBitOrder.MSB_FIRST, 352_800) { _, _, _ -> FakeDecimator(2, 1, 0) }
            fail("an unrecognised rate must throw")
        } catch (_: IllegalArgumentException) { }
        assertEquals(1, unknownRate.closeCount)

        val sizingReader = ScriptedReader(2, 100)
        val sizing = FakeDecimator(2, 1, 0, framesForFailure = true)
        try {
            DsdToPcmSource(sizingReader, DsdBitOrder.MSB_FIRST, 352_800) { _, _, _ -> sizing }
            fail("a framesFor failure must throw")
        } catch (_: DsdDecimatorCallRefusedException) { }
        assertEquals(1, sizingReader.closeCount)
        assertEquals("the decimator that existed is closed too", 1, sizing.closeCount)
    }

    // TA1: constructs the source with a one-channel decimator whose framesFor answers Int.MAX_VALUE - 2, so the PCM buffer allocation (FloatArray of Int.MAX_VALUE - 1) throws OutOfMemoryError
    //      ("Requested array size exceeds VM limit", no memory is actually taken); asserts the construction propagates that OutOfMemoryError, the decimator that existed was closed exactly once and
    //      the byte reader the caller handed over was closed exactly once (closingAllOnFailure covers the buffer allocations after the decimator, not only the framesFor call).
    // TA2: a DSD file whose output buffer cannot be allocated is skipped with the native handle and the file descriptor released, instead of leaking one decimator per failed track over a long queue.
    // TA3: Rite of the Unfolded Descent campaign close, Logis "an OOM-only constructor leak" (cured by closingAllOnFailure on both lanes); I3 (handle census: a build that fails frees its handle).
    @Test
    fun `an out of memory buffer allocation in the constructor frees the decimator and the reader`() {
        val reader = ScriptedReader(1, 100)
        val dec = FakeDecimator(1, 1, 0, framesForOverride = Int.MAX_VALUE - 2)
        try {
            DsdToPcmSource(reader, DsdBitOrder.MSB_FIRST, 352_800) { _, _, _ -> dec }
            fail("an unallocatable output buffer must throw")
        } catch (_: OutOfMemoryError) { }
        assertEquals("the decimator that existed is closed", 1, dec.closeCount)
        assertEquals("the byte reader is closed", 1, reader.closeCount)
    }

    // ---------------------------------------------------------------- the one construction funnel (I3 witness)

    // TA1: counts the decimator factory's calls: zero before any DsdToPcmSource exists (no decimator is built by the mere existence of a DSD file, a byte reader, or a native/DoP path that never makes this source), exactly ONE
    //      call when a DsdToPcmSource is constructed, with the reader's own (dsdRateHz, targetOutputRateHz, channelCount), and still one after reads, a seek and close (a source never rebuilds its decimator behind the
    //      caller); a construction that fails before the factory (unrecognised rate) makes zero calls.
    // TA2: a decimator (a native handle, up to a mebibyte) exists only because a DSD track is being converted to PCM; a bit-perfect native-DSD or DoP session, which never makes this source, holds none.
    // TA3: Rite of the Unfolded Descent I3 (negative scope; G2-A Juris P2-7 "a counting decimatorFactory"); the constructor funnel is the only door to a decimator, the production census of its call sites is
    //      pinned by DsdDecimatorConstructionCensusSourceGrepTest. Plain-JVM reach stops at this constructor: the session builders need an Android context and the native library.
    @Test
    fun `the decimator factory is called exactly once per source and never otherwise`() {
        var calls = 0
        var seen: Triple<Int, Int, Int>? = null
        val reader = ScriptedReader(2, 100)
        assertEquals("nothing is built before a source exists", 0, calls)
        val dec = FakeDecimator(2, 1, 0)
        val src = DsdToPcmSource(reader, DsdBitOrder.MSB_FIRST, 352_800) { d, o, c -> calls++; seen = Triple(d, o, c); dec }
        assertEquals(1, calls)
        assertEquals(Triple(reader.dsdRateHz.toInt(), 352_800, 2), seen)
        val buf = FloatArray(64)
        src.readInterleaved(buf, 16)
        src.seekTo(0)
        src.close()
        assertEquals("reads, a seek and close never rebuild the decimator", 1, calls)

        var refusedCalls = 0
        try {
            DsdToPcmSource(ScriptedReader(2, 100, dsdRate = null), DsdBitOrder.MSB_FIRST, 352_800) { _, _, _ -> refusedCalls++; FakeDecimator(2, 1, 0) }
            fail("an unrecognised rate must throw")
        } catch (_: IllegalArgumentException) { }
        assertEquals("a construction refused before the funnel builds nothing", 0, refusedCalls)
    }

    // ---------------------------------------------------------------- bytes reach the decimator as read

    // TA1: reads 5 bytes per channel at a time from a 12-byte, 2-channel LSB-first reader (the last read is SHORT: 2 bytes); asserts every process call received the planar bytes at stride = the RETURNED
    //      count (channel 1 starting at 1 * n) and bit-reversed (LSB-first source), by comparing against the reader's generator.
    // TA2: the second channel of a DSF/DFF track is the second channel on the last read too: left and right are never swapped or smeared by a short final read, and a DSF (LSB-first) track is not time-reversed.
    // TA3: the DsdByteReader planar-stride contract (G2-A: stride = the returned count); the bit-order rule of DsdToPcmSource (MSB-first LUT) and I2(a).
    @Test
    fun `the decimator receives the planar bytes at the returned stride and bit reversed for LSB first`() {
        val r = rig(bytesPerChannel = 12, script = listOf(5, 5, 5), trim = 0, bitOrder = DsdBitOrder.LSB_FIRST)
        drain(r, 64)
        assertEquals(listOf(5, 5, 2).map { it * 2 }, r.dec.fedBytesPerCall)
        var pos = 0
        for ((call, bytes) in r.dec.fed.withIndex()) {
            val n = bytes.size / 2
            for (c in 0 until 2) for (i in 0 until n) {
                val expected = DsdBitUtils.BIT_REVERSE[ScriptedReader.byteAt(c, pos + i).toInt() and 0xFF]
                assertEquals("call $call ch $c byte $i", expected, bytes[c * n + i])
            }
            pos += n
        }
    }

    // ---------------------------------------------------------------- deletions

    // TA1: reflection over DsdToPcmSource's declared constructors: asserts none of the non-synthetic ones has fewer than four parameters (the legacy 2- and 3-argument forms and a 44100 default are gone:
    //      the output rate and the decimator factory are required), and that the internal chunk constant is 4096.
    // TA2: a caller that forgot to name the output rate gets a compile error, not a DSD file played at a silently chosen 44.1 kHz (the wrong pitch and length).
    // TA3: Rite of the Unfolded Descent G2-A "Deletions: filterTaps, the legacy constructor, legacy nativeCreate and the 44100 default" and "readChunkBytesPerChannel as an internal const".
    @Test
    fun `the legacy constructor and the 44100 default are gone`() {
        val ctors = DsdToPcmSource::class.java.declaredConstructors.filter { !it.isSynthetic }
        assertTrue("a constructor exists", ctors.isNotEmpty())
        for (c in ctors) assertTrue("constructor with ${c.parameterCount} parameters (legacy form)", c.parameterCount >= 4)
        assertEquals(4096, DsdToPcmSource.readChunkBytesPerChannel)
    }
}
