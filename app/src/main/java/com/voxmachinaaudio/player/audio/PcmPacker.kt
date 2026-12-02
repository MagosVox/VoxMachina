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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.audio.dither.DitherMode
import com.voxmachinaaudio.player.audio.dither.DitherSource
import com.voxmachinaaudio.player.audio.dither.RandomDitherSource
import kotlin.math.roundToInt

/**
 * PCM byte-forging component.
 *
 * Quantizes float32 PCM to integer and packs into byte format.
 * Supports: S16_LE, S24_3LE, S32_LE, S24_IN_32 (MSB), S24_IN_32_LSB.
 *
 * ## Clipping responsibility
 *
 * The integer clamp here is a **FORCER**: it saturates a sample the float domain delivered out of range, in
 * every chain that reaches the packer -- EQ-active sessions (where `HeadroomApplier` is bypassed and the
 * EQ's own preamp is the only float-domain conditioning), ramped-gain chunks, convolver and DSP gain, and
 * sessions with no headroom stage at all. It is not a "last resort that should never fire": a nonzero
 * count is the truthful record that the signal met full scale.
 *
 * [PackedAudioBuffer.clippedSamples] is the **DETECTOR**: it counts the samples for which a clamp arm was
 * taken -- the integer after dither and rounding lay outside the target range. Dither-induced saturation
 * of a sample just inside full scale is therefore counted (it is a clamp); the former pre-dither basis
 * (`abs(sample) > 1.0f`, which also counted in-range samples) is retired. The count rides the buffer by
 * value to the per-session [com.voxmachinaaudio.player.common.SessionClipLedger] (handed over by
 * `FloatPayloadAssembler`); no clamp depends on it, and it is a confession, not a tier. The full count
 * definition lives on that class. (Honest Quantization §PK1: dither still precedes the clamp.)
 *
 * ## Quantization doctrine (Charter I.1)
 *
 * All paths use **explicit saturation** — never implicit overflow.
 * S32_LE uses Double precision to avoid float32 quantization loss
 * near full scale.
 *
 * ## Dither doctrine (§PK1)
 *
 * TPDF dither adds triangular noise at ±1 LSB before rounding, converting
 * correlated quantization distortion into uncorrelated white noise floor.
 * This is quantization conditioning, not signal processing — it does not
 * affect fidelity classification (Law F1 note in RenderFidelityComputer).
 * Dither is suppressed for intentional silence (constraint C1).
 * S32_LE never dithers (float32→int32 is lossless for practical amplitudes).
 */
object PcmPacker {

    /** Lazy production dither source — only allocated if TPDF mode is used with null source. */
    private val defaultDitherSource by lazy { RandomDitherSource() }

    /**
     * Pack interleaved float32 PCM into a frame-aligned byte buffer.
     * Allocates a new backing array per call.
     */
    fun pack(
        input: FloatArray,
        streamSpec: StreamSpec,
        ditherMode: DitherMode = DitherMode.NONE,
        ditherSource: DitherSource? = null,
    ): PackedAudioBuffer {
        val outputSize = computeOutputSize(input, streamSpec)
        val output = ByteArray(outputSize)
        return packInto(input, streamSpec, output, ditherMode, ditherSource)
    }

    /**
     * Pack interleaved float32 PCM into a caller-provided byte buffer.
     * Zero-allocation on the packing path — intended for the hot loop.
     */
    fun packInto(
        input: FloatArray,
        streamSpec: StreamSpec,
        output: ByteArray,
        ditherMode: DitherMode = DitherMode.NONE,
        ditherSource: DitherSource? = null,
    ): PackedAudioBuffer {
        val outputSize = computeOutputSize(input, streamSpec)

        require(output.size >= outputSize) {
            "Output buffer too small: ${output.size} < required $outputSize bytes."
        }

        val frameCount = input.size / streamSpec.channelCount

        // Resolve dither source: if TPDF mode but null source, use production default.
        val resolvedSource = if (ditherMode == DitherMode.TPDF) {
            ditherSource ?: defaultDitherSource
        } else null

        return when (streamSpec.payloadFormat) {
            PayloadFormat.S16_LE -> packS16_LE(input, output, streamSpec.channelCount, frameCount, ditherMode, resolvedSource)
            PayloadFormat.S24_3LE -> packS24_3LE(input, output, streamSpec.channelCount, frameCount, ditherMode, resolvedSource)
            PayloadFormat.S32_LE -> packS32_LE(input, output, streamSpec.channelCount, frameCount)
            PayloadFormat.S24_IN_32 -> packS24In32Msb(input, output, streamSpec.channelCount, frameCount, ditherMode, resolvedSource)
            PayloadFormat.S24_IN_32_LSB -> packS24In32Lsb(input, output, streamSpec.channelCount, frameCount, ditherMode, resolvedSource)
            PayloadFormat.S16_IN_S24_3LE -> packS16InS24_3LE(input, output, streamSpec.channelCount, frameCount, ditherMode, resolvedSource)
            PayloadFormat.S16_IN_4BYTE_SUBSLOT -> packS16In4ByteSubslot(input, output, streamSpec.channelCount, frameCount, ditherMode, resolvedSource)
            // DOP_24 and DSD_RAW are non-PCM formats — float packing is not applicable.
            // These formats are handled by dedicated DSD session paths and never route here.
            PayloadFormat.DOP_24, PayloadFormat.DSD_RAW ->
                throw IllegalArgumentException("Unsupported format in packInto: ${streamSpec.payloadFormat}")
        }
    }


    private fun packS16_LE(
        input: FloatArray,
        output: ByteArray,
        channelCount: Int,
        frameCount: Int,
        ditherMode: DitherMode,
        ditherSource: DitherSource?,
    ): PackedAudioBuffer {
        val bytesPerSample = 2
        val scale = 32_767.0f
        val ditherScale = 1.0f / scale  // ±1 LSB in float domain
        var clippedSamples = 0L

        for (i in input.indices) {
            val sample = input[i]


            val effective = if (ditherMode == DitherMode.TPDF && ditherSource != null) {
                sample + ditherSource.nextTpdf() * ditherScale
            } else sample

            val scaled = effective * scale
            val quantized = scaled.roundToInt()

            val clamped: Int
            if (quantized > 32_767) {
                clamped = 32_767
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else if (quantized < -32_768) {
                clamped = -32_768
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else {
                clamped = quantized
            }

            val byteOffset = i * bytesPerSample
            output[byteOffset] = (clamped and 0xFF).toByte()
            output[byteOffset + 1] = ((clamped shr 8) and 0xFF).toByte()
        }

        return PackedAudioBuffer(bytes = output, frameCount = frameCount, clippedSamples = clippedSamples)
    }


    private fun packS24_3LE(
        input: FloatArray,
        output: ByteArray,
        channelCount: Int,
        frameCount: Int,
        ditherMode: DitherMode,
        ditherSource: DitherSource?,
    ): PackedAudioBuffer {
        val bytesPerSample = 3
        val scale = 8_388_607.0f
        val ditherScale = 1.0f / scale
        var clippedSamples = 0L

        for (i in input.indices) {
            val sample = input[i]

            val effective = if (ditherMode == DitherMode.TPDF && ditherSource != null) {
                sample + ditherSource.nextTpdf() * ditherScale
            } else sample

            val scaled = effective * scale
            val quantized = scaled.roundToInt()

            val clamped: Int
            if (quantized > 8_388_607) {
                clamped = 8_388_607
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else if (quantized < -8_388_608) {
                clamped = -8_388_608
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else {
                clamped = quantized
            }

            val byteOffset = i * bytesPerSample
            output[byteOffset] = (clamped and 0xFF).toByte()
            output[byteOffset + 1] = ((clamped shr 8) and 0xFF).toByte()
            output[byteOffset + 2] = ((clamped shr 16) and 0xFF).toByte()
        }

        return PackedAudioBuffer(bytes = output, frameCount = frameCount, clippedSamples = clippedSamples)
    }

    // ---- S32_LE: true 32-bit little-endian (4 bytes/sample) ----
    // Never dithered — float32→int32 is lossless for practical amplitudes (§PK1).

    private fun packS32_LE(
        input: FloatArray,
        output: ByteArray,
        channelCount: Int,
        frameCount: Int,
    ): PackedAudioBuffer {
        val bytesPerSample = 4
        var clippedSamples = 0L

        for (i in input.indices) {
            val sample = input[i]
            val scaled = sample.toDouble() * 2_147_483_647.0

            val quantized: Int
            if (scaled > 2_147_483_647.0) {
                quantized = 2_147_483_647
                clippedSamples++
            } else if (scaled < -2_147_483_648.0) {
                quantized = -2_147_483_648.toInt()
                clippedSamples++
            } else {
                quantized = scaled.roundToInt()
            }

            val byteOffset = i * bytesPerSample
            output[byteOffset] = (quantized and 0xFF).toByte()
            output[byteOffset + 1] = ((quantized shr 8) and 0xFF).toByte()
            output[byteOffset + 2] = ((quantized shr 16) and 0xFF).toByte()
            output[byteOffset + 3] = ((quantized shr 24) and 0xFF).toByte()
        }

        return PackedAudioBuffer(bytes = output, frameCount = frameCount, clippedSamples = clippedSamples)
    }


    private fun packS24In32Msb(
        input: FloatArray,
        output: ByteArray,
        channelCount: Int,
        frameCount: Int,
        ditherMode: DitherMode,
        ditherSource: DitherSource?,
    ): PackedAudioBuffer {
        val bytesPerSample = 4
        val scale = 8_388_607.0f
        val ditherScale = 1.0f / scale
        var clippedSamples = 0L

        for (i in input.indices) {
            val sample = input[i]

            val effective = if (ditherMode == DitherMode.TPDF && ditherSource != null) {
                sample + ditherSource.nextTpdf() * ditherScale
            } else sample

            val scaled = effective * scale
            val quantized = scaled.roundToInt()

            val clamped: Int
            if (quantized > 8_388_607) {
                clamped = 8_388_607
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else if (quantized < -8_388_608) {
                clamped = -8_388_608
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else {
                clamped = quantized
            }

            val byteOffset = i * bytesPerSample
            output[byteOffset] = 0x00.toByte()
            output[byteOffset + 1] = (clamped and 0xFF).toByte()
            output[byteOffset + 2] = ((clamped shr 8) and 0xFF).toByte()
            output[byteOffset + 3] = ((clamped shr 16) and 0xFF).toByte()
        }

        return PackedAudioBuffer(bytes = output, frameCount = frameCount, clippedSamples = clippedSamples)
    }


    private fun packS24In32Lsb(
        input: FloatArray,
        output: ByteArray,
        channelCount: Int,
        frameCount: Int,
        ditherMode: DitherMode,
        ditherSource: DitherSource?,
    ): PackedAudioBuffer {
        val bytesPerSample = 4
        val scale = 8_388_607.0f
        val ditherScale = 1.0f / scale
        var clippedSamples = 0L

        for (i in input.indices) {
            val sample = input[i]

            val effective = if (ditherMode == DitherMode.TPDF && ditherSource != null) {
                sample + ditherSource.nextTpdf() * ditherScale
            } else sample

            val scaled = effective * scale
            val quantized = scaled.roundToInt()

            val clamped: Int
            if (quantized > 8_388_607) {
                clamped = 8_388_607
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else if (quantized < -8_388_608) {
                clamped = -8_388_608
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else {
                clamped = quantized
            }

            val byteOffset = i * bytesPerSample
            output[byteOffset] = (clamped and 0xFF).toByte()
            output[byteOffset + 1] = ((clamped shr 8) and 0xFF).toByte()
            output[byteOffset + 2] = ((clamped shr 16) and 0xFF).toByte()
            output[byteOffset + 3] = if (clamped < 0) 0xFF.toByte() else 0x00.toByte()
        }

        return PackedAudioBuffer(bytes = output, frameCount = frameCount, clippedSamples = clippedSamples)
    }

    // ---- S16_IN_S24_3LE: 16-bit MSB-justified in 3-byte container (WL-FC2 Case C) ----

    private fun packS16InS24_3LE(
        input: FloatArray,
        output: ByteArray,
        channelCount: Int,
        frameCount: Int,
        ditherMode: DitherMode,
        ditherSource: DitherSource?,
    ): PackedAudioBuffer {
        // Wire bytes: [0x00, lo, hi] — pad at byte 0 (LSB), 16-bit sample at bytes 1-2.
        // UAC2 §2.3.1.7.1. sourceBps=2, transportBps=3.
        val bytesPerSample = 3
        val scale = 32_767.0f
        val ditherScale = 1.0f / scale
        var clippedSamples = 0L

        for (i in input.indices) {
            val sample = input[i]

            val effective = if (ditherMode == DitherMode.TPDF && ditherSource != null) {
                sample + ditherSource.nextTpdf() * ditherScale
            } else sample

            val scaled = effective * scale
            val quantized = scaled.roundToInt()

            val clamped: Int
            if (quantized > 32_767) {
                clamped = 32_767
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else if (quantized < -32_768) {
                clamped = -32_768
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else {
                clamped = quantized
            }

            val byteOffset = i * bytesPerSample
            output[byteOffset] = 0x00.toByte()                          // LSB pad
            output[byteOffset + 1] = (clamped and 0xFF).toByte()        // lo byte
            output[byteOffset + 2] = ((clamped shr 8) and 0xFF).toByte() // hi byte
        }

        return PackedAudioBuffer(bytes = output, frameCount = frameCount, clippedSamples = clippedSamples)
    }

    // ---- S16_IN_4BYTE_SUBSLOT: 16-bit MSB-justified in 4-byte subslot (WL-FC2 Case D) ----

    private fun packS16In4ByteSubslot(
        input: FloatArray,
        output: ByteArray,
        channelCount: Int,
        frameCount: Int,
        ditherMode: DitherMode,
        ditherSource: DitherSource?,
    ): PackedAudioBuffer {
        // Wire bytes: [0x00, 0x00, lo, hi] — two pad bytes at bytes 0-1 (LSB end), 16-bit sample at bytes 2-3.
        // UAC2 §2.3.1.7.1. sourceBps=2, transportBps=4.
        // Wire bytes are identical regardless of descriptor bitResolution (24 or 32) — both Case D
        // variants produce [0x00, 0x00, lo, hi]. descriptorBitDepth carries the declared value for diag.Dev1.
        val bytesPerSample = 4
        val scale = 32_767.0f
        val ditherScale = 1.0f / scale
        var clippedSamples = 0L

        for (i in input.indices) {
            val sample = input[i]

            val effective = if (ditherMode == DitherMode.TPDF && ditherSource != null) {
                sample + ditherSource.nextTpdf() * ditherScale
            } else sample

            val scaled = effective * scale
            val quantized = scaled.roundToInt()

            val clamped: Int
            if (quantized > 32_767) {
                clamped = 32_767
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else if (quantized < -32_768) {
                clamped = -32_768
                clippedSamples++  // DETECTOR: the clamp arm was taken
            } else {
                clamped = quantized
            }

            val byteOffset = i * bytesPerSample
            output[byteOffset] = 0x00.toByte()                          // LSB pad byte 0
            output[byteOffset + 1] = 0x00.toByte()                      // LSB pad byte 1
            output[byteOffset + 2] = (clamped and 0xFF).toByte()        // lo byte
            output[byteOffset + 3] = ((clamped shr 8) and 0xFF).toByte() // hi byte
        }

        return PackedAudioBuffer(bytes = output, frameCount = frameCount, clippedSamples = clippedSamples)
    }


    private fun computeOutputSize(input: FloatArray, streamSpec: StreamSpec): Int {
        require(streamSpec.channelCount == 2) {
            "Unsupported channel count: ${streamSpec.channelCount}. Only stereo (2) is implemented."
        }

        when (streamSpec.payloadFormat) {
            PayloadFormat.S16_LE -> {
                require(streamSpec.subslotSize == 2) { "S16_LE requires subslotSize=2, got ${streamSpec.subslotSize}" }
                require(streamSpec.bitResolution == 16) { "S16_LE requires bitResolution=16, got ${streamSpec.bitResolution}" }
            }
            PayloadFormat.S24_3LE -> {
                require(streamSpec.subslotSize == 3) { "S24_3LE requires subslotSize=3, got ${streamSpec.subslotSize}" }
                require(streamSpec.bitResolution == 24) { "S24_3LE requires bitResolution=24, got ${streamSpec.bitResolution}" }
            }
            PayloadFormat.S32_LE -> {
                require(streamSpec.subslotSize == 4) { "S32_LE requires subslotSize=4, got ${streamSpec.subslotSize}" }
                require(streamSpec.bitResolution == 32) { "S32_LE requires bitResolution=32, got ${streamSpec.bitResolution}" }
            }
            PayloadFormat.S24_IN_32, PayloadFormat.S24_IN_32_LSB -> {
                require(streamSpec.subslotSize == 4) { "${streamSpec.payloadFormat} requires subslotSize=4, got ${streamSpec.subslotSize}" }
                require(streamSpec.bitResolution == 24) { "${streamSpec.payloadFormat} requires bitResolution=24, got ${streamSpec.bitResolution}" }
            }
            PayloadFormat.S16_IN_S24_3LE -> {
                // WL-FC2 Case C: 16-bit source packed MSB-justified in 3-byte container.
                require(streamSpec.subslotSize == 3) { "S16_IN_S24_3LE requires subslotSize=3, got ${streamSpec.subslotSize}" }
                require(streamSpec.bitResolution == 16) { "S16_IN_S24_3LE requires bitResolution=16 (Seam 2 override applied), got ${streamSpec.bitResolution}" }
            }
            PayloadFormat.S16_IN_4BYTE_SUBSLOT -> {
                // WL-FC2 Case D: 16-bit source packed MSB-justified in 4-byte subslot.
                // Descriptor bitResolution may be 24 or 32; Seam 2 overrides to 16 in StreamSpec.
                require(streamSpec.subslotSize == 4) { "S16_IN_4BYTE_SUBSLOT requires subslotSize=4, got ${streamSpec.subslotSize}" }
                require(streamSpec.bitResolution == 16) { "S16_IN_4BYTE_SUBSLOT requires bitResolution=16 (Seam 2 override applied), got ${streamSpec.bitResolution}" }
            }
            // DOP_24 and DSD_RAW are non-PCM; float packing is not applicable.
            PayloadFormat.DOP_24, PayloadFormat.DSD_RAW ->
                throw IllegalArgumentException("Unsupported payload format in PcmPacker: ${streamSpec.payloadFormat}")
        }

        require(input.size % streamSpec.channelCount == 0) {
            "Input length ${input.size} is not divisible by channel count ${streamSpec.channelCount}. " +
                    "Partial frames are forbidden."
        }

        val bytesPerFrame = FrameMath.bytesPerFrame(streamSpec.channelCount, streamSpec.subslotSize)
        val frameCount = input.size / streamSpec.channelCount
        return frameCount * bytesPerFrame
    }
}
