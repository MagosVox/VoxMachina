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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Tests for [AiffChunkWalker].
 *
 * Campaign of the Honored Witnesses — G7.
 */
class AiffChunkWalkerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Long-safe helper; rejects values that would silently truncate to a negative i32. */
    private fun i32BeLong(v: Long): ByteArray {
        require(v in 0L..Int.MAX_VALUE.toLong()) { "i32 BE would truncate: $v" }
        return i32Be(v.toInt())
    }

    private fun i32Be(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun chunk(id: String, body: ByteArray): ByteArray {
        require(id.length == 4)
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.US_ASCII))
        out.write(i32Be(body.size))
        out.write(body)
        if ((body.size and 1) == 1) out.write(0)
        return out.toByteArray()
    }

    private fun aiffFile(payload: ByteArray, magic: String = "FORM", form: String = "AIFF"): File {
        val out = ByteArrayOutputStream()
        out.write(magic.toByteArray(Charsets.US_ASCII))
        out.write(i32Be(4 + payload.size))
        out.write(form.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        val file = tmp.newFile()
        file.writeBytes(out.toByteArray())
        return file
    }

    private fun commBody18(): ByteArray {
        val buf = ByteBuffer.allocate(18).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(2)                  // channels
        buf.putInt(44100 * 2)            // numSampleFrames
        buf.putShort(16)                 // sampleSize
        // 44100 sample rate (10-byte 80-bit extended)
        buf.put(byteArrayOf(0x40.toByte(), 0x0E.toByte(),
            0xAC.toByte(), 0x44.toByte(), 0, 0, 0, 0, 0, 0))
        return buf.array()
    }

    private fun walk(file: File) = RandomAccessFile(file, "r").use { raf ->
        AiffChunkWalker.walk(raf.channel, file.length())
    }

    @Test
    fun minimal_aiff_walks_comm_and_ssnd() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("COMM", commBody18()))
            write(chunk("SSND", ByteArray(8)))
        }.toByteArray()
        val file = aiffFile(payload)

        val result = walk(file)!!
        assertEquals("AIFF", result.formType)
        assertArrayEquals(commBody18(), result.commChunk)
        assertEquals(8L, result.ssndChunkSize)
        assertNull(result.id3ChunkBody)
    }

    @Test
    fun aifc_form_admitted() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("COMM", commBody18() + "NONE".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)))
        }.toByteArray()
        val file = aiffFile(payload, form = "AIFC")
        val result = walk(file)
        assertNotNull(result)
        assertEquals("AIFC", result!!.formType)
    }

    @Test
    fun bad_magic_rejected() {
        val file = aiffFile(ByteArrayOutputStream().apply {
            write(chunk("COMM", commBody18()))
        }.toByteArray(), magic = "RIFF")
        assertNull(walk(file))
    }

    @Test
    fun bad_form_type_rejected() {
        val file = aiffFile(ByteArrayOutputStream().apply {
            write(chunk("COMM", commBody18()))
        }.toByteArray(), form = "JUNK")
        assertNull(walk(file))
    }

    @Test
    fun text_chunks_and_id3_captured_with_absolute_offset() {
        val nameBody = "Title".toByteArray(Charsets.ISO_8859_1)
        val authBody = "Artist".toByteArray(Charsets.ISO_8859_1)
        val annoBody = "Comment".toByteArray(Charsets.ISO_8859_1)
        val id3Body = "ID3-FAKE-BODY".toByteArray(Charsets.US_ASCII)
        val payload = ByteArrayOutputStream().apply {
            write(chunk("COMM", commBody18()))
            write(chunk("NAME", nameBody))
            write(chunk("AUTH", authBody))
            write(chunk("ANNO", annoBody))
            write(chunk("ID3 ", id3Body))
            write(chunk("SSND", ByteArray(0)))
        }.toByteArray()
        val file = aiffFile(payload)

        val result = walk(file)!!
        assertArrayEquals(nameBody, result.nameChunk)
        assertArrayEquals(authBody, result.authChunk)
        assertArrayEquals(annoBody, result.annoChunk)
        assertArrayEquals(id3Body, result.id3ChunkBody)
        assertNotNull(result.id3ChunkBodyAbsoluteFileOffset)
        assertTrue("ID3 chunk must not be at offset 0",
            result.id3ChunkBodyAbsoluteFileOffset!! > 0L)
    }

    @Test
    fun odd_size_chunk_padding_handled() {
        // Odd 7-byte NAME, then ANNO must align at correct offset.
        val odd = ByteArray(7) { it.toByte() }
        val payload = ByteArrayOutputStream().apply {
            write(chunk("COMM", commBody18()))
            write(chunk("NAME", odd))
            write(chunk("ANNO", "X".toByteArray(Charsets.ISO_8859_1)))
        }.toByteArray()
        val file = aiffFile(payload)
        val result = walk(file)!!
        assertArrayEquals(odd, result.nameChunk)
        assertArrayEquals(byteArrayOf('X'.code.toByte()), result.annoChunk)
    }

    @Test
    fun chunks_in_noncanonical_order_ssnd_before_comm() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("SSND", ByteArray(4)))
            write(chunk("COMM", commBody18()))
        }.toByteArray()
        val file = aiffFile(payload)
        val result = walk(file)!!
        assertNotNull(result.commChunk)
        assertEquals(4L, result.ssndChunkSize)
    }

    @Test
    fun negative_signed_size_rejected() {
        // Write a chunk header with a negative size (high bit set).
        val file = tmp.newFile()
        val out = ByteArrayOutputStream()
        out.write("FORM".toByteArray(Charsets.US_ASCII))
        out.write(i32Be(100))
        out.write("AIFF".toByteArray(Charsets.US_ASCII))
        out.write("COMM".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))  // -1
        out.write(ByteArray(16))
        file.writeBytes(out.toByteArray())
        assertNull(walk(file))
    }

    @Test
    fun too_short_file_rejected() {
        val file = tmp.newFile()
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertNull(walk(file))
    }

    @Test
    fun large_ssnd_walks_under_1_second_without_reading_body() {
        // Sparse 50 MiB SSND — must NOT be read (I10 / T9).
        val largeSsndSize = 50L * 1024 * 1024
        val file = tmp.newFile()
        RandomAccessFile(file, "rw").use { raf ->
            raf.write("FORM".toByteArray(Charsets.US_ASCII))
            raf.write(i32BeLong(4L + 8 + 18 + 8 + largeSsndSize))
            raf.write("AIFF".toByteArray(Charsets.US_ASCII))
            raf.write("COMM".toByteArray(Charsets.US_ASCII))
            raf.write(i32Be(18))
            raf.write(commBody18())
            raf.write("SSND".toByteArray(Charsets.US_ASCII))
            raf.write(i32BeLong(largeSsndSize))
            raf.setLength(raf.filePointer + largeSsndSize)
        }
        val t0 = System.nanoTime()
        val result = walk(file)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        assertNotNull(result)
        assertEquals(largeSsndSize, result!!.ssndChunkSize)
        assertNotNull(result.commChunk)
        assertTrue("walk took ${elapsedMs}ms — SSND body may have been read (I10 violated)",
            elapsedMs < 1000)
    }

    @Test
    fun oversized_id3_chunk_rejected() {
        // G7 post-audit perf-P1 closure 2026-05-13: an AIFF declaring an ID3 chunk
        // larger than the 32 MiB cap must be rejected — no per-file 100+ MiB heap.
        // We use a sparse file so the test is fast.
        val oversizeId3 = 64L * 1024 * 1024  // 64 MiB > 32 MiB cap
        val file = tmp.newFile()
        RandomAccessFile(file, "rw").use { raf ->
            raf.write("FORM".toByteArray(Charsets.US_ASCII))
            raf.write(i32BeLong(4L + 8 + 18 + 8 + oversizeId3))
            raf.write("AIFF".toByteArray(Charsets.US_ASCII))
            raf.write("COMM".toByteArray(Charsets.US_ASCII))
            raf.write(i32Be(18))
            raf.write(commBody18())
            raf.write("ID3 ".toByteArray(Charsets.US_ASCII))
            raf.write(i32BeLong(oversizeId3))
            raf.setLength(raf.filePointer + oversizeId3)
        }
        assertNull("oversize ID3 must reject; walker must not allocate 64 MiB", walk(file))
    }

    @Test
    fun oversized_text_chunk_rejected() {
        // Native text chunks (NAME/AUTH/(c) /ANNO) capped at 1 MiB.
        val oversizeName = 4L * 1024 * 1024  // 4 MiB > 1 MiB cap
        val file = tmp.newFile()
        RandomAccessFile(file, "rw").use { raf ->
            raf.write("FORM".toByteArray(Charsets.US_ASCII))
            raf.write(i32BeLong(4L + 8 + 18 + 8 + oversizeName))
            raf.write("AIFF".toByteArray(Charsets.US_ASCII))
            raf.write("COMM".toByteArray(Charsets.US_ASCII))
            raf.write(i32Be(18))
            raf.write(commBody18())
            raf.write("NAME".toByteArray(Charsets.US_ASCII))
            raf.write(i32BeLong(oversizeName))
            raf.setLength(raf.filePointer + oversizeName)
        }
        assertNull("oversize NAME must reject; walker must not allocate 4 MiB", walk(file))
    }
}
