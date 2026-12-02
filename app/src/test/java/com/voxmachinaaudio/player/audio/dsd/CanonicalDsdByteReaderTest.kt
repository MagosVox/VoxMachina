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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.audio.transform.ChannelLayout
import com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderCause
import com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderRefusedException
import com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolution
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.transform.canonicalDsdReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-B ("Rebind, stay seamless"): the BYTE CANONICALISER ([CanonicalDsdByteReader], [canonicalDsdReader]) on the plain JVM. A track's bit order and its DSDIFF declared channel order are not
 * gapless-join format keys; the adapter applies both to the bytes before the one decimator, which then continues across a join. The ruling requires an equivalence test against the old
 * way (decimate, then permute the PCM channels: the former engine `DsdiffChannelReorderPcmSource`, now the test-local [PcmPermuteOracle]): the decimator is independent per channel, so permuting the input planes and permuting the output channels are the same thing.
 *
 * The decimator below is a deterministic FAKE whose output for channel `c` depends only on channel `c`'s own bytes (a two-byte-frame IIR over the byte values), so the equivalence is exact in floats and a
 * wrong plane, a wrong bit order or a cross-channel leak changes it. No native library is loaded; no peer code is used (L7).
 *
 * THE ORACLE IS TEST-LOCAL ([PcmPermuteOracle]). The engine's PCM-domain `DsdiffChannelReorderPcmSource` wrapper had no production caller once the join-capable lane took the byte adapter, and was cut (G2-B cure,
 * "Keep, cut dead code"). The oracle restates its one semantic - `out[permutation[fileChannel]] = in[fileChannel]` per frame (the resolver contract, `permutation[file] == canonical`) - independently of
 * [CanonicalDsdByteReader], which realises the inverse mapping on byte planes; the equivalence the Regent required therefore still compares two separately written permutations.
 * Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
class CanonicalDsdByteReaderTest {

    /** Planar scripted reader of file planes; `lsbFirst` only labels the stream (the bytes are whatever the generator says). */
    private class FileReader(
        override val channelCount: Int,
        private val totalBytesPerChannel: Int,
        script: List<Int> = emptyList(),
        override val dsdRate: DsdRate? = DsdRate.DSD128,
    ) : DsdByteReader {
        private val caps = ArrayDeque(script)
        var pos = 0
            private set
        var closeCount = 0
            private set
        var cancelCount = 0
            private set
        val seeks = ArrayList<Long>()
        override val dsdRateHz: Long get() = (dsdRate ?: DsdRate.DSD128).bitRateHz
        override val isSeekable = true
        override val isExhausted: Boolean get() = pos >= totalBytesPerChannel

        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            val cap = if (caps.isNotEmpty()) caps.removeFirst() else Int.MAX_VALUE
            val n = minOf(bytesPerChannel, cap, totalBytesPerChannel - pos)
            for (c in 0 until channelCount) for (i in 0 until n) output[c * n + i] = byteAt(c, pos + i)
            pos += n
            return n
        }

        override fun seekTo(dsdByteOffsetPerChannel: Long): Long { seeks.add(dsdByteOffsetPerChannel); return dsdByteOffsetPerChannel }
        override fun close() { closeCount++ }
        override fun cancel() { cancelCount++ }

        companion object {
            fun byteAt(channel: Int, index: Int): Byte = ((index * 37 + channel * 101 + 11) xor (index shr 3)).toByte()
        }
    }

    /**
     * A per-channel-independent fake: frame `f` of channel `c` is `acc_c = acc_c * 0.5 + sum of the frame's bytes`. Bytes per frame is [bytesPerFrame] (2 at DSD128 -> 352.8 kHz); a partial frame carries.
     * No trim, no tail: the equivalence under test is the planes, not the flush.
     */
    private class PerChannelFake(private val channels: Int, override val bytesPerFrame: Int) : DsdDecimator {
        override val leadingTrimFrames: Int = 0
        private val pending = List(channels) { ArrayList<Int>() }
        private val acc = FloatArray(channels)
        var closeCount = 0
            private set

        override fun framesFor(dsdBytes: Int): Int = (pending[0].size + dsdBytes / channels) / bytesPerFrame

        override fun process(dsdData: ByteArray, dsdBytes: Int, pcmOut: FloatArray, maxOutputFrames: Int): Int {
            val per = dsdBytes / channels
            for (c in 0 until channels) for (i in 0 until per) pending[c].add(dsdData[c * per + i].toInt() and 0xFF)
            val frames = pending[0].size / bytesPerFrame
            for (f in 0 until frames) for (c in 0 until channels) {
                var sum = 0
                for (b in 0 until bytesPerFrame) sum += pending[c][f * bytesPerFrame + b]
                acc[c] = acc[c] * 0.5f + sum
                pcmOut[f * channels + c] = acc[c]
            }
            for (c in 0 until channels) pending[c].subList(0, frames * bytesPerFrame).clear()
            return frames
        }

        override fun flush(pcmOut: FloatArray, maxOutputFrames: Int): Int = 0
        override fun reset() { pending.forEach { it.clear() }; acc.fill(0f) }
        override fun close() { closeCount++ }
    }

    /**
     * The OLD way, restated in the test: decimate first, then permute the interleaved PCM channels of every frame, `out[permutation[file]] = in[file]`. The identity permutation passes through.
     * Deliberately NOT derived from [CanonicalDsdByteReader]'s inverse table: it is the resolver contract read forward.
     */
    private class PcmPermuteOracle(private val upstream: PcmFloatSource, private val permutation: IntArray) : PcmFloatSource {
        private var scratch = FloatArray(0)
        override val sampleRateHz: Int get() = upstream.sampleRateHz
        override val channelCount: Int get() = upstream.channelCount
        override val sourceBitDepth: Int get() = upstream.sourceBitDepth
        override val isExhausted: Boolean get() = upstream.isExhausted
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val ch = channelCount
            if (scratch.size < requestedFrames * ch) scratch = FloatArray(requestedFrames * ch)
            val n = upstream.readInterleaved(scratch, requestedFrames)
            for (f in 0 until n) for (file in 0 until ch) target[f * ch + permutation[file]] = scratch[f * ch + file]
            return n
        }
        override fun close() = upstream.close()
    }

    private fun readAll(source: PcmFloatSource, channels: Int, request: Int): FloatArray {
        val out = ArrayList<Float>()
        val buf = FloatArray(request * channels)
        var guard = 0
        while (guard++ < 100_000) {
            val n = source.readInterleaved(buf, request)
            for (i in 0 until n * channels) out.add(buf[i])
            if (source.isExhausted) break
        }
        assertTrue(guard < 100_000)
        return out.toFloatArray()
    }

    private fun layoutFor(channels: Int) = if (channels == 6) ChannelLayout.FIVE_POINT_ONE else ChannelLayout.STEREO

    // TA1: all 256 byte values in each of 3 channels, read through CanonicalDsdByteReader(reverseBits = true, no permutation) in reads of 1, 7 and 256 bytes per channel; asserts every delivered byte equals
    //      DsdBitUtils.BIT_REVERSE (the table DsdToPcmSource's old in-source reversal used), computed independently by a bit loop, and that the planar stride is the RETURNED count on every read. With reverseBits = false
    //      and no permutation canonicalDsdReader returns the SAME instance (MSB-first needs nothing).
    // TA2: a DSF (LSB-first) track reaches the decimator as the same bits a DFF would, whichever container it came from; a track played with its bits in the wrong order is heard as noise.
    // TA3: the Regent's ruling "Rebind, stay seamless" (bit order is not a format key; the adapter reverses before the decimator); the equivalence required against the old LUT; contract 11.10 item 6.
    @Test
    fun `bit reversal equals the old table byte for byte and an MSB-first track is passed through as the same reader`() {
        for (request in listOf(1, 7, 256)) {
            val inner = FileReader(3, 256)
            val adapter = CanonicalDsdByteReader(inner, reverseBits = true, permutation = null)
            val ref = FileReader(3, 256)
            val buf = ByteArray(request * 3)
            val rbuf = ByteArray(request * 3)
            var total = 0
            while (true) {
                val n = adapter.readBytes(buf, request)
                val rn = ref.readBytes(rbuf, request)
                assertEquals("request $request: the adapter returns the inner's count", rn, n)
                if (n == 0) break
                for (c in 0 until 3) for (i in 0 until n) {
                    val raw = rbuf[c * n + i].toInt() and 0xFF
                    var expected = 0
                    for (bit in 0 until 8) if (raw and (1 shl bit) != 0) expected = expected or (0x80 shr bit)
                    assertEquals("request $request ch $c byte ${total + i}", expected.toByte(), buf[c * n + i])
                    assertEquals(DsdBitUtils.BIT_REVERSE[raw], buf[c * n + i])
                }
                total += n
            }
            assertEquals(256, total)
        }
        val plain = FileReader(2, 10)
        assertSame(plain, canonicalDsdReader(plain, DsdBitOrder.MSB_FIRST, null))
        assertTrue(canonicalDsdReader(plain, DsdBitOrder.LSB_FIRST, null) is CanonicalDsdByteReader)
        val identity = DsdiffChannelOrderResolution.Resolved(ChannelLayout.STEREO, listOf(0, 1))
        val viaIdentity = canonicalDsdReader(FileReader(2, 10), DsdBitOrder.MSB_FIRST, identity)
        val direct = FileReader(2, 10)
        val a = ByteArray(20)
        val b = ByteArray(20)
        assertEquals(10, viaIdentity.readBytes(a, 10))
        assertEquals(10, direct.readBytes(b, 10))
        assertArrayEquals("an identity order with an MSB-first track changes no byte", b, a)
    }

    // TA1: for stereo (swap) and 5.1 (permutation {0,1,4,5,2,3}, declared file order -> canonical), for LSB-first and MSB-first tracks and for 2-, 5-byte and unscripted short reads, builds (A) the NEW path: file planes ->
    //      canonicalDsdReader -> DsdToPcmSource built MSB-first with the per-channel fake decimator, and (B) the OLD path: the same file planes -> DsdToPcmSource built with the track's own bit order ->
    //      PcmPermuteOracle(permutation); asserts the two interleaved float streams are EQUAL, sample for sample, and not empty. POSITIVE CONTROL: skipping the plane permute (or the bit reversal on
    //      the LSB-first track) in path A changes the stream.
    // TA2: an LSB-first DSF followed by an MSB-first DFF with a declared channel order plays each channel on its own speaker through the one continued decimator, exactly as it did when each track had a decimator of its
    //      own and the PCM channels were permuted afterwards: the rebind costs no channel and no bit.
    // TA3: the Regent's ruling "Rebind, stay seamless" ("It needs an equivalence test against the existing DsdiffChannelReorderPcmSource" - now the test-local oracle of its semantics); the Witnessed Channel Order rite's permutation semantics
    //      (permutation[file channel] == canonical channel); contract 11.10 items 1 and 6.
    @Test
    fun `adapter permute then decimate equals decimate then the PCM permute oracle for both bit orders`() {
        data class Case(val channels: Int, val permutation: List<Int>)
        val cases = listOf(Case(2, listOf(1, 0)), Case(6, listOf(0, 1, 4, 5, 2, 3)), Case(6, listOf(2, 3, 0, 1, 5, 4)))
        for (case in cases) for (bitOrder in DsdBitOrder.values()) for (script in listOf(emptyList(), List(2_000) { 2 }, List(2_000) { 5 })) {
            val label = "${case.channels}ch ${case.permutation} $bitOrder script=${script.firstOrNull()}"
            val bytes = 1_001   // not a multiple of the 2-byte frame: the partial frame is carried, and the same on both paths
            val resolution = DsdiffChannelOrderResolution.Resolved(layoutFor(case.channels), case.permutation)

            val newPath = DsdToPcmSource(
                canonicalDsdReader(FileReader(case.channels, bytes, script), bitOrder, resolution),
                DsdBitOrder.MSB_FIRST, 352_800,
            ) { _, _, ch -> PerChannelFake(ch, 2) }
            val oldPath = PcmPermuteOracle(
                DsdToPcmSource(FileReader(case.channels, bytes, script), bitOrder, 352_800) { _, _, ch -> PerChannelFake(ch, 2) },
                case.permutation.toIntArray(),
            )
            val a = readAll(newPath, case.channels, 33)
            val b = readAll(oldPath, case.channels, 33)
            assertTrue("$label: empty", a.isNotEmpty())
            assertArrayEquals("$label: new path differs from decimate-then-permute", b, a, 0f)

            val noPermute = DsdToPcmSource(
                canonicalDsdReader(FileReader(case.channels, bytes, script), bitOrder, null),
                DsdBitOrder.MSB_FIRST, 352_800,
            ) { _, _, ch -> PerChannelFake(ch, 2) }
            assertTrue("$label: POSITIVE CONTROL: skipping the plane permute must change the stream", !readAll(noPermute, case.channels, 33).contentEquals(b))
            if (bitOrder == DsdBitOrder.LSB_FIRST) {
                val noReverse = DsdToPcmSource(
                    canonicalDsdReader(FileReader(case.channels, bytes, script), DsdBitOrder.MSB_FIRST, resolution),
                    DsdBitOrder.MSB_FIRST, 352_800,
                ) { _, _, ch -> PerChannelFake(ch, 2) }
                assertTrue("$label: POSITIVE CONTROL: skipping the bit reversal must change the stream", !readAll(noReverse, case.channels, 33).contentEquals(b))
            }
        }
    }

    // TA1: a Refused resolution makes canonicalDsdReader throw DsdiffChannelOrderRefusedException WITHOUT closing the upstream (the caller owns it and closes it on the refusal, as the PCM wrapper's call site does);
    //      a permutation whose length is not the reader's channel count throws IllegalArgumentException; a list that repeats a canonical index (not a permutation) throws IllegalArgumentException; seek, close and
    //      cancel forward to the inner exactly once and the seek value is passed through untouched; the adapter reports the inner's channel count, rate, seekability and exhaustion.
    // TA2: a file whose declared channel order the engine cannot name is refused whole (never played with guessed speakers), and the adapter neither swallows a seek nor leaks the byte source.
    // TA3: the Witnessed Channel Order rite's refusal rule ("the Engine refuses the file rather than fold a guessed order"); the CanonicalDsdByteReader KDoc (contract kept; permutation validated); contract 11.10 item 6.
    @Test
    fun `a refused order throws without closing, a bad permutation is rejected and seek close and cancel forward`() {
        val upstream = FileReader(6, 50)
        try {
            canonicalDsdReader(upstream, DsdBitOrder.LSB_FIRST, DsdiffChannelOrderResolution.Refused(DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL))
            fail("a refused order must throw")
        } catch (_: DsdiffChannelOrderRefusedException) { }
        assertEquals("the caller owns the upstream and closes it", 0, upstream.closeCount)

        try { CanonicalDsdByteReader(FileReader(6, 50), false, intArrayOf(1, 0)); fail("a short permutation must throw") } catch (_: IllegalArgumentException) { }
        try { CanonicalDsdByteReader(FileReader(2, 50), false, intArrayOf(1, 1)); fail("a repeated index must throw") } catch (_: IllegalArgumentException) { }
        try { CanonicalDsdByteReader(FileReader(2, 50), false, intArrayOf(0, 2)); fail("an out-of-range index must throw") } catch (_: IllegalArgumentException) { }

        val inner = FileReader(2, 50)
        val adapter = CanonicalDsdByteReader(inner, true, intArrayOf(1, 0))
        assertEquals(2, adapter.channelCount)
        assertEquals(inner.dsdRateHz, adapter.dsdRateHz)
        assertTrue(adapter.isSeekable)
        assertEquals(1234L, adapter.seekTo(1234L))
        assertEquals(listOf(1234L), inner.seeks)
        adapter.cancel(); adapter.close()
        assertEquals(1, inner.cancelCount)
        assertEquals(1, inner.closeCount)
        assertEquals(false, adapter.isExhausted)
        val buf = ByteArray(200)
        while (adapter.readBytes(buf, 100) > 0) { /* drain */ }
        assertTrue(adapter.isExhausted)
    }
}
