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
 * In-memory WAV file synthesizer for [WavParserTest] and [ConvolverIrLoaderTest].
 *
 * Builds the byte sequences the parser expects to consume so that the tests
 * are self-contained — no checked-in binary fixture files, no hex dumps to
 * chase, every test reads exactly the bytes it produces.
 *
 * Supports the variants the production loader actually accepts:
 *   - PCM 16/24/32 bit signed integer, mono or stereo
 *   - IEEE_FLOAT 32 bit, mono or stereo
 *   - WAVE_FORMAT_EXTENSIBLE wrapping either of the above
 *
 * Plus a few intentional malformations for the rejection tests:
 *   - Truncated file
 *   - Bad RIFF / WAVE magic
 *   - Missing fmt chunk
 *   - Missing data chunk
 *   - Surround channel count
 *   - Unknown EXTENSIBLE subformat
 *   - Empty data chunk
 */
internal object WavBuilder {

    private const val FOURCC_RIFF = 0x46464952
    private const val FOURCC_WAVE = 0x45564157
    private const val FOURCC_FMT  = 0x20746D66
    private const val FOURCC_DATA = 0x61746164
    private const val FOURCC_JUNK = 0x4B4E554A

    private const val FORMAT_PCM = 0x0001
    private const val FORMAT_IEEE_FLOAT = 0x0003
    private const val FORMAT_EXTENSIBLE = 0xFFFE

    private val SUBFORMAT_PCM = byteArrayOf(
        0x01, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x10, 0x00,
        0x80.toByte(), 0x00, 0x00, 0xAA.toByte(),
        0x00, 0x38, 0x9B.toByte(), 0x71,
    )

    private val SUBFORMAT_IEEE_FLOAT = byteArrayOf(
        0x03, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x10, 0x00,
        0x80.toByte(), 0x00, 0x00, 0xAA.toByte(),
        0x00, 0x38, 0x9B.toByte(), 0x71,
    )

    // ---- PCM happy-path builders ----

    fun pcm16(sampleRate: Int, channels: Int, samples: ShortArray): ByteArray {
        require(samples.size % channels == 0)
        val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) data.putShort(s)
        return buildWav(FORMAT_PCM, channels, sampleRate, 16, data.array(), useExtensible = false)
    }

    fun pcm24(sampleRate: Int, channels: Int, samples24: IntArray): ByteArray {
        require(samples24.size % channels == 0)
        val data = ByteArray(samples24.size * 3)
        var off = 0
        for (s in samples24) {
            data[off++] = (s and 0xFF).toByte()
            data[off++] = ((s shr 8) and 0xFF).toByte()
            data[off++] = ((s shr 16) and 0xFF).toByte()
        }
        return buildWav(FORMAT_PCM, channels, sampleRate, 24, data, useExtensible = false)
    }

    fun pcm32(sampleRate: Int, channels: Int, samples: IntArray): ByteArray {
        require(samples.size % channels == 0)
        val data = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) data.putInt(s)
        return buildWav(FORMAT_PCM, channels, sampleRate, 32, data.array(), useExtensible = false)
    }

    fun float32(sampleRate: Int, channels: Int, samples: FloatArray): ByteArray {
        require(samples.size % channels == 0)
        val data = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) data.putFloat(s)
        return buildWav(
            FORMAT_IEEE_FLOAT, channels, sampleRate, 32,
            data.array(), useExtensible = false,
        )
    }

    // ---- EXTENSIBLE builders ----

    fun extensiblePcm16(sampleRate: Int, channels: Int, samples: ShortArray): ByteArray {
        val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) data.putShort(s)
        return buildWav(
            FORMAT_PCM, channels, sampleRate, 16, data.array(),
            useExtensible = true, extensibleSubformat = SUBFORMAT_PCM,
        )
    }

    fun extensibleFloat32(sampleRate: Int, channels: Int, samples: FloatArray): ByteArray {
        val data = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) data.putFloat(s)
        return buildWav(
            FORMAT_IEEE_FLOAT, channels, sampleRate, 32, data.array(),
            useExtensible = true, extensibleSubformat = SUBFORMAT_IEEE_FLOAT,
        )
    }

    /** EXTENSIBLE with a garbage SubFormat GUID — used to test UNSUPPORTED_FORMAT. */
    fun extensibleUnknownSubformat(
        sampleRate: Int,
        channels: Int,
        samples: ShortArray,
    ): ByteArray {
        val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) data.putShort(s)
        val garbageGuid = ByteArray(16) { 0xCC.toByte() }
        return buildWav(
            FORMAT_PCM, channels, sampleRate, 16, data.array(),
            useExtensible = true, extensibleSubformat = garbageGuid,
        )
    }

    // ---- Variants for chunk-skipping tests ----

    /** Inserts a JUNK chunk before the fmt chunk to verify parser skips unknowns. */
    fun pcm16WithJunkBeforeFmt(sampleRate: Int, channels: Int, samples: ShortArray): ByteArray {
        val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) data.putShort(s)
        return buildWav(
            FORMAT_PCM, channels, sampleRate, 16, data.array(),
            useExtensible = false, junkChunkBeforeFmt = ByteArray(7) { 0xAB.toByte() },
        )
    }

    // ---- Malformations for rejection tests ----

    /** 8 bytes — too small to even hold the RIFF/WAVE header. */
    fun truncatedJustHeader(): ByteArray = ByteArray(8)

    fun badRiffMagic(): ByteArray = ByteArray(64) { 0x00 }
        .also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(0x12345678) }

    fun missingFmtChunk(): ByteArray {
        // RIFF + size + WAVE + data chunk only — no fmt chunk
        val dataBytes = ByteArray(8) { it.toByte() }
        val total = 12 + 8 + dataBytes.size  // RIFF/size/WAVE + data hdr + data body
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(FOURCC_RIFF)
        buf.putInt(total - 8)
        buf.putInt(FOURCC_WAVE)
        buf.putInt(FOURCC_DATA)
        buf.putInt(dataBytes.size)
        buf.put(dataBytes)
        return buf.array()
    }

    fun missingDataChunk(): ByteArray {
        // RIFF + size + WAVE + fmt chunk only — no data chunk
        val total = 12 + 8 + 16  // RIFF/size/WAVE + fmt hdr + fmt body
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(FOURCC_RIFF)
        buf.putInt(total - 8)
        buf.putInt(FOURCC_WAVE)
        buf.putInt(FOURCC_FMT)
        buf.putInt(16)
        buf.putShort(FORMAT_PCM.toShort())
        buf.putShort(2)  // channels
        buf.putInt(48000)  // sampleRate
        buf.putInt(48000 * 4)  // byteRate
        buf.putShort(4)  // blockAlign
        buf.putShort(16)  // bitsPerSample
        return buf.array()
    }

    fun pcm16Surround(sampleRate: Int, frameCount: Int): ByteArray {
        // 6 channels (5.1) — should be rejected by BAD_CHANNEL_COUNT
        val samples = ShortArray(frameCount * 6)
        return buildWav(FORMAT_PCM, 6, sampleRate, 16,
            run {
                val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (s in samples) data.putShort(s)
                data.array()
            },
            useExtensible = false,
        )
    }

    fun emptyDataChunk(): ByteArray = buildWav(
        FORMAT_PCM, 2, 48000, 16, ByteArray(0), useExtensible = false,
    )

    fun pcm8Bit(): ByteArray = buildWav(
        FORMAT_PCM, 2, 48000, 8, ByteArray(8) { it.toByte() }, useExtensible = false,
    )

    // ---- Low-level builder ----

    /**
     * @param audioFormat WAV format code (used directly when useExtensible=false).
     *   When useExtensible=true, the wave-format field is set to 0xFFFE and
     *   [extensibleSubformat] is written into the SubFormat GUID slot.
     * @param junkChunkBeforeFmt Optional payload for a JUNK chunk written
     *   before the fmt chunk. Used to verify the parser skips unknown chunks.
     */
    private fun buildWav(
        audioFormat: Int,
        channels: Int,
        sampleRate: Int,
        bitsPerSample: Int,
        dataBytes: ByteArray,
        useExtensible: Boolean,
        extensibleSubformat: ByteArray? = null,
        junkChunkBeforeFmt: ByteArray? = null,
    ): ByteArray {
        if (useExtensible) require(extensibleSubformat != null && extensibleSubformat.size == 16)

        val bytesPerSample = bitsPerSample / 8
        val blockAlign = channels * bytesPerSample
        val byteRate = sampleRate * blockAlign
        val fmtChunkSize = if (useExtensible) 40 else 16

        val junkChunkBytes = junkChunkBeforeFmt?.let {
            val padded = if (it.size and 1 == 1) it.size + 1 else it.size
            8 + padded
        } ?: 0

        val fileSize = 4 +  // "WAVE"
            junkChunkBytes +
            8 + fmtChunkSize +  // fmt chunk header + body
            8 + dataBytes.size  // data chunk header + body

        val buf = ByteBuffer.allocate(8 + fileSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(FOURCC_RIFF)
        buf.putInt(fileSize)
        buf.putInt(FOURCC_WAVE)

        if (junkChunkBeforeFmt != null) {
            buf.putInt(FOURCC_JUNK)
            buf.putInt(junkChunkBeforeFmt.size)
            buf.put(junkChunkBeforeFmt)
            if (junkChunkBeforeFmt.size and 1 == 1) buf.put(0)  // padding byte
        }

        buf.putInt(FOURCC_FMT)
        buf.putInt(fmtChunkSize)
        buf.putShort((if (useExtensible) FORMAT_EXTENSIBLE else audioFormat).toShort())
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(byteRate)
        buf.putShort(blockAlign.toShort())
        buf.putShort(bitsPerSample.toShort())
        if (useExtensible) {
            buf.putShort(22)  // cbSize
            buf.putShort(bitsPerSample.toShort())  // validBitsPerSample
            buf.putInt(0x03)  // channelMask: FRONT_LEFT | FRONT_RIGHT
            buf.put(extensibleSubformat!!)
        }

        buf.putInt(FOURCC_DATA)
        buf.putInt(dataBytes.size)
        buf.put(dataBytes)

        return buf.array()
    }
}
