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

package com.voxmachinaaudio.player.data

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin decoder for MP4 `moov.trak.mdia.minf.stbl.stsd` (sample-description).
 *
 * Parses the first sample-entry to surface codec 4CC, channel count, and sample
 * rate from the AudioSampleEntry layout (ISO/IEC 14496-12 §8.5.2). The full-box
 * 4B (version+flags) + u32 entry-count precede the first entry.
 *
 * **AudioSampleEntry layout (BE):**
 *  - 6 bytes reserved
 *  - u16 data-reference index
 *  - 8 bytes reserved (version + revision + vendor)
 *  - u16 channel count
 *  - u16 sample size (16 for PCM-via-mp4a; meaningless for AAC)
 *  - 4 bytes pre-defined + reserved
 *  - u32 sample rate (top 16 bits are integer Hz; .16 fixed-point)
 *
 * **bitDepth source:**
 *  - `mp4a` → null (AAC has no meaningful bit depth — lossy-honest)
 *  - `alac` → read from `alac` cookie child atom (ALACSpecificConfig byte 5)
 *  - `fLaC` → read from `dfLa` cookie (FLAC STREAMINFO bits 36..40)
 *  - other → null (probe fallback)
 *
 * Never throws — returns null on truncation or malformed structure.
 */
object Mp4StsdDecoder {

    /**
     * Decode the first sample-entry from an `stsd` body. [mdhdBody] is consulted
     * for `durationMs` per `mdhd.duration / mdhd.timeScale * 1000`.
     */
    fun decode(stsdBody: ByteArray?, mdhdBody: ByteArray?): Mp4Mp4aFidelity? {
        if (stsdBody == null || stsdBody.size < 16) return null
        return try {
            decodeInternal(stsdBody, mdhdBody)
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeInternal(stsd: ByteArray, mdhdBody: ByteArray?): Mp4Mp4aFidelity? {
        // Skip 4B full-box header + 4B entry count.
        if (stsd.size < 16) return null
        // First sample-entry: [u32 entrySize][4CC codec][8B reserved][u16 dref][...]
        val entrySize = beU32AsInt(stsd, 8) ?: return null
        if (entrySize < 36 || 8 + entrySize > stsd.size) return null
        val codec = String(stsd, 12, 4, Charsets.US_ASCII)

        // AudioSampleEntry begins at stsd[16]. Layout per ISO/IEC 14496-12 §8.5.2:
        // [u32 entrySize][4CC type][6B reserved][u16 dref-index] = 16B header offset within entry.
        val aseStart = 16
        if (aseStart + 28 > stsd.size) return null
        val channelCount = beU16(stsd, aseStart + 16)
        val sampleSize = beU16(stsd, aseStart + 18)
        val sampleRateInt = beU16(stsd, aseStart + 24)        // top 16 bits of 16.16 fixed-point
        val sampleRate = if (sampleRateInt > 0) sampleRateInt else null

        val bitDepth: Int? = when (codec) {
            "mp4a" -> null                                                  // AAC: no meaningful bit depth
            "alac" -> readAlacBitDepth(stsd, aseStart + 28, 8 + entrySize)
            "fLaC" -> readFlacBitDepth(stsd, aseStart + 28, 8 + entrySize)
            // Unrecognized codec — Mp4Extractor routes to SourceFidelityProbe,
            // ignoring this null. Keep it null rather than synthesizing from sampleSize
            // (which is meaningless for unknown codecs).
            else -> null
        }

        val durationMs = computeDurationMs(mdhdBody)

        return Mp4Mp4aFidelity(
            codec4cc = codec,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            channelCount = if (channelCount > 0) channelCount else null,
            durationMs = durationMs,
        )
    }

    /** Find a child atom by 4CC inside [start, end); return its body offset + length. */
    private fun findChildAtom(body: ByteArray, start: Int, end: Int, fourCC: String): Pair<Int, Int>? {
        var pos = start
        while (pos + 8 <= end) {
            val size = beU32AsInt(body, pos) ?: return null
            if (size < 8 || pos + size > end) return null
            val type = String(body, pos + 4, 4, Charsets.US_ASCII)
            if (type == fourCC) return (pos + 8) to (size - 8)
            pos += size
        }
        return null
    }

    /** ALACSpecificConfig (24 bytes): byte 5 is bitDepth. Wrapped in `alac` child atom. */
    private fun readAlacBitDepth(body: ByteArray, childrenStart: Int, end: Int): Int? {
        val (off, len) = findChildAtom(body, childrenStart, end, "alac") ?: return null
        // `alac` atom is full-box: skip 4B version+flags, then 24B ALACSpecificConfig.
        if (len < 4 + 24) return null
        val cfg = off + 4
        return body[cfg + 5].toInt() and 0xFF
    }

    /** `dfLa` carries STREAMINFO; bit-depth in bits 36..40 of the 34-byte block. */
    private fun readFlacBitDepth(body: ByteArray, childrenStart: Int, end: Int): Int? {
        val (off, len) = findChildAtom(body, childrenStart, end, "dfLa") ?: return null
        // dfLa full-box (4B v+flags) + METADATA_BLOCK_HEADER (4B) + STREAMINFO (34B).
        if (len < 4 + 4 + 34) return null
        val si = off + 4 + 4
        // bits 36..40 — byte si+12 bits 4..0 high + byte si+13 bits 7..4 low, total 5 bits encoding (depth-1).
        val b12 = body[si + 12].toInt() and 0xFF
        val b13 = body[si + 13].toInt() and 0xFF
        val raw = (((b12 and 0x01) shl 4) or ((b13 ushr 4) and 0x0F))
        return raw + 1
    }

    private fun computeDurationMs(mdhd: ByteArray?): Long {
        if (mdhd == null || mdhd.size < 4) return 0L
        val version = mdhd[0].toInt() and 0xFF
        return try {
            if (version == 1) {
                // v1: 4B v+flags, 8B creation, 8B modification, 4B timescale, 8B duration.
                if (mdhd.size < 32) return 0L
                val timeScale = beU32AsLong(mdhd, 20)
                val duration = beU64(mdhd, 24)
                if (timeScale <= 0L || duration <= 0L) 0L else duration * 1000L / timeScale
            } else {
                // v0: 4B v+flags, 4B creation, 4B modification, 4B timescale, 4B duration.
                if (mdhd.size < 20) return 0L
                val timeScale = beU32AsLong(mdhd, 12)
                val duration = beU32AsLong(mdhd, 16)
                if (timeScale <= 0L || duration <= 0L) 0L else duration * 1000L / timeScale
            }
        } catch (_: Throwable) {
            0L
        }
    }

    private fun beU16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun beU32AsInt(b: ByteArray, off: Int): Int? {
        if (off + 4 > b.size) return null
        val v = ByteBuffer.wrap(b, off, 4).order(ByteOrder.BIG_ENDIAN).int
        return if (v < 0) null else v
    }

    private fun beU32AsLong(b: ByteArray, off: Int): Long =
        ByteBuffer.wrap(b, off, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFF_FFFFL

    private fun beU64(b: ByteArray, off: Int): Long =
        ByteBuffer.wrap(b, off, 8).order(ByteOrder.BIG_ENDIAN).long
}
