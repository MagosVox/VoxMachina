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

package com.voxmachinaaudio.player.engine.tempered.listen

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Test-side WAV I/O for the G3c render harness (never ships): reads PCM 16/24/32-bit integer and 32-bit float
 * (RIFF/WAVE, plain or `WAVE_FORMAT_EXTENSIBLE`) into interleaved float32 in [-1, 1); writes 32-bit float WAV.
 * The writer adds no metadata chunk beyond `fmt `, `fact` and `data`, so a file carries nothing but its audio.
 */
internal object WavIo {
    class Wav(val sampleRateHz: Int, val channels: Int, val samples: FloatArray) {
        val frames: Int get() = samples.size / channels
    }

    private const val PCM = 1
    private const val FLOAT = 3
    private const val EXTENSIBLE = 0xFFFE

    fun read(file: File): Wav = parse(ByteBuffer.wrap(file.readBytes()))

    fun parse(bytes: ByteArray): Wav = parse(ByteBuffer.wrap(bytes))

    private fun parse(b: ByteBuffer): Wav {
        b.order(ByteOrder.LITTLE_ENDIAN)
        require(b.remaining() >= 12 && tag(b, 0) == "RIFF" && tag(b, 8) == "WAVE") { "not a RIFF/WAVE file" }
        var pos = 12
        var format = 0
        var channels = 0
        var rate = 0
        var bits = 0
        var dataAt = -1
        var dataLen = 0
        while (pos + 8 <= b.limit()) {
            val id = tag(b, pos)
            val size = b.getInt(pos + 4).toLong() and 0xFFFFFFFFL
            val body = pos + 8
            if (id == "fmt ") {
                format = b.getShort(body).toInt() and 0xFFFF
                channels = b.getShort(body + 2).toInt() and 0xFFFF
                rate = b.getInt(body + 4)
                bits = b.getShort(body + 14).toInt() and 0xFFFF
                if (format == EXTENSIBLE) format = b.getShort(body + 24).toInt() and 0xFFFF // the sub-format GUID's first word
            } else if (id == "data") {
                dataAt = body
                dataLen = minOf(size, (b.limit() - body).toLong()).toInt()
                break
            }
            pos = body + size.toInt() + (size.toInt() and 1)
        }
        require(dataAt >= 0 && channels > 0 && rate > 0) { "no fmt/data chunk" }
        val bytesPer = bits / 8
        val count = dataLen / bytesPer / channels * channels
        val out = FloatArray(count)
        for (i in 0 until count) {
            val at = dataAt + i * bytesPer
            out[i] = when {
                format == FLOAT && bits == 32 -> b.getFloat(at)
                format == PCM && bits == 16 -> b.getShort(at) / 32768f
                format == PCM && bits == 24 -> {
                    val v = (b.get(at).toInt() and 0xFF) or ((b.get(at + 1).toInt() and 0xFF) shl 8) or (b.get(at + 2).toInt() shl 16)
                    v / 8388608f
                }
                format == PCM && bits == 32 -> (b.getInt(at) / 2147483648.0).toFloat()
                else -> error("unsupported WAV format $format at $bits bits")
            }
        }
        return Wav(rate, channels, out)
    }

    private fun tag(b: ByteBuffer, at: Int) = String(CharArray(4) { (b.get(at + it).toInt() and 0xFF).toChar() })

    fun toBytes(wav: Wav): ByteArray {
        val data = wav.samples.size * 4
        val b = ByteBuffer.allocate(12 + 26 + 12 + 8 + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(b.capacity() - 8).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(18).putShort(FLOAT.toShort()).putShort(wav.channels.toShort())
            .putInt(wav.sampleRateHz).putInt(wav.sampleRateHz * wav.channels * 4).putShort((wav.channels * 4).toShort())
            .putShort(32).putShort(0)
        b.put("fact".toByteArray()).putInt(4).putInt(wav.frames)
        b.put("data".toByteArray()).putInt(data)
        for (v in wav.samples) b.putFloat(v)
        return b.array()
    }

    fun write(file: File, wav: Wav) = file.writeBytes(toBytes(wav))
}
