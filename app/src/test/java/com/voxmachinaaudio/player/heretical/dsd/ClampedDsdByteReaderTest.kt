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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-B ("Decimator path now"): the floor(S/8) CLAMP adapter ([ClampedDsdByteReader], [clampedAtDeclaredSamples]) on the plain JVM.
 * The adapter ends every channel of the reader it wraps at the container's declared sample count, so a DSF's 0x00 block padding (full-scale negative DC to the decimator)
 * never reaches a decimator. The scripted reader below returns music bytes up to its `musicBytes`, then `0x00` pad bytes up to `fileBytes`, in short reads on command, and lays each
 * read out at the PLANAR STRIDE of the returned count (the [DsdByteReader] contract). No native library is loaded; no peer code is used (L7).
 *
 * MIRROR: `heretical/dsd/ClampedDsdByteReaderTest.kt` is the same file with the package line changed (I8; the heretical clamp is a byte-identical twin).
 * Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
class ClampedDsdByteReaderTest {

    /** Planar scripted reader. Byte `i` of channel `c` is a music byte for `i < musicBytes` and 0x00 padding for `musicBytes <= i < fileBytes`. */
    private class PaddedReader(
        override val channelCount: Int,
        private val fileBytes: Int,
        private val musicBytes: Int,
        script: List<Int> = emptyList(),
        private val starveCalls: Set<Int> = emptySet(),
    ) : DsdByteReader {
        private val caps = ArrayDeque(script)
        var pos = 0
            private set
        var calls = 0
            private set
        val asked = ArrayList<Int>()
        val seeks = ArrayList<Long>()
        var closeCount = 0
            private set
        var cancelCount = 0
            private set
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val dsdRateHz: Long get() = DsdRate.DSD64.bitRateHz
        override val isSeekable = true
        override val isExhausted: Boolean get() = pos >= fileBytes

        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            calls++
            asked.add(bytesPerChannel)
            if (calls in starveCalls) return 0   // a buffering reader starving: 0 with isExhausted still false
            val cap = if (caps.isNotEmpty()) caps.removeFirst() else Int.MAX_VALUE
            val n = minOf(bytesPerChannel, cap, fileBytes - pos)
            for (c in 0 until channelCount) for (i in 0 until n) output[c * n + i] = byteAt(c, pos + i, musicBytes)
            pos += n
            return n
        }

        override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
            seeks.add(dsdByteOffsetPerChannel)
            val aligned = dsdByteOffsetPerChannel - dsdByteOffsetPerChannel % 8
            pos = aligned.toInt().coerceIn(0, fileBytes)
            return aligned
        }

        override fun close() { closeCount++ }
        override fun cancel() { cancelCount++ }

        companion object {
            /** A music byte is never 0x00 (it is `1 + ...`), so a pad byte is told apart from music by value. */
            fun byteAt(channel: Int, index: Int, musicBytes: Int): Byte =
                if (index < musicBytes) (1 + (index * 7 + channel * 31) % 250).toByte() else 0x00
        }
    }

    /** Reads everything through `reader` in `request`-byte asks; asserts the planar stride at EVERY read; returns the bytes per channel delivered, per channel. */
    private fun drain(reader: DsdByteReader, request: Int, musicBytes: Int, fileBytes: Int): List<ByteArray> {
        val ch = reader.channelCount
        val out = List(ch) { java.io.ByteArrayOutputStream() }
        val buf = ByteArray(request * ch)
        var pos = 0
        var guard = 0
        while (guard++ < 100_000) {
            val n = reader.readBytes(buf, request)
            if (n == 0) break
            assertTrue("a read of $n exceeds the ask $request", n in 1..request)
            for (c in 0 until ch) {
                for (i in 0 until n) assertEquals("planar stride: ch $c byte ${pos + i} of a read of $n", PaddedReader.byteAt(c, pos + i, musicBytes), buf[c * n + i])
                out[c].write(buf, c * n, n)
            }
            pos += n
        }
        assertTrue("the drain never ended", guard < 100_000)
        assertTrue(pos <= fileBytes)
        return out.map { it.toByteArray() }
    }

    // TA1: a 3-channel DSF-like file of 10_000 bytes per channel whose declared sample count is S = 8 * 9_000 + 5 (music = 9_000 bytes, the rest 0x00 pad) is wrapped by clampedAtDeclaredSamples and read in
    //      1_000, 4_096 and 1-byte asks over reads the inner caps at 7, 4_096, 1 and 333; asserts for each ask size that EXACTLY floor(S/8) = 9_000 bytes per channel are delivered (the 5 stray bits give no
    //      ninth-thousand-and-first byte), every delivered byte of every channel is the music (no 0x00 pad byte), the planar stride equals the returned count on every read (channel c begins at c * n, the
    //      bytes compared against the generator), the inner was never asked for more than the bytes left to the limit, and a read after the limit answers 0 with isExhausted true.
    // TA2: the last fraction of a second of a DSF track is its music and not the container's block padding; a listener does not hear the thump of full-scale negative DC at the end of every DSF track, and the
    //      loudness measurement does not count that DC in a track's peak.
    // TA3: the Regent's ruling "Decimator path now" (each decimator stream is clamped at floor(S/8) bytes per channel); contract 11.10 item 1; the DsdByteReader planar-stride contract (G2-A); L3 (no content cut: the
    //      music is delivered whole).
    @Test
    fun `the clamp ends every channel at floor of S over 8 bytes and the planar stride holds at every read`() {
        val music = 9_000
        val file = 10_000
        val s = music * 8L + 5L
        for (request in listOf(1_000, 4_096, 1)) {
            val inner = PaddedReader(3, file, music, script = listOf(7, 4_096, 1, 333))
            val clamped = clampedAtDeclaredSamples(inner, s)
            val delivered = drain(clamped, request, music, file)
            for ((c, bytes) in delivered.withIndex()) {
                assertEquals("request $request ch $c: floor(S/8) bytes", music, bytes.size)
                assertFalse("request $request ch $c: a pad byte (0x00) was delivered", bytes.any { it == 0.toByte() })
            }
            assertTrue("request $request: the inner was asked for more than the bytes left to the limit", inner.asked.all { it <= request })
            assertEquals("request $request: a read after the limit answers 0", 0, clamped.readBytes(ByteArray(request * 3), request))
            assertTrue("request $request: exhausted at the limit", clamped.isExhausted)
            assertFalse("request $request: the inner was NOT drained (the pad stays unread)", inner.isExhausted)
        }
    }

    // TA1: the inner is asked for exactly the bytes left at the end: with a limit of 9_000 and 4_096-byte asks the asks are 4_096, 4_096 and 808 (never 4_096 on the last read), so a reader that cannot return less than
    //      it is asked, or one that lays a short read out at the requested stride, is handed the right count; asserts the asks.
    // TA2: a short last read is laid out whole (every channel begins at its own n), so the right channel's music reaches the right speaker at the very end of a track.
    // TA3: the DsdByteReader stride contract (G2-A: stride = the returned count) kept by the clamp (it asks for less, it does not truncate a returned buffer); contract 11.10 item 5.
    @Test
    fun `the clamp asks the inner for at most the bytes left`() {
        val inner = PaddedReader(2, 10_000, 9_000)
        val clamped = clampedAtDeclaredSamples(inner, 9_000L * 8)
        drain(clamped, 4_096, 9_000, 10_000)
        assertEquals(listOf(4_096, 4_096, 808), inner.asked)
    }

    // TA1: where the container's declared count is exact (a DFF of whole channels, a DST of whole frames, a WavPack of known length) the file ends AT the limit: wrapping changes no byte and no count: the bytes delivered
    //      through the clamp equal the bytes delivered by the bare reader, for the same short-read script; the inner's own end of stream (a 0 with isExhausted true) is passed through, and the clamp reports exhausted;
    //      and a declared count of zero or less ("length unknown") returns the SAME reader instance (assertSame), not a zero-byte reader.
    // TA2: a DFF, DST or WavPack-DSD track is untouched by the adapter: no byte lost, no byte added, and a track of unknown length is not cut to nothing.
    // TA3: contract 11.10 item 1 ("where the container is exact it is a no-op"); the clampedAtDeclaredSamples KDoc ("a declared count of zero or less is length unknown"); L3.
    @Test
    fun `where the declared count is exact the clamp is a no-op and an unknown length is the same reader`() {
        val bare = drain(PaddedReader(2, 5_000, 5_000, script = listOf(3, 4_096, 2)), 4_096, 5_000, 5_000)
        val inner = PaddedReader(2, 5_000, 5_000, script = listOf(3, 4_096, 2))
        val clamped = clampedAtDeclaredSamples(inner, 5_000L * 8)
        val through = drain(clamped, 4_096, 5_000, 5_000)
        for (c in 0..1) assertEquals(bare[c].toList(), through[c].toList())
        assertTrue(clamped.isExhausted)
        assertTrue("the inner ended on its own", inner.isExhausted)

        val unknown = PaddedReader(2, 100, 100)
        assertSame(unknown, clampedAtDeclaredSamples(unknown, 0L))
        assertSame(unknown, clampedAtDeclaredSamples(unknown, -1L))
        val sixBits = PaddedReader(2, 100, 100)
        val tiny = clampedAtDeclaredSamples(sixBits, 7L)   // floor(7/8) = 0 bytes: a declared stream of no whole byte
        assertEquals("a declared count under one byte yields no byte", 0, tiny.readBytes(ByteArray(8), 4))
    }

    // TA1: the 0-only-at-EOF precondition of DsdToPcmSource is preserved: an inner that STARVES (answers 0 on its 2nd and 3rd calls while isExhausted is false) is passed through untouched: the clamp answers 0 with
    //      isExhausted FALSE (it must not claim the stream ended, or the decimator would flush mid-track), the next call resumes the music, and 0 with isExhausted true appears only at the limit.
    // TA2: a stall in a slow reader never ends a DSD track early and never inserts the filter's flush into the middle of the music.
    // TA3: the DsdToPcmSource PRECONDITION ("fed only by readers that return 0 SOLELY at end of stream"; the Errant's G2-A P2 "enforced only by documentation") and the clamp's contract ("0 only when inner returned 0 or the clamp is reached");
    //      contract 11.10 item 4 / the HOLD rule rest on it.
    @Test
    fun `an inner starvation passes through as zero with the clamp not exhausted`() {
        val inner = PaddedReader(1, 400, 400, starveCalls = setOf(2, 3))
        val clamped = clampedAtDeclaredSamples(inner, 300L * 8)
        val buf = ByteArray(100)
        assertEquals(100, clamped.readBytes(buf, 100))
        assertEquals("the starved call answers 0", 0, clamped.readBytes(buf, 100))
        assertFalse("a starvation is not the end", clamped.isExhausted)
        assertEquals(0, clamped.readBytes(buf, 100))
        assertFalse(clamped.isExhausted)
        assertEquals(100, clamped.readBytes(buf, 100))
        assertEquals(100, clamped.readBytes(buf, 100))
        assertTrue("the limit (300) is reached: exhausted", clamped.isExhausted)
        assertEquals(0, clamped.readBytes(buf, 100))
    }

    // TA1: after reading 8_000 bytes, seekTo(1_000) forwards to the inner (recorded) and the clamp re-bases on the position the inner REPORTS (the inner snaps 1_003 down to 1_000): asserts the bytes then delivered are
    //      exactly the limit minus the aligned position (9_000 - 1_000 = 8_000), not the limit minus 8_000 (a stale count) nor the limit (an unrebased one), and that close() and cancel() each forward once.
    // TA2: seeking back in a DSF track and playing to the end still plays its music to the last byte and still stops before the pad: a seek neither shortens the track nor lets the pad through.
    // TA3: the clamp's seekTo KDoc ("forwards and re-bases the byte count on the position the source reports"); I5 (b) seek; L3.
    @Test
    fun `a seek re-bases the count on the aligned position and close and cancel forward`() {
        val inner = PaddedReader(2, 10_000, 9_000)
        val clamped = clampedAtDeclaredSamples(inner, 9_000L * 8)
        val buf = ByteArray(2 * 4_096)
        var read = 0
        while (read < 8_000) read += clamped.readBytes(buf, minOf(4_096, 8_000 - read))
        assertEquals(1_000L, clamped.seekTo(1_003L))
        assertEquals(listOf(1_003L), inner.seeks)
        var after = 0
        while (true) { val n = clamped.readBytes(buf, 4_096); if (n == 0) break; after += n }
        assertEquals(8_000, after)
        clamped.cancel()
        clamped.close()
        assertEquals(1, inner.cancelCount)
        assertEquals(1, inner.closeCount)
    }

    // TA1: constructing the adapter with a negative limit throws IllegalArgumentException (the init guard); a limit of zero constructed directly yields a reader that answers 0 at once and reports exhausted.
    // TA2: a malformed declared count is refused loudly in development rather than silently cutting a track to nothing.
    // TA3: the ClampedDsdByteReader init guard; the factory function's named treatment of "unknown" so no zero limit arises from a missing count.
    @Test
    fun `a negative limit is refused and a zero limit reads nothing`() {
        try {
            ClampedDsdByteReader(PaddedReader(1, 10, 10), -1L)
            org.junit.Assert.fail("a negative limit must throw")
        } catch (_: IllegalArgumentException) { }
        val zero = ClampedDsdByteReader(PaddedReader(1, 10, 10), 0L)
        assertEquals(0, zero.readBytes(ByteArray(4), 4))
        assertTrue(zero.isExhausted)
    }
}
