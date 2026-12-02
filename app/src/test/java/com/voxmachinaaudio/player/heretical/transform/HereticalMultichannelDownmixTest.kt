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

package com.voxmachinaaudio.player.heretical.transform

import com.voxmachinaaudio.player.heretical.dsd.DsdBitOrder
import com.voxmachinaaudio.player.heretical.dsd.DsdByteReader
import com.voxmachinaaudio.player.heretical.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.heretical.dsd.DsdRate
import com.voxmachinaaudio.player.heretical.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.heretical.dsd.DstBridgeApi
import com.voxmachinaaudio.player.heretical.dsd.DstDecodingDsdByteSource
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Gate D deliverable (b) + (c) — Wayward Rite path-level proof:
 * heretical multichannel decimator and 5.1→stereo downmix value-level tests.
 *
 * ## Deliverable (b): 6-channel decimator byte-source path
 *
 * Proves a 6-channel [DstDecodingDsdByteSource] (driven by a fake [DstBridgeApi])
 * yields 6-channel output from the [DsdByteReader] interface — the shape that a
 * [com.voxmachinaaudio.player.heretical.dsd.DsdToPcmSource] with `numChannels=6`
 * would receive. This test drives the byte-source layer of the 6-channel decimation
 * path end-to-end (fake bridge → DsdByteReader → channelCount==6 output).
 *
 * Note: Full behavioral end-to-end test through [com.voxmachinaaudio.player.heretical.dsd.DsdDecimatorBridge]
 * to float PCM is deferred to the hardware ceremony because [com.voxmachinaaudio.player.heretical.dsd.DsdDecimatorBridge]
 * fires `System.loadLibrary` in its `companion object init` — not instantiable on the
 * host JVM. The byte-source layer is the JVM-testable boundary.
 *
 * ## Deliverable (c): 5.1→stereo downmix value-level proof
 *
 * Proves that a controlled 6-channel PCM frame in **WAVEX channel order
 * (L, R, C, LFE, LS, RS)** flows through [MultichannelToStereoPcmSource]
 * with [ChannelLayout.FIVE_POINT_ONE] and produces stereo output samples
 * that EXACTLY match the expected matrix result from [DownmixCoefficients]:
 *
 *   L_out = L + CENTER_ATTEN × C + SURROUND_ATTEN × LS
 *   R_out = R + CENTER_ATTEN × C + SURROUND_ATTEN × RS
 *   LFE (index 3) is explicitly dropped.
 *
 * This proves the downmix ARITHMETIC is correct, not just that channelCount == 2.
 *
 * ## Channel-order assumption
 *
 * **This test assumes WAVEX channel order: L, R, C, LFE, LS, RS (indices 0–5).**
 * This is the order declared in [ChannelLayout.FIVE_POINT_ONE] and
 * [DownmixCoefficients]. The Senioris is disclosing the channel-order
 * limitation separately; this test pins correctness UNDER the assumed order.
 * If a source uses a different channel order (e.g. SMPTE 5.1), the downmix
 * coefficients will be applied to wrong channels — that is an out-of-scope
 * channel-reordering concern, not a defect in the downmix arithmetic.
 *
 * Origin: Crusade of the Wayward Rite — Gate D, deliverables (b) and (c).
 * Companion: [HereticalCompressedDsdPathTest] (Gate D deliverable (a)),
 *            [ChannelConformReachabilityTest] (routing / type dispatch).
 */
class HereticalMultichannelDownmixTest {

    // ── Fake DstBridgeApi for deliverable (b) ─────────────────────────────────

    private class FakeSixChannelBridge : DstBridgeApi {
        val readScript: ArrayDeque<(ByteArray) -> Int> = ArrayDeque()
        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int =
            if (readScript.isNotEmpty()) readScript.removeFirst()(outBuf) else 0
        override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = 0L
        override fun cancel(handle: Long) {}
        override fun close(handle: Long) {}
        override fun lastError(handle: Long): String = ""
        override fun channels(handle: Long): Int = 6
        override fun dsdBitRateHz(handle: Long): Long = 2_822_400L
    }

    private fun sixChannelStreamInfo(): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = 6,
        sampleCountPerChannel = 2_822_400L / 8L * 10L,
        dsdRate = DsdRate.DSD64,
        durationMs = 10_000L,
        blockSizePerChannel = 0,
        dataOffset = 0L,
        dataSize = 0L,
        compressionType = "DST ",
    )

    private fun fillChannel(buf: ByteArray, ch: Int, count: Int, value: Byte) {
        val base = ch * DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES
        for (i in 0 until count) buf[base + i] = value
    }

    // ── Fake PcmFloatSource for deliverable (c) ────────────────────────────────

    /**
     * Deterministic fake [PcmFloatSource] emitting a fixed list of interleaved frames.
     * Used to supply controlled per-channel sample values to [MultichannelToStereoPcmSource].
     */
    private class FakeMultichannelSource(
        override val channelCount: Int,
        private val frames: List<FloatArray>,
        override val sampleRateHz: Int = 48_000,
        override val sourceBitDepth: Int = 32,
    ) : PcmFloatSource {
        private var pos = 0
        var closed = false
            private set
        override val isExhausted: Boolean get() = pos >= frames.size

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (pos >= frames.size) return 0
            val available = minOf(requestedFrames, frames.size - pos)
            var outIdx = 0
            for (f in pos until pos + available) {
                for (s in frames[f]) target[outIdx++] = s
            }
            pos += available
            return available
        }

        override fun close() { closed = true }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Deliverable (b): 6-channel DstDecodingDsdByteSource as DsdByteReader
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Gate D (b): a 6-channel [DstDecodingDsdByteSource] (fake bridge emission)
     * yields [DsdByteReader.channelCount] == 6 and delivers
     * [DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES] bytes for each of the 6
     * channels with distinct non-silent content per channel.
     *
     * This is the byte-input shape a [com.voxmachinaaudio.player.heretical.dsd.DsdToPcmSource]
     * constructed with `numChannels=6` would receive from its upstream [DsdByteReader].
     * The test proves the 6-channel path through the byte-source layer is correct
     * before the native decimator receives the bytes.
     */
    @Test
    fun `6ch DstDecodingDsdByteSource as DsdByteReader yields channelCount 6 and correct emission shape`() {
        val channels = 6
        val bridge = FakeSixChannelBridge()
        val cycleBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES

        // Distinct sentinel per channel to catch any channel-region mis-assignment.
        val sentinels = byteArrayOf(
            0x10, 0x20, 0x30, 0x40, 0x50, 0x60,
        )
        bridge.readScript.addLast { outBuf ->
            for (ch in 0 until channels) fillChannel(outBuf, ch, cycleBytes, sentinels[ch])
            cycleBytes
        }

        val source = DstDecodingDsdByteSource(
            nativeHandle = 1L,
            streamInfo = sixChannelStreamInfo(),
            nativeBridge = bridge,
        )

        // Assert channelCount at the DsdByteReader interface — this is the value
        // DsdToPcmSource reads as `dsdSource.channelCount` and passes to
        // DsdDecimatorBridge(numChannels=...).
        val reader: DsdByteReader = source
        assertEquals(
            "6-channel DsdByteReader.channelCount must be 6 — " +
                "DsdToPcmSource passes this to DsdDecimatorBridge(numChannels)",
            6,
            reader.channelCount,
        )
        assertFalse("reader must not be exhausted before first read", reader.isExhausted)

        val output = ByteArray(cycleBytes * channels)
        val delivered = reader.readBytes(output, cycleBytes)

        assertEquals(
            "readBytes must deliver $cycleBytes bytes per channel for 6ch source",
            cycleBytes,
            delivered,
        )

        // All 6 channels must carry distinct non-silent content.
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

    /**
     * Gate D (b) — multi-cycle: a 6-channel source delivers fresh bytes across
     * two successive emission cycles. Proves the byte accumulation path for the
     * 6-channel case across cycle boundaries.
     */
    @Test
    fun `6ch DstDecodingDsdByteSource delivers fresh non-silent bytes across two emission cycles`() {
        val channels = 6
        val bridge = FakeSixChannelBridge()
        val cycleBytes = DstDecodingDsdByteSource.EMISSION_BLOCK_BYTES

        bridge.readScript.addLast { outBuf ->
            for (ch in 0 until channels) fillChannel(outBuf, ch, cycleBytes, (0xA0 + ch).toByte())
            cycleBytes
        }
        bridge.readScript.addLast { outBuf ->
            for (ch in 0 until channels) fillChannel(outBuf, ch, cycleBytes, (0xB0 + ch).toByte())
            cycleBytes
        }

        val source = DstDecodingDsdByteSource(
            nativeHandle = 1L,
            streamInfo = sixChannelStreamInfo(),
            nativeBridge = bridge,
        )

        val out1 = ByteArray(cycleBytes * channels)
        val out2 = ByteArray(cycleBytes * channels)
        val d1 = source.readBytes(out1, cycleBytes)
        val d2 = source.readBytes(out2, cycleBytes)

        assertEquals("cycle1 delivered $cycleBytes per channel", cycleBytes, d1)
        assertEquals("cycle2 delivered $cycleBytes per channel", cycleBytes, d2)

        // Cycle 1 and cycle 2 must be distinct — proves the bridge was called twice.
        assertEquals("cycle1 ch0[0] must be 0xA0", 0xA0.toByte(), out1[0])
        assertEquals("cycle2 ch0[0] must be 0xB0", 0xB0.toByte(), out2[0])
        assertEquals("cycle1 ch5[0] must be 0xA5", 0xA5.toByte(), out1[cycleBytes * 5])
        assertEquals("cycle2 ch5[0] must be 0xB5", 0xB5.toByte(), out2[cycleBytes * 5])
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Deliverable (c): 5.1 → stereo downmix value-level proof (WAVEX order)
    //
    // Channel order assumption: WAVEX L,R,C,LFE,LS,RS (indices 0,1,2,3,4,5).
    // Documented per brief and consistent with ChannelLayout.FIVE_POINT_ONE and
    // DownmixCoefficients constant index declarations.
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Gate D (c) primary value-level test: 5.1 → stereo coefficient matrix proof.
     *
     * **WAVEX channel order assumed: L(0), R(1), C(2), LFE(3), LS(4), RS(5).**
     *
     * Input (one frame): L=0.5, R=0.3, C=0.4, LFE=0.9, LS=0.2, RS=0.1
     *
     * Expected output:
     *   L_out = L + CENTER_ATTEN × C + SURROUND_ATTEN × LS
     *         = 0.5 + 0.7071068 × 0.4 + 0.7071068 × 0.2
     *   R_out = R + CENTER_ATTEN × C + SURROUND_ATTEN × RS
     *         = 0.3 + 0.7071068 × 0.4 + 0.7071068 × 0.1
     *   LFE (index 3) is explicitly dropped — does not contribute to either channel.
     *
     * This test pins the exact arithmetic from [DownmixCoefficients] for the 5.1
     * layout, proving the MATRIX is applied correctly, not just that channelCount==2.
     */
    @Test
    fun `5point1 downmix value-level proof — WAVEX order L R C LFE LS RS — LFE dropped`() {
        // WAVEX order: index 0=L, 1=R, 2=C, 3=LFE, 4=LS, 5=RS
        val l   = 0.5f
        val r   = 0.3f
        val c   = 0.4f
        val lfe = 0.9f  // dropped — must not appear in output
        val ls  = 0.2f
        val rs  = 0.1f

        val frame = floatArrayOf(l, r, c, lfe, ls, rs)
        val upstream = FakeMultichannelSource(channelCount = 6, frames = listOf(frame))
        val downmix = MultichannelToStereoPcmSource(upstream, ChannelLayout.FIVE_POINT_ONE)

        assertEquals("downmix output channelCount must be 2", 2, downmix.channelCount)
        assertFalse("downmix must not be exhausted before first read", downmix.isExhausted)

        val output = FloatArray(2)
        val framesRead = downmix.readInterleaved(output, 1)

        assertEquals("must read exactly 1 frame", 1, framesRead)

        // L_out = L + CENTER_ATTEN × C + SURROUND_ATTEN × LS
        val expectedL = l + DownmixCoefficients.CENTER_ATTEN * c +
                DownmixCoefficients.SURROUND_ATTEN * ls
        // R_out = R + CENTER_ATTEN × C + SURROUND_ATTEN × RS
        val expectedR = r + DownmixCoefficients.CENTER_ATTEN * c +
                DownmixCoefficients.SURROUND_ATTEN * rs

        assertEquals(
            "L_out must equal L + CENTER_ATTEN×C + SURROUND_ATTEN×LS " +
                "(WAVEX: LFE dropped, LS contributes to L only)",
            expectedL,
            output[0],
            1e-6f,
        )
        assertEquals(
            "R_out must equal R + CENTER_ATTEN×C + SURROUND_ATTEN×RS " +
                "(WAVEX: LFE dropped, RS contributes to R only)",
            expectedR,
            output[1],
            1e-6f,
        )
    }

    /**
     * Gate D (c) — LFE isolation: a frame with ONLY the LFE channel non-zero
     * must produce silence at both output channels.
     *
     * **WAVEX channel order assumed: LFE is index 3.**
     *
     * This is the definitive proof that LFE is dropped (not mixed in), not just
     * a side-effect of the coefficient values.
     */
    @Test
    fun `5point1 LFE-only frame produces stereo silence — WAVEX order LFE at index 3 dropped`() {
        // WAVEX: index 3 = LFE. All others zero.
        val frame = floatArrayOf(0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f)
        val upstream = FakeMultichannelSource(channelCount = 6, frames = listOf(frame))
        val downmix = MultichannelToStereoPcmSource(upstream, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(2)
        downmix.readInterleaved(output, 1)

        assertEquals(
            "LFE-only frame must produce silence at L_out (LFE dropped, WAVEX index 3)",
            0.0f,
            output[0],
            0.0f,
        )
        assertEquals(
            "LFE-only frame must produce silence at R_out (LFE dropped, WAVEX index 3)",
            0.0f,
            output[1],
            0.0f,
        )
    }

    /**
     * Gate D (c) — surround isolation (left): a frame with ONLY LS non-zero
     * contributes to L_out only (WAVEX index 4 = LS).
     *
     * **WAVEX channel order assumed: LS is index 4, RS is index 5.**
     */
    @Test
    fun `5point1 LS-only frame contributes to L_out only — WAVEX order LS at index 4`() {
        // WAVEX: index 4 = LS. All others zero.
        val lsValue = 0.8f
        val frame = floatArrayOf(0.0f, 0.0f, 0.0f, 0.0f, lsValue, 0.0f)
        val upstream = FakeMultichannelSource(channelCount = 6, frames = listOf(frame))
        val downmix = MultichannelToStereoPcmSource(upstream, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(2)
        downmix.readInterleaved(output, 1)

        assertEquals(
            "LS-only frame: L_out must be SURROUND_ATTEN × LS (WAVEX index 4)",
            DownmixCoefficients.SURROUND_ATTEN * lsValue,
            output[0],
            1e-6f,
        )
        assertEquals(
            "LS-only frame: R_out must be 0.0 (LS contributes to L only)",
            0.0f,
            output[1],
            1e-6f,
        )
    }

    /**
     * Gate D (c) — surround isolation (right): a frame with ONLY RS non-zero
     * contributes to R_out only (WAVEX index 5 = RS).
     *
     * **WAVEX channel order assumed: RS is index 5.**
     */
    @Test
    fun `5point1 RS-only frame contributes to R_out only — WAVEX order RS at index 5`() {
        // WAVEX: index 5 = RS. All others zero.
        val rsValue = 0.6f
        val frame = floatArrayOf(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, rsValue)
        val upstream = FakeMultichannelSource(channelCount = 6, frames = listOf(frame))
        val downmix = MultichannelToStereoPcmSource(upstream, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(2)
        downmix.readInterleaved(output, 1)

        assertEquals(
            "RS-only frame: L_out must be 0.0 (RS contributes to R only)",
            0.0f,
            output[0],
            1e-6f,
        )
        assertEquals(
            "RS-only frame: R_out must be SURROUND_ATTEN × RS (WAVEX index 5)",
            DownmixCoefficients.SURROUND_ATTEN * rsValue,
            output[1],
            1e-6f,
        )
    }

    /**
     * Gate D (c) — center isolation: a frame with ONLY C non-zero produces
     * equal L_out and R_out (symmetric center channel, WAVEX index 2).
     *
     * **WAVEX channel order assumed: C is index 2.**
     */
    @Test
    fun `5point1 center-only frame produces equal L_out and R_out — WAVEX order C at index 2`() {
        // WAVEX: index 2 = C. All others zero.
        val cValue = 0.7f
        val frame = floatArrayOf(0.0f, 0.0f, cValue, 0.0f, 0.0f, 0.0f)
        val upstream = FakeMultichannelSource(channelCount = 6, frames = listOf(frame))
        val downmix = MultichannelToStereoPcmSource(upstream, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(2)
        downmix.readInterleaved(output, 1)

        val expected = DownmixCoefficients.CENTER_ATTEN * cValue
        assertEquals(
            "C-only frame: L_out must be CENTER_ATTEN × C (WAVEX index 2)",
            expected,
            output[0],
            1e-6f,
        )
        assertEquals(
            "C-only frame: R_out must be CENTER_ATTEN × C (symmetric, WAVEX index 2)",
            expected,
            output[1],
            1e-6f,
        )
        assertEquals(
            "C-only frame: L_out and R_out must be equal (center is symmetric)",
            output[0],
            output[1],
            0.0f,
        )
    }

    /**
     * Gate D (c) — multiple-frame value stability: three frames processed in
     * sequence, each with a different dominant channel, produce correct stereo
     * values per frame.
     *
     * **WAVEX channel order assumed: L(0), R(1), C(2), LFE(3), LS(4), RS(5).**
     *
     * Frame 0: L=1.0 only → L_out=1.0, R_out=0.0
     * Frame 1: R=1.0 only → L_out=0.0, R_out=1.0
     * Frame 2: C=1.0 only → L_out=CENTER_ATTEN, R_out=CENTER_ATTEN
     */
    @Test
    fun `5point1 multi-frame sequence produces correct stereo per frame — WAVEX order`() {
        val frames = listOf(
            floatArrayOf(1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f),  // L only
            floatArrayOf(0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f),  // R only
            floatArrayOf(0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f),  // C only
        )
        val upstream = FakeMultichannelSource(channelCount = 6, frames = frames)
        val downmix = MultichannelToStereoPcmSource(upstream, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(6)  // 3 stereo frames × 2 channels
        val read = downmix.readInterleaved(output, 3)

        assertEquals("must process all 3 frames", 3, read)

        // Frame 0: L=1.0 → L_out=1.0, R_out=0.0
        assertEquals("frame0 L_out", 1.0f, output[0], 1e-6f)
        assertEquals("frame0 R_out", 0.0f, output[1], 1e-6f)

        // Frame 1: R=1.0 → L_out=0.0, R_out=1.0
        assertEquals("frame1 L_out", 0.0f, output[2], 1e-6f)
        assertEquals("frame1 R_out", 1.0f, output[3], 1e-6f)

        // Frame 2: C=1.0 → L_out=CENTER_ATTEN, R_out=CENTER_ATTEN
        assertEquals("frame2 L_out", DownmixCoefficients.CENTER_ATTEN, output[4], 1e-6f)
        assertEquals("frame2 R_out", DownmixCoefficients.CENTER_ATTEN, output[5], 1e-6f)
    }

    /**
     * Gate D (c) — silence identity: an all-zero 5.1 frame produces all-zero stereo.
     * Proves the downmix does not inject any DC offset or noise.
     */
    @Test
    fun `5point1 all-zero frame produces stereo silence`() {
        val frame = FloatArray(6) { 0.0f }
        val upstream = FakeMultichannelSource(channelCount = 6, frames = listOf(frame))
        val downmix = MultichannelToStereoPcmSource(upstream, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(2)
        downmix.readInterleaved(output, 1)

        assertEquals("all-zero 5.1 frame must produce L_out=0.0", 0.0f, output[0], 0.0f)
        assertEquals("all-zero 5.1 frame must produce R_out=0.0", 0.0f, output[1], 0.0f)
    }

    /**
     * Gate D (c) — EOS propagation: [MultichannelToStereoPcmSource] returns 0 and
     * becomes exhausted when the upstream source is drained.
     */
    @Test
    fun `5point1 downmix propagates EOS from upstream`() {
        val upstream = FakeMultichannelSource(channelCount = 6, frames = emptyList())
        val downmix = MultichannelToStereoPcmSource(upstream, ChannelLayout.FIVE_POINT_ONE)

        val output = FloatArray(2)
        val read = downmix.readInterleaved(output, 1)

        assertEquals("empty upstream must return 0 frames", 0, read)
        assertTrue("downmix must be exhausted when upstream is empty", downmix.isExhausted)
    }

    /**
     * Gate D (c) — output channelCount invariant: [MultichannelToStereoPcmSource]
     * always reports channelCount == 2 regardless of input layout.
     */
    @Test
    fun `5point1 MultichannelToStereoPcmSource channelCount is always 2`() {
        val upstream = FakeMultichannelSource(channelCount = 6, frames = emptyList())
        val downmix = MultichannelToStereoPcmSource(upstream, ChannelLayout.FIVE_POINT_ONE)
        assertEquals(
            "MultichannelToStereoPcmSource output channelCount must be 2",
            2,
            downmix.channelCount,
        )
    }

    /**
     * Gate D (c) — constructor guard: mismatched channel count between upstream
     * and layout is rejected at construction time.
     */
    @Test
    fun `5point1 construction rejects upstream with wrong channel count`() {
        val upstream = FakeMultichannelSource(channelCount = 2, frames = emptyList())
        try {
            MultichannelToStereoPcmSource(upstream, ChannelLayout.FIVE_POINT_ONE)
            fail("must reject upstream with channelCount=2 for FIVE_POINT_ONE layout")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "rejection message must mention channel count mismatch",
                e.message?.contains("does not match") == true,
            )
        }
    }

    /**
     * Gate D (c) — HereticalTransformationFactory routing: a 6-channel source routes
     * to [MultichannelToStereoPcmSource] with [ChannelLayout.FIVE_POINT_ONE] and
     * produces channelCount==2 output.
     *
     * This proves the factory wiring is correct for the full 5.1-DSD → stereo path,
     * complementing the byte-source layer test in deliverable (b).
     */
    @Test
    fun `HereticalTransformationFactory routes 6ch source to MultichannelToStereoPcmSource`() {
        val upstream = FakeMultichannelSource(channelCount = 6, frames = emptyList())
        val result = HereticalTransformationFactory.conformChannels(upstream, framesPerChunk = 512)

        assertTrue(
            "conformChannels(6ch) must return MultichannelToStereoPcmSource — " +
                "got ${result.javaClass.simpleName}",
            result is MultichannelToStereoPcmSource,
        )
        assertEquals(
            "MultichannelToStereoPcmSource output channelCount must be 2",
            2,
            result.channelCount,
        )
    }
}
