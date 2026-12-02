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

package com.voxmachinaaudio.player.audio.wav

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Pure-Kotlin RIFF/WAVE chunk-tree walker.
 *
 * Reads `[4CC id][u32 LE size]` chunk headers from a [FileChannel] backed by a
 * single PFD lifecycle. Top-level container must be `"RIFF"` + payload-type
 * `"WAVE"`; either mismatch → null.
 *
 * Pads each chunk body to the next even byte (`size + (size and 1)`) per RIFF
 * spec. Tolerates a one-byte over-read at EOF inside the final pad byte.
 *
 * **`data` chunk header-only read:** when the walker encounters `"data"`,
 * it captures the chunk size from the 8-byte header and advances the channel
 * past the body **without** reading it. WAV `data` chunks are commonly hundreds
 * of MiB; reading them would stall library scans on every WAV.
 *
 * **Captures for the WAV extractor:**
 *  - `fmtChunk` — body of the `"fmt "` chunk (variable size; 16/18/40 bytes typical).
 *  - `listInfoChunk` — body of the FIRST `"LIST"` chunk whose payload is `"INFO"`
 *    (subsequent occurrences ignored — first wins).
 *  - `id3ChunkBody` + `id3ChunkBodyAbsoluteFileOffset` — body bytes and absolute
 *    file offset of the first `"ID3 "` chunk (note 4CC trailing space). Absolute
 *    offset is **load-bearing** for APIC arithmetic.
 *  - `dataChunkSize` — size from the `"data"` chunk header; body never read.
 *
 * Never throws — outer try/catch returns null on any structural defect.
 */
object RiffChunkWalker {

    /** Walker output. All fields are independently nullable. */
    data class RiffWalkResult(
        val fmtChunk: ByteArray?,
        val listInfoChunk: ByteArray?,
        val id3ChunkBody: ByteArray?,
        val id3ChunkBodyAbsoluteFileOffset: Long?,
        val dataChunkSize: Long?,
    )

    /**
     * Walk the RIFF tree from offset 0 of [channel].
     *
     * @param channel  positioned anywhere — walker repositions to 0.
     * @param fileSize total file size in bytes; used to bound every chunk-size read.
     */
    fun walk(channel: FileChannel, fileSize: Long): RiffWalkResult? = try {
        walkInternal(channel, fileSize)
    } catch (_: Throwable) {
        null
    }

    private fun walkInternal(channel: FileChannel, fileSize: Long): RiffWalkResult? {
        if (fileSize < 12L) return null  // minimum RIFF header

        channel.position(0L)
        val header = readExact(channel, 12) ?: return null
        if (header[0] != 'R'.code.toByte() ||
            header[1] != 'I'.code.toByte() ||
            header[2] != 'F'.code.toByte() ||
            header[3] != 'F'.code.toByte()
        ) return null
        // header[4..7] = RIFF payload size (LE u32); we trust fileSize instead.
        if (header[8] != 'W'.code.toByte() ||
            header[9] != 'A'.code.toByte() ||
            header[10] != 'V'.code.toByte() ||
            header[11] != 'E'.code.toByte()
        ) return null

        var fmtChunk: ByteArray? = null
        var listInfoChunk: ByteArray? = null
        var id3ChunkBody: ByteArray? = null
        var id3AbsOffset: Long? = null
        var dataSize: Long? = null

        // Sub-chunks begin at offset 12 (right after RIFF/WAVE header).
        var pos = 12L
        while (pos + 8 <= fileSize) {
            channel.position(pos)
            val hdr = readExact(channel, 8) ?: return null
            val id = ByteArray(4).also { System.arraycopy(hdr, 0, it, 0, 4) }
            val size = (hdr[4].toLong() and 0xFF) or
                ((hdr[5].toLong() and 0xFF) shl 8) or
                ((hdr[6].toLong() and 0xFF) shl 16) or
                ((hdr[7].toLong() and 0xFF) shl 24)
            // Out-of-bounds chunk: strict-greater rejects bodies that extend past EOF.
            // Exact-fit (pos + 8 + size == fileSize) is admitted by virtue of the strict
            // inequality — a chunk that lands precisely on file boundary is valid regardless
            // of size parity (the trailing pad byte, if any, is implicit at EOF).
            if (size < 0L || pos + 8L + size > fileSize) return null

            val bodyStart = pos + 8L
            val key = String(id, Charsets.US_ASCII)

            when (key) {
                "fmt " -> {
                    if (fmtChunk == null) {
                        channel.position(bodyStart)
                        fmtChunk = readExact(channel, size.toIntClampedFor("fmt ") ?: return null)
                    }
                }
                "LIST" -> {
                    // Body starts with a 4CC list type. Read it; if "INFO", capture body.
                    if (size >= 4L) {
                        channel.position(bodyStart)
                        val listType = readExact(channel, 4) ?: return null
                        if (listInfoChunk == null &&
                            listType[0] == 'I'.code.toByte() &&
                            listType[1] == 'N'.code.toByte() &&
                            listType[2] == 'F'.code.toByte() &&
                            listType[3] == 'O'.code.toByte()
                        ) {
                            val infoBodySize = (size - 4L).toIntClampedFor("LIST INFO") ?: return null
                            listInfoChunk = readExact(channel, infoBodySize)
                        }
                    }
                }
                "ID3 " -> {
                    if (id3ChunkBody == null) {
                        channel.position(bodyStart)
                        val n = size.toIntClampedFor("ID3 ") ?: return null
                        id3ChunkBody = readExact(channel, n)
                        id3AbsOffset = bodyStart
                    }
                }
                "data" -> {
                    if (dataSize == null) dataSize = size
                    // Header-only: do NOT read the body (I10).
                }
                else -> Unit  // unknown chunk, skip
            }

            pos = bodyStart + size + (size and 1L)
        }

        return RiffWalkResult(
            fmtChunk = fmtChunk,
            listInfoChunk = listInfoChunk,
            id3ChunkBody = id3ChunkBody,
            id3ChunkBodyAbsoluteFileOffset = id3AbsOffset,
            dataChunkSize = dataSize,
        )
    }


    private fun readExact(channel: FileChannel, n: Int): ByteArray? {
        if (n < 0) return null
        if (n == 0) return ByteArray(0)
        val buf = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        var read = 0
        while (read < n) {
            val r = channel.read(buf)
            if (r < 0) return null
            read += r
        }
        return buf.array()
    }

    /** Clamp a 64-bit chunk size to Int for buffer allocation; null if unsafe. */
    private fun Long.toIntClampedFor(@Suppress("UNUSED_PARAMETER") tag: String): Int? {
        if (this < 0L || this > Int.MAX_VALUE.toLong()) return null
        return this.toInt()
    }
}
