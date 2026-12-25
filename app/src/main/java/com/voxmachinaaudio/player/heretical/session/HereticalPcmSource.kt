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

// Zero engine.* or audio.* imports.
// Parameterized by [OutputEncoding] — FLOAT pass-through, S24_LE pack, S16_LE dither.
package com.voxmachinaaudio.player.heretical.session

import android.media.AudioFormat
import com.voxmachinaaudio.player.common.SessionClipLedger
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import kotlin.math.roundToInt

/**
 * Output encoding mode for [HereticalPcmSource].
 *
 * - [FLOAT]    — pass the float samples through unchanged; the pacing loop writes a
 *               [FloatArray] directly to AudioTrack via the float overload.
 * - [PCM_24BIT] — pack each sample as 3-byte S24_LE into the output [ByteArray].
 * - [PCM_16BIT] — existing TPDF-dithered S16_LE path (backward-compatible default).
 *
 * [bytesPerSampleInByteArray] is the packed byte count per sample in the output
 * [ByteArray]. For [FLOAT] this is 0 — the source does not write a [ByteArray];
 * the float array is carried through [readFloat].
 */
internal enum class OutputEncoding(
    /** Bytes per sample in the packed output ByteArray. 0 for FLOAT (no byte packing). */
    val bytesPerSampleInByteArray: Int,
) {
    FLOAT(0),
    PCM_24BIT(3),
    PCM_16BIT(2),
    ;

    companion object {
        /**
         * Derive [OutputEncoding] from an [AudioFormat] encoding constant.
         * Unknown values fall back to [PCM_16BIT].
         */
        fun fromAudioFormatEncoding(encoding: Int): OutputEncoding = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> FLOAT
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> PCM_24BIT
            AudioFormat.ENCODING_PCM_16BIT -> PCM_16BIT
            else -> PCM_16BIT
        }
    }
}

/**
 * Concrete [HereticalAudioSource] for the heretical pipeline.
 *
 * Reads float32 PCM from [upstream] (the assembled resampler, DSP and gain chain),
 * and produces output according to [outputEncoding]:
 *
 * - **FLOAT** — float samples are passed through unchanged; the pacing loop writes
 *   them directly via [AudioTrack.write(FloatArray, …)]. Access via [readFloat].
 * - **24-bit (S24_LE)** — each float sample is scaled to ±8_388_607 and packed as
 *   3-byte little-endian into the output [ByteArray]. No dither (24-bit headroom is
 *   sufficient for material from a floating-point chain). Access via [read].
 * - **16-bit (S16_LE)** — existing TPDF-dithered S16_LE path. Access via [read].
 *
 * The downstream AudioTrack saturating clamp is the final clip guard for all paths.
 *
 * ## Pipeline position
 *
 * ```
 * Decoder → [optional DsdToPcmSource] → DSP chain → HotSwappableResamplerSource
 *         → [AudioTrack path: DSP chain] → HereticalGainStage → [this class] → HereticalAudioTrackSink.write*()
 * ```
 *
 * ## Dither (16-bit path only)
 *
 * TPDF dither is applied at ±1 LSB of S16 resolution using an LCG to avoid
 * `AtomicLong` CAS contention on the pacing thread. Dither is suppressed for zero
 * samples (silence) per §PK1 constraint C1.
 *
 * ## Quantization
 *
 * S16_LE: saturating clamp to ±32767 / -32768 with explicit overflow prevention.
 * S24_LE: saturating clamp to ±8_388_607 / -8_388_608.
 * FLOAT: no quantization — samples pass through as-is from upstream.
 *
 * ## Thread safety
 *
 * All methods are called from the heretical pacing thread only. No concurrent callers.
 */
internal class HereticalPcmSource(
    private val upstream: PcmFloatSource,
    /**
     * Frames per read chunk. Drives the float work-buffer size.
     * Must match the [HereticalStreamingSession] chunk frame count for zero-allocation hot path.
     */
    private val framesPerChunk: Int,
    /**
     * Output encoding mode. Controls whether [read] packs bytes or [readFloat]
     * passes the float array through.
     *
     * Default: [OutputEncoding.PCM_16BIT] — backward-compatible with existing callers.
     */
    private val outputEncoding: OutputEncoding = OutputEncoding.PCM_16BIT,
    /**
     * G-CLIP: the per-session clip carrier. The S16 and S24 integer clamps below are FORCERs; their counts
     * (samples whose clamp arm was taken, post-dither) are DETECTORs added once per read as
     * `hereticalSourceClamps`. Null = uncounted (no behaviour differs). Count-only: no limiter, no level
     * change, no output-bit change; a confession, not a tier.
     */
    private val clipLedger: SessionClipLedger? = null,
) : HereticalAudioSource {

    private companion object {
        private const val BYTES_PER_SAMPLE_S16 = 2

        private const val BYTES_PER_SAMPLE_S24 = 3

        /** S16_LE quantization scale — max positive value for 16-bit signed integer. */
        private const val S16_SCALE = 32_767.0f

        /** S24_LE quantization scale — max positive value for 24-bit signed integer. */
        private const val S24_SCALE = 8_388_607.0f

        /** ±1 LSB dither amplitude in float domain (S16 only). */
        private val DITHER_SCALE = 1.0f / S16_SCALE

        private const val LCG_MULT = 0x5DEECE66DL
        private const val LCG_ADD = 0xBL
        private const val LCG_MASK = 0xFFFFFFFFFFFFL  // 48-bit modulus
    }

    private val channelCount = upstream.channelCount
    private val floatBuf = FloatArray(framesPerChunk * channelCount)

    private var lcgSeed = System.nanoTime() xor 0x5DEECE66DL

    private fun lcgNextFloat(): Float {
        lcgSeed = (lcgSeed * LCG_MULT + LCG_ADD) and LCG_MASK
        return ((lcgSeed ushr 24) and 0xFFFFFFL).toFloat() / (1 shl 24).toFloat()
    }

    private fun nextTpdf(): Float = lcgNextFloat() - lcgNextFloat()

    override val isExhausted: Boolean
        get() = upstream.isExhausted

    /**
     * Read up to [maxBytes] of packed integer PCM into [buf] at [offsetInBytes].
     *
     * For [OutputEncoding.PCM_16BIT]: reads float frames, dithers, quantizes to S16_LE,
     * packs into [buf]. For [OutputEncoding.PCM_24BIT]: reads float frames, quantizes to
     * S24_LE (3 bytes per sample, little-endian), packs into [buf].
     *
     * For [OutputEncoding.FLOAT]: returns 0 — use [readFloat] instead.
     *
     * @return Bytes written, 0 on source exhaustion or unsupported encoding, negative on error.
     */
    override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
        return when (outputEncoding) {
            OutputEncoding.PCM_16BIT -> readS16(buf, offsetInBytes, maxBytes)
            OutputEncoding.PCM_24BIT -> readS24(buf, offsetInBytes, maxBytes)
            OutputEncoding.FLOAT -> 0 // Caller must use readFloat() for FLOAT encoding
        }
    }

    /**
     * Read up to [maxFrames] float frames into [target] (for [OutputEncoding.FLOAT]).
     *
     * Reads [maxFrames] interleaved float samples from [upstream] directly into [target].
     * No quantization, no dither — samples are passed through as-is from the float chain
     * (already processed by [HereticalGainStage]).
     *
     * Returns 0 when encoding is NOT [OutputEncoding.FLOAT] (caller must use [read]).
     *
     * @param target  Pre-allocated destination FloatArray from the pacing loop.
     * @param maxFrames Maximum frames to read (must be <= target.size / channelCount).
     * @return Frames written into [target], or 0 when not applicable.
     */
    fun readFloat(target: FloatArray, maxFrames: Int): Int {
        if (outputEncoding != OutputEncoding.FLOAT) return 0
        return upstream.readInterleaved(target, maxFrames)
    }


    private fun readS16(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
        val maxFrames = minOf(framesPerChunk, maxBytes / (channelCount * BYTES_PER_SAMPLE_S16))
        if (maxFrames <= 0) return 0

        val framesRead = upstream.readInterleaved(floatBuf, maxFrames)
        if (framesRead <= 0) return 0

        val samplesRead = framesRead * channelCount
        var outPos = offsetInBytes
        var clamps = 0L

        for (i in 0 until samplesRead) {
            val sample = floatBuf[i]

            // TPDF dither: suppress for silence (§PK1 constraint C1)
            val effective = if (sample == 0.0f) {
                sample
            } else {
                sample + nextTpdf() * DITHER_SCALE
            }

            val scaled = effective * S16_SCALE
            val quantized = scaled.roundToInt()

            // Saturating clamp — explicit, never wrap
            val clamped = when {
                quantized > 32_767 -> { clamps++; 32_767 }
                quantized < -32_768 -> { clamps++; -32_768 }
                else -> quantized
            }

            // S16_LE: low byte first
            buf[outPos] = (clamped and 0xFF).toByte()
            buf[outPos + 1] = ((clamped shr 8) and 0xFF).toByte()
            outPos += BYTES_PER_SAMPLE_S16
        }
        clipLedger?.addHereticalSource(clamps)

        return framesRead * channelCount * BYTES_PER_SAMPLE_S16
    }


    /**
     * Read up to [maxBytes] of 24-bit little-endian integer PCM into [buf].
     *
     * Each float sample is scaled by [S24_SCALE] (8_388_607) and clamped to
     * ±8_388_607 / -8_388_608. No dither — 24-bit resolution has sufficient
     * headroom that TPDF dither is below the noise floor of any downstream device.
     *
     * S24_LE packing: 3 bytes per sample, low byte first (byte 0 = bits 7-0,
     * byte 1 = bits 15-8, byte 2 = bits 23-16). This matches
     * `AudioFormat.ENCODING_PCM_24BIT_PACKED`.
     */
    private fun readS24(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
        val maxFrames = minOf(framesPerChunk, maxBytes / (channelCount * BYTES_PER_SAMPLE_S24))
        if (maxFrames <= 0) return 0

        val framesRead = upstream.readInterleaved(floatBuf, maxFrames)
        if (framesRead <= 0) return 0

        val samplesRead = framesRead * channelCount
        var outPos = offsetInBytes
        var clamps = 0L

        for (i in 0 until samplesRead) {
            val scaled = floatBuf[i] * S24_SCALE
            val quantized = scaled.roundToInt()

            // Saturating clamp — explicit, never wrap (S24 signed range)
            val clamped = when {
                quantized > 8_388_607  -> { clamps++; 8_388_607 }
                quantized < -8_388_608 -> { clamps++; -8_388_608 }
                else -> quantized
            }

            // S24_LE: 3 bytes, low byte first
            buf[outPos]     = (clamped          and 0xFF).toByte()
            buf[outPos + 1] = ((clamped shr 8)  and 0xFF).toByte()
            buf[outPos + 2] = ((clamped shr 16) and 0xFF).toByte()
            outPos += BYTES_PER_SAMPLE_S24
        }
        clipLedger?.addHereticalSource(clamps)

        return framesRead * channelCount * BYTES_PER_SAMPLE_S24
    }

    override fun close() {
        upstream.close()
    }
}
