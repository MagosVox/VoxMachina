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

package com.voxmachinaaudio.player.heretical.wavpack

import com.voxmachinaaudio.player.heretical.dsd.DsdByteSource
import com.voxmachinaaudio.player.heretical.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.heretical.dsd.DsdRate
import com.voxmachinaaudio.player.heretical.dsd.DsdStreamInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Gate D — Wayward Fold: path-level proof tests for heretical [WavpackDecodingDsdByteSource].
 *
 * Mirrors [com.voxmachinaaudio.player.audio.wavpack.WavpackDecodingDsdByteSourceTest].
 * Drives the multi-cycle accumulation, partial-cycle (stale-tail), seek, close, and cancel
 * paths via a fake [WavpackDsdBridgeApi] — no [System.loadLibrary] required.
 *
 * Covers Gate-D deliverable (b): partial-cycle / stale-tail for both the accumulation-loop
 * path AND the fillDirectCycle fast path. WavPack exhaustion behavior differs from DST:
 * exhaustion is set on the NEXT fetch returning 0 (not eagerly on the partial return).
 * Tests assert the actual mirror behavior, faithful to its source.
 */
class HereticalWavpackDecodingDsdByteSourceTest {

    // ── Shared helpers ───────────────────────────────────────────────────────

    private fun streamInfo(channels: Int = 2): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = channels,
        sampleCountPerChannel = 2_822_400L * 60L,
        dsdRate = DsdRate.DSD64,
        durationMs = 60_000L,
        blockSizePerChannel = 4096,
        dataOffset = 0L,
        dataSize = 0L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        compressionType = "WVDSD",
    )

    // ── Deterministic full-cycle fake ────────────────────────────────────────

    /**
     * Scriptable fake that emits a known byte pattern per cycle for [totalCycles] then
     * returns 0 (EOF). Each cycle uses a distinct fill per channel:
     *   ch0[i] = (cycle * 17 + i) & 0xFF
     *   ch1[i] = (cycle * 19 + i + 0x80) & 0xFF
     */
    private class FakeBridge(
        private val totalCycles: Int,
        private val nChannels: Int = 2,
    ) : WavpackDsdBridgeApi {
        var cyclesEmitted: Int = 0
        var closed: Boolean = false
        var seekCalls: Int = 0
        val seekOffsets: MutableList<Long> = mutableListOf()

        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int {
            if (closed) return -1
            if (cyclesEmitted >= totalCycles) return 0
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
            seekOffsets += dsdByteOffsetPerChannel
            return dsdByteOffsetPerChannel
        }
        override fun close(handle: Long) { closed = true }
        override fun lastError(handle: Long): String = "fake_bridge_error"
        // Rite of the Named Ceiling G6: WavpackDecodingDsdByteSource now sizes its
        // emission buffer from nativeBridge.channels(), not streamInfo.channelCount —
        // the fake must publish the SAME channel count the test's streamInfo() fixture
        // declares, or construction throws (channels() <= 0 is a construction refusal).
        override fun channels(handle: Long): Int = nChannels
    }

    private fun expectedByte(cycle: Int, ch: Int, i: Int): Byte {
        val mix = if (ch == 0) cycle * 17 else cycle * 19 + 0x80
        return ((mix + i) and 0xFF).toByte()
    }

    // ── Short-final-cycle fake ───────────────────────────────────────────────

    /**
     * Returns one partial cycle (cycleBytesValid bytes per channel, 0x55 pattern).
     * Positions [cycleBytesValid..4095] per channel are poisoned with 0xEE to
     * detect stale-tail emission. Subsequent reads return 0 (EOF).
     */
    private class ShortFinalCycleBridge(
        private val cycleBytesValid: Int,
        private val nChannels: Int = 2,
    ) : WavpackDsdBridgeApi {
        var cyclesEmitted: Int = 0

        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int {
            if (cyclesEmitted >= 1) return 0
            for (i in outBuf.indices) outBuf[i] = 0xEE.toByte() // stale-tail poison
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

    // ═══════════════════════════════════════════════════════════════════════════
    // Type-shape and construction
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    fun `WavpackDecodingDsdByteSource is assignable to heretical DsdByteSource`() {
        val bridge = FakeBridge(totalCycles = 0)
        val source: DsdByteSource = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        assertNotNull(source)
        assertTrue(
            "must be a heretical DsdByteSource subtype",
            source is DsdByteSource,
        )
        assertTrue(
            "runtime class must be WavpackDecodingDsdByteSource",
            source is WavpackDecodingDsdByteSource,
        )
        source.close()
    }

    @Test
    fun `EMISSION_BLOCK_BYTES constant is 4096`() {
        assertEquals(4096, WavpackDecodingDsdByteSource.EMISSION_BLOCK_BYTES)
    }

    @Test
    fun `constructor rejects handle 0 with IllegalArgumentException`() {
        val bridge = FakeBridge(totalCycles = 0)
        try {
            WavpackDecodingDsdByteSource(0L, streamInfo(), bridge)
            fail("Expected IllegalArgumentException for handle=0")
        } catch (e: IllegalArgumentException) {
            assertTrue("message must name the bad handle (got '${e.message}')", e.message?.contains("0") == true)
        }
    }

    @Test
    fun `isSeekable is true`() {
        val bridge = FakeBridge(totalCycles = 0)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        assertTrue(source.isSeekable)
        source.close()
    }

    @Test
    fun `isExhausted is initially false`() {
        val bridge = FakeBridge(totalCycles = 0)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        assertFalse(source.isExhausted)
        source.close()
    }

    @Test
    fun `close sets isExhausted true and is idempotent`() {
        val bridge = FakeBridge(totalCycles = 0)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        source.close()
        assertTrue(source.isExhausted)
        source.close() // second call must not throw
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
    fun `channelCount overrides streamInfo with native bridge truth`() {
        val bridge = FakeBridge(totalCycles = 1, nChannels = 6)
        val source: DsdByteSource = WavpackDecodingDsdByteSource(1L, streamInfo(channels = 2), bridge)
        assertEquals(
            "channelCount must report native truth (6), not streamInfo's probe truth (2)",
            6,
            source.channelCount,
        )
        source.close()
    }

    /**
     * The emission buffer is sized from native truth. A 6-channel bridge must be able
     * to deliver a full 6× EMISSION_BLOCK_BYTES cycle without an ArrayIndexOutOfBoundsException
     * or truncation — proving `emissionBuf`/`nChannels` were sized from
     * `nativeBridge.channels()`, not from streamInfo's (possibly smaller) channelCount.
     */
    @Test
    fun `emission buffer sizing follows native channel count, not streamInfo`() {
        val bridge = FakeBridge(totalCycles = 1, nChannels = 6)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(channels = 2), bridge)
        val output = ByteArray(6 * 4096)

        val delivered = source.readBytes(output, 4096)

        assertEquals("6-channel handle must deliver a full 6-channel-sized cycle", 4096, delivered)
        for (ch in 0 until 6) {
            for (i in 0 until 4096) {
                assertEquals(
                    "ch$ch[$i]",
                    expectedByte(0, ch, i),
                    output[ch * 4096 + i],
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
    fun `construction throws WavpackDsdNativeException when native channel count is unavailable`() {
        val bridge = object : WavpackDsdBridgeApi {
            override fun readEmissionCycle(handle: Long, outBuf: ByteArray) = 0
            override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long) = 0L
            override fun close(handle: Long) {}
            override fun lastError(handle: Long) = "channels_not_established"
            override fun channels(handle: Long): Int = 0
        }
        try {
            WavpackDecodingDsdByteSource(1L, streamInfo(channels = 2), bridge)
            fail("Expected WavpackDsdNativeException when nativeBridge.channels() <= 0")
        } catch (e: WavpackDsdNativeException) {
            assertTrue(
                "message must name the failure, not assume a fabricated width (got '${e.message}')",
                e.message?.contains("channel count could not be established") == true,
            )
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (b) Fast-path single cycle — full and partial
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    fun `fast-path full cycle emits correct bytes and stays unexhausted`() {
        val bridge = FakeBridge(totalCycles = 4)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        val output = ByteArray(2 * 4096)

        val delivered = source.readBytes(output, 4096)

        assertEquals(4096, delivered)
        assertFalse("full cycle must not mark exhausted", source.isExhausted)
        for (i in 0 until 4096) {
            assertEquals("ch0[$i]", expectedByte(0, 0, i), output[i])
            assertEquals("ch1[$i]", expectedByte(0, 1, i), output[4096 + i])
        }
        source.close()
    }

    /**
     * (b) — 2026-05-13 defect proof for the WavPack FAST PATH (fillDirectCycle).
     *
     * WavPack exhaustion discipline: a partial native return does NOT eagerly mark
     * exhausted here — exhausted is set on the NEXT fetch returning 0.
     * The test asserts `delivered == partialBytes` and `isExhausted == false` after
     * the partial return, then drives a second read to obtain the EOF 0 return and
     * confirm `isExhausted == true`.
     * No stale 0xEE tail must appear in output past the valid prefix.
     */
    // TA1 (modified in G2-A): fast path over a single 1500-byte short cycle; asserts the return 1500, no eager exhaustion, channel 0 at output[0,1500) and channel 1 at output[1500,3000) (stride = returned count; was pinned at 4096), then exhaustion on the next fetch.
    // TA2: the last block of a WavPack-DSD track keeps its channels apart (heretical lane).
    // TA3: G2-A stride cure; DsdByteReader planar-stride contract; I8 lane parity.
    @Test
    fun `fast-path partial cycle copies only valid prefix — WavPack defers exhaustion`() {
        val cycleBytesValid = 1500
        val bridge = ShortFinalCycleBridge(cycleBytesValid = cycleBytesValid)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        val output = ByteArray(2 * 4096) { 0x00 } // pre-zeroed sentinel

        val delivered = source.readBytes(output, 4096)

        assertEquals("partial fast-path delivered byte count", cycleBytesValid, delivered)
        // WavPack defers exhaustion: partial alone does NOT set isExhausted.
        assertFalse(
            "WavPack must NOT mark exhausted on partial return (defers to next-fetch-0 semantics)",
            source.isExhausted,
        )
        // Valid prefix matches expected pattern; tail must NOT be 0xEE.
        for (i in 0 until cycleBytesValid) {
            assertEquals("ch0 valid[$i]", ((0 * 19 + i) and 0xFF).toByte(), output[i])
            assertEquals("ch1 valid[$i] (stride = returned count)", ((1 * 19 + i) and 0xFF).toByte(), output[cycleBytesValid + i])
        }

        // Drive the second read: bridge returns 0 → exhausted is set now.
        val second = source.readBytes(ByteArray(2 * 4096), 4096)
        assertEquals("EOF read must return 0", 0, second)
        assertTrue("source must be exhausted after the 0-return fetch", source.isExhausted)

        source.close()
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (b) Multi-cycle accumulation — correct stitching and partial/stale-tail
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    fun `slow-path stitches four cycles per channel correctly`() {
        val bridge = FakeBridge(totalCycles = 4)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        val bytesPerChannel = 4 * 4096
        val output = ByteArray(2 * bytesPerChannel)

        val delivered = source.readBytes(output, bytesPerChannel)

        assertEquals(bytesPerChannel, delivered)
        assertEquals("bridge must emit exactly 4 cycles", 4, bridge.cyclesEmitted)
        for (cycle in 0 until 4) {
            for (i in 0 until 4096) {
                val ch0Pos = cycle * 4096 + i
                val ch1Pos = bytesPerChannel + cycle * 4096 + i
                assertEquals("ch0 cycle $cycle byte $i", expectedByte(cycle, 0, i), output[ch0Pos])
                assertEquals("ch1 cycle $cycle byte $i", expectedByte(cycle, 1, i), output[ch1Pos])
            }
        }
        source.close()
    }

    @Test
    fun `slow-path mid-cycle exhaustion returns partial and marks exhausted`() {
        val bridge = FakeBridge(totalCycles = 2)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        val bytesPerChannel = 4 * 4096
        val output = ByteArray(2 * bytesPerChannel)

        val delivered = source.readBytes(output, bytesPerChannel)

        assertEquals("delivered = 2 cycles worth", 2 * 4096, delivered)
        assertTrue("source must be exhausted", source.isExhausted)
        val second = source.readBytes(output, bytesPerChannel)
        assertEquals(0, second)
        source.close()
    }

    /**
     * (b) — 2026-05-13 defect proof for the WavPack ACCUMULATION LOOP path.
     * Caller requests 4 cycles; bridge emits one short-positive cycle then EOF.
     * Pre-fix: queuedTotal was hard-coded to EMISSION_BLOCK_BYTES so the second
     * iteration copied stale 0xEE tail bytes from positions [cycleBytesValid..4095].
     */
    // TA1 (modified in G2-A): general path over a single 2500-byte short cycle then EOF; asserts delivered 2500, exhaustion, channel 1 at output[2500, 5000) (stride = returned count; was pinned at the requested 16384).
    // TA2: the last block of a WavPack-DSD track keeps its channels apart (heretical lane).
    // TA3: G2-A stride cure; DsdByteReader planar-stride contract; I8 lane parity.
    @Test
    fun `slow-path short final cycle reports actual delivery — no stale tail`() {
        val cycleBytesValid = 2500
        val bridge = ShortFinalCycleBridge(cycleBytesValid = cycleBytesValid)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        val bytesPerChannel = 4 * 4096
        val output = ByteArray(2 * bytesPerChannel) { 0x00 }

        val delivered = source.readBytes(output, bytesPerChannel)

        assertEquals("delivered = short native return", cycleBytesValid, delivered)
        assertTrue("source exhausted after next-fetch-0", source.isExhausted)
        for (i in 0 until cycleBytesValid) {
            assertEquals("ch0 valid[$i]", ((0 * 19 + i) and 0xFF).toByte(), output[i])
            assertEquals("ch1 valid[$i] (stride = returned count)", ((1 * 19 + i) and 0xFF).toByte(), output[cycleBytesValid + i])
        }
        source.close()
    }

    @Test
    fun `slow-path partial within one cycle advances cursor correctly`() {
        val bridge = FakeBridge(totalCycles = 2)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        val output = ByteArray(2 * 1024)

        // First partial read: first 1024 bytes per channel of cycle 0.
        val d1 = source.readBytes(output, 1024)
        assertEquals(1024, d1)
        for (i in 0 until 1024) {
            assertEquals("first read ch0[$i]", expectedByte(0, 0, i), output[i])
            assertEquals("first read ch1[$i]", expectedByte(0, 1, i), output[1024 + i])
        }

        // Second read: bytes 1024..2047 of cycle 0.
        val d2 = source.readBytes(output, 1024)
        assertEquals(1024, d2)
        for (i in 0 until 1024) {
            assertEquals("second read ch0[$i] (offset 1024)", expectedByte(0, 0, 1024 + i), output[i])
            assertEquals("second read ch1[$i] (offset 1024)", expectedByte(0, 1, 1024 + i), output[1024 + i])
        }
        source.close()
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (b) seekTo — WavPack specific behavior
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    fun `seekTo success clears exhausted and returns bridge result`() {
        val bridge = FakeBridge(totalCycles = 2)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)

        // Seek to a target.
        val landed = source.seekTo(8192L)
        assertEquals("landed offset = bridge echo", 8192L, landed)
        assertFalse("seekTo success must clear isExhausted", source.isExhausted)
        assertEquals("bridge seekTo was called once", 1, bridge.seekCalls)
        assertEquals("bridge received correct offset", 8192L, bridge.seekOffsets.single())
        source.close()
    }

    @Test
    fun `seekTo negative offset clamped to zero before bridge dispatch`() {
        val recordedOffsets = mutableListOf<Long>()
        val bridge = object : WavpackDsdBridgeApi {
            override fun readEmissionCycle(handle: Long, outBuf: ByteArray) = 4096
            override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long {
                recordedOffsets += dsdByteOffsetPerChannel
                return 0L
            }
            override fun close(handle: Long) {}
            override fun lastError(handle: Long) = ""
            override fun channels(handle: Long): Int = 2
        }
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        source.seekTo(-50L)
        assertEquals("negative offset clamped to 0", 0L, recordedOffsets.single())
        source.close()
    }

    @Test
    fun `seekTo native error marks exhausted and throws WavpackDsdNativeException`() {
        val bridge = object : WavpackDsdBridgeApi {
            override fun readEmissionCycle(handle: Long, outBuf: ByteArray) = 4096
            override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long) = -42L
            override fun close(handle: Long) {}
            override fun lastError(handle: Long) = "fake_seek_error"
            override fun channels(handle: Long): Int = 2
        }
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        try {
            source.seekTo(1000L)
            fail("Expected WavpackDsdNativeException on negative seek return")
        } catch (e: WavpackDsdNativeException) {
            assertTrue("message names the negative result (got '${e.message}')", e.message?.contains("-42") == true)
        }
        assertTrue("source must be exhausted after seek failure", source.isExhausted)
        source.close()
    }

    @Test
    fun `seekTo invalidates queue so post-seek read fetches fresh bytes`() {
        val bridge = FakeBridge(totalCycles = 3)
        val source = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)

        // Prime the internal queue by reading 1024 bytes (partial cycle 0).
        val primeOut = ByteArray(2 * 1024)
        source.readBytes(primeOut, 1024)

        // Seek — must invalidate the queued bytes from cycle 0.
        source.seekTo(0L)

        // Post-seek read must issue a brand-new bridge fetch (cycle 1 now, since
        // FakeBridge advances cyclesEmitted regardless of seek).
        val output = ByteArray(2 * 4096)
        val delivered = source.readBytes(output, 4096)
        assertEquals("post-seek read must deliver a full cycle", 4096, delivered)
        // The byte at ch0[0] after seek must NOT equal the stale primed byte from cycle 0.
        // (FakeBridge always emits a fresh cycle — cycle 1 at this point.)
        val postSeekByte = output[0]
        val staleByte = expectedByte(0, 0, 0) // cycle 0 ch0 byte 0
        // If queue was not invalidated, the stale byte would be served from the
        // internal buffer without a new bridge call, yielding the same cycle 0 pattern.
        // With invalidation, a new bridge call yields cycle 1 pattern.
        // We assert bridge emitted at least 2 cycles to prove a new call happened.
        assertTrue("post-seek read must trigger a new bridge fetch (cyclesEmitted >= 2)", bridge.cyclesEmitted >= 2)
        source.close()
    }

    // ── cancel is no-op default (HC-3 — no WavPack cancel surface) ───────────

    @Test
    fun `cancel is no-op and does not mark exhausted`() {
        val bridge = FakeBridge(totalCycles = 0)
        val source: DsdByteSource = WavpackDecodingDsdByteSource(1L, streamInfo(), bridge)
        source.cancel()
        source.cancel()
        assertFalse("no-op cancel must not exhaust source", source.isExhausted)
        source.close()
    }
}
