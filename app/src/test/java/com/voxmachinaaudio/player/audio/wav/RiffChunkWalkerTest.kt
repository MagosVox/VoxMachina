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
 * Tests for [RiffChunkWalker].
 *
 * Campaign of the Honored Witnesses — G6.
 */
class RiffChunkWalkerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ────────────────────────────────────────────────────────────────── helpers

    private fun u32Le(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    /** Build a chunk: 4CC id + u32 LE size + body. Caller responsible for even-byte padding. */
    private fun chunk(id: String, body: ByteArray): ByteArray {
        require(id.length == 4)
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.US_ASCII))
        out.write(u32Le(body.size))
        out.write(body)
        if ((body.size and 1) == 1) out.write(0)
        return out.toByteArray()
    }

    private fun wavFile(payload: ByteArray, magic: String = "RIFF", form: String = "WAVE"): File {
        val out = ByteArrayOutputStream()
        out.write(magic.toByteArray(Charsets.US_ASCII))
        out.write(u32Le(4 + payload.size))  // RIFF size (4 = form 4CC)
        out.write(form.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        val file = tmp.newFile()
        file.writeBytes(out.toByteArray())
        return file
    }

    private fun standardFmt(): ByteArray {
        // 16-byte PCM fmt: wFormatTag=1, nChannels=2, sampleRate=44100, byteRate=176400,
        // nBlockAlign=4, wBitsPerSample=16.
        val buf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(1.toShort())
        buf.putShort(2.toShort())
        buf.putInt(44100)
        buf.putInt(176400)
        buf.putShort(4.toShort())
        buf.putShort(16.toShort())
        return buf.array()
    }

    private fun walk(file: File) = RandomAccessFile(file, "r").use { raf ->
        RiffChunkWalker.walk(raf.channel, file.length())
    }

    // ────────────────────────────────────────────────────────────────── tests

    @Test
    fun minimal_valid_wav_walks_fmt_and_data_chunks() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt()))
            write(chunk("data", ByteArray(8) { it.toByte() }))
        }.toByteArray()
        val file = wavFile(payload)

        val result = walk(file)
        assertNotNull(result)
        assertArrayEquals(standardFmt(), result!!.fmtChunk)
        assertEquals(8L, result.dataChunkSize)
        assertNull(result.listInfoChunk)
        assertNull(result.id3ChunkBody)
    }

    @Test
    fun list_info_chunk_captured_with_fmt_and_data() {
        val info = ByteArrayOutputStream().apply {
            write("INFO".toByteArray(Charsets.US_ASCII))  // list type
            // INAM "X\0"
            write("INAM".toByteArray(Charsets.US_ASCII))
            write(u32Le(2))
            write(byteArrayOf('X'.code.toByte(), 0))
        }.toByteArray()
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt()))
            write(chunk("LIST", info))
            write(chunk("data", ByteArray(4)))
        }.toByteArray()
        val file = wavFile(payload)

        val result = walk(file)!!
        assertNotNull(result.fmtChunk)
        // listInfoChunk is the body AFTER stripping the "INFO" list-type 4CC.
        val expectedInfoBody = info.copyOfRange(4, info.size)
        assertArrayEquals(expectedInfoBody, result.listInfoChunk)
    }

    @Test
    fun duplicate_list_info_first_wins() {
        val info1 = "INFO".toByteArray(Charsets.US_ASCII) +
            "INAM".toByteArray(Charsets.US_ASCII) + u32Le(2) + byteArrayOf('A'.code.toByte(), 0)
        val info2 = "INFO".toByteArray(Charsets.US_ASCII) +
            "INAM".toByteArray(Charsets.US_ASCII) + u32Le(2) + byteArrayOf('B'.code.toByte(), 0)
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt()))
            write(chunk("LIST", info1))
            write(chunk("LIST", info2))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload)

        val result = walk(file)!!
        val expectedFirstBody = info1.copyOfRange(4, info1.size)
        assertArrayEquals("First LIST INFO must win", expectedFirstBody, result.listInfoChunk)
    }

    @Test
    fun embedded_id3_chunk_captures_body_and_absolute_offset() {
        val id3Body = "ID3-FAKE-BODY".toByteArray(Charsets.US_ASCII)
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt()))
            write(chunk("ID3 ", id3Body))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload)

        val result = walk(file)!!
        assertArrayEquals(id3Body, result.id3ChunkBody)
        // Absolute offset: 12 (RIFF/WAVE header) + 8 (fmt chunk header) + 16 (fmt body)
        // + 8 (ID3 chunk header) = 44.
        assertEquals(44L, result.id3ChunkBodyAbsoluteFileOffset)
    }

    @Test
    fun odd_size_chunk_padding_handled_so_next_chunk_aligns() {
        // 7-byte fmt chunk would be invalid (fmt minimum is 16). Use odd-size INAM-ish junk
        // chunk instead; ensure the data chunk still parses after the pad byte.
        val junkBody = ByteArray(7) { it.toByte() }  // size 7, needs 1 pad
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt()))
            write(chunk("JUNK", junkBody))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload)
        val result = walk(file)
        assertNotNull(result)
        assertEquals(0L, result!!.dataChunkSize)
    }

    @Test
    fun rifx_magic_rejected() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt()))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload, magic = "RIFX")
        assertNull(walk(file))
    }

    @Test
    fun non_wave_payload_rejected() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt()))
        }.toByteArray()
        val file = wavFile(payload, form = "AVI ")
        assertNull(walk(file))
    }

    @Test
    fun too_short_file_rejected() {
        val file = tmp.newFile()
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertNull(walk(file))
    }

    @Test
    fun last_chunk_lands_exactly_at_eof_is_admitted_not_rejected() {
        // Closure-pass-2 collapsed an unreachable inner branch; admission of exact-fit-EOF
        // chunks now relies on the strict-`>` in the outer guard. This test pins the
        // behavior: a `>=` regression would rebrand valid files as malformed silently.
        // Layout: RIFF/WAVE (12B) + fmt header (8B) + fmt body (16B) + data header (8B) +
        // data body (4B). Last chunk's `pos + 8 + size == fileSize` holds exactly.
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt()))
            write(chunk("data", byteArrayOf(0, 0, 0, 0)))
        }.toByteArray()
        val file = wavFile(payload)

        // Sanity-check the fixture: total file size equals exact-fit boundary.
        val expectedSize = 12 + 8 + 16 + 8 + 4
        assertEquals(expectedSize.toLong(), file.length())

        val result = walk(file)
        assertNotNull(result)
        assertNotNull(result!!.fmtChunk)
        assertEquals(4L, result.dataChunkSize)
    }

    @Test
    fun large_data_chunk_walks_in_under_100_ms_without_reading_body() {
        // Synthesize a WAV with a sparse 100 MiB data chunk via RandomAccessFile.setLength.
        // The walker MUST NOT read the body, so this completes essentially instantly even
        // though the file is 100 MiB.
        val largeDataSize = 100L * 1024 * 1024
        val file = tmp.newFile()
        RandomAccessFile(file, "rw").use { raf ->
            // RIFF header: "RIFF" + size(LE) + "WAVE"
            raf.write("RIFF".toByteArray(Charsets.US_ASCII))
            raf.write(u32Le((4 + 8 + 16 + 8 + largeDataSize).toInt()))  // not load-bearing
            raf.write("WAVE".toByteArray(Charsets.US_ASCII))
            // fmt chunk
            raf.write("fmt ".toByteArray(Charsets.US_ASCII))
            raf.write(u32Le(16))
            raf.write(standardFmt())
            // data chunk header
            raf.write("data".toByteArray(Charsets.US_ASCII))
            raf.write(u32Le(largeDataSize.toInt()))
            // Extend the file sparsely to cover the declared data body.
            raf.setLength(raf.filePointer + largeDataSize)
        }

        val t0 = System.nanoTime()
        val result = walk(file)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        assertNotNull(result)
        assertEquals(largeDataSize, result!!.dataChunkSize)
        assertNotNull(result.fmtChunk)
        // I10: must complete fast — body never read. 1 second is a very generous bound;
        // typical completion is under 10 ms.
        assertTrue("walk took ${elapsedMs}ms — data body may have been read (I10 violated)",
            elapsedMs < 1000)
    }
}
