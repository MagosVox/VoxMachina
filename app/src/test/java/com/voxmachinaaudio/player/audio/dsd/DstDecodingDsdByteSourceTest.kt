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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Crusade of the DST-Compressed Source — Gate 4: JVM byte-source behavior.
 *
 * Pins the [DstDecodingDsdByteSource] read/seek/error branches against a
 * scripted [DstBridgeApi] fake. Closes the Council P2 verification gap:
 * the existing G4 atomicity tests prove container discrimination, routing,
 * and bridge symbol shape, but never drove the byte-source's
 *  - partial-cycle EOF stale-byte discipline (field defect 2026-05-13)
 *  - queued-buffer invalidation on seek failure
 *  - native-error propagation through DstDecodeFailure
 *
 * Test corpus is JVM-only — no `System.loadLibrary`. The fake bridge
 * carries scripted return values and inspectable counters so each test
 * pins exactly one branch.
 */
class DstDecodingDsdByteSourceTest {

    // ── Fake bridge ──────────────────────────────────────────────────────────

    /**
     * Scriptable fake. [readScript] pulls one lambda per `readEmissionCycle`
     * call (returns the int result and may fill the outBuf as a side effect).
     * Empty script returns 0 (EOF). [seekScript] pulls one Long per `seekTo`.
     */
    private class FakeDstBridgeApi : DstBridgeApi {
        val readScript: ArrayDeque<(ByteArray) -> Int> = ArrayDeque()
        val seekScript: ArrayDeque<Long> = ArrayDeque()
        var lastError: String = ""
        var cancelCount = 0
        var closeCount = 0

        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int {
            val action = if (readScript.isNotEmpty()) readScript.removeFirst() else { _: ByteArray -> 0 }
            return action(outBuf)
        }
        override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long =
            if (seekScript.isNotEmpty()) seekScript.removeFirst() else 0L
        override fun cancel(handle: Long) { cancelCount++ }
        override fun close(handle: Long) { closeCount++ }
        override fun lastError(handle: Long): String = lastError
        override fun channels(handle: Long): Int = 2
        override fun dsdBitRateHz(handle: Long): Long = 2_822_400L
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun streamInfo(): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = 2,
        sampleCountPerChannel = 1_000_000L,
        dsdRate = DsdRate.DSD64,
        durationMs = 1000L,
        blockSizePerChannel = 0,
        dataOffset = 0L,
        dataSize = 1_000_000L,
        compressionType = "DST ",
    )

    private fun source(fake: FakeDstBridgeApi): DstDecodingDsdByteSource =
        DstDecodingDsdByteSource(nativeHandle = 1L, streamInfo = streamInfo(), nativeBridge = fake)

    /** Fill the per-channel region of [buf] (stereo, 4096-per-channel layout). */
    private fun fillChannel(buf: ByteArray, ch: Int, from: Int, len: Int, value: Byte) {
        val base = ch * DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        for (i in 0 until len) buf[base + from + i] = value
    }

    // ── Fast-path readBytes (caller asks for exactly EMISSION_BLOCK_BYTES) ──

    @Test
    fun `fast-path full cycle emits exact bytes and stays unexhausted`() {
        val fake = FakeDstBridgeApi()
        val srcBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        fake.readScript.addLast { outBuf ->
            // Fill ch0 with 0x11 and ch1 with 0x22 across the full cycle.
            fillChannel(outBuf, 0, 0, srcBytes, 0x11)
            fillChannel(outBuf, 1, 0, srcBytes, 0x22)
            srcBytes
        }
        val src = source(fake)
        val output = ByteArray(srcBytes * 2) // caller-side layout: [ch0 4096B][ch1 4096B]
        val delivered = src.readBytes(output, srcBytes)
        assertEquals(srcBytes, delivered)
        assertFalse("source must not flag exhausted on a full cycle", src.isExhausted)
        for (i in 0 until srcBytes) {
            assertEquals("ch0 byte $i", 0x11.toByte(), output[i])
            assertEquals("ch1 byte $i", 0x22.toByte(), output[srcBytes + i])
        }
    }

    // TA1: a full 0xAA cycle then a SHORT 600-byte 0x55 cycle (the emission buffer keeps 0xAA past byte 600) are read through the fast path; asserts the second read returns 600, the source is exhausted, channel 0 sits at
    //      output[0, 600) and channel 1 at output[600, 1200) (the planar stride EQUALS the returned count), all 0x55, and that no stale 0xAA from the reused emission buffer is anywhere in those two planes.
    //      REPLACES the pre-G2 test that pinned channel 1 at output[4096 + i], the requested stride.
    // TA2: the end of a DST-compressed DSD track decodes each channel from its own bytes (the field defect of 2026-05-13 was stale bytes bleeding into the tail; the stride defect was the right channel turning to
    //      noise at the very end of every track).
    // TA3: Rite of the Unfolded Descent G2-A "WavPack and DST short-final-read stride cure" and the DsdByteReader planar-stride contract; Scrutator G2 P1(b); the 2026-05-13 stale-tail pin is kept.
    @Test
    fun `fast-path partial cycle lays the planes out at the returned count and leaks no stale bytes`() {
        val fake = FakeDstBridgeApi()
        val srcBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        val partialBytes = 600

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

        val src = source(fake)
        src.readBytes(ByteArray(srcBytes * 2), srcBytes) // drain cycle 1

        val sentinel = 0x33.toByte()
        val output2 = ByteArray(srcBytes * 2) { sentinel }
        val delivered = src.readBytes(output2, srcBytes)

        assertEquals("partial cycle delivered byte-count", partialBytes, delivered)
        assertTrue("source must flag exhausted after a partial cycle", src.isExhausted)
        for (c in 0..1) for (i in 0 until partialBytes) {
            assertEquals("ch$c valid byte $i (stride = returned count)", 0x55.toByte(), output2[c * partialBytes + i])
        }
        for (i in 0 until 2 * partialBytes) {
            assertTrue("stale 0xAA leaked into the planes at $i", output2[i] != 0xAA.toByte())
        }
    }

    // TA1: the accumulation path, request 8000 per channel, a full 0xAA cycle then a 600-byte 0x55 cycle then EOF; asserts delivered == 4696, the source is exhausted, and that each channel occupies
    //      output[c * 4696, (c+1) * 4696): the 4096 0xAA bytes then the 600 0x55 bytes (stride = the total returned, not the requested 8000). REPLACES the pre-G2 pin of channel 1 at output[8000 + i].
    // TA2: a DST track whose last block is short keeps both channels intact through the join of its full and its partial cycle.
    // TA3: G2-A stride cure; the DsdByteReader planar-stride contract; the 2026-05-13 stale-tail pin.
    @Test
    fun `slow-path accumulates a full cycle and a partial at the stride of the total returned`() {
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
        // Third script entry omitted: the empty deque answers 0 (EOF).

        val src = source(fake)
        val output = ByteArray(request * 2) { 0x33 }
        val delivered = src.readBytes(output, request)

        assertEquals("delivered = full + partial", srcBytes + partialBytes, delivered)
        assertTrue("partial then EOF must mark exhausted", src.isExhausted)
        for (c in 0..1) {
            val base = c * delivered
            for (i in 0 until srcBytes) assertEquals("ch$c full-cycle byte $i", 0xAA.toByte(), output[base + i])
            for (i in srcBytes until delivered) assertEquals("ch$c partial-cycle byte $i", 0x55.toByte(), output[base + i])
        }
    }

    private fun streamInfoOf(channels: Int): DsdStreamInfo = DsdStreamInfo(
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

    // TA1: for five cycle shapes (one short cycle; two whole cycles then EOF; two whole + a short; a SIX-channel stream of a whole and a 2500 short cycle; four whole cycles exactly satisfying the request)
    //      scripted through the fake bridge, with cycle j / channel c / byte i = (j*17 + c*19 + i) & 0x7F and the tail past the valid count poisoned 0xEE, asserts delivered == the sum of the valid counts and
    //      that EVERY channel (including 2..5) sits at output[c * delivered, ...) and equals the cycles' bytes in order, with no 0xEE leaked.
    // TA2: a DST track of any channel count plays its last block with every channel on its own bytes, whether it ends on a whole or a partial block.
    // TA3: G2-A stride cure; the DsdByteReader planar-stride contract; cross-reader sibling of WavpackDecodingDsdByteSourceTest.readBytes_planarStrideEqualsTheReturnedCount_forEveryCycleShape.
    @Test
    fun `planar stride equals the returned count for every cycle shape and channel count`() {
        data class Shape(val valid: List<Int>, val channels: Int, val requestBlocks: Int)
        val shapes = listOf(
            Shape(listOf(1500), 2, 1),
            Shape(listOf(4096, 4096), 2, 4),
            Shape(listOf(4096, 4096, 1500), 2, 4),
            Shape(listOf(4096, 2500), 6, 4),
            Shape(listOf(4096, 4096, 4096, 4096), 2, 4),
        )
        for (s in shapes) {
            val fake = FakeDstBridgeApi()
            s.valid.forEachIndexed { j, v ->
                fake.readScript.addLast { outBuf ->
                    java.util.Arrays.fill(outBuf, 0xEE.toByte())
                    for (c in 0 until s.channels) for (i in 0 until v) {
                        outBuf[c * DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES + i] = ((j * 17 + c * 19 + i) and 0x7F).toByte()
                    }
                    v
                }
            }
            val src = DstDecodingDsdByteSource(nativeHandle = 1L, streamInfo = streamInfoOf(s.channels), nativeBridge = fake)
            val request = s.requestBlocks * DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
            val out = ByteArray(s.channels * request)
            val delivered = src.readBytes(out, request)
            assertEquals("$s: delivered", s.valid.sum(), delivered)
            for (c in 0 until s.channels) {
                var k = 0
                s.valid.forEachIndexed { j, v ->
                    for (i in 0 until v) {
                        assertEquals("$s ch$c byte $k (stride must be the returned count)", ((j * 17 + c * 19 + i) and 0x7F).toByte(), out[c * delivered + k])
                        k++
                    }
                }
            }
            for (i in 0 until s.channels * delivered) assertTrue("$s: stale 0xEE at $i", out[i] != 0xEE.toByte())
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
    fun `fast-path native error throws DstDecodeFailure carrying the native error string`() {
        val fake = FakeDstBridgeApi()
        fake.lastError = "dst_engine: FrameDecoder rejected DST frame: status=2"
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
                "exception message must name the native error code -5 (got: '${e.message}')",
                e.message!!.contains("-5"),
            )
        }
    }

    // ── Slow-path readBytes (multi-cycle accumulation) ──────────────────────


    @Test
    fun `slow-path native error throws DstDecodeFailure carrying the native error string`() {
        val fake = FakeDstBridgeApi()
        fake.lastError = "dst_engine: cancelled"
        fake.readScript.addLast { _ -> -7 }
        val src = source(fake)
        try {
            // Request larger than one cycle to force the slow path.
            src.readBytes(ByteArray(DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES * 2 * 2), 8000)
            fail("Expected DstDecodeFailure on negative native return")
        } catch (e: DstDecodeFailure) {
            assertEquals(fake.lastError, e.nativeError)
            assertTrue(
                "exception message must name the native error code -7 (got: '${e.message}')",
                (e.message ?: "").contains("-7"),
            )
        }
    }

    // ── Exhaustion stickiness ───────────────────────────────────────────────

    @Test
    fun `readBytes after exhaustion returns 0 without invoking the bridge`() {
        val fake = FakeDstBridgeApi()
        fake.readScript.addLast { _ -> 0 } // first call exhausts.
        val src = source(fake)
        val outBuf = ByteArray(DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES * 2)
        src.readBytes(outBuf, DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES) // drains EOF
        assertTrue(src.isExhausted)
        assertEquals(0, fake.readScript.size)
        // Second call must short-circuit at the _isExhausted check — no further
        // bridge invocation (would throw NoSuchElementException if the deque
        // were polled).
        val secondCall = src.readBytes(outBuf, DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES)
        assertEquals(0, secondCall)
    }

    // ── seekTo discipline ───────────────────────────────────────────────────

    @Test
    fun `seekTo success returns landed offset, invalidates queue, clears exhausted`() {
        val fake = FakeDstBridgeApi()
        val srcBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        // Pre-seek: drain a full cycle so queued/queuedTotal would be set if not
        // for the seek invalidation (queued advances to srcBytes after the read).
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, 0, srcBytes, 0xAA.toByte())
            fillChannel(outBuf, 1, 0, srcBytes, 0xAA.toByte())
            srcBytes
        }
        fake.seekScript.addLast(12345L)
        // Post-seek read: fresh cycle filled 0x55. If the seek invalidated the
        // queue correctly, this read must trigger a NEW bridge fetch.
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, 0, srcBytes, 0x55)
            fillChannel(outBuf, 1, 0, srcBytes, 0x55)
            srcBytes
        }

        val src = source(fake)
        src.readBytes(ByteArray(srcBytes * 2), srcBytes) // drain cycle 1

        val landed = src.seekTo(99_999L)
        assertEquals(12345L, landed)
        assertFalse("seekTo success must clear _isExhausted", src.isExhausted)

        val postSeekOut = ByteArray(srcBytes * 2)
        val delivered = src.readBytes(postSeekOut, srcBytes)
        assertEquals(srcBytes, delivered)
        // Post-seek bytes must be 0x55 (fresh fetch), NOT 0xAA (queued bytes from
        // the pre-seek cycle — would prove the queue was not invalidated).
        for (i in 0 until srcBytes) {
            assertEquals("post-seek ch0 byte $i", 0x55.toByte(), postSeekOut[i])
        }
    }

    @Test
    fun `seekTo failure throws DstDecodeFailure and marks exhausted`() {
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
                "exception message must name the seek target and native code (got: '${e.message}')",
                (e.message ?: "").contains("50000") && (e.message ?: "").contains("-2"),
            )
        }
        assertTrue("failed seek must leave source exhausted (caller-retry returns 0)", src.isExhausted)
    }

    @Test
    fun `seekTo coerces negative offset to zero before dispatching to bridge`() {
        val fake = FakeDstBridgeApi()
        // Capture the offset the bridge actually sees.
        var observedOffset: Long = Long.MIN_VALUE
        val recordingFake = object : DstBridgeApi by fake {
            override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long {
                observedOffset = dsdByteOffsetPerChannel
                return 0L
            }
        }
        val src = DstDecodingDsdByteSource(
            nativeHandle = 1L,
            streamInfo = streamInfo(),
            nativeBridge = recordingFake,
        )
        src.seekTo(-42L)
        assertEquals("negative offset must be coerced to 0", 0L, observedOffset)
    }

    // ── close discipline ────────────────────────────────────────────────────

    @Test
    fun `close is idempotent and forwards every call to the native bridge`() {
        val fake = FakeDstBridgeApi()
        val src = source(fake)
        src.close()
        src.close()
        src.close()
        // Source contract: idempotent at the JVM level. Each call forwards to
        // bridge.close (the bridge itself is responsible for native idempotency).
        assertEquals(3, fake.closeCount)
        assertTrue("close must mark exhausted", src.isExhausted)
    }

    @Test
    fun `cancel forwards to native bridge`() {
        val fake = FakeDstBridgeApi()
        val src = source(fake)
        src.cancel()
        src.cancel()
        assertEquals(2, fake.cancelCount)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Six Closures HC-3 / HC-4 — polymorphic cancel reach + cancel ≠ exhausted
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * G2-T3 — cancel surface is reachable through the base [DsdByteSource] type
     * (open method introduced for HC-3). A variable typed as the base class
     * still forwards into the native bridge.
     */
    @Test
    fun `G2-T3 cancel reachable via base DsdByteSource type`() {
        val fake = FakeDstBridgeApi()
        val polymorphic: DsdByteSource = source(fake)
        polymorphic.cancel()
        assertEquals(
            "cancel() via DsdByteSource base type must reach native bridge",
            1, fake.cancelCount,
        )
    }

    /**
     * G2-T5b — a cancelled seek throws [DstSeekCancelled] WITHOUT marking the
     * source exhausted (I7a). A subsequent read against the same source must
     * succeed because cancellation is not exhaustion.
     */
    @Test
    fun `G2-T5b cancel during seek does not exhaust source`() {
        val fake = FakeDstBridgeApi()
        // Native returns -8L (kCancelled).
        fake.seekScript.addLast(-DstNativeErrorCode.kCancelled.code)
        // Next read returns a full cycle so we can verify the source is still alive.
        val srcBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, 0, srcBytes, 0x77)
            fillChannel(outBuf, 1, 0, srcBytes, 0x77)
            srcBytes
        }
        val src = source(fake)

        var threw: DstSeekCancelled? = null
        try {
            src.seekTo(123_456L)
            fail("expected DstSeekCancelled")
        } catch (e: DstSeekCancelled) {
            threw = e
        }
        assertNotNull(threw)
        assertFalse(
            "cancelled seek MUST NOT mark source exhausted (I7a)",
            src.isExhausted,
        )

        val output = ByteArray(srcBytes * 2)
        val delivered = src.readBytes(output, srcBytes)
        assertEquals(
            "subsequent read must succeed after cancelled seek",
            srcBytes, delivered,
        )
    }
}
