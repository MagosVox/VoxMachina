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

package com.voxmachinaaudio.player.engine.dsp

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal hand-rolled WAV parser for IR loading.
 *
 * Supports the file format variants commonly produced by AutoEQ, Oratory1990,
 * REW, and standard DAW IR exporters:
 *
 *   - WAVE_FORMAT_PCM (0x0001): 16, 24, or 32 bit signed little-endian integer
 *   - WAVE_FORMAT_IEEE_FLOAT (0x0003): 32 bit little-endian float
 *   - WAVE_FORMAT_EXTENSIBLE (0xFFFE) with the PCM or IEEE_FLOAT SubFormat GUID
 *
 * Channel layout: mono or stereo only (1 or 2 channels). Higher channel counts
 * are rejected with [WavParseError.BAD_CHANNEL_COUNT] before any sample data
 * is read.
 *
 * Sample data is converted to interleaved float32 in the [-1.0, 1.0] range,
 * matching the format the convolver and the float pipeline expect downstream.
 *
 * Pure Kotlin, no Android dependency. JVM unit-testable.
 */
internal object WavParser {

    /** WAV audioFormat codes (fmt chunk, first u16 little-endian). */
    private const val FORMAT_PCM = 0x0001
    private const val FORMAT_IEEE_FLOAT = 0x0003
    private const val FORMAT_EXTENSIBLE = 0xFFFE

    /**
     * KSDATAFORMAT_SUBTYPE_PCM GUID for EXTENSIBLE format.
     * 00000001-0000-0010-8000-00aa00389b71 in little-endian byte order.
     */
    private val SUBFORMAT_PCM = byteArrayOf(
        0x01, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x10, 0x00,
        0x80.toByte(), 0x00, 0x00, 0xAA.toByte(),
        0x00, 0x38, 0x9B.toByte(), 0x71,
    )

    /**
     * KSDATAFORMAT_SUBTYPE_IEEE_FLOAT GUID for EXTENSIBLE format.
     * 00000003-0000-0010-8000-00aa00389b71 in little-endian byte order.
     */
    private val SUBFORMAT_IEEE_FLOAT = byteArrayOf(
        0x03, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x10, 0x00,
        0x80.toByte(), 0x00, 0x00, 0xAA.toByte(),
        0x00, 0x38, 0x9B.toByte(), 0x71,
    )

    /**
     * Parse a WAV file from raw bytes.
     *
     * @param bytes Full WAV file contents.
     * @param maxSamplesPerChannel Hard cap on per-channel sample count. Files
     *   exceeding this are rejected with [WavParseError.TOO_MANY_FRAMES] without
     *   allocating the float sample array.
     */
    fun parse(bytes: ByteArray, maxSamplesPerChannel: Int): WavParseResult {
        // Minimum bytes needed to safely read the RIFF/WAVE header (4 + 4 + 4).
        // Files larger than this but missing required chunks fall through to
        // the chunk-iteration loop, which produces a more specific failure
        // (MISSING_FMT_CHUNK / MISSING_DATA_CHUNK / TRUNCATED via the chunk
        // size overflow check).
        if (bytes.size < 12) {
            return WavParseResult.Failure(
                WavParseError.TRUNCATED,
                "file is ${bytes.size} bytes, minimum RIFF/WAVE header is 12",
            )
        }

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        val riffMagic = buf.getInt()  // "RIFF"
        if (riffMagic != FOURCC_RIFF) {
            return WavParseResult.Failure(
                WavParseError.BAD_RIFF_MAGIC,
                "expected RIFF magic, got 0x${riffMagic.toString(16)}",
            )
        }
        // Skip RIFF size (4 bytes)
        buf.getInt()
        val waveMagic = buf.getInt()  // "WAVE"
        if (waveMagic != FOURCC_WAVE) {
            return WavParseResult.Failure(
                WavParseError.BAD_RIFF_MAGIC,
                "expected WAVE magic, got 0x${waveMagic.toString(16)}",
            )
        }

        var fmt: FmtChunk? = null
        var dataStart = -1
        var dataSize = -1

        while (buf.remaining() >= 8) {
            val chunkId = buf.getInt()
            val chunkSize = buf.getInt()
            if (chunkSize < 0 || chunkSize > buf.remaining()) {
                return WavParseResult.Failure(
                    WavParseError.TRUNCATED,
                    "chunk 0x${chunkId.toString(16)} declares size=$chunkSize," +
                        " remaining=${buf.remaining()}",
                )
            }
            val chunkStart = buf.position()
            when (chunkId) {
                FOURCC_FMT -> {
                    fmt = parseFmtChunk(bytes, chunkStart, chunkSize)
                        ?: return WavParseResult.Failure(
                            WavParseError.UNSUPPORTED_FORMAT,
                            "fmt chunk parse failed (size=$chunkSize)",
                        )
                }
                FOURCC_DATA -> {
                    dataStart = chunkStart
                    dataSize = chunkSize
                }
                else -> {
                    // Skip unknown/uninteresting chunks (LIST, JUNK, fact, etc.)
                }
            }
            // Advance past this chunk. WAV chunks are 2-byte aligned: pad if odd.
            buf.position(chunkStart + chunkSize)
            if (chunkSize and 1 == 1 && buf.remaining() >= 1) {
                buf.position(buf.position() + 1)  // pad byte
            }
            if (fmt != null && dataStart >= 0) break
        }

        if (fmt == null) {
            return WavParseResult.Failure(WavParseError.MISSING_FMT_CHUNK, "no fmt chunk found")
        }
        if (dataStart < 0) {
            return WavParseResult.Failure(WavParseError.MISSING_DATA_CHUNK, "no data chunk found")
        }

        if (fmt.channels !in 1..2) {
            return WavParseResult.Failure(
                WavParseError.BAD_CHANNEL_COUNT,
                "channels=${fmt.channels} (only 1 or 2 supported)",
            )
        }
        if (fmt.sampleRate <= 0) {
            return WavParseResult.Failure(
                WavParseError.BAD_SAMPLE_RATE,
                "sampleRate=${fmt.sampleRate}",
            )
        }
        if (fmt.blockAlign <= 0) {
            return WavParseResult.Failure(
                WavParseError.UNSUPPORTED_FORMAT,
                "blockAlign=${fmt.blockAlign}",
            )
        }

        val samplesPerChannel = dataSize / fmt.blockAlign
        if (samplesPerChannel == 0) {
            return WavParseResult.Failure(
                WavParseError.EMPTY_IR,
                "data chunk holds zero frames",
            )
        }
        if (samplesPerChannel > maxSamplesPerChannel) {
            return WavParseResult.Failure(
                WavParseError.TOO_MANY_FRAMES,
                "samplesPerChannel=$samplesPerChannel exceeds cap $maxSamplesPerChannel",
                frames = samplesPerChannel.toLong(),
                rateHz = fmt.sampleRate,
            )
        }

        val interleavedSize = samplesPerChannel * fmt.channels
        val out = FloatArray(interleavedSize)
        when (fmt.effectiveFormat) {
            FORMAT_PCM -> when (fmt.bitsPerSample) {
                16 -> decodePcm16(bytes, dataStart, out)
                24 -> decodePcm24(bytes, dataStart, out)
                32 -> decodePcm32(bytes, dataStart, out)
                else -> return WavParseResult.Failure(
                    WavParseError.UNSUPPORTED_FORMAT,
                    "PCM bitsPerSample=${fmt.bitsPerSample} (need 16, 24, or 32)",
                )
            }
            FORMAT_IEEE_FLOAT -> when (fmt.bitsPerSample) {
                32 -> decodeFloat32(bytes, dataStart, out)
                else -> return WavParseResult.Failure(
                    WavParseError.UNSUPPORTED_FORMAT,
                    "IEEE_FLOAT bitsPerSample=${fmt.bitsPerSample} (need 32)",
                )
            }
            else -> return WavParseResult.Failure(
                WavParseError.UNSUPPORTED_FORMAT,
                "audioFormat=0x${fmt.effectiveFormat.toString(16)}",
            )
        }

        return WavParseResult.Success(
            WavData(
                sampleRate = fmt.sampleRate,
                channels = fmt.channels,
                samplesPerChannel = samplesPerChannel,
                samples = out,
            ),
        )
    }


    /**
     * Parsed fmt chunk fields. [effectiveFormat] is either [FORMAT_PCM] or
     * [FORMAT_IEEE_FLOAT] — even for EXTENSIBLE files, the parser collapses
     * the SubFormat GUID down to one of these two for the downstream switch.
     */
    private data class FmtChunk(
        val effectiveFormat: Int,
        val channels: Int,
        val sampleRate: Int,
        val blockAlign: Int,
        val bitsPerSample: Int,
    )

    private fun parseFmtChunk(bytes: ByteArray, start: Int, size: Int): FmtChunk? {
        if (size < 16) return null
        val buf = ByteBuffer.wrap(bytes, start, size).order(ByteOrder.LITTLE_ENDIAN)
        val audioFormat = buf.getShort().toInt() and 0xFFFF
        val channels = buf.getShort().toInt() and 0xFFFF
        val sampleRate = buf.getInt()
        // skip byteRate (4 bytes)
        buf.getInt()
        val blockAlign = buf.getShort().toInt() and 0xFFFF
        val bitsPerSample = buf.getShort().toInt() and 0xFFFF

        val effectiveFormat = if (audioFormat == FORMAT_EXTENSIBLE) {
            // EXTENSIBLE: needs cbSize + extension fields including SubFormat GUID
            if (size < 40) return null
            // skip cbSize (2 bytes), validBitsPerSample (2 bytes), channelMask (4 bytes)
            buf.getShort()
            buf.getShort()
            buf.getInt()
            // SubFormat GUID is 16 bytes
            val subFormat = ByteArray(16)
            buf.get(subFormat)
            when {
                subFormat.contentEquals(SUBFORMAT_PCM) -> FORMAT_PCM
                subFormat.contentEquals(SUBFORMAT_IEEE_FLOAT) -> FORMAT_IEEE_FLOAT
                else -> return null  // unsupported SubFormat GUID
            }
        } else {
            audioFormat
        }

        return FmtChunk(effectiveFormat, channels, sampleRate, blockAlign, bitsPerSample)
    }

    private fun decodePcm16(bytes: ByteArray, start: Int, out: FloatArray) {
        val buf = ByteBuffer.wrap(bytes, start, out.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        val scale = 1.0f / 32768.0f
        for (i in out.indices) {
            out[i] = buf.getShort().toInt() * scale
        }
    }

    private fun decodePcm24(bytes: ByteArray, start: Int, out: FloatArray) {
        val scale = 1.0f / 8388608.0f  // 2^23
        var off = start
        for (i in out.indices) {
            // Little-endian 24-bit signed: low byte, mid byte, high byte (signed)
            val b0 = bytes[off].toInt() and 0xFF
            val b1 = bytes[off + 1].toInt() and 0xFF
            val b2 = bytes[off + 2].toInt()  // signed — preserves sign extension
            val sample24 = (b2 shl 16) or (b1 shl 8) or b0
            out[i] = sample24 * scale
            off += 3
        }
    }

    private fun decodePcm32(bytes: ByteArray, start: Int, out: FloatArray) {
        val buf = ByteBuffer.wrap(bytes, start, out.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        val scale = 1.0f / 2147483648.0f  // 2^31
        for (i in out.indices) {
            out[i] = buf.getInt() * scale
        }
    }

    private fun decodeFloat32(bytes: ByteArray, start: Int, out: FloatArray) {
        val buf = ByteBuffer.wrap(bytes, start, out.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in out.indices) {
            out[i] = buf.getFloat()
        }
    }

    // FourCC constants in little-endian DWORD form
    private const val FOURCC_RIFF = 0x46464952  // "RIFF"
    private const val FOURCC_WAVE = 0x45564157  // "WAVE"
    private const val FOURCC_FMT  = 0x20746D66  // "fmt "
    private const val FOURCC_DATA = 0x61746164  // "data"
}

/** Internal failure vocabulary for [WavParser]. */
internal enum class WavParseError {
    BAD_RIFF_MAGIC,
    TRUNCATED,
    MISSING_FMT_CHUNK,
    MISSING_DATA_CHUNK,
    UNSUPPORTED_FORMAT,
    BAD_CHANNEL_COUNT,
    BAD_SAMPLE_RATE,
    TOO_MANY_FRAMES,
    EMPTY_IR,
}

/** Sealed result type for [WavParser.parse]. */
internal sealed class WavParseResult {
    data class Success(val data: WavData) : WavParseResult()
    /**
     * [frames] and [rateHz] are the file's own length and rate, filled only by [WavParseError.TOO_MANY_FRAMES] (the refusal is by
     * frames, so its length in time follows the file's rate); null for every other error.
     */
    data class Failure(
        val error: WavParseError,
        val detail: String,
        val frames: Long? = null,
        val rateHz: Int? = null,
    ) : WavParseResult()
}

/**
 * Successfully parsed WAV file.
 *
 * @property sampleRate Source sample rate from the fmt chunk.
 * @property channels 1 (mono) or 2 (stereo).
 * @property samplesPerChannel Per-channel sample count.
 * @property samples Interleaved float32 samples in [-1.0, 1.0]. Length is
 *   [samplesPerChannel] × [channels].
 */
internal data class WavData(
    val sampleRate: Int,
    val channels: Int,
    val samplesPerChannel: Int,
    val samples: FloatArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WavData) return false
        if (sampleRate != other.sampleRate) return false
        if (channels != other.channels) return false
        if (samplesPerChannel != other.samplesPerChannel) return false
        if (!samples.contentEquals(other.samples)) return false
        return true
    }

    override fun hashCode(): Int {
        var result = sampleRate
        result = 31 * result + channels
        result = 31 * result + samplesPerChannel
        result = 31 * result + samples.contentHashCode()
        return result
    }
}
