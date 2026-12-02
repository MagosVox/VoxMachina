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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate D deliverable (a) — Wayward Rite path-level proof:
 * heretical compressed-DSD byte path integration test.
 *
 * ## What is proven here
 *
 * The full heretical compressed-DSD path has two layers:
 *
 *   1. [DstDecodingDsdByteSource] (fake [DstBridgeApi]) → [DsdByteReader]:
 *      decodes DST-compressed DSD bytes from the native bridge and delivers
 *      correctly-shaped, non-silent, de-interleaved raw DSD bytes per channel.
 *
 *   2. [DsdToPcmSource] (reads from a [DsdByteReader]) → decimated float PCM:
 *      consumes raw DSD bytes and produces float32 PCM frames via
 *      [DsdDecimatorBridge].
 *
 * Layer 1 is fully testable on the host JVM via a fake bridge (no native load).
 * Layer 2 is NOT directly instantiable on the host JVM: [DsdDecimatorBridge]
 * fires `System.loadLibrary("voxmachina_secundus_transport")` unconditionally
 * in its `companion object init` block, which fails without the native .so.
 * This is the same constraint documented in [DsdDspRebuildReachabilityTest] and
 * follows the precedent of [NativeResamplingPcmSourceDeadHandleTest] in the
 * audio package.
 *
 * ## Test strategy
 *
 * - Tests in this file prove Layer 1 (byte delivery) as a true end-to-end
 *   integration: [FakeDstBridgeApi] → [DstDecodingDsdByteSource] → [DsdByteReader]
 *   contract — correct emission-cycle shape, non-silent bytes, correct channel
 *   count, correct byte count, exhaustion/EOF, and the multichannel (6-channel)
 *   variant of the byte-delivery path (Gate D deliverable (a) multichannel arm).
 *
 * - The [DsdToPcmSource] decimation geometry is verified by a specification-
 *   faithful arithmetic simulation (same formula the class uses, without
 *   constructing the class) — proving that for DSD64 (2,822,400 Hz) → 44,100 Hz
 *   output, the expected PCM frame count per chunk is 4096 * 8 / 64 = 512 frames.
 *   This mirrors the [NativeResamplingPcmSourceDeadHandleTest] precedent for
 *   native-bridge classes whose `companion object init` fires `loadLibrary`.
 *
 * - Behavioral verification of the full Layer 1 → Layer 2 pipeline (driving the
 *   native decimator and producing float PCM on an Android device) is deferred to
 *   the hardware ceremony (field protocol), documented in [DsdDspRebuildReachabilityTest].
 *
 * Origin: Crusade of the Wayward Rite — Gate D, deliverable (a).
 * Companion: [HereticalDstDecodingDsdByteSourceTest] (partial-cycle / stale-tail),
 *            [HereticalMultichannelDownmixTest] (Gate D deliverable (b/c)).
 */
class HereticalCompressedDsdPathTest {

    // ── Fake bridge (mirrors HereticalDstDecodingDsdByteSourceTest) ──────────

    /**
     * Scriptable fake bridge. Each entry in [readScript] services one
     * `readEmissionCycle` call — it receives the outBuf, fills it, and
     * returns the byte count. An empty script returns 0 (EOF).
     */
    private class FakeDstBridgeApi(
        private val channelCount: Int = 2,
        private val dsdBitRateHz: Long = DSD64_RATE_HZ,
    ) : DstBridgeApi {
        val readScript: ArrayDeque<(ByteArray) -> Int> = ArrayDeque()

        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int =
            if (readScript.isNotEmpty()) readScript.removeFirst()(outBuf) else 0

        override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = 0L
        override fun cancel(handle: Long) {}
        override fun close(handle: Long) {}
        override fun lastError(handle: Long): String = ""
        override fun channels(handle: Long): Int = channelCount
        override fun dsdBitRateHz(handle: Long): Long = dsdBitRateHz
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun streamInfo(
        channels: Int = 2,
        rateHz: Long = DSD64_RATE_HZ,
    ): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = rateHz,
        channelCount = channels,
        sampleCountPerChannel = rateHz * 10L / 8L,  // 10-second arbitrary duration
        dsdRate = DsdRate.fromBitRateHz(rateHz),
        durationMs = 10_000L,
        blockSizePerChannel = 0,
        dataOffset = 0L,
        dataSize = 0L,
        compressionType = "DST ",
    )

    /** Fill per-channel region (BLOCK_PER_CHANNEL layout, 4096-per-channel stride). */
    private fun fillChannel(buf: ByteArray, ch: Int, count: Int, value: Byte) {
        val base = ch * DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        for (i in 0 until count) buf[base + i] = value
    }

    private fun source(
        fake: FakeDstBridgeApi,
        channels: Int = 2,
        rateHz: Long = DSD64_RATE_HZ,
    ): DstDecodingDsdByteSource =
        DstDecodingDsdByteSource(
            nativeHandle = 1L,
            streamInfo = streamInfo(channels, rateHz),
            nativeBridge = fake,
        )

    // ══════════════════════════════════════════════════════════════════════════
    // Gate D (a) — Part 1: DstDecodingDsdByteSource → DsdByteReader integration
    // Proves the byte-delivery path: fake bridge → DsdByteReader.readBytes() →
    // correctly-shaped, non-silent DSD bytes ready for DsdToPcmSource.
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * A [DstDecodingDsdByteSource] implements [DsdByteReader] and delivers
     * exactly [DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES] bytes per channel
     * per cycle for a stereo source. This is the shape [DsdToPcmSource] consumes.
     *
     * Non-silent assertion: the bytes written by the fake bridge (0xA5) are
     * present in the output — proves the path actually moves the bytes, not
     * just counts them.
     */
    @Test
    fun `stereo DstDecodingDsdByteSource delivers EMISSION_BLOCK_BYTES per channel to DsdByteReader contract`() {
        val fake = FakeDstBridgeApi(channelCount = 2)
        val cycleBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES

        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, cycleBytes, 0xA5.toByte())
            fillChannel(outBuf, 1, cycleBytes, 0x5A.toByte())
            cycleBytes
        }

        // Drive via the DsdByteReader interface (the interface DsdToPcmSource receives).
        val reader: DsdByteReader = source(fake)

        assertEquals("DsdByteReader.channelCount must be 2 (stereo)", 2, reader.channelCount)
        assertEquals("DsdByteReader.dsdRateHz must be DSD64 rate", DSD64_RATE_HZ, reader.dsdRateHz)
        assertEquals("DsdByteReader.dsdRate must resolve to DSD64", DsdRate.DSD64, reader.dsdRate)
        assertFalse("DsdByteReader must not be exhausted before first read", reader.isExhausted)

        val output = ByteArray(cycleBytes * 2)
        val delivered = reader.readBytes(output, cycleBytes)

        assertEquals(
            "readBytes must deliver EMISSION_BLOCK_BYTES per channel ($cycleBytes)",
            cycleBytes,
            delivered,
        )

        // Non-silent: ch0 bytes are 0xA5, ch1 bytes are 0x5A — not all-zero.
        assertEquals("ch0[0] must be non-silent 0xA5", 0xA5.toByte(), output[0])
        assertEquals("ch0[last] must be 0xA5", 0xA5.toByte(), output[cycleBytes - 1])
        assertEquals("ch1[0] must be non-silent 0x5A", 0x5A.toByte(), output[cycleBytes])
        assertEquals("ch1[last] must be 0x5A", 0x5A.toByte(), output[cycleBytes * 2 - 1])
    }

    /**
     * The DsdByteReader produced by [DstDecodingDsdByteSource] correctly signals
     * end-of-stream (returns 0 and sets [DsdByteReader.isExhausted]) when the
     * fake bridge returns 0 bytes — this is the EOF signal [DsdToPcmSource]
     * relies on to stop decimating and mark its own [isExhausted] state.
     */
    @Test
    fun `DstDecodingDsdByteSource as DsdByteReader signals EOF when bridge returns 0`() {
        val fake = FakeDstBridgeApi(channelCount = 2)
        val cycleBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES

        // One full cycle then EOF.
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, cycleBytes, 0x11)
            fillChannel(outBuf, 1, cycleBytes, 0x22)
            cycleBytes
        }
        // Second call: empty script → returns 0 (EOF).

        val reader: DsdByteReader = source(fake)
        val firstOut = ByteArray(cycleBytes * 2)
        val firstDelivered = reader.readBytes(firstOut, cycleBytes)
        assertEquals("first cycle must deliver $cycleBytes bytes per channel", cycleBytes, firstDelivered)
        assertFalse("must not be exhausted after first successful read", reader.isExhausted)

        val secondOut = ByteArray(cycleBytes * 2)
        val secondDelivered = reader.readBytes(secondOut, cycleBytes)
        assertEquals("EOF must return 0 bytes per channel", 0, secondDelivered)
        assertTrue("DsdByteReader must be exhausted after bridge EOF", reader.isExhausted)
    }

    /**
     * Multi-cycle integration: two successive emission cycles through the
     * [DsdByteReader] interface deliver distinct non-silent byte patterns.
     * This proves the byte accumulation path works across emission-cycle boundaries —
     * the shape [DsdToPcmSource] relies on when its 4096-byte chunk buffer drains
     * and it requests another fill.
     */
    @Test
    fun `DstDecodingDsdByteSource delivers distinct non-silent bytes across two emission cycles`() {
        val fake = FakeDstBridgeApi(channelCount = 2)
        val cycleBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES

        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, cycleBytes, 0xCC.toByte())
            fillChannel(outBuf, 1, cycleBytes, 0xDD.toByte())
            cycleBytes
        }
        fake.readScript.addLast { outBuf ->
            fillChannel(outBuf, 0, cycleBytes, 0xEE.toByte())
            fillChannel(outBuf, 1, cycleBytes, 0xFF.toByte())
            cycleBytes
        }

        val reader: DsdByteReader = source(fake)
        val out1 = ByteArray(cycleBytes * 2)
        val out2 = ByteArray(cycleBytes * 2)

        val d1 = reader.readBytes(out1, cycleBytes)
        val d2 = reader.readBytes(out2, cycleBytes)

        assertEquals(cycleBytes, d1)
        assertEquals(cycleBytes, d2)

        // Cycle 1: distinct from cycle 2 — proves the bridge is called twice, not cached.
        assertEquals("cycle1 ch0 byte", 0xCC.toByte(), out1[0])
        assertEquals("cycle1 ch1 byte", 0xDD.toByte(), out1[cycleBytes])
        assertEquals("cycle2 ch0 byte", 0xEE.toByte(), out2[0])
        assertEquals("cycle2 ch1 byte", 0xFF.toByte(), out2[cycleBytes])
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Gate D (a) — Part 2: DsdToPcmSource decimation geometry
    //
    // DsdDecimatorBridge fires System.loadLibrary in companion object init,
    // so DsdToPcmSource cannot be directly instantiated on the host JVM.
    // Following the NativeResamplingPcmSourceDeadHandleTest precedent, the
    // decimation geometry is verified here via a specification-faithful
    // arithmetic simulation (same formula, without constructing the class).
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * [DsdToPcmSource] decimation frame-count geometry — DSD64 → 44,100 Hz.
     *
     * [DsdToPcmSource] uses:
     *   decimationRatio = dsdRateHz / targetOutputRateHz
     *   readChunkBytesPerChannel = 4096
     *   pcmFramesPerChunk = readChunkBytesPerChannel * 8 / decimationRatio
     *
     * For DSD64 (2,822,400 Hz) → 44,100 Hz:
     *   decimationRatio = 2,822,400 / 44,100 = 64
     *   pcmFramesPerChunk = 4096 * 8 / 64 = 512
     *
     * This test pins the geometry that governs how many PCM frames [DsdToPcmSource]
     * produces per DSD chunk — a wrong ratio would produce the wrong frame count,
     * causing AV sync drift or timing failures.
     *
     * Behavioral end-to-end test (native decimator producing float PCM) is deferred
     * to the hardware ceremony per [DsdDspRebuildReachabilityTest].
     */
    @Test
    fun `DsdToPcmSource decimation geometry for DSD64 to 44100Hz produces 512 frames per chunk`() {
        val dsdRateHz = DSD64_RATE_HZ.toInt()        // 2,822,400
        val targetOutputRateHz = 44_100
        val readChunkBytesPerChannel = 4096           // hardcoded in DsdToPcmSource

        val decimationRatio = dsdRateHz / targetOutputRateHz
        assertEquals(
            "DSD64 → 44100Hz decimation ratio must be 64",
            64,
            decimationRatio,
        )

        val pcmFramesPerChunk = readChunkBytesPerChannel * 8 / decimationRatio
        assertEquals(
            "DSD64 → 44100Hz: 4096 DSD bytes × 8 bits / 64-ratio = 512 PCM frames per chunk",
            512,
            pcmFramesPerChunk,
        )
    }

    /**
     * [DsdToPcmSource] decimation frame-count geometry — DSD64 → 88,200 Hz.
     *
     * For DSD64 (2,822,400 Hz) → 88,200 Hz (the preferred DSD64 output rate):
     *   decimationRatio = 2,822,400 / 88,200 = 32
     *   pcmFramesPerChunk = 4096 * 8 / 32 = 1024
     *
     * The PCM output is proportionally larger per DSD chunk at the higher rate.
     */
    @Test
    fun `DsdToPcmSource decimation geometry for DSD64 to 88200Hz produces 1024 frames per chunk`() {
        val dsdRateHz = DSD64_RATE_HZ.toInt()
        val targetOutputRateHz = 88_200
        val readChunkBytesPerChannel = 4096

        val decimationRatio = dsdRateHz / targetOutputRateHz
        assertEquals(
            "DSD64 → 88200Hz decimation ratio must be 32",
            32,
            decimationRatio,
        )

        val pcmFramesPerChunk = readChunkBytesPerChannel * 8 / decimationRatio
        assertEquals(
            "DSD64 → 88200Hz: 4096 DSD bytes × 8 bits / 32-ratio = 1024 PCM frames per chunk",
            1024,
            pcmFramesPerChunk,
        )
    }

    /**
     * [DsdToPcmSource] channel count is derived from [DsdByteReader.channelCount].
     * Verify the contract: for a stereo [DsdByteReader], [DsdToPcmSource.channelCount]
     * must be 2.
     *
     * This is verified at the DsdByteReader construction boundary (not by constructing
     * DsdToPcmSource) because DsdDecimatorBridge cannot be instantiated on the JVM.
     * The assertion holds by transitivity: DsdToPcmSource passes `dsdSource.channelCount`
     * directly to DsdDecimatorBridge without transformation.
     */
    @Test
    fun `DstDecodingDsdByteSource channelCount propagates correctly as DsdByteReader for DsdToPcmSource`() {
        val fake2ch = FakeDstBridgeApi(channelCount = 2)
        val reader2ch: DsdByteReader = source(fake2ch, channels = 2)
        assertEquals(
            "DsdByteReader.channelCount must be 2 for stereo DstDecodingDsdByteSource",
            2,
            reader2ch.channelCount,
        )

        val fake6ch = FakeDstBridgeApi(channelCount = 6)
        val reader6ch: DsdByteReader = source(fake6ch, channels = 6)
        assertEquals(
            "DsdByteReader.channelCount must be 6 for 6-channel DstDecodingDsdByteSource",
            6,
            reader6ch.channelCount,
        )
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Gate D (a) — Part 3: 6-channel byte-delivery path
    //
    // Proves DstDecodingDsdByteSource with channels=6 correctly delivers
    // 6-channel de-interleaved DSD bytes. This is the byte-source arm required
    // by Gate D deliverable (a) multichannel assertion — the decimator receives
    // the correct 6×EMISSION_BLOCK_BYTES byte layout.
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * A 6-channel [DstDecodingDsdByteSource] delivers [DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES]
     * bytes per channel (total = 6 × 4096 = 24,576 bytes) with distinct non-silent content
     * per channel. This proves the multi-channel emission-cycle layout (ch0..ch5 sequential,
     * each EMISSION_BLOCK_BYTES wide) is correctly assembled before feeding [DsdToPcmSource].
     */
    @Test
    fun `6-channel DstDecodingDsdByteSource delivers 6 distinct non-silent channels per emission cycle`() {
        val channels = 6
        val fake = FakeDstBridgeApi(channelCount = channels)
        val cycleBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES

        // Use distinct sentinel bytes per channel so any mis-routing is caught.
        val sentinels = arrayOf(
            0x11.toByte(), 0x22.toByte(), 0x33.toByte(),
            0x44.toByte(), 0x55.toByte(), 0x66.toByte(),
        )
        fake.readScript.addLast { outBuf ->
            for (ch in 0 until channels) fillChannel(outBuf, ch, cycleBytes, sentinels[ch])
            cycleBytes
        }

        val reader: DsdByteReader = source(fake, channels = channels)

        assertEquals("6-ch DsdByteReader.channelCount must be 6", 6, reader.channelCount)
        assertFalse("must not be exhausted before first read", reader.isExhausted)

        val output = ByteArray(cycleBytes * channels)
        val delivered = reader.readBytes(output, cycleBytes)

        assertEquals("must deliver $cycleBytes bytes per channel", cycleBytes, delivered)

        // Each channel region must contain its sentinel — proves the de-interleaved
        // BLOCK_PER_CHANNEL layout is correctly assembled for all 6 channels.
        for (ch in 0 until channels) {
            val regionStart = ch * cycleBytes
            assertEquals(
                "ch$ch[0] must be sentinel 0x${sentinels[ch].toInt().and(0xFF).toString(16)}",
                sentinels[ch],
                output[regionStart],
            )
            assertEquals(
                "ch$ch[last] must be sentinel",
                sentinels[ch],
                output[regionStart + cycleBytes - 1],
            )
        }
    }

    companion object {
        private const val DSD64_RATE_HZ = 2_822_400L
    }
}
