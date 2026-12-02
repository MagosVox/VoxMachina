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

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Named Ceiling — closing the one gap the campaign left open.
 *
 * The campaign proved the native ENGINE places six channels in the correct
 * slots (`GroupAssembly_FiveOne_DecodesAllSixChannelsDistinctly`, plus a
 * byte-exact decode of a real reference-encoder 5.1 fixture). It never proved
 * the DECIMATOR does. Premise P13 — "`DsdDecimator`/`DsdToPcmSource` are
 * genuinely N-channel capable, not merely N-channel typed" — was discharged by
 * READING the native code (per-channel `history_`, the `ch < numChannels_`
 * loop, the `pcmOut[frames * numChannels_ + ch]` stride). Correct on
 * inspection. Never executed with six channels.
 *
 * That left a specific untested seam. The engine emits DSF BLOCK_PER_CHANNEL
 * layout — `[ch0 x 4096][ch1 x 4096]...`. [DsdDecimatorBridge] expects
 * de-interleaved input in that same shape and writes INTERLEAVED float output.
 * For stereo the correspondence is proven by every hour of playback. For six
 * channels nothing had ever verified the two agree — and a mismatch there is
 * exactly how Centre ends up where LFE belongs, silently, in audio that still
 * sounds entirely plausible.
 *
 * This test cannot live in `test/`: [DsdDecimatorBridge] is JNI and needs the
 * real `.so` loaded from device memory. Hence `androidTest/`, matching the
 * [GainTestHarnessBridge] / [DopTestHarnessBridge] precedent.
 *
 * ## Why this fixture cannot be fooled by bit order
 *
 * Twice in this campaign, correct decoder output was mistaken for corruption
 * because the engine emits MSB-first while a DSF source is LSB-first — once
 * nearly costing an unnecessary change to the forbidden `WvDsdDecoder`. This
 * fixture is immune by construction: every channel is a CONSTANT byte, and a
 * constant byte's population count is identical under either bit order. The
 * decimated DC level therefore does not depend on the convention at all.
 *
 * ## The signal
 *
 * DSD encodes amplitude as the density of 1-bits: a set bit is +1, a clear bit
 * is -1, so a constant byte of popcount `k` decimates to a DC level of
 * `(k / 8) * 2 - 1`. Six distinct popcounts give six distinct, monotonically
 * increasing DC levels:
 *
 * | channel | byte | ones | expected DC |
 * |---|---|---|---|
 * | 0 | 0x01 | 1 | -0.75 |
 * | 1 | 0x03 | 2 | -0.50 |
 * | 2 | 0x07 | 3 | -0.25 |
 * | 3 | 0x0F | 4 |  0.00 |
 * | 4 | 0x1F | 5 | +0.25 |
 * | 5 | 0x3F | 6 | +0.50 |
 *
 * Any transposition of two channels breaks the strict ordering. Any channel
 * dropped, duplicated, or written at the wrong interleave stride breaks the
 * per-channel value. This is a mechanical proof of the exact defect class
 * listening cannot reliably catch.
 *
 * ## Rite of the Unfolded Descent, G2-A (modified)
 *
 * TA1: six constant-byte channels are decimated by a real DsdToPcmSource at DSD64 -> 352800 Hz (was 44100: the pairing the production ladder never picks for DSD64
 *   and that the cascade core refuses), 8 x 4096 bytes per channel; asserts exactly 32_768 frames arrive (trim + flush), and that the mean of a 256-frame window
 *   MID-STREAM (clear of the head ramp and the flush decay: the filter now has a 0x55 seed and a flushed tail, so the old 'last 128 frames' window would measure the
 *   decay) equals each channel's DC level within 0.05 and is strictly ordered across channels. The stereo guard does the same.
 * TA2: on a 5.1 DSD file every channel (centre, LFE, surrounds) reaches its own speaker through the real native decimator; none is swapped, dropped or doubled.
 * TA3: Rite of the Named Ceiling G6 (premise P13: the decimator is genuinely N-channel); Rite of the Unfolded Descent I2 (exact count) and I1 (DC is an absolute floor).
 */
@RunWith(AndroidJUnit4::class)
class MultichannelDecimationChannelIdentityTest {

    private companion object {
        const val CHANNELS = 6
        const val BYTES_PER_CHANNEL_PER_READ = 4096
        const val CHUNKS = 8
        /** DSD64 (2822400 Hz) -> 352800 Hz: ratio 8, one byte per output frame (the rate pair the production ladder picks for DSD64). */
        const val TARGET_RATE_HZ = 352_800

        /** Frames clear of the head ramp (the filter's rise from its seed, about 160 frames) and of the flush decay: the window sits mid-stream. */
        const val WINDOW_FRAMES = 256

        /** Constant byte per channel, popcount 1..6 — see class KDoc. */
        val CHANNEL_PATTERN = byteArrayOf(0x01, 0x03, 0x07, 0x0F, 0x1F, 0x3F)

        /** DC level a constant byte of popcount k decimates to: (k/8)*2 - 1. */
        fun expectedDc(channel: Int): Float {
            val ones = Integer.bitCount(CHANNEL_PATTERN[channel].toInt() and 0xFF)
            return (ones / 8.0f) * 2.0f - 1.0f
        }
    }

    /**
     * Six-channel DSD source emitting the constant-per-channel pattern in
     * DSF BLOCK_PER_CHANNEL layout — `[ch0 bytes][ch1 bytes]...` — which is
     * exactly what the native engine's `ReadEmissionCycle` produces and what
     * [DsdToPcmSource] hands the decimator.
     */
    private class ConstantPatternSource(
        override val channelCount: Int,
        private val chunks: Int,
    ) : DsdByteReader {
        override val dsdRateHz: Long = DsdRate.DSD64.bitRateHz
        override val dsdRate: DsdRate = DsdRate.DSD64
        override val isSeekable: Boolean = false

        private var chunksServed = 0
        override val isExhausted: Boolean get() = chunksServed >= chunks

        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            if (chunksServed >= chunks) return 0
            for (ch in 0 until channelCount) {
                val base = ch * bytesPerChannel
                val fill = CHANNEL_PATTERN[ch]
                for (i in 0 until bytesPerChannel) output[base + i] = fill
            }
            chunksServed++
            return bytesPerChannel
        }

        override fun seekTo(dsdByteOffsetPerChannel: Long): Long = 0L
        override fun close() { /* nothing owned */ }
    }

    @Test
    fun sixChannels_eachLandsInItsOwnInterleaveSlot_afterRealDecimation() {
        val source = ConstantPatternSource(CHANNELS, CHUNKS)
        val pcm = DsdToPcmSource(
            dsdSource = source,
            bitOrder = DsdBitOrder.MSB_FIRST,
            targetOutputRateHz = TARGET_RATE_HZ,
        )

        assertEquals(
            "DsdToPcmSource must report the source's channel count",
            CHANNELS, pcm.channelCount,
        )

        // Drain everything the source will give us.
        val framesPerRead = 512
        val scratch = FloatArray(framesPerRead * CHANNELS)
        val collected = ArrayList<FloatArray>()
        while (true) {
            val n = pcm.readInterleaved(scratch, framesPerRead)
            if (n <= 0) break
            collected.add(scratch.copyOf(n * CHANNELS))
        }
        pcm.close()

        val totalFrames = collected.sumOf { it.size / CHANNELS }
        assertTrue(
            "expected a meaningful number of decimated frames, got $totalFrames",
            totalFrames > 2 * WINDOW_FRAMES,
        )

        // Average a window MID-STREAM: the head carries the filter's rise from its 0x55 seed and the tail its flush decay, so a window at either end
        // would measure the transient, not the channel. The stream is exactly CHUNKS * BYTES_PER_CHANNEL_PER_READ frames (N * R / 8 bytes -> N frames at ratio 8).
        assertEquals("exact frame count: the leading delay trimmed, the tail flushed", CHUNKS * BYTES_PER_CHANNEL_PER_READ, totalFrames)
        val flat = FloatArray(totalFrames * CHANNELS)
        var at = 0
        for (buf in collected) { System.arraycopy(buf, 0, flat, at, buf.size); at += buf.size }
        val from = totalFrames / 2 - WINDOW_FRAMES / 2
        val sums = DoubleArray(CHANNELS)
        for (f in from until from + WINDOW_FRAMES) for (ch in 0 until CHANNELS) sums[ch] += flat[f * CHANNELS + ch]
        val counted = WINDOW_FRAMES
        val measured = FloatArray(CHANNELS) { (sums[it] / counted).toFloat() }

        // 1. Every channel carries its OWN level. Catches a wrong interleave
        //    stride, a dropped channel, or a duplicated one.
        for (ch in 0 until CHANNELS) {
            assertEquals(
                "channel $ch decimated to the wrong DC level — " +
                    "measured ${measured.toList()}, expected " +
                    "${(0 until CHANNELS).map { expectedDc(it) }}",
                expectedDc(ch).toDouble(), measured[ch].toDouble(), 0.05,
            )
        }

        // 2. Strict monotonic ordering. This is the transposition detector:
        //    swap any two channels and this fails even if every individual
        //    level is still present somewhere in the frame.
        for (ch in 1 until CHANNELS) {
            assertTrue(
                "channel ordering broken between ${ch - 1} and $ch — " +
                    "a transposition would look exactly like this. " +
                    "measured ${measured.toList()}",
                measured[ch] > measured[ch - 1],
            )
        }
    }

    /**
     * Stereo regression guard on the same harness. The shipping cohort must
     * behave identically through the path this test exercises — if this fails
     * while the six-channel case passes, the defect is in N-channel handling;
     * if both fail, the harness itself is wrong.
     */
    @Test
    fun stereo_stillLandsCorrectly_onTheSameHarness() {
        val source = ConstantPatternSource(2, CHUNKS)
        val pcm = DsdToPcmSource(
            dsdSource = source,
            bitOrder = DsdBitOrder.MSB_FIRST,
            targetOutputRateHz = TARGET_RATE_HZ,
        )
        assertEquals(2, pcm.channelCount)

        val framesPerRead = 512
        val scratch = FloatArray(framesPerRead * 2)
        val all = ArrayList<FloatArray>()
        var total = 0
        while (true) {
            val n = pcm.readInterleaved(scratch, framesPerRead)
            if (n <= 0) break
            all.add(scratch.copyOf(n * 2))
            total += n
        }
        pcm.close()

        assertEquals("exact frame count", CHUNKS * BYTES_PER_CHANNEL_PER_READ, total)
        val flat = FloatArray(total * 2)
        var at = 0
        for (b in all) { System.arraycopy(b, 0, flat, at, b.size); at += b.size }
        val tail = WINDOW_FRAMES
        val from = total / 2 - tail / 2
        var l = 0.0
        var r = 0.0
        for (f in from until from + tail) { l += flat[f * 2]; r += flat[f * 2 + 1] }
        assertEquals(expectedDc(0).toDouble(), (l / tail), 0.05)
        assertEquals(expectedDc(1).toDouble(), (r / tail), 0.05)
        assertTrue("stereo channels must remain distinct", (r / tail) > (l / tail))
    }
}
