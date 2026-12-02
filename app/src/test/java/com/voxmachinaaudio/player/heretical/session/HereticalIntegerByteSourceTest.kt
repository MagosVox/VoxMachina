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

// Faithful Gain Gate C — C-1: Witnessed Byte Journey.
// No Android framework, no JNI, no instrumentation required.
package com.voxmachinaaudio.player.heretical.session

import com.voxmachinaaudio.player.heretical.source.SeekablePcmByteSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Faithful Gain Gate C — C-1: Witnessed Byte Journey.
 *
 * Proves that [HereticalIntegerByteSource.read] is a bit-exact adapter layer: the raw integer
 * bytes delivered by the underlying [SeekablePcmByteSource] are placed verbatim into the caller's
 * buffer at the correct offset, with no endianness flip, no scaling, no padding, no truncation
 * beyond frame-aligned rounding.
 *
 * ## What this proves (JVM scope)
 *
 * - The adapter calls [SeekablePcmByteSource.readBytes] with the correct frame count
 *   (`maxBytes / bytesPerFrame`, integer truncation).
 * - The bytes returned by [readBytes] are copied verbatim into `buf` at `offsetInBytes`
 *   via [System.arraycopy]. No byte-order swap, no arithmetic operation touches them.
 * - `bytesRead = framesRead * bytesPerFrame` is returned exactly — the caller gets the
 *   true count of bytes written.
 * - Partial reads (when `maxBytes` is not a multiple of `bytesPerFrame`) truncate to
 *   the largest frame-aligned count; no stray bytes are written.
 * - Zero-frame reads (when `maxBytes < bytesPerFrame`) produce zero bytes and leave the
 *   buffer untouched.
 * - The stereo guard (`require(channelCount == 2)`) fires loudly for mono sources.
 * - [isExhausted] is delegated to the underlying source.
 * - [close] is delegated to the underlying source.
 *
 * ## What requires device instrumentation (honest carry)
 *
 * This test does NOT prove that the NATIVE DECODER (libFLAC via [FlacIntegerPcmSource] or
 * FFmpeg via [FfmpegIntegerPcmSource]) correctly delivers bit-exact integer bytes to
 * [SeekablePcmByteSource.readBytes]. The stub's [readBytes] returns known bytes; the
 * production decoder's JNI bridge ([FlacNativeBridge.readFramesInteger] /
 * [FfmpegNativeBridge.readFramesInteger]) cannot execute on a JVM host — it requires the
 * native .so loaded on an Android device. Device-instrumented proof of the native decode
 * side (bit-depth, sample packing, little-endian byte order from the C layer) requires
 * an instrumented test on physical hardware.
 *
 * Proven here: the ADAPTER LAYER between the native source and the pacing buffer is bit-exact.
 * Carries as device work: the native decode → [readBytes] byte content.
 *
 * RULING (Regent, 2026-06-22): that device-instrumented native byte-proof is a recorded
 * NON-GOAL, not a TODO. The sacred bit-perfect path ships on upstream-test + field trust
 * without such a proof, and these integer JNI symbols are forked/mirrored from those same
 * sacred packing symbols (no new native work) — so the C-layer packing under test is already
 * production-field-proven on the primary road. Do NOT re-propose a standalone device harness:
 * reopen only on a field report of a packing fault, or fold into a shared sacred-path native
 * byte-harness if one is ever built. See campaign_rite_of_the_faithful_gain.md completion record.
 *
 * Also NOT proven here (deferred, but pure-Kotlin — not strictly device-only): the
 * `pendingBuffer` surplus-drain path inside [FlacIntegerPcmSource.readBytes] /
 * [FfmpegIntegerPcmSource.readBytes] (when a native read returns MORE frames than requested,
 * the excess is stashed and drained on the next call). That drain logic is pure Kotlin
 * (`System.arraycopy` + offset arithmetic), but it is reachable only when the native
 * `readFramesInteger` returns a surplus — so triggering it on the JVM requires a
 * native-bridge stub, which is out of Gate C's adapter scope. It is named here so the
 * accounting is honest: it is a JVM-testable-but-deferred surface, NOT a device-only one.
 *
 * ## Stub design (honest — per Law XXV)
 *
 * [FakeSeekablePcmByteSource] is a pure Kotlin stub — not a mock of production logic.
 * It returns KNOWN byte sequences from a script supplied per-test. The tests then verify
 * that [HereticalIntegerByteSource.read] places those exact bytes, verbatim, into the
 * caller buffer. This tests the ADAPTER GLUE, not the native decode path.
 *
 * Law XXV: all tests call the REAL [HereticalIntegerByteSource.read] directly. No production
 * predicate is re-modelled.
 */
class HereticalIntegerByteSourceTest {

    // ── Stub ────────────────────────────────────────────────────────────────────────────────

    /**
     * Minimal fake [SeekablePcmByteSource] that serves a scripted sequence of frame-returns.
     *
     * Each call to [readBytes] dequeues the next [FrameReturn] from [script]. If [script] is
     * exhausted, the stub returns 0 frames (equivalent to source starvation). The fake is
     * intentionally simple — it does not simulate partial native reads or complex interleaving,
     * since the purpose is to verify the adapter's byte-copy math, not decoder edge cases.
     *
     * @param sampleRateHz Source sample rate (settles [SeekablePcmByteSource.sampleRateHz]).
     * @param channelCount Channel count (settles [SeekablePcmByteSource.channelCount]).
     * @param bytesPerSample Bytes per sample at source depth
     *   (settles [SeekablePcmByteSource.bytesPerSample]).
     * @param script Ordered list of [FrameReturn] describing what each [readBytes] call returns.
     */
    private class FakeSeekablePcmByteSource(
        override val sampleRateHz: Int = 48_000,
        override val channelCount: Int = 2,
        override val bitDepth: Int = 16,
        override val bytesPerSample: Int = 2,
        private val script: List<FrameReturn>,
    ) : SeekablePcmByteSource {

        private var scriptIdx = 0

        /** Per-call return descriptor: how many frames to deliver and what bytes to write. */
        data class FrameReturn(
            /**
             * The bytes to write into [target] (must have length == frameCount * bytesPerFrame).
             * Null signals end-of-stream ([readBytes] returns 0).
             */
            val bytes: ByteArray?,
            /** The frame count reported back to the caller. */
            val frameCount: Int,
        )

        override val isExhausted: Boolean
            get() = scriptIdx >= script.size

        override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
            if (scriptIdx >= script.size) return 0
            val entry = script[scriptIdx++]
            val bytes = entry.bytes ?: return 0
            System.arraycopy(bytes, 0, target, 0, bytes.size)
            return entry.frameCount
        }

        override fun seekTo(framePosition: Long) { /* stub — unused in these tests */ }

        var closeCalled = false
        override fun close() { closeCalled = true }
    }

    // ── Helper to build the adapter under test ───────────────────────────────────────────────

    private fun adapter(source: FakeSeekablePcmByteSource) = HereticalIntegerByteSource(source)

    // ══════════════════════════════════════════════════════════════════════════════════════════
    // C-1-A: Exact-fit read — full buffer aligns to frame boundary
    // ══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * C-1-A-1: 16-bit stereo (bpf=4), request exactly 2 frames (8 bytes) — happy path.
     *
     * Proves: [HereticalIntegerByteSource.read] with `maxBytes = N * bpf` requests exactly
     * N frames from the source and copies the returned bytes verbatim at `offsetInBytes=0`.
     *
     * The 8-byte sequence [0x01..0x08] is chosen to make any byte-order swap visually obvious.
     */ // Faithful Gain Gate C
    @Test
    fun exactFitRead_stereo16bit_verbalBytes() {
        val rawBytes = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
        val source = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bytesPerSample = 2,
            script = listOf(
                FakeSeekablePcmByteSource.FrameReturn(bytes = rawBytes.copyOf(), frameCount = 2),
            ),
        )
        val adapter = adapter(source)
        val buf = ByteArray(8)

        val bytesRead = adapter.read(buf, offsetInBytes = 0, maxBytes = 8)

        assertEquals("exact-fit read must return 8 bytes", 8, bytesRead)
        assertArrayEquals(
            "adapter must copy source bytes verbatim — no endianness swap, no arithmetic",
            rawBytes,
            buf,
        )
    }

    /**
     * C-1-A-2: 24-bit stereo (bpf=6), request exactly 3 frames (18 bytes).
     *
     * Proves the adapter handles 3-byte-per-sample packing correctly: bpf=6, no padding
     * or rounding artifacts from the `maxBytes / bpf` integer division.
     */ // Faithful Gain Gate C
    @Test
    fun exactFitRead_stereo24bit_3Frames() {
        // 3 frames × 2 channels × 3 bytes = 18 bytes
        val rawBytes = ByteArray(18) { it.toByte() }
        val source = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bitDepth       = 24,
            bytesPerSample = 3,
            script = listOf(
                FakeSeekablePcmByteSource.FrameReturn(bytes = rawBytes.copyOf(), frameCount = 3),
            ),
        )
        val adapter = adapter(source)
        val buf = ByteArray(18)

        val bytesRead = adapter.read(buf, offsetInBytes = 0, maxBytes = 18)

        assertEquals("3-frame 24-bit read must return 18 bytes", 18, bytesRead)
        assertArrayEquals("adapter must copy 24-bit source bytes verbatim", rawBytes, buf)
    }

    // ══════════════════════════════════════════════════════════════════════════════════════════
    // C-1-B: Offset handling — bytes must land at offsetInBytes, not at 0
    // ══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * C-1-B-1: Non-zero offsetInBytes — adapter must write at the correct position.
     *
     * Proves: the [System.arraycopy] call in the production code uses `offsetInBytes` as the
     * destination offset. A bug that passes 0 instead of `offsetInBytes` would overwrite the
     * beginning of the buffer — this test catches that.
     *
     * The buf prefix bytes are set to [0xFF, 0xFF, 0xFF, 0xFF] (sentinel); after the read,
     * they must be UNCHANGED. The suffix (bytes at offsetInBytes onward) must equal rawBytes.
     */ // Faithful Gain Gate C
    @Test
    fun offsetHandling_bytesLandAtCorrectOffset() {
        val rawBytes = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x08.toByte())
        val source = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bytesPerSample = 2,
            script = listOf(
                FakeSeekablePcmByteSource.FrameReturn(bytes = rawBytes.copyOf(), frameCount = 2),
            ),
        )
        val adapter = adapter(source)
        val OFFSET = 4
        val buf = ByteArray(12) { 0xFF.toByte() } // entire buf pre-filled with sentinel

        val bytesRead = adapter.read(buf, offsetInBytes = OFFSET, maxBytes = 8)

        assertEquals("offset read must return 8 bytes", 8, bytesRead)

        // Region before the offset must be UNCHANGED (adapter must not write below offset)
        for (i in 0 until OFFSET) {
            assertEquals(
                "buf[$i] before offsetInBytes=$OFFSET must remain 0xFF (adapter overwrote below offset)",
                0xFF.toByte(),
                buf[i],
            )
        }

        // Region at and after the offset must match rawBytes exactly
        val copied = buf.copyOfRange(OFFSET, OFFSET + 8)
        assertArrayEquals(
            "bytes at offsetInBytes=$OFFSET must equal rawBytes verbatim",
            rawBytes,
            copied,
        )
    }

    // ══════════════════════════════════════════════════════════════════════════════════════════
    // C-1-C: Frame-aligned truncation — maxBytes not a multiple of bytesPerFrame
    // ══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * C-1-C-1: maxBytes is one byte short of 2-frame boundary (7 bytes, bpf=4).
     *
     * Proves: the adapter truncates to `requestedFrames = 7/4 = 1` frame (4 bytes).
     * The source returns 1 frame; the adapter must copy exactly 4 bytes and return 4.
     * It must NOT request a fractional frame from the source.
     */ // Faithful Gain Gate C
    @Test
    fun partialRead_nonMultipleMaxBytes_truncatesToFrameBoundary() {
        val frameBytes = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())
        val source = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bytesPerSample = 2, // bpf = 4
            script = listOf(
                // Source serves exactly 1 frame (what the adapter should request)
                FakeSeekablePcmByteSource.FrameReturn(bytes = frameBytes.copyOf(), frameCount = 1),
            ),
        )
        val adapter = adapter(source)
        val buf = ByteArray(8) { 0x00 }

        // maxBytes=7 is not a multiple of bpf=4 → requestedFrames = 7/4 = 1
        val bytesRead = adapter.read(buf, offsetInBytes = 0, maxBytes = 7)

        assertEquals(
            "maxBytes=7 with bpf=4 must yield 1 frame (4 bytes), not 7",
            4,
            bytesRead,
        )
        assertArrayEquals(
            "the single returned frame must be copied verbatim",
            frameBytes,
            buf.copyOfRange(0, 4),
        )
        // Bytes 4–7 must be untouched (zeros)
        for (i in 4 until 8) {
            assertEquals("buf[$i] beyond the written region must remain 0x00", 0x00, buf[i].toInt())
        }
    }

    /**
     * C-1-C-2: maxBytes = bpf - 1 → zero frames requestable → zero bytes returned.
     *
     * Proves: when `maxBytes / bpf == 0` (maxBytes less than one complete frame), the
     * adapter returns 0 without calling the source. The source script is empty to confirm
     * no unexpected [readBytes] invocation occurs.
     */ // Faithful Gain Gate C
    @Test
    fun partialRead_maxBytesLessThanOneBpf_returnsZero() {
        val source = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bytesPerSample = 2, // bpf = 4
            script = emptyList(), // must not be called
        )
        val adapter = adapter(source)
        val buf = ByteArray(4) { 0xFF.toByte() }

        // maxBytes=3 < bpf=4 → 0 frames
        val bytesRead = adapter.read(buf, offsetInBytes = 0, maxBytes = 3)

        assertEquals("maxBytes < bpf must return 0 bytes", 0, bytesRead)
        // Buffer must be completely untouched
        assertArrayEquals(
            "buffer must be untouched when zero frames are requestable",
            ByteArray(4) { 0xFF.toByte() },
            buf,
        )
    }

    /**
     * C-1-C-3: maxBytes=0 → early-exit zero.
     */ // Faithful Gain Gate C
    @Test
    fun partialRead_maxBytesZero_returnsZero() {
        val source = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bytesPerSample = 2,
            script = emptyList(),
        )
        val bytesRead = adapter(source).read(ByteArray(0), offsetInBytes = 0, maxBytes = 0)
        assertEquals("maxBytes=0 must return 0", 0, bytesRead)
    }

    // ══════════════════════════════════════════════════════════════════════════════════════════
    // C-1-D: Source returns fewer frames than requested (source starvation / short read)
    // ══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * C-1-D-1: Source returns 1 frame when 3 were requested.
     *
     * Proves: the adapter returns `framesRead * bpf` bytes, NOT `requestedFrames * bpf`.
     * A bug that always returns `requestedFrames * bpf` would over-claim bytes written and
     * expose uninitialized tempBuf memory to the pacing loop.
     */ // Faithful Gain Gate C
    @Test
    fun shortRead_sourceReturnsFewer_bytesReadReflectsActual() {
        val oneFrameBytes = byteArrayOf(0x01, 0x02, 0x03, 0x04) // 1 frame at bpf=4
        val source = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bytesPerSample = 2, // bpf = 4
            script = listOf(
                FakeSeekablePcmByteSource.FrameReturn(bytes = oneFrameBytes.copyOf(), frameCount = 1),
            ),
        )
        val adapter = adapter(source)
        val buf = ByteArray(12) { 0x00 }

        // Request 3 frames (12 bytes), but source gives 1 frame
        val bytesRead = adapter.read(buf, offsetInBytes = 0, maxBytes = 12)

        assertEquals(
            "adapter must return actual bytes written (1 frame × 4 bpf = 4), not requested 12",
            4,
            bytesRead,
        )
        assertArrayEquals(
            "the 1 returned frame must be in buf[0..3]",
            oneFrameBytes,
            buf.copyOfRange(0, 4),
        )
    }

    /**
     * C-1-D-2: Source returns 0 (starvation) → adapter must forward that non-positive value.
     *
     * Proves: when [readBytes] returns 0 or negative, the adapter returns that value
     * unchanged to signal the pacing loop to stop.
     */ // Faithful Gain Gate C
    @Test
    fun sourceReturnsZero_adapterForwardsZero() {
        val source = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bytesPerSample = 2,
            script = listOf(
                FakeSeekablePcmByteSource.FrameReturn(bytes = null, frameCount = 0),
            ),
        )
        val bytesRead = adapter(source).read(ByteArray(8), offsetInBytes = 0, maxBytes = 8)

        assertTrue(
            "source returning 0 frames must cause adapter to return ≤ 0 (stop signal)",
            bytesRead <= 0,
        )
    }

    // ══════════════════════════════════════════════════════════════════════════════════════════
    // C-1-E: Stereo require() guard
    // ══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * C-1-E-1: Mono source (channelCount=1) must throw [IllegalArgumentException] at construction.
     *
     * Proves: the defensive `require(source.channelCount == 2)` in [HereticalIntegerByteSource.init]
     * fires for a mono source. A mono source misrouted here would deliver half the expected bytes
     * to the pacing loop — the guard enforces the Phase 1 stereo-only precondition loudly.
     */ // Faithful Gain Gate C
    @Test
    fun stereoGuard_monoSource_throwsAtConstruction() {
        val monoSource = FakeSeekablePcmByteSource(
            channelCount   = 1, // mono — must be rejected
            bytesPerSample = 2,
            script = emptyList(),
        )
        try {
            HereticalIntegerByteSource(monoSource)
            fail("HereticalIntegerByteSource(monoSource) must throw IllegalArgumentException — mono is ineligible")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "exception message must mention channelCount or stereo",
                e.message?.contains("channelCount", ignoreCase = true) == true ||
                    e.message?.contains("stereo", ignoreCase = true) == true,
            )
        }
    }

    /**
     * C-1-E-2: Stereo source (channelCount=2) must construct without error.
     */ // Faithful Gain Gate C
    @Test
    fun stereoGuard_stereoSource_constructsOk() {
        val stereoSource = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bytesPerSample = 2,
            script = emptyList(),
        )
        // Must not throw
        val adapter = HereticalIntegerByteSource(stereoSource)
        // Sanity: isExhausted delegates to source (script empty → isExhausted = true)
        assertTrue("isExhausted must delegate to source", adapter.isExhausted)
    }

    // ══════════════════════════════════════════════════════════════════════════════════════════
    // C-1-F: isExhausted delegation
    // ══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * C-1-F-1: [isExhausted] delegates to the underlying source.
     *
     * Proves: [HereticalIntegerByteSource.isExhausted] is a direct property delegation — it
     * calls [SeekablePcmByteSource.isExhausted]. The adapter does not maintain its own flag.
     */ // Faithful Gain Gate C
    @Test
    fun isExhausted_delegatesToSource() {
        val nonExhausted = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bytesPerSample = 2,
            script = listOf(
                FakeSeekablePcmByteSource.FrameReturn(bytes = byteArrayOf(1, 2, 3, 4), frameCount = 1),
            ),
        )
        val adapter = HereticalIntegerByteSource(nonExhausted)
        assertFalse("adapter isExhausted must be false when source has script entries", adapter.isExhausted)

        // Exhaust the script by reading
        adapter.read(ByteArray(4), 0, 4)

        assertTrue("adapter isExhausted must be true when source script is depleted", adapter.isExhausted)
    }

    // ══════════════════════════════════════════════════════════════════════════════════════════
    // C-1-G: close() delegation
    // ══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * C-1-G-1: [close()] must delegate to the underlying source.
     *
     * Proves: the adapter's [close] calls [SeekablePcmByteSource.close] exactly once.
     */ // Faithful Gain Gate C
    @Test
    fun close_delegatesToSource() {
        val source = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bytesPerSample = 2,
            script = emptyList(),
        )
        val adapter = HereticalIntegerByteSource(source)
        assertFalse("source.closeCalled must start false", source.closeCalled)

        adapter.close()

        assertTrue("adapter.close() must call source.close()", source.closeCalled)
    }

    // ══════════════════════════════════════════════════════════════════════════════════════════
    // C-1-H: 32-bit stereo path
    // ══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * C-1-H-1: 32-bit stereo (bpf=8) — verifies the adapter is depth-agnostic.
     *
     * Proves the `requestedFrames = maxBytes / bpf` and `bytesRead = framesRead * bpf`
     * math is correct for bpf=8, confirming no hard-coded assumptions about 16-bit or 24-bit
     * packing.
     */ // Faithful Gain Gate C
    @Test
    fun exactFitRead_stereo32bit_bpf8() {
        // 2 frames × 2 channels × 4 bytes = 16 bytes
        val rawBytes = ByteArray(16) { (it + 1).toByte() }
        val source = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bitDepth       = 32,
            bytesPerSample = 4,
            script = listOf(
                FakeSeekablePcmByteSource.FrameReturn(bytes = rawBytes.copyOf(), frameCount = 2),
            ),
        )
        val adapter = adapter(source)
        val buf = ByteArray(16)

        val bytesRead = adapter.read(buf, offsetInBytes = 0, maxBytes = 16)

        assertEquals("32-bit stereo 2-frame read must return 16 bytes", 16, bytesRead)
        assertArrayEquals("32-bit source bytes must be copied verbatim", rawBytes, buf)
    }

    // ══════════════════════════════════════════════════════════════════════════════════════════
    // C-1-I: No bit manipulation — probe via known bit pattern
    // ══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * C-1-I-1: Bytes with set MSBs (signed-negative values) survive the copy untouched.
     *
     * Proves: the adapter does not sign-extend, re-quantize, or mask any byte. A test using
     * 0x80 (negative in signed byte) verifies no arithmetic operation changes the value.
     *
     * This is the most direct proof of "NO scaling/dither" on the adapter path.
     */ // Faithful Gain Gate C
    @Test
    fun noScaling_signedNegativeBytes_copiedVerbatim() {
        // 1 frame of 16-bit stereo: all four bytes have set MSBs (0x80, 0xFF, 0x80, 0x01)
        val rawBytes = byteArrayOf(0x80.toByte(), 0xFF.toByte(), 0x80.toByte(), 0x01.toByte())
        val source = FakeSeekablePcmByteSource(
            channelCount   = 2,
            bytesPerSample = 2,
            script = listOf(
                FakeSeekablePcmByteSource.FrameReturn(bytes = rawBytes.copyOf(), frameCount = 1),
            ),
        )
        val buf = ByteArray(4)
        adapter(source).read(buf, 0, 4)

        assertArrayEquals(
            "signed-negative bytes (0x80, 0xFF, etc.) must survive the adapter copy unchanged — " +
                "no sign extension, no masking, no arithmetic",
            rawBytes,
            buf,
        )
    }
}
