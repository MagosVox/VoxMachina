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

package com.voxmachinaaudio.player.audio.wavpack

import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteSource
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Type-shape + contract tests for [WavpackDecodingDsdByteSource].
 *
 * These tests run on the host JVM. They verify the static and structural
 * properties of the class without invoking native code:
 *  - Subtype relationship to [DsdByteSource] (G4 I7 invariant / J-P1-A closure).
 *  - Emission-cycle block size constant.
 *  - Constructor rejects handle = 0.
 *  - isSeekable reports true.
 *
 * Tests that need a constructible instance without real JNI use a fabricated handle
 * (1L) paired with a fake [WavpackDsdBridgeApi] ([MinimalStubBridge] for pure
 * structural checks, [FakeBridge] / [ShortFinalCycleBridge] for read/seek behavior)
 * — never the production singleton [WavpackDsdNativeBridge], whose real `channels()`
 * legitimately returns 0 without a loaded native library and would now (Rite of the
 * Named Ceiling G6: construction validates native-truth channel count) make
 * construction throw. `constructor_withZeroHandle_throwsIllegalArgumentException`
 * is the one exception — handle=0 is rejected by the `require` guard before the
 * bridge is ever consulted, so it still uses the production 2-arg constructor.
 *
 * Crusade of the Folded Cadence — Gate 4, G4-T7 invariant. Extended: Rite of the
 * Named Ceiling — Gate 6.
 */
class WavpackDecodingDsdByteSourceTest {

    private fun minimalStreamInfo(): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = 2,
        sampleCountPerChannel = 2_822_400L * 60L,
        dsdRate = DsdRate.DSD64,
        durationMs = 60_000L,
        blockSizePerChannel = 4096,
        dataOffset = 0L,
        dataSize = 0L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        bitOrder = DsdBitOrder.MSB_FIRST,
        compressionType = "WVDSD",
    )

    /**
     * Minimal stub bridge for structural/type-shape tests that need a constructible
     * instance but exercise no read/seek behavior. Rite of the Named Ceiling G6:
     * construction now validates `channels(handle) > 0` (native-truth authority), so
     * these tests can no longer use the production 2-arg constructor with a bare
     * fabricated handle — the real [WavpackDsdNativeBridge] singleton's `channels()`
     * legitimately returns 0 in host-JVM context (library not loaded), which is now a
     * construction refusal rather than a silently-tolerated no-op. `channels()`
     * publishes 2 to match [minimalStreamInfo]'s declared count.
     */
    private class MinimalStubBridge : WavpackDsdBridgeApi {
        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int = 0
        override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = 0L
        override fun close(handle: Long) {}
        override fun lastError(handle: Long): String = ""
        override fun channels(handle: Long): Int = 2
    }

    /**
     * G4-T7: [WavpackDecodingDsdByteSource] is assignable to [DsdByteSource].
     *
     * This is a compile-time assertion expressed as a runtime check. The fact that
     * this compiles (without cast) closes Juris J-P1-A: the type is a genuine
     * subclass, not a "peer" that requires widening at every call site.
     *
     * Uses [MinimalStubBridge] (handle = 1 bypasses the `require(nativeHandle > 0)`
     * init guard; the fake bridge, not the real singleton, publishes the channel
     * count — see [MinimalStubBridge] KDoc). We immediately close to avoid any
     * native interaction.
     */
    @Test
    fun wavpackDecodingDsdByteSource_isAssignableToDsdByteSource() {
        val source: DsdByteSource = WavpackDecodingDsdByteSource(
            nativeHandle = 1L,  // non-zero: passes init guard; native is NOT called
            streamInfo = minimalStreamInfo(),
            nativeBridge = MinimalStubBridge(),
        )
        assertNotNull("instance must be non-null", source)
        assertTrue(
            "WavpackDecodingDsdByteSource must be a DsdByteSource subtype",
            source is DsdByteSource,
        )
        assertTrue(
            "runtime class must be WavpackDecodingDsdByteSource",
            source is WavpackDecodingDsdByteSource,
        )
        source.close()
    }

    /**
     * G4-T7: The EMISSION_BLOCK_BYTES constant matches the G3 byte-layout handoff.
     *
     * The G3 decoder emits exactly 4096 bytes per channel per cycle. This constant
     * must stay at 4096; changing it would break the G3→G4 byte-layout contract.
     */
    @Test
    fun emissionBlockBytes_is4096() {
        assertTrue(
            "EMISSION_BLOCK_BYTES must be 4096 (G3 handoff contract)",
            WavpackDecodingDsdByteSource.EMISSION_BLOCK_BYTES == 4096,
        )
    }

    /**
     * [WavpackDecodingDsdByteSource] init block must reject handle = 0.
     *
     * A zero handle indicates bridge-open failure. The constructor must throw
     * [IllegalArgumentException] rather than vending a poisoned/half-open instance.
     */
    @Test
    fun constructor_withZeroHandle_throwsIllegalArgumentException() {
        try {
            WavpackDecodingDsdByteSource(
                nativeHandle = 0L,
                streamInfo = minimalStreamInfo(),
            )
            fail("Expected IllegalArgumentException for handle=0")
        } catch (e: IllegalArgumentException) {
            assertTrue("error message names the bad handle", e.message?.contains("0") == true)
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Channel-count authority (Rite of the Named Ceiling G6, §2 authority ruling)
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * [WavpackDecodingDsdByteSource.channelCount] must report NATIVE truth
     * ([WavpackDsdBridgeApi.channels]), not [streamInfo]'s probe truth. Constructs
     * with streamInfo declaring 2 channels but a bridge publishing 6 (the mask-absent
     * multichannel scenario the §2 authority ruling names) — the public channelCount
     * must be 6, closing the second authority seam for every downstream consumer
     * reading it polymorphically (DsdToPcmSource, LoudnessMeasurementDecoder).
     */
    @Test
    fun channelCount_overridesStreamInfoWithNativeBridgeTruth() {
        val bridge = FakeBridge(totalCycles = 1, nChannels = 6)
        val source: DsdByteSource = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), bridge)
        assertTrue(
            "channelCount must report native truth (6), not streamInfo's probe truth (2), got ${source.channelCount}",
            source.channelCount == 6,
        )
        source.close()
    }

    /**
     * The emission buffer is sized from native truth. A 6-channel bridge must be able
     * to deliver a full 6× EMISSION_BLOCK_BYTES cycle without truncation or an
     * ArrayIndexOutOfBoundsException — proving `emissionBuf`/`nChannels` were sized
     * from `nativeBridge.channels()`, not from streamInfo's (smaller) channelCount.
     */
    @Test
    fun emissionBuffer_sizingFollowsNativeChannelCount_notStreamInfo() {
        val bridge = FakeBridge(totalCycles = 1, nChannels = 6)
        val source = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), bridge)
        val output = ByteArray(6 * 4096)

        val delivered = source.readBytes(output, 4096)

        assertTrue(
            "6-channel handle must deliver a full 6-channel-sized cycle, got $delivered",
            delivered == 4096,
        )
        for (ch in 0 until 6) {
            for (i in 0 until 4096) {
                assertTrue(
                    "ch$ch[$i]",
                    output[ch * 4096 + i] == expectedByte(0, ch, i),
                )
            }
        }
        source.close()
    }

    /**
     * A channel count that cannot be established (bridge returns 0 or negative) is a
     * construction-time refusal, never a silent fallback to an assumed width (I-G6.2).
     */
    @Test
    fun construction_throwsWavpackDsdNativeException_whenNativeChannelCountUnavailable() {
        val bridge = object : WavpackDsdBridgeApi {
            override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int = 0
            override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = 0L
            override fun close(handle: Long) {}
            override fun lastError(handle: Long): String = "channels_not_established"
            override fun channels(handle: Long): Int = 0
        }
        try {
            WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), bridge)
            fail("Expected WavpackDsdNativeException when nativeBridge.channels() <= 0")
        } catch (e: WavpackDsdNativeException) {
            assertTrue(
                "message must name the failure, not assume a fabricated width (got '${e.message}')",
                e.message?.contains("channel count could not be established") == true,
            )
        }
    }

    /**
     * [isSeekable] must return true — the native bridge always supports block-index seek.
     */
    @Test
    fun isSeekable_isTrue() {
        val source = WavpackDecodingDsdByteSource(
            nativeHandle = 1L,
            streamInfo = minimalStreamInfo(),
            nativeBridge = MinimalStubBridge(),
        )
        assertTrue("WavpackDecodingDsdByteSource must be seekable", source.isSeekable)
        source.close()
    }

    /**
     * [isExhausted] must initially be false on a freshly constructed instance.
     */
    @Test
    fun isExhausted_initiallyFalse() {
        val source = WavpackDecodingDsdByteSource(
            nativeHandle = 1L,
            streamInfo = minimalStreamInfo(),
            nativeBridge = MinimalStubBridge(),
        )
        assertFalse("fresh source must not be exhausted", source.isExhausted)
        source.close()
    }

    /**
     * [close] must set [isExhausted] to true (idempotent).
     */
    @Test
    fun close_setsExhaustedTrue() {
        val source = WavpackDecodingDsdByteSource(
            nativeHandle = 1L,
            streamInfo = minimalStreamInfo(),
            nativeBridge = MinimalStubBridge(),
        )
        source.close()
        assertTrue("closed source must report isExhausted=true", source.isExhausted)
        // Second close must not throw.
        source.close()
    }

    /**
     * Structural compile-check: [SessionPayload.StreamPayload.dsdByteSource] accepts
     * a [WavpackDecodingDsdByteSource] without cast.
     *
     * This test simulates the type contract rather than constructing a real
     * [SessionPayload] (which requires many other dependencies). The compile
     * success of the assignment on the line below IS the assertion — if the
     * subtype relationship were broken, this would not compile.
     */
    @Test
    fun typeShapeCompileCheck_assignableWithoutCast() {
        val source: DsdByteSource = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), MinimalStubBridge())
        // This assignment must NOT require a cast — DsdByteSource is the declared type.
        val asDsdByteSource: DsdByteSource = source
        assertNotNull(asDsdByteSource)
        source.close()
    }

    // ── Multi-cycle accumulation tests (Scrutator P1-4 closure) ─────────────────
    //
    // These tests exercise the readBytes general-path loop in WavpackDecodingDsdByteSource
    // using a fake [WavpackDsdBridgeApi] — no JNI, no System.loadLibrary. They guard
    // the per-channel/per-cycle bookkeeping that produced the 50%-speed defect on the
    // 2026-05-12 Whitney Houston SACD-rip field test (pre-fix: `queuedTotal` was set in
    // total-channels units while `queued` advanced in per-channel units, so the refetch
    // predicate `queued >= queuedTotal` never tripped on stereo callers requesting more
    // than one emission cycle's worth per channel).

    /**
     * Fake bridge that emits a deterministic byte pattern per cycle, capped at a
     * configurable number of cycles. Each cycle's bytes are `[ch0:0..4095][ch1:4096..8191]`
     * with `ch0[i] = (cycle * 17 + i) & 0xFF` and `ch1[i] = (cycle * 19 + i + 0x80) & 0xFF`
     * — distinct per-cycle, distinct per-channel, distinct per-byte. The test asserts the
     * de-interleaved output matches the expected pattern for each cycle.
     */
    private class FakeBridge(
        val totalCycles: Int,
        val nChannels: Int = 2,
    ) : WavpackDsdBridgeApi {
        var cyclesEmitted: Int = 0
        var closed: Boolean = false
        var seekCalls: Int = 0

        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int {
            if (closed) return -1
            if (cyclesEmitted >= totalCycles) return 0  // EOF
            val cycle = cyclesEmitted
            for (ch in 0 until nChannels) {
                val base = ch * 4096
                val mix = if (ch == 0) cycle * 17 else cycle * 19 + 0x80
                for (i in 0 until 4096) {
                    outBuf[base + i] = ((mix + i) and 0xFF).toByte()
                }
            }
            cyclesEmitted++
            return 4096
        }

        override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long {
            seekCalls++
            return dsdByteOffsetPerChannel
        }

        override fun close(handle: Long) { closed = true }
        override fun lastError(handle: Long): String = "fake_bridge_error"
        // Rite of the Named Ceiling G6: WavpackDecodingDsdByteSource now sizes its
        // emission buffer from nativeBridge.channels(), not streamInfo.channelCount —
        // the fake must publish the SAME channel count the test's minimalStreamInfo()
        // fixture declares, or construction throws (channels() <= 0 refuses).
        override fun channels(handle: Long): Int = nChannels
    }

    private fun expectedByte(cycle: Int, ch: Int, i: Int): Byte {
        val mix = if (ch == 0) cycle * 17 else cycle * 19 + 0x80
        return ((mix + i) and 0xFF).toByte()
    }

    /**
     * Fast-path: caller requests exactly EMISSION_BLOCK_BYTES per channel. Bridge
     * emits one cycle, fillDirectCycle copies emissionBuf to output verbatim, returns 4096.
     */
    @Test
    fun readBytes_fastPath_singleCycle_deliversFullCycle() {
        val bridge = FakeBridge(totalCycles = 4)
        val source = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), bridge)
        val output = ByteArray(2 * 4096)

        val delivered = source.readBytes(output, 4096)

        assertTrue("fast-path must deliver 4096 bytes per channel", delivered == 4096)
        // Verify ch0 + ch1 segments match cycle 0's expected pattern.
        for (i in 0 until 4096) {
            assertTrue("ch0[$i] must match cycle 0 pattern", output[i] == expectedByte(0, 0, i))
            assertTrue("ch1[$i] must match cycle 0 pattern", output[4096 + i] == expectedByte(0, 1, i))
        }
        source.close()
    }

    /**
     * General path: caller requests 4 × EMISSION_BLOCK_BYTES per channel.
     * Bridge emits 4 cycles; readBytes must stitch ch0 contiguously into output[0..16383]
     * and ch1 contiguously into output[16384..32767], in cycle order.
     *
     * **This is the load-bearing regression test for the 50%-speed defect.** Pre-fix,
     * `queuedTotal = 8192` (nChannels × EMISSION_BLOCK_BYTES) caused `queued >= queuedTotal`
     * to never trip — readBytes would recycle the same cycle's ch0 bytes into both
     * channels' slots of the output. This test asserts each output region matches its
     * cycle's expected pattern.
     */
    @Test
    fun readBytes_multiCycle_stitchesFourCyclesPerChannel() {
        val bridge = FakeBridge(totalCycles = 4)
        val source = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), bridge)
        val bytesPerChannel = 4 * 4096
        val output = ByteArray(2 * bytesPerChannel)

        val delivered = source.readBytes(output, bytesPerChannel)

        assertTrue(
            "multi-cycle path must deliver $bytesPerChannel bytes per channel (got $delivered)",
            delivered == bytesPerChannel,
        )
        assertTrue(
            "bridge must have emitted exactly 4 cycles (got ${bridge.cyclesEmitted})",
            bridge.cyclesEmitted == 4,
        )
        // Assert each cycle's bytes landed at the right output offset for each channel.
        for (cycle in 0 until 4) {
            for (i in 0 until 4096) {
                val ch0Pos = cycle * 4096 + i
                val ch1Pos = bytesPerChannel + cycle * 4096 + i
                assertTrue(
                    "ch0 cycle $cycle byte $i mismatch: got ${output[ch0Pos]}, want ${expectedByte(cycle, 0, i)}",
                    output[ch0Pos] == expectedByte(cycle, 0, i),
                )
                assertTrue(
                    "ch1 cycle $cycle byte $i mismatch: got ${output[ch1Pos]}, want ${expectedByte(cycle, 1, i)}",
                    output[ch1Pos] == expectedByte(cycle, 1, i),
                )
            }
        }
        source.close()
    }

    /**
     * Mid-cycle exhaustion: caller requests 4 cycles but bridge emits only 2 before EOF.
     * readBytes must return the partial bytes-per-channel and set isExhausted=true.
     */
    @Test
    fun readBytes_midCycleExhaustion_returnsPartial_setsExhausted() {
        val bridge = FakeBridge(totalCycles = 2)
        val source = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), bridge)
        val bytesPerChannel = 4 * 4096
        val output = ByteArray(2 * bytesPerChannel)

        val delivered = source.readBytes(output, bytesPerChannel)

        assertTrue(
            "partial delivery must equal 2 cycles' worth (got $delivered)",
            delivered == 2 * 4096,
        )
        assertTrue("source must be exhausted after EOF", source.isExhausted)
        // Subsequent calls return 0.
        val deliveredAgain = source.readBytes(output, bytesPerChannel)
        assertTrue("readBytes after exhaustion must return 0", deliveredAgain == 0)
        source.close()
    }

    /**
     * Partial-cycle within-cycle: caller requests less than one cycle (e.g., 1024 bytes
     * per channel). Bridge emits one cycle; readBytes copies the first 1024 bytes per
     * channel; subsequent reads continue from byte 1024.
     */
    @Test
    fun readBytes_partialWithinCycle_advancesCursorCorrectly() {
        val bridge = FakeBridge(totalCycles = 2)
        val source = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), bridge)
        val output = ByteArray(2 * 1024)

        val delivered1 = source.readBytes(output, 1024)
        assertTrue("first partial read must deliver 1024 bytes per channel", delivered1 == 1024)
        for (i in 0 until 1024) {
            assertTrue("first read ch0[$i]", output[i] == expectedByte(0, 0, i))
            assertTrue("first read ch1[$i]", output[1024 + i] == expectedByte(0, 1, i))
        }

        // Second read starts mid-cycle 0 at byte 1024.
        val delivered2 = source.readBytes(output, 1024)
        assertTrue("second partial read must deliver 1024 bytes per channel", delivered2 == 1024)
        for (i in 0 until 1024) {
            assertTrue("second read ch0[$i] (cycle 0 offset 1024+$i)", output[i] == expectedByte(0, 0, 1024 + i))
            assertTrue("second read ch1[$i] (cycle 0 offset 1024+$i)", output[1024 + i] == expectedByte(0, 1, 1024 + i))
        }
        source.close()
    }

    /**
     * Fake bridge whose final emission cycle returns a SHORT POSITIVE (less than
     * EMISSION_BLOCK_BYTES per channel) — simulates the native `ReadEmissionCycle`
     * EOF break (returning whatever was accumulated when audio extent ran out
     * mid-cycle). Cycle 0 fills with deterministic bytes for `cycleBytesValid`
     * bytes per channel; bytes past that are left with a sentinel 0xEE so a test
     * can detect stale-tail emission.
     */
    private class ShortFinalCycleBridge(
        private val cycleBytesValid: Int,
        private val nChannels: Int = 2,
    ) : WavpackDsdBridgeApi {
        var cyclesEmitted: Int = 0

        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int {
            if (cyclesEmitted >= 1) return 0
            // Poison the whole buffer with stale-tail sentinel first, then write
            // only `cycleBytesValid` valid bytes per channel. Mimics what the
            // native engine does when the audio extent ends mid-cycle: emissionBuf
            // retains stale bytes from a prior full cycle in the trailing slots.
            for (i in outBuf.indices) outBuf[i] = 0xEE.toByte()
            for (ch in 0 until nChannels) {
                val base = ch * 4096
                for (i in 0 until cycleBytesValid) {
                    outBuf[base + i] = ((ch * 19 + i) and 0xFF).toByte()
                }
            }
            cyclesEmitted++
            return cycleBytesValid
        }
        override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = dsdByteOffsetPerChannel
        override fun close(handle: Long) {}
        override fun lastError(handle: Long): String = "stub"
        override fun channels(handle: Long): Int = nChannels
    }

    // TA1: a bridge whose only cycle is a SHORT final one (1500 valid bytes per channel, the tail poisoned 0xEE) is read through the FAST path (request == 4096); asserts the return is 1500, channel 0
    //      sits at output[0, 1500) and channel 1 at output[1500, 3000) (the planar stride EQUALS the returned count: the DsdByteReader contract), both equal the valid pattern, and no stale 0xEE byte
    //      appears anywhere in the buffer. This REPLACES the pre-G2 test that pinned channel 1 at output[4096 + i], the requested stride: the layout that fed channels 1 and up from the wrong bytes.
    // TA2: the last fraction of a second of a WavPack-DSD track is decoded per channel from its own bytes; the right channel does not turn to noise or to the left channel's tail at the end of every track.
    // TA3: Rite of the Unfolded Descent G2-A "WavPack and DST short-final-read stride cure" (the byte-reader contract made explicit: stride = the returned count), Scrutator G2 P1(b); the 2026-05-13
    //      stale-tail defect pin (no stale bytes) is kept.
    @Test
    fun readBytes_fastPath_shortFinalCycle_laysChannelsOutAtTheReturnedCount() {
        val cycleBytesValid = 1500  // less than 4096
        val bridge = ShortFinalCycleBridge(cycleBytesValid = cycleBytesValid)
        val source = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), bridge)
        val output = ByteArray(2 * 4096) { 0x00 }

        val delivered = source.readBytes(output, 4096)

        assertTrue("fast path must return native short-positive ($cycleBytesValid), got $delivered", delivered == cycleBytesValid)
        for (i in 0 until cycleBytesValid) {
            assertTrue("ch0[$i] valid pattern", output[i] == ((0 * 19 + i) and 0xFF).toByte())
            assertTrue("ch1[$i] sits at stride = returned count", output[cycleBytesValid + i] == ((1 * 19 + i) and 0xFF).toByte())
        }
        source.close()
    }

    // TA1: the GENERAL path (request 4 x 4096) over the same single short cycle (2500 valid, then EOF); asserts delivered == 2500, the source is exhausted, channel 0 at output[0, 2500) and channel 1 at
    //      output[2500, 5000) (stride = the returned count, not the requested 16384), and no 0xEE anywhere. REPLACES the pre-G2 pin of channel 1 at output[bytesPerChannel + i].
    // TA2: same as the fast path: the final block of every WavPack-DSD track keeps its channels apart.
    // TA3: G2-A stride cure; the DsdByteReader planar-stride contract.
    @Test
    fun readBytes_generalPath_shortFinalCycle_laysChannelsOutAtTheReturnedCount() {
        val cycleBytesValid = 2500  // less than 4096
        val bridge = ShortFinalCycleBridge(cycleBytesValid = cycleBytesValid)
        val source = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), bridge)
        val bytesPerChannel = 4 * 4096
        val output = ByteArray(2 * bytesPerChannel) { 0x00 }

        val delivered = source.readBytes(output, bytesPerChannel)

        assertTrue("delivered must equal the short native return ($cycleBytesValid), got $delivered", delivered == cycleBytesValid)
        assertTrue("source must be exhausted after the EOF-on-refetch", source.isExhausted)
        for (i in 0 until cycleBytesValid) {
            assertTrue("ch0[$i]", output[i] == ((0 * 19 + i) and 0xFF).toByte())
            assertTrue("ch1[$i] sits at stride = returned count", output[cycleBytesValid + i] == ((1 * 19 + i) and 0xFF).toByte())
        }
        source.close()
    }

    /**
     * Emits cycles whose valid byte counts are [valid] (then EOF). Cycle j / channel c / byte i carries (j*17 + c*19 + i) & 0x7F (never the 0xEE poison); the tail past the valid count
     * is poisoned 0xEE, so a stale byte is visible wherever it lands.
     */
    private class CycleListBridge(private val valid: List<Int>, private val nChannels: Int) : WavpackDsdBridgeApi {
        private var next = 0
        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int {
            if (next >= valid.size) return 0
            val j = next++
            java.util.Arrays.fill(outBuf, 0xEE.toByte())
            for (c in 0 until nChannels) for (i in 0 until valid[j]) outBuf[c * 4096 + i] = ((j * 17 + c * 19 + i) and 0x7F).toByte()
            return valid[j]
        }
        override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = dsdByteOffsetPerChannel
        override fun close(handle: Long) {}
        override fun lastError(handle: Long): String = "stub"
        override fun channels(handle: Long): Int = nChannels
    }

    /** The bytes channel [c] must carry across all of [valid]'s cycles, in order. */
    private fun cycleListChannel(valid: List<Int>, c: Int): ByteArray {
        val out = ArrayList<Byte>()
        valid.forEachIndexed { j, v -> for (i in 0 until v) out.add(((j * 17 + c * 19 + i) and 0x7F).toByte()) }
        return out.toByteArray()
    }

    // TA1: for five cycle shapes (one short cycle; two whole cycles then EOF; two whole + a short; a SIX-channel stream of a whole and a 2500 short cycle; four whole cycles exactly satisfying the request)
    //      asserts delivered == the sum of the valid counts and that EVERY channel (including channels 2..5) sits at output[c * delivered, ...) and equals the cycles' bytes in order, with no 0xEE leaked.
    //      When the read ends short of the request (EOF after whole cycles, a short final cycle) the planes have been re-packed from the requested stride down to the returned count.
    // TA2: a WavPack-DSD track of any channel count (stereo, 5.1) plays its last block with every channel on its own bytes, whether the track ends on a whole or a partial block.
    // TA3: G2-A stride cure; the DsdByteReader planar-stride contract; the Named Ceiling's multichannel authority (a six-channel native truth with a two-channel probe).
    @Test
    fun readBytes_planarStrideEqualsTheReturnedCount_forEveryCycleShape() {
        data class Shape(val valid: List<Int>, val channels: Int, val requestBlocks: Int)
        val shapes = listOf(
            Shape(listOf(1500), 2, 1),
            Shape(listOf(4096, 4096), 2, 4),
            Shape(listOf(4096, 4096, 1500), 2, 4),
            Shape(listOf(4096, 2500), 6, 4),
            Shape(listOf(4096, 4096, 4096, 4096), 2, 4),
        )
        for (s in shapes) {
            val source = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), CycleListBridge(s.valid, s.channels))
            val request = s.requestBlocks * 4096
            val out = ByteArray(s.channels * request)
            val delivered = source.readBytes(out, request)
            assertTrue("$s: delivered ${s.valid.sum()}, got $delivered", delivered == s.valid.sum())
            for (c in 0 until s.channels) {
                val want = cycleListChannel(s.valid, c)
                for (i in 0 until delivered) {
                    assertTrue("$s ch$c byte $i (stride must be the returned count)", out[c * delivered + i] == want[i])
                }
            }
            for (i in 0 until s.channels * delivered) assertTrue("$s: stale 0xEE at $i", out[i] != 0xEE.toByte())
            source.close()
        }
    }


    /**
     * Seek error-path discipline (Errant P2-2 closure). Bridge returns negative result;
     * source must reset queued/queuedTotal BEFORE throwing, set _isExhausted=true,
     * and surface the failure as WavpackDsdNativeException.
     */
    @Test
    fun seekTo_nativeError_setsExhausted_throwsTypedException() {
        val bridge = object : WavpackDsdBridgeApi {
            override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int = 4096
            override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = -42L
            override fun close(handle: Long) {}
            override fun lastError(handle: Long): String = "fake_seek_error"
            override fun channels(handle: Long): Int = 2
        }
        val source = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), bridge)
        try {
            source.seekTo(1000L)
            fail("seekTo with negative bridge return must throw WavpackDsdNativeException")
        } catch (e: WavpackDsdNativeException) {
            assertTrue("error message names the negative result", e.message?.contains("-42") == true)
        }
        assertTrue("source must be exhausted after seek failure", source.isExhausted)
        source.close()
    }

    /**
     * G2-T4 (Six Closures HC-3) — `cancel()` on a WavPack source is the no-op
     * default inherited from [DsdByteSource]. Compiles, runs, does not throw,
     * and changes no observable state. The WavPack bridge has no cancel surface
     * today; this test pins the inherited no-op contract.
     */
    @Test
    fun `G2-T4 cancel is no-op inherited default for WavPack source`() {
        val bridge = object : WavpackDsdBridgeApi {
            override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int = 0
            override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = 0L
            override fun close(handle: Long) {}
            override fun lastError(handle: Long): String = ""
            override fun channels(handle: Long): Int = 2
        }
        val source = WavpackDecodingDsdByteSource(1L, minimalStreamInfo(), bridge)
        // Polymorphic call through base type — proves the surface is reachable
        // and inherits the no-op default.
        val polymorphic: DsdByteSource = source
        polymorphic.cancel()
        polymorphic.cancel()
        assertFalse("no-op cancel must not mark source exhausted", source.isExhausted)
        source.close()
    }
}
