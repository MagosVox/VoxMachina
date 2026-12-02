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

package com.voxmachinaaudio.player.audio.aiff

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Pure-Kotlin AIFF/AIFF-C chunk-tree walker.
 *
 * Reads `[4CC id][i32 BE size]` chunk headers from a [FileChannel]. Top-level
 * container must be `"FORM"` + payload-type `"AIFF"` OR `"AIFC"`; either mismatch
 * → null (I2). AIFF chunks are big-endian and **size is spec-signed** — negative
 * sizes are a reject path per EA-IFF-85 §1.3 (I1; deliberately diverges from
 * RiffChunkWalker which unsigned-extends per RIFF spec).
 *
 * Pads each chunk body to the next even byte (`size + (size and 1)`) per AIFF
 * spec (I1); tolerates one-byte over-read at EOF.
 *
 * **`SSND` chunk header-only read (I10):** when the walker encounters `"SSND"`,
 * it captures the size and advances past the body without reading it. SSND
 * bodies are commonly 10s–100s of MiB (raw PCM frames); reading would stall
 * library scans on every AIFF. Same hazard class as WAV `data`.
 *
 * **Captures for the AIFF extractor:**
 *  - `commChunk` — body of the `"COMM"` chunk (18 bytes AIFF; 22+ bytes AIFC).
 *  - `nameChunk` / `authChunk` / `copyChunk` / `annoChunk` — first-occurrence
 *    bodies for native text chunks (I3 order tolerance).
 *  - `id3ChunkBody` + `id3ChunkBodyAbsoluteFileOffset` — body and absolute file
 *    offset of the first `"ID3 "` chunk. Absolute offset is **load-bearing**
 *    for APIC arithmetic (I6 — embedded ID3 floats inside FORM tree).
 *  - `ssndChunkSize` — size from the `"SSND"` header; body never read.
 *  - `formType` — `"AIFF"` or `"AIFC"` payload-type 4CC.
 *
 * Never throws — outer try/catch returns null on any structural defect.
 *
 */
object AiffChunkWalker {

    // Per-chunk allocation ceilings.
    // A spec-legal-but-malicious AIFF can declare arbitrarily large native chunks
    // whose `pos + 8 + size <= fileSize` guard passes. Without explicit caps,
    // a scan would allocate `size` bytes per chunk regardless of practical limits.
    private const val ID3_CHUNK_MAX_BYTES = 32 * 1024 * 1024   // 32 MiB — covers hi-res APIC
    private const val TEXT_CHUNK_MAX_BYTES = 1 * 1024 * 1024   // 1 MiB — text tags

    /** Walker output. All fields except [formType] are independently nullable. */
    data class AiffWalkResult(
        val formType: String,
        val commChunk: ByteArray?,
        val nameChunk: ByteArray?,
        val authChunk: ByteArray?,
        val copyChunk: ByteArray?,
        val annoChunk: ByteArray?,
        val id3ChunkBody: ByteArray?,
        val id3ChunkBodyAbsoluteFileOffset: Long?,
        val ssndChunkSize: Long?,
    )

    fun walk(channel: FileChannel, fileSize: Long): AiffWalkResult? = try {
        walkInternal(channel, fileSize)
    } catch (_: Throwable) {
        null
    }

    private fun walkInternal(channel: FileChannel, fileSize: Long): AiffWalkResult? {
        if (fileSize < 12L) return null

        channel.position(0L)
        val header = readExact(channel, 12) ?: return null
        if (header[0] != 'F'.code.toByte() ||
            header[1] != 'O'.code.toByte() ||
            header[2] != 'R'.code.toByte() ||
            header[3] != 'M'.code.toByte()
        ) return null
        val formType = String(header, 8, 4, Charsets.US_ASCII)
        if (formType != "AIFF" && formType != "AIFC") return null

        var commChunk: ByteArray? = null
        var nameChunk: ByteArray? = null
        var authChunk: ByteArray? = null
        var copyChunk: ByteArray? = null
        var annoChunk: ByteArray? = null
        var id3ChunkBody: ByteArray? = null
        var id3AbsOffset: Long? = null
        var ssndSize: Long? = null

        var pos = 12L
        while (pos + 8 <= fileSize) {
            channel.position(pos)
            val hdr = readExact(channel, 8) ?: return null
            val id = ByteArray(4).also { System.arraycopy(hdr, 0, it, 0, 4) }
            // AIFF chunk size is spec-signed BE i32 — negative is a reject path (I1).
            val size = ByteBuffer.wrap(hdr, 4, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
            if (size < 0L || pos + 8L + size > fileSize) return null

            val bodyStart = pos + 8L
            val key = String(id, Charsets.US_ASCII)

            // Note: 4CC `"(c) "` (paren-c-paren-SPACE) is the copyright chunk; the
            // trailing space is PART OF THE 4CC, not whitespace. Do NOT trim.
            when (key) {
                "COMM" -> {
                    if (commChunk == null) {
                        if (size > TEXT_CHUNK_MAX_BYTES) return null
                        channel.position(bodyStart)
                        commChunk = readExact(channel, size.toIntClamped() ?: return null)
                    }
                }
                "NAME" -> if (nameChunk == null) {
                    if (size > TEXT_CHUNK_MAX_BYTES) return null
                    channel.position(bodyStart)
                    nameChunk = readExact(channel, size.toIntClamped() ?: return null)
                }
                "AUTH" -> if (authChunk == null) {
                    if (size > TEXT_CHUNK_MAX_BYTES) return null
                    channel.position(bodyStart)
                    authChunk = readExact(channel, size.toIntClamped() ?: return null)
                }
                "(c) " -> if (copyChunk == null) {
                    if (size > TEXT_CHUNK_MAX_BYTES) return null
                    channel.position(bodyStart)
                    copyChunk = readExact(channel, size.toIntClamped() ?: return null)
                }
                "ANNO" -> if (annoChunk == null) {
                    if (size > TEXT_CHUNK_MAX_BYTES) return null
                    channel.position(bodyStart)
                    annoChunk = readExact(channel, size.toIntClamped() ?: return null)
                }
                "ID3 " -> {
                    if (id3ChunkBody == null) {
                        if (size > ID3_CHUNK_MAX_BYTES) return null
                        channel.position(bodyStart)
                        val n = size.toIntClamped() ?: return null
                        id3ChunkBody = readExact(channel, n)
                        id3AbsOffset = bodyStart
                    }
                }
                "SSND" -> {
                    if (ssndSize == null) ssndSize = size
                    // I10: header-only — do NOT read body.
                }
                else -> Unit
            }

            pos = bodyStart + size + (size and 1L)
        }

        return AiffWalkResult(
            formType = formType,
            commChunk = commChunk,
            nameChunk = nameChunk,
            authChunk = authChunk,
            copyChunk = copyChunk,
            annoChunk = annoChunk,
            id3ChunkBody = id3ChunkBody,
            id3ChunkBodyAbsoluteFileOffset = id3AbsOffset,
            ssndChunkSize = ssndSize,
        )
    }

    private fun readExact(channel: FileChannel, n: Int): ByteArray? {
        if (n < 0) return null
        if (n == 0) return ByteArray(0)
        val buf = ByteBuffer.allocate(n)
        var read = 0
        while (read < n) {
            val r = channel.read(buf)
            if (r < 0) return null
            read += r
        }
        return buf.array()
    }

    private fun Long.toIntClamped(): Int? {
        if (this < 0L || this > Int.MAX_VALUE.toLong()) return null
        return this.toInt()
    }
}
