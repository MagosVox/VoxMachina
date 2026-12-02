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

// MIRROR: transcribed from audio/PcmPacker.kt per charter.H1.
// Heretical delta: operates on HereticalPcmSpec (AAudio-relevant formats only — no USB-DAC fields,
// no DSD variants). audio/FrameMath.bytesPerFrame() NOT mirrored; inline as channelCount × bytesPerSample.
// Zero engine.* or audio.* imports (charter.H1).
// packInto returns a @JvmInline value class over a Long and takes an explicit inputSampleCount
// (samples) — zero per-call heap allocation on the hot pacing path.
package com.voxmachinaaudio.player.heretical.session

import com.voxmachinaaudio.player.common.SessionClipLedger
import com.voxmachinaaudio.player.heretical.dither.HereticalDitherMode
import com.voxmachinaaudio.player.heretical.dither.HereticalDitherSource
import com.voxmachinaaudio.player.heretical.dither.HereticalFixedDitherSource
import com.voxmachinaaudio.player.heretical.dither.HereticalRandomDitherSource
import kotlin.math.roundToInt

/**
 * Heretical-side PCM byte-forging component.
 *
 * Quantizes float32 PCM to integer and packs into byte format for the heretical AAudio path.
 * Mirrors `audio/PcmPacker.kt`. Operates on
 * [HereticalPcmSpec] (S16_LE / S24In32 / S24_3LE / S32_LE — the AAudio-relevant subset).
 * USB-DAC wire formats (DOP, S16_IN_S24_3LE, etc.) are excluded — they never reach this path.
 *
 * ## Clipping responsibility
 *
 * The integer clamp is a **FORCER**: the heretical lane applies NO default level and NO headroom (level, headroom and clip behaviour are the phone's domain), so a float signal beyond
 * full scale reaches this clamp unattenuated and is saturated here. It is not a guardrail behind a
 * conditioning stage; there is none on this lane.
 *
 * [HereticalPackedAudioBuffer.clippedSamples] is the **DETECTOR**: it counts ONLY actual clamps (the
 * post-dither integer exceeded the format range), so a dither-induced saturation just inside full scale is
 * counted -- the same definition as the engine lane (`SessionClipLedger` holds the one statement of it).
 * The count drives no control flow; with a [SessionClipLedger] passed to [packInto] it is added to the
 * per-session carrier as `hereticalPackerClamps`. It is a confession, not a tier. COUNT-ONLY: no limiter,
 * no level change, no output-bit change.
 *
 * ## Dither doctrine (§PK1)
 *
 * [HereticalDitherMode.TPDF] is the production default. Truncation is foreclosed (terminal-fallback
 * discipline). S32_LE never dithers (float32→int32 is lossless
 * for practical amplitudes — same rationale as engine-side §PK1).
 *
 * ## Thread safety
 *
 * [packInto] is pacing-thread-only. The default [HereticalRandomDitherSource] is NOT
 * shared across threads — instantiated lazily here per call to avoid allocation on the
 * hot path once warm.
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1).
 */
internal object HereticalPcmPacker {

    /** Lazy production dither source — only allocated if TPDF mode is used with null source. */
    private val defaultDitherSource by lazy { HereticalRandomDitherSource() }

    /**
     * Pack interleaved float32 PCM into a caller-provided byte buffer.
     *
     * The hot packing path is zero-allocation: [output] is caller-supplied,
     * [HereticalPackedAudioBuffer] is a `@JvmInline value class` over a single `Long`
     * (no heap object), and no intermediate slice copy is performed.
     *
     * @param input Interleaved stereo float array (may be larger than [inputSampleCount]).
     *   Length of the valid region is governed by [inputSampleCount], not `input.size`.
     * @param inputSampleCount Number of samples to consume from [input] (frames × channelCount).
     *   Unit is **samples** (not frames). Must satisfy `inputSampleCount in 0..input.size`
     *   and `inputSampleCount % channelCount == 0`.
     * @param spec Target [HereticalPcmSpec] describing the integer format.
     * @param output Pre-allocated byte buffer. Must be large enough:
     *   `inputSampleCount / channelCount × bytesPerFrame(channelCount, spec)`.
     * @param ditherMode [HereticalDitherMode.TPDF] is the production default.
     * @param ditherSource Injectable for testing; null uses the lazy production LCG.
     * @param clipLedger G-CLIP: when non-null, this call's clamp count is added to
     *   [SessionClipLedger.addHereticalPacker] (DETECTOR; the output is identical with or without it).
     * @return [HereticalPackedAudioBuffer] with [frameCount] and [clippedSamples] packed into a
     *   single `Long` — genuinely zero-alloc on the hot packing path.
     */
    fun packInto(
        input: FloatArray,
        inputSampleCount: Int,
        spec: HereticalPcmSpec,
        output: ByteArray,
        ditherMode: HereticalDitherMode = HereticalDitherMode.TPDF,
        ditherSource: HereticalDitherSource? = null,
        clipLedger: SessionClipLedger? = null,
    ): HereticalPackedAudioBuffer {
        val channelCount = 2  // heretical pipeline is always stereo

        require(inputSampleCount in 0..input.size) {
            "HereticalPcmPacker: inputSampleCount $inputSampleCount out of range 0..${input.size}."
        }
        require(inputSampleCount % channelCount == 0) {
            "HereticalPcmPacker: inputSampleCount $inputSampleCount not divisible by channelCount $channelCount."
        }

        val frameCount = inputSampleCount / channelCount
        val bytesPerSample = spec.bytesPerSample()
        val outputSize = frameCount * channelCount * bytesPerSample

        require(output.size >= outputSize) {
            "HereticalPcmPacker: output buffer too small: ${output.size} < required $outputSize bytes."
        }

        val resolvedSource: HereticalDitherSource? = if (ditherMode == HereticalDitherMode.TPDF) {
            ditherSource ?: defaultDitherSource
        } else null

        val packed = when (spec) {
            HereticalPcmSpec.S16_LE  -> packS16_LE(input, inputSampleCount, output, frameCount, ditherMode, resolvedSource)
            HereticalPcmSpec.S24_3LE -> packS24_3LE(input, inputSampleCount, output, frameCount, ditherMode, resolvedSource)
            HereticalPcmSpec.S24In32 -> packS24In32(input, inputSampleCount, output, frameCount, ditherMode, resolvedSource)
            HereticalPcmSpec.S32_LE  -> packS32_LE(input, inputSampleCount, output, frameCount)
        }
        clipLedger?.addHereticalPacker(packed.clippedSamples)
        return packed
    }


    private fun packS16_LE(
        input: FloatArray,
        inputSampleCount: Int,
        output: ByteArray,
        frameCount: Int,
        ditherMode: HereticalDitherMode,
        ditherSource: HereticalDitherSource?,
    ): HereticalPackedAudioBuffer {
        val bytesPerSample = 2
        val scale = 32_767.0f
        val ditherScale = 1.0f / scale
        var clippedSamples = 0L

        for (i in 0 until inputSampleCount) {
            val sample = input[i]

            val effective = if (ditherMode == HereticalDitherMode.TPDF && ditherSource != null) {
                sample + ditherSource.nextTpdf() * ditherScale
            } else sample

            val scaled = effective * scale
            val quantized = scaled.roundToInt()

            val clamped: Int
            if (quantized > 32_767) {
                clamped = 32_767
                clippedSamples++
            } else if (quantized < -32_768) {
                clamped = -32_768
                clippedSamples++
            } else {
                clamped = quantized
            }

            val byteOffset = i * bytesPerSample
            output[byteOffset]     = (clamped and 0xFF).toByte()
            output[byteOffset + 1] = ((clamped shr 8) and 0xFF).toByte()
        }

        return HereticalPackedAudioBuffer.of(frameCount = frameCount, clippedSamples = clippedSamples)
    }


    private fun packS24_3LE(
        input: FloatArray,
        inputSampleCount: Int,
        output: ByteArray,
        frameCount: Int,
        ditherMode: HereticalDitherMode,
        ditherSource: HereticalDitherSource?,
    ): HereticalPackedAudioBuffer {
        val bytesPerSample = 3
        val scale = 8_388_607.0f
        val ditherScale = 1.0f / scale
        var clippedSamples = 0L

        for (i in 0 until inputSampleCount) {
            val sample = input[i]

            val effective = if (ditherMode == HereticalDitherMode.TPDF && ditherSource != null) {
                sample + ditherSource.nextTpdf() * ditherScale
            } else sample

            val scaled = effective * scale
            val quantized = scaled.roundToInt()

            val clamped: Int
            if (quantized > 8_388_607) {
                clamped = 8_388_607
                clippedSamples++
            } else if (quantized < -8_388_608) {
                clamped = -8_388_608
                clippedSamples++
            } else {
                clamped = quantized
            }

            val byteOffset = i * bytesPerSample
            output[byteOffset]     = (clamped and 0xFF).toByte()
            output[byteOffset + 1] = ((clamped shr 8) and 0xFF).toByte()
            output[byteOffset + 2] = ((clamped shr 16) and 0xFF).toByte()
        }

        return HereticalPackedAudioBuffer.of(frameCount = frameCount, clippedSamples = clippedSamples)
    }

    // ---- S24In32: 24-bit MSB-justified in 32-bit container (4 bytes/sample) ----
    // Wire: [0x00, lo, mid, hi] — matches engine-side S24_IN_32 MSB layout.

    private fun packS24In32(
        input: FloatArray,
        inputSampleCount: Int,
        output: ByteArray,
        frameCount: Int,
        ditherMode: HereticalDitherMode,
        ditherSource: HereticalDitherSource?,
    ): HereticalPackedAudioBuffer {
        val bytesPerSample = 4
        val scale = 8_388_607.0f
        val ditherScale = 1.0f / scale
        var clippedSamples = 0L

        for (i in 0 until inputSampleCount) {
            val sample = input[i]

            val effective = if (ditherMode == HereticalDitherMode.TPDF && ditherSource != null) {
                sample + ditherSource.nextTpdf() * ditherScale
            } else sample

            val scaled = effective * scale
            val quantized = scaled.roundToInt()

            val clamped: Int
            if (quantized > 8_388_607) {
                clamped = 8_388_607
                clippedSamples++
            } else if (quantized < -8_388_608) {
                clamped = -8_388_608
                clippedSamples++
            } else {
                clamped = quantized
            }

            val byteOffset = i * bytesPerSample
            output[byteOffset]     = 0x00.toByte()
            output[byteOffset + 1] = (clamped and 0xFF).toByte()
            output[byteOffset + 2] = ((clamped shr 8) and 0xFF).toByte()
            output[byteOffset + 3] = ((clamped shr 16) and 0xFF).toByte()
        }

        return HereticalPackedAudioBuffer.of(frameCount = frameCount, clippedSamples = clippedSamples)
    }

    // ---- S32_LE: true 32-bit little-endian (4 bytes/sample) — never dithered ----
    // float32→int32 is lossless for practical amplitudes (§PK1). Mirrors engine-side packS32_LE.

    private fun packS32_LE(
        input: FloatArray,
        inputSampleCount: Int,
        output: ByteArray,
        frameCount: Int,
    ): HereticalPackedAudioBuffer {
        val bytesPerSample = 4
        var clippedSamples = 0L

        for (i in 0 until inputSampleCount) {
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
            output[byteOffset]     = (quantized and 0xFF).toByte()
            output[byteOffset + 1] = ((quantized shr 8) and 0xFF).toByte()
            output[byteOffset + 2] = ((quantized shr 16) and 0xFF).toByte()
            output[byteOffset + 3] = ((quantized shr 24) and 0xFF).toByte()
        }

        return HereticalPackedAudioBuffer.of(frameCount = frameCount, clippedSamples = clippedSamples)
    }
}

/**
 * Result of a [HereticalPcmPacker.packInto] call.
 *
 * Typealias-equivalent inlined result type (not a separate file: folds HereticalPackedAudioBuffer as typealias/inline).
 *
 * Packed as a single `Long`: `(frameCount.toLong() shl 32) or (clippedSamples and 0xFFFF_FFFFL)`.
 * Both values are well within range — `frameCount ≤ CHUNK_FRAMES = 4096` and
 * `clippedSamples ≤ sampleCount = 2 × frameCount ≤ 8192` — so no lossless-packing constraint
 * is violated.
 *
 * Genuinely zero-alloc: as a `@JvmInline value class` the JVM unboxes this to a raw `Long`
 * on every hot-path call site where the value is a local `val` consumed immediately (not
 * stored in a collection, made nullable, or passed as `Any`).
 *
 * @property raw The packed `Long` storing frameCount in the high 32 bits and clippedSamples in
 *   the low 32 bits.
 */
@JvmInline
internal value class HereticalPackedAudioBuffer(val raw: Long) {

    /**
     * Number of frames packed.
     *
     * Bounded: `frameCount ≤ CHUNK_FRAMES = 4096`.
     */
    val frameCount: Int get() = (raw ushr 32).toInt()

    /**
     * Count of ACTUAL post-dither clamps that occurred during packing.
     *
     * Incremented only when the quantized integer value exceeded the format range after dither
     * (the heretical true-clamp-count semantic — see [HereticalPcmPacker] class KDoc §"Clipping
     * responsibility"). Non-zero values indicate upstream headroom gaps; this field drives no
     * control flow (diagnostics only).
     *
     * Bounded: `clippedSamples ≤ sampleCount = 2 × frameCount ≤ 8192`.
     *
     * The low-half extractor uses `(raw and 0xFFFF_FFFFL)` — NOT `.toInt()`, which would
     * sign-extend a value with bit 31 set and corrupt the count.
     */
    val clippedSamples: Long get() = raw and 0xFFFF_FFFFL

    companion object {
        /**
         * Pack [frameCount] and [clippedSamples] into a [HereticalPackedAudioBuffer].
         *
         * @param frameCount Number of frames packed. Must be ≤ CHUNK_FRAMES = 4096.
         * @param clippedSamples Count of ACTUAL post-dither clamps. Must be ≤ 8192.
         */
        fun of(frameCount: Int, clippedSamples: Long): HereticalPackedAudioBuffer =
            HereticalPackedAudioBuffer((frameCount.toLong() shl 32) or (clippedSamples and 0xFFFF_FFFFL))
    }
}


/**
 * Bytes per sample for [HereticalPcmSpec].
 *
 * Inlined directly here rather than mirroring `audio/FrameMath.bytesPerFrame()` as a separate
 * file — under AAudio integer formats the computation is `channelCount × bytesPerSample(spec)`
 * with no UAC subslot/bitResolution divergence. Inlining satisfies the rule
 * "audio/FrameMath.bytesPerFrame() is NOT mirrored."
 */
internal fun HereticalPcmSpec.bytesPerSample(): Int = when (this) {
    HereticalPcmSpec.S16_LE  -> 2
    HereticalPcmSpec.S24_3LE -> 3
    HereticalPcmSpec.S24In32 -> 4
    HereticalPcmSpec.S32_LE  -> 4
}

/** Bytes per stereo frame (always channelCount=2 on the heretical path). */
internal fun HereticalPcmSpec.bytesPerFrame(): Int = 2 * bytesPerSample()
