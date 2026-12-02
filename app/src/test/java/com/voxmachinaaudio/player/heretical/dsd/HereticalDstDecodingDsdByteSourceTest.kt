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

/**
 * Gate D — Wayward Fold: path-level proof tests for heretical [DstDecodingDsdByteSource].
 *
 * Mirrors [com.voxmachinaaudio.player.audio.dsd.DstDecodingDsdByteSourceTest].
 * Drives the multi-cycle accumulation, EOF, seek, and cancel paths via a fake
 * [DstBridgeApi] — no [System.loadLibrary] required.
 *
 * Covers Gate-D deliverable (a): partial-cycle / stale-tail for both the
 * accumulation-loop path AND the [DstDecodingDsdByteSource.fillDirectCycle] fast path.
 * Covers Gate-D deliverable (c): [seekTo] delegate + queue invalidation.
 */
class HereticalDstDecodingDsdByteSourceTest {

    // ── Fake bridge ──────────────────────────────────────────────────────────

    /**
     * Scriptable fake. [readScript] pulls one lambda per `readEmissionCycle` call
     * (returns the int result and may fill the outBuf as a side effect).
     * Empty script returns 0 (EOF). [seekScript] pulls one Long per `seekTo`.
     */
    private class FakeDstBridgeApi : DstBridgeApi {
        val readScript: ArrayDeque<(ByteArray) -> Int> = ArrayDeque()
        val seekScript: ArrayDeque<Long> = ArrayDeque()
        var lastError: String = ""
        var cancelCount = 0
        var closeCount = 0
        val seekOffsets: MutableList<Long> = mutableListOf()

        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int {
            val action = if (readScript.isNotEmpty()) readScript.removeFirst() else { _: ByteArray -> 0 }
            return action(outBuf)
        }
        override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long {
            seekOffsets += dsdByteOffsetPerChannel
            return if (seekScript.isNotEmpty()) seekScript.removeFirst() else 0L
        }
        override fun cancel(handle: Long) { cancelCount++ }
        override fun close(handle: Long) { closeCount++ }
        override fun lastError(handle: Long): String = lastError
        override fun channels(handle: Long): Int = 2
        override fun dsdBitRateHz(handle: Long): Long = 2_822_400L
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun streamInfo(channels: Int = 2): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = channels,
        sampleCountPerChannel = 1_000_000L,
        dsdRate = DsdRate.DSD64,
        durationMs = 1000L,
        blockSizePerChannel = 0,
        dataOffset = 0L,
        dataSize = 1_000_000L,
        compressionType = "DST ",
    )

    private fun source(fake: FakeDstBridgeApi, channels: Int = 2): DstDecodingDsdByteSource =
        DstDecodingDsdByteSource(nativeHandle = 1L, streamInfo = streamInfo(channels), nativeBridge = fake)

    /** Fill the per-channel region of [buf] (nChannels layout, 4096-per-channel stride). */
    private fun fillChannel(buf: ByteArray, ch: Int, from: Int, len: Int, value: Byte) {
        val base = ch * DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        for (i in 0 until len) buf[base + from + i] = value
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (a) Fast-path / fillDirectCycle — partial-cycle stale-tail discipline
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    fun `fast-path full cycle emits exact bytes and stays unexhausted`() {
        val fake = FakeDstBridgeApi()
        val srcBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, 0, srcBytes, 0x11)
            fillChannel(outBuf, 1, 0, srcBytes, 0x22)
            srcBytes
        }
        val src = source(fake)
        val output = ByteArray(srcBytes * 2)
        val delivered = src.readBytes(output, srcBytes)
        assertEquals(srcBytes, delivered)
        assertFalse("full-cycle fast-path must not mark exhausted", src.isExhausted)
        for (i in 0 until srcBytes) {
            assertEquals("ch0[$i]", 0x11.toByte(), output[i])
            assertEquals("ch1[$i]", 0x22.toByte(), output[srcBytes + i])
        }
    }

    /**
     * (a) — the 2026-05-13 defect proof for the FAST PATH (fillDirectCycle).
     *
     * First cycle fills emissionBuf with 0xAA across all channels. Second cycle writes
     * only [partialBytes] bytes per channel (0x55), leaving [partialBytes..4095] still
     * holding 0xAA from the prior fill. Pre-fix: the bulk arraycopy in fillDirectCycle
     * emitted the full 4096 bytes including stale 0xAA tail. Post-fix: only [partialBytes]
     * are copied per channel; the sentinel region in `output` remains 0x33.
     */
    // TA1 (modified in G2-A): fast path over a full 0xAA then a 600-byte 0x55 cycle; asserts 600 returned, exhaustion, channel 1 at output[600, 1200) and no stale 0xAA in the planes.
    // TA2: the end of a DST-compressed DSD track decodes each channel from its own bytes; the right channel does not turn to noise at the end of every track (heretical lane).
    // TA3: Rite of the Unfolded Descent G2-A stride cure (DsdByteReader planar-stride contract: stride = the returned count; the pre-G2 pin used the requested stride), I8 lane parity.
    @Test
    fun `fast-path partial cycle copies only valid prefix — no stale tail`() {
        val fake = FakeDstBridgeApi()
        val srcBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        val partialBytes = 600

        // Cycle 1: full — establishes stale 0xAA in the shared emissionBuf.
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, 0, srcBytes, 0xAA.toByte())
            fillChannel(outBuf, 1, 0, srcBytes, 0xAA.toByte())
            srcBytes
        }
        // Cycle 2: partial — only [0..partialBytes) per channel is 0x55; tail retains 0xAA.
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, 0, partialBytes, 0x55)
            fillChannel(outBuf, 1, 0, partialBytes, 0x55)
            partialBytes
        }

        val src = source(fake)
        // Drain cycle 1 via fast path.
        src.readBytes(ByteArray(srcBytes * 2), srcBytes)

        // Pre-fill output with sentinel 0x33 — must NOT become 0xAA (stale tail).
        val sentinel = 0x33.toByte()
        val output = ByteArray(srcBytes * 2) { sentinel }
        val delivered = src.readBytes(output, srcBytes)

        assertEquals("partial fast-path delivered byte count", partialBytes, delivered)
        assertTrue("fast-path partial must mark exhausted", src.isExhausted)

        // Valid prefix: 0x55. Trailing region: sentinel 0x33 (not stale 0xAA).
        for (i in 0 until partialBytes) {
            assertEquals("ch0 valid[$i]", 0x55.toByte(), output[i])
        }
        for (i in 0 until partialBytes) {
            assertEquals("ch1 valid[$i] (stride = returned count)", 0x55.toByte(), output[partialBytes + i])
        }
        for (i in 0 until 2 * partialBytes) {
            assertTrue("stale 0xAA leaked at $i", output[i] != 0xAA.toByte())
        }
    }

    @Test
    fun `fast-path EOF returns 0 and marks exhausted`() {
        val fake = FakeDstBridgeApi()
        fake.readScript.addLast { _ -> 0 }
        val src = source(fake)
        val delivered = src.readBytes(
            ByteArray(DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES * 2),
            DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES,
        )
        assertEquals(0, delivered)
        assertTrue(src.isExhausted)
    }

    @Test
    fun `fast-path native error throws DstDecodeFailure with native error string`() {
        val fake = FakeDstBridgeApi()
        fake.lastError = "dst_engine: frame decode rejected status=2"
        fake.readScript.addLast { _ -> -5 }
        val src = source(fake)
        try {
            src.readBytes(
                ByteArray(DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES * 2),
                DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES,
            )
            fail("Expected DstDecodeFailure on negative native return")
        } catch (e: DstDecodeFailure) {
            assertEquals(fake.lastError, e.nativeError)
            assertNotNull(e.message)
            assertTrue(
                "message must name native error code -5 (got '${e.message}')",
                e.message!!.contains("-5"),
            )
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (a) Accumulation-loop (slow) path — partial-cycle stale-tail discipline
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * (a) — the 2026-05-13 defect proof for the ACCUMULATION LOOP path.
     *
     * Caller requests 8000 bytes/channel (> EMISSION_BLOCK_BYTES). First fetch: full
     * 4096 with 0xAA. Second fetch: partial 600 with 0x55. Third fetch: empty deque → EOF.
     * Post-fix: delivered = 4096 + 600 = 4696; trailing sentinel region untouched.
     */
    // TA1 (modified in G2-A): request 8000; a full cycle then a 600 partial then EOF; asserts 4696 delivered and each channel at c * 4696.
    // TA2: the end of a DST-compressed DSD track decodes each channel from its own bytes; the right channel does not turn to noise at the end of every track (heretical lane).
    // TA3: Rite of the Unfolded Descent G2-A stride cure (DsdByteReader planar-stride contract: stride = the returned count; the pre-G2 pin used the requested stride), I8 lane parity.
    @Test
    fun `slow-path accumulates full cycle then partial — no stale tail`() {
        val fake = FakeDstBridgeApi()
        val srcBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        val partialBytes = 600
        val request = 8000

        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, 0, srcBytes, 0xAA.toByte())
            fillChannel(outBuf, 1, 0, srcBytes, 0xAA.toByte())
            srcBytes
        }
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, 0, partialBytes, 0x55)
            fillChannel(outBuf, 1, 0, partialBytes, 0x55)
            partialBytes
        }
        // Empty deque returns 0 (EOF) on the third poll.

        val src = source(fake)
        val sentinel = 0x33.toByte()
        val output = ByteArray(request * 2) { sentinel }
        val delivered = src.readBytes(output, request)

        assertEquals("delivered = 4096 + 600", srcBytes + partialBytes, delivered)
        assertTrue("partial then EOF must mark exhausted", src.isExhausted)

        // Each channel occupies [c * delivered, (c+1) * delivered): 4096 x 0xAA then 600 x 0x55 (stride = the total returned, not the requested 8000).
        for (c in 0..1) {
            val base = c * delivered
            for (i in 0 until srcBytes) assertEquals("ch$c full-cycle[$i]", 0xAA.toByte(), output[base + i])
            for (i in srcBytes until delivered) assertEquals("ch$c partial[$i]", 0x55.toByte(), output[base + i])
        }
    }

    @Test
    fun `slow-path native error throws DstDecodeFailure`() {
        val fake = FakeDstBridgeApi()
        fake.lastError = "dst_engine: cancelled"
        fake.readScript.addLast { _ -> -7 }
        val src = source(fake)
        try {
            src.readBytes(ByteArray(DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES * 2 * 2), 8000)
            fail("Expected DstDecodeFailure")
        } catch (e: DstDecodeFailure) {
            assertEquals(fake.lastError, e.nativeError)
            assertTrue(
                "message must name native error code -7 (got '${e.message}')",
                e.message?.contains("-7") == true,
            )
        }
    }

    @Test
    fun `readBytes after exhaustion short-circuits without invoking bridge`() {
        val fake = FakeDstBridgeApi()
        fake.readScript.addLast { _ -> 0 } // first call exhausts.
        val src = source(fake)
        val outBuf = ByteArray(DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES * 2)
        src.readBytes(outBuf, DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES)
        assertTrue(src.isExhausted)
        assertEquals("script must be drained after one call", 0, fake.readScript.size)
        val second = src.readBytes(outBuf, DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES)
        assertEquals(0, second)
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (c) seekTo — delegate + queue invalidation
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * (c) — seekTo delegates to the native bridge with the clamped offset, and the
     * queued emission buffer is invalidated BEFORE the native call so a post-seek read
     * triggers a fresh fetch (not stale pre-seek bytes).
     */
    @Test
    fun `seekTo delegates to bridge with clamped offset and invalidates queue`() {
        val fake = FakeDstBridgeApi()
        val srcBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES

        // Pre-seek: drain one full cycle so queued/queuedTotal would be set.
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, 0, srcBytes, 0xAA.toByte())
            fillChannel(outBuf, 1, 0, srcBytes, 0xAA.toByte())
            srcBytes
        }
        fake.seekScript.addLast(12345L)
        // Post-seek: fresh cycle 0x55. Must come from a new bridge fetch, not stale queue.
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, 0, srcBytes, 0x55)
            fillChannel(outBuf, 1, 0, srcBytes, 0x55)
            srcBytes
        }

        val src = source(fake)
        src.readBytes(ByteArray(srcBytes * 2), srcBytes) // drain cycle 1

        val landed = src.seekTo(99_999L)
        assertEquals("seek return = bridged landed offset", 12345L, landed)
        assertFalse("seekTo success must clear _isExhausted", src.isExhausted)
        // Bridge must have received the seek offset we passed.
        assertEquals("bridge received correct seek offset", 99_999L, fake.seekOffsets.last())

        val postSeekOut = ByteArray(srcBytes * 2)
        val delivered = src.readBytes(postSeekOut, srcBytes)
        assertEquals(srcBytes, delivered)
        // If queue was not invalidated, ch0[0] would still be 0xAA (stale pre-seek).
        for (i in 0 until srcBytes) {
            assertEquals("post-seek ch0[$i] must be fresh 0x55 (not stale 0xAA)", 0x55.toByte(), postSeekOut[i])
        }
    }

    @Test
    fun `seekTo negative offset is clamped to zero before bridge dispatch`() {
        val fake = FakeDstBridgeApi()
        val recordedOffsets = mutableListOf<Long>()
        val recording = object : DstBridgeApi by fake {
            override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long {
                recordedOffsets += dsdByteOffsetPerChannel
                return 0L
            }
        }
        val src = DstDecodingDsdByteSource(1L, streamInfo(), recording)
        src.seekTo(-100L)
        assertEquals("negative offset clamped to 0", 0L, recordedOffsets.single())
    }

    @Test
    fun `seekTo failure marks exhausted and throws DstDecodeFailure`() {
        val fake = FakeDstBridgeApi()
        fake.lastError = "dst_engine: seek-index build found no DSTF sub-chunks"
        fake.seekScript.addLast(-2L)
        val src = source(fake)
        try {
            src.seekTo(50_000L)
            fail("Expected DstDecodeFailure on negative seek return")
        } catch (e: DstDecodeFailure) {
            assertEquals(fake.lastError, e.nativeError)
            assertTrue(
                "message must name seek target and native code (got '${e.message}')",
                e.message?.contains("50000") == true && e.message?.contains("-2") == true,
            )
        }
        assertTrue("failed seek must mark exhausted", src.isExhausted)
    }

    @Test
    fun `seekTo cancel code throws DstSeekCancelled and does NOT mark exhausted`() {
        val fake = FakeDstBridgeApi()
        fake.seekScript.addLast(-DstNativeErrorCode.kCancelled.code)
        val srcBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        // Next read after cancel must succeed (source is not exhausted by a cancel).
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, 0, srcBytes, 0x77)
            fillChannel(outBuf, 1, 0, srcBytes, 0x77)
            srcBytes
        }
        val src = source(fake)

        var cancelled: DstSeekCancelled? = null
        try {
            src.seekTo(123_456L)
            fail("expected DstSeekCancelled")
        } catch (e: DstSeekCancelled) {
            cancelled = e
        }
        assertNotNull("DstSeekCancelled must have been thrown", cancelled)
        assertFalse("cancelled seek must NOT exhaust source (I7a)", src.isExhausted)

        val output = ByteArray(srcBytes * 2)
        val delivered = src.readBytes(output, srcBytes)
        assertEquals("read after cancel-seek must succeed", srcBytes, delivered)
    }

    // ── cancel / close discipline ────────────────────────────────────────────

    @Test
    fun `cancel forwards to native bridge`() {
        val fake = FakeDstBridgeApi()
        val src = source(fake)
        src.cancel()
        src.cancel()
        assertEquals(2, fake.cancelCount)
    }

    @Test
    fun `cancel reachable via DsdByteSource base type (HC-3 polymorphic surface)`() {
        val fake = FakeDstBridgeApi()
        val polymorphic: DsdByteSource = source(fake)
        polymorphic.cancel()
        assertEquals("cancel via base type must reach native bridge", 1, fake.cancelCount)
    }

    @Test
    fun `close is idempotent and forwards every call to the native bridge`() {
        val fake = FakeDstBridgeApi()
        val src = source(fake)
        src.close()
        src.close()
        src.close()
        assertEquals(3, fake.closeCount)
        assertTrue("close must mark exhausted", src.isExhausted)
    }
}
