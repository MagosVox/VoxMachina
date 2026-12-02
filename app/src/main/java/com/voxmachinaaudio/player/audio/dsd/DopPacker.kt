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

/**
 * Packs raw DSD bytes into DoP (DSD over PCM) frames.
 *
 * DoP encodes DSD data in 24-bit PCM words:
 * ```
 * Byte 0 (MSB): Marker byte (alternates 0x05 / 0xFA per frame)
 * Byte 1:       DSD data high byte (8 DSD samples)
 * Byte 2 (LSB): DSD data low byte (8 DSD samples)
 * ```
 *
 * Each 24-bit PCM "sample" carries 16 DSD bits (2 bytes). The marker byte
 * identifies the frame as DoP to the DAC. The DAC strips the marker and
 * extracts the DSD bitstream.
 *
 * DoP carrier rates:
 * - DSD64 (2.8 MHz): 176.4 kHz PCM (2,822,400 / 16 = 176,400)
 * - DSD128 (5.6 MHz): 352.8 kHz PCM
 * - DSD256 (11.2 MHz): 705.6 kHz PCM
 *
 * Charter Law E1: frame alignment.
 */
object DopPacker {

    /** DoP marker for even frames (alternates with [MARKER_ODD]). */
    const val MARKER_EVEN: Byte = 0x05
    /** DoP marker for odd frames (alternates with [MARKER_EVEN]). */
    const val MARKER_ODD: Byte = 0xFA.toByte()

    /** Bytes per DoP sample (24-bit = 3 bytes). */
    const val DOP_BYTES_PER_SAMPLE = 3

    /** DSD bytes consumed per DoP sample (16 bits = 2 bytes). */
    const val DSD_BYTES_PER_DOP_SAMPLE = 2

    /** Shared bit reversal LUT — single source of truth in [DsdBitUtils]. */
    private val BIT_REVERSE = DsdBitUtils.BIT_REVERSE

    /**
     * Compute the DoP carrier rate for a given DSD sample rate.
     *
     * Each DoP PCM sample carries 16 DSD bits, so the carrier rate is
     * the DSD rate divided by 16.
     */
    fun carrierRateHz(dsdSampleRateHz: Long): Int = (dsdSampleRateHz / 16).toInt()

    /**
     * Pack DSD bytes into DoP-formatted 24-bit PCM output.
     *
     * Input: de-interleaved DSD bytes (all bytes for channel 0, then channel 1, etc.)
     * Output: interleaved 24-bit DoP samples in S24_3LE format (little-endian: LSB first).
     *
     * @param dsdData De-interleaved DSD bytes.
     * @param dsdBytesPerChannel Number of DSD bytes per channel.
     * @param channelCount Number of audio channels.
     * @param markerEven If true, start with [MARKER_EVEN]; if false, start with [MARKER_ODD].
     * @param output Output buffer (must hold dsdBytesPerChannel / 2 × channelCount × 3 bytes).
     * @return Number of DoP frames (PCM samples per channel) produced.
     */
    fun pack(
        dsdData: ByteArray,
        dsdBytesPerChannel: Int,
        channelCount: Int,
        markerEven: Boolean,
        output: ByteArray,
        reverseBits: Boolean = false,
    ): Int {
        val dopSamplesPerChannel = dsdBytesPerChannel / DSD_BYTES_PER_DOP_SAMPLE
        var marker = if (markerEven) MARKER_EVEN else MARKER_ODD
        var outPos = 0

        for (s in 0 until dopSamplesPerChannel) {
            for (ch in 0 until channelCount) {
                val chOffset = ch * dsdBytesPerChannel
                var dsdHigh = dsdData[chOffset + s * 2]
                var dsdLow = dsdData[chOffset + s * 2 + 1]

                // DSF stores LSB-first; DoP requires MSB-first.
                if (reverseBits) {
                    dsdHigh = BIT_REVERSE[dsdHigh.toInt() and 0xFF]
                    dsdLow = BIT_REVERSE[dsdLow.toInt() and 0xFF]
                }

                // S24_3LE: little-endian 24-bit = [LSB, mid, MSB]
                // DoP word: marker (MSB), dsdHigh (mid), dsdLow (LSB)
                output[outPos++] = dsdLow       // LSB
                output[outPos++] = dsdHigh       // mid
                output[outPos++] = marker        // MSB (marker)
            }
            // Alternate marker every frame
            marker = if (marker == MARKER_EVEN) MARKER_ODD else MARKER_EVEN
        }

        return dopSamplesPerChannel
    }

    /**
     * Pack DSD bytes into DoP output and return the next marker state.
     *
     * Convenience wrapper that tracks marker alternation across calls.
     *
     * @return Pair of (frames produced, next markerEven state for the next call).
     */
    fun packWithState(
        dsdData: ByteArray,
        dsdBytesPerChannel: Int,
        channelCount: Int,
        markerEven: Boolean,
        output: ByteArray,
        reverseBits: Boolean = false,
    ): Pair<Int, Boolean> {
        val frames = pack(dsdData, dsdBytesPerChannel, channelCount, markerEven, output, reverseBits)
        // After 'frames' samples, marker alternated 'frames' times.
        // If frames is even, marker state is unchanged. If odd, flipped.
        val nextMarkerEven = if (frames % 2 == 0) markerEven else !markerEven
        return frames to nextMarkerEven
    }

    /**
     * Pack interleaved DSD bytes into DoP-formatted 24-bit PCM output (The Swift Current).
     *
     * Input layout: [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...] — interleaved,
     * as stored directly in the ring buffer. Eliminates the de-interleave
     * round-trip. The [reverseBits] branch is hoisted: two code paths, no per-sample conditional.
     */
    fun packInterleaved(
        dsdData: ByteArray,
        dsdBytesPerChannel: Int,
        channelCount: Int,
        markerEven: Boolean,
        output: ByteArray,
        reverseBits: Boolean = false,
    ): Int {
        val dopSamplesPerChannel = dsdBytesPerChannel / DSD_BYTES_PER_DOP_SAMPLE
        var marker = if (markerEven) MARKER_EVEN else MARKER_ODD
        var outPos = 0

        if (reverseBits) {
            for (s in 0 until dopSamplesPerChannel) {
                for (ch in 0 until channelCount) {
                    val dsdHigh = BIT_REVERSE[dsdData[(s * 2) * channelCount + ch].toInt() and 0xFF]
                    val dsdLow = BIT_REVERSE[dsdData[(s * 2 + 1) * channelCount + ch].toInt() and 0xFF]
                    output[outPos++] = dsdLow
                    output[outPos++] = dsdHigh
                    output[outPos++] = marker
                }
                marker = if (marker == MARKER_EVEN) MARKER_ODD else MARKER_EVEN
            }
        } else {
            for (s in 0 until dopSamplesPerChannel) {
                for (ch in 0 until channelCount) {
                    val dsdHigh = dsdData[(s * 2) * channelCount + ch]
                    val dsdLow = dsdData[(s * 2 + 1) * channelCount + ch]
                    output[outPos++] = dsdLow
                    output[outPos++] = dsdHigh
                    output[outPos++] = marker
                }
                marker = if (marker == MARKER_EVEN) MARKER_ODD else MARKER_EVEN
            }
        }

        return dopSamplesPerChannel
    }
}
