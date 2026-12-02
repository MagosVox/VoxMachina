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

import com.voxmachinaaudio.player.data.AiffMetadataDecoder
import com.voxmachinaaudio.player.data.Id3v2FrameDecoder
import com.voxmachinaaudio.player.data.TrackMetadata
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
 * T1–T9 tests for [AiffExtractor].
 *
 * Mirrors [com.voxmachinaaudio.player.audio.wav.WavExtractorTest] discipline:
 * pure-JVM tests synthesize AIFF files on disk and exercise
 * [AiffChunkWalker.walk] + [AiffMetadataDecoder.decode] + [AiffExtractor.buildMetadata] —
 * the same internal seams the production [AiffExtractor.extract] dispatches into
 * post-PFD-open.
 *
 * Campaign of the Honored Witnesses — G7.
 */
class AiffExtractorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ─────────────────────────────────────────────────── byte helpers

    /** Long-safe helper; rejects values that would silently truncate to a negative i32. */
    private fun i32BeLong(v: Long): ByteArray {
        require(v in 0L..Int.MAX_VALUE.toLong()) { "i32 BE would truncate: $v" }
        return i32Be(v.toInt())
    }

    private fun i32Be(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun be4(n: Int): ByteArray = byteArrayOf(
        ((n shr 24) and 0xFF).toByte(),
        ((n shr 16) and 0xFF).toByte(),
        ((n shr 8) and 0xFF).toByte(),
        (n and 0xFF).toByte(),
    )

    private fun synchsafe4(n: Int): ByteArray = byteArrayOf(
        ((n shr 21) and 0x7F).toByte(),
        ((n shr 14) and 0x7F).toByte(),
        ((n shr 7) and 0x7F).toByte(),
        (n and 0x7F).toByte(),
    )

    private fun chunk(id: String, body: ByteArray): ByteArray {
        require(id.length == 4)
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.US_ASCII))
        out.write(i32Be(body.size))
        out.write(body)
        if ((body.size and 1) == 1) out.write(0)
        return out.toByteArray()
    }

    private fun sampleRate44100(): ByteArray = byteArrayOf(
        0x40.toByte(), 0x0E.toByte(),
        0xAC.toByte(), 0x44.toByte(),
        0, 0, 0, 0, 0, 0,
    )

    private fun commBody(
        channels: Int = 2,
        numSampleFrames: Long = 44100L * 2,
        sampleSize: Int = 16,
        aifcType: String? = null,
    ): ByteArray {
        val buf = ByteBuffer.allocate(if (aifcType == null) 18 else 22).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(channels.toShort())
        buf.putInt(numSampleFrames.toInt())
        buf.putShort(sampleSize.toShort())
        buf.put(sampleRate44100())
        if (aifcType != null) buf.put(aifcType.toByteArray(Charsets.US_ASCII))
        return buf.array()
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

    private fun id3v2Body(frames: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream()
        frames.forEach { body.write(it) }
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(3, 0))
        out.write(0)
        out.write(synchsafe4(bodyBytes.size))
        out.write(bodyBytes)
        return out.toByteArray()
    }

    private fun id3v23Frame(id: String, body: ByteArray): ByteArray {
        require(id.length == 4)
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(be4(body.size))
        out.write(byteArrayOf(0, 0))
        out.write(body)
        return out.toByteArray()
    }

    private fun textBody(s: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x00)
        out.write(s.toByteArray(Charsets.ISO_8859_1))
        return out.toByteArray()
    }

    private fun apicBody(mime: String, pictureType: Int, description: String, image: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x00)
        out.write(mime.toByteArray(Charsets.ISO_8859_1))
        out.write(0)
        out.write(pictureType)
        out.write(description.toByteArray(Charsets.ISO_8859_1))
        out.write(0)
        out.write(image)
        return out.toByteArray()
    }

    private fun walk(file: File) = RandomAccessFile(file, "r").use { raf ->
        AiffChunkWalker.walk(raf.channel, file.length())
    }

    /** End-to-end walker → decoder → buildMetadata pipeline matching [AiffExtractor.extract]. */
    private fun extract(file: File, mimeType: String = "audio/aiff"): TrackMetadata {
        val stem = file.nameWithoutExtension
        val result = walk(file)
        val tags = result?.let {
            AiffMetadataDecoder.decode(
                formType = it.formType,
                commBody = it.commChunk,
                nameBody = it.nameChunk,
                authBody = it.authChunk,
                copyBody = it.copyChunk,
                annoBody = it.annoChunk,
            )
        }
        val comm = tags?.commFidelity
        val sampleRate: Int?
        val bitDepth: Int?
        val durationMs: Long
        if (comm != null && comm.isPcmEquivalent) {
            sampleRate = comm.sampleRate
            bitDepth = comm.bitDepth
            durationMs = if (comm.numSampleFrames > 0)
                comm.numSampleFrames * 1000L / comm.sampleRate else 0L
        } else if (comm != null) {
            sampleRate = comm.sampleRate
            bitDepth = null
            durationMs = if (comm.numSampleFrames > 0)
                comm.numSampleFrames * 1000L / comm.sampleRate else 0L
        } else {
            sampleRate = null
            bitDepth = null
            durationMs = 0L
        }
        val id3 = result?.id3ChunkBody?.let { Id3v2FrameDecoder.decode(it) }
        return AiffExtractor.buildMetadata(
            stem = stem,
            mimeType = mimeType,
            tags = tags,
            id3 = id3,
            id3ChunkAbsOffset = result?.id3ChunkBodyAbsoluteFileOffset,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            durationMs = durationMs,
        )
    }

    // ──────────────────────────────────────────────────── tests

    @Test
    fun t1_comm_plus_native_text_surfaces() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("COMM", commBody()))
            write(chunk("NAME", "AIFF Title".toByteArray(Charsets.ISO_8859_1)))
            write(chunk("AUTH", "AIFF Artist".toByteArray(Charsets.ISO_8859_1)))
            write(chunk("ANNO", "Note".toByteArray(Charsets.ISO_8859_1)))
            write(chunk("SSND", ByteArray(0)))
        }.toByteArray()
        val file = aiffFile(payload)
        val meta = extract(file)
        assertEquals("AIFF Title", meta.title)
        assertEquals("AIFF Artist", meta.artist)
        assertEquals(44100, meta.sampleRate)
        assertEquals(16, meta.bitDepth)
        assertEquals(2000L, meta.durationMs)
    }

    @Test
    fun t2_id3_at_nonzero_offset_apic_uses_absolute_arithmetic() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0, 0x10, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte())
        val id3 = id3v2Body(listOf(
            id3v23Frame("TIT2", textBody("ID3 Title")),
            id3v23Frame("TPE1", textBody("ID3 Artist")),
            id3v23Frame("TALB", textBody("ID3 Album")),
            id3v23Frame("APIC", apicBody("image/jpeg", 3, "", jpeg)),
        ))
        val payload = ByteArrayOutputStream().apply {
            write(chunk("COMM", commBody()))
            write(chunk("NAME", "Should Lose".toByteArray(Charsets.ISO_8859_1)))
            write(chunk("SSND", ByteArray(4096)))  // bulk before ID3 so it's not at offset 0
            write(chunk("ID3 ", id3))
        }.toByteArray()
        val file = aiffFile(payload)
        val result = walk(file)!!
        val id3AbsOffset = result.id3ChunkBodyAbsoluteFileOffset!!
        assertTrue("ID3 chunk must not be at offset 0", id3AbsOffset > 0L)

        val recovered = Id3v2FrameDecoder.decode(result.id3ChunkBody!!)
        val expectedOffsetWithinChunk = recovered!!.picture!!.offsetWithinChunk
        val expectedAbsoluteOffset = id3AbsOffset + expectedOffsetWithinChunk.toLong()

        val meta = extract(file)
        assertEquals("ID3 wins over NAME", "ID3 Title", meta.title)
        assertEquals("ID3 Artist", meta.artist)
        assertEquals("ID3 Album", meta.album)
        assertNotNull(meta.apicOffset)
        assertEquals("apicOffset must be id3ChunkAbsOffset + offsetWithinChunk",
            expectedAbsoluteOffset, meta.apicOffset)

        val bytes = file.readBytes()
        val off = meta.apicOffset!!.toInt()
        assertEquals("JPEG SOI[0]", 0xFF.toByte(), bytes[off])
        assertEquals("JPEG SOI[1]", 0xD8.toByte(), bytes[off + 1])
    }

    @Test
    fun t3_noncanonical_order_ssnd_before_comm() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("SSND", ByteArray(4)))
            write(chunk("COMM", commBody()))
            write(chunk("NAME", "After".toByteArray(Charsets.ISO_8859_1)))
        }.toByteArray()
        val file = aiffFile(payload)
        val meta = extract(file)
        assertEquals("After", meta.title)
        assertEquals(44100, meta.sampleRate)
    }

    @Test
    fun t4_aifc_sowt_compressionType_null_per_i8() {
        // AIFC with sowt: bitDepth from COMM.sampleSize; compressionType MUST be null
        // (I8 — reserved for Folded Cadence DSD discriminators).
        val payload = ByteArrayOutputStream().apply {
            write(chunk("COMM", commBody(sampleSize = 24, aifcType = "sowt")))
            write(chunk("SSND", ByteArray(0)))
        }.toByteArray()
        val file = aiffFile(payload, form = "AIFC")
        val meta = extract(file)
        assertEquals(24, meta.bitDepth)
        assertEquals(44100, meta.sampleRate)
        assertNull("compressionType must be null even for AIFC variants (I8)", meta.compressionType)
    }

    @Test
    fun t5_odd_size_name_chunk_padding_handled() {
        val odd = "TitleAB".toByteArray(Charsets.ISO_8859_1)  // 7 bytes
        val payload = ByteArrayOutputStream().apply {
            write(chunk("COMM", commBody()))
            write(chunk("NAME", odd))
            write(chunk("AUTH", "Artist".toByteArray(Charsets.ISO_8859_1)))
        }.toByteArray()
        val file = aiffFile(payload)
        val meta = extract(file)
        assertEquals("TitleAB", meta.title)
        assertEquals("Artist", meta.artist)
    }

    @Test
    fun t6_truncated_comm_blank_guards() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("COMM", ByteArray(10)))  // < 18 bytes minimum
            write(chunk("SSND", ByteArray(0)))
        }.toByteArray()
        val file = aiffFile(payload)
        val meta = extract(file)
        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.album)
        assertNull(meta.sampleRate)
        assertNull(meta.bitDepth)
    }

    @Test
    fun t7_non_aiff_form_type_synthesizes_i3a_fallback() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("COMM", commBody()))
        }.toByteArray()
        val file = aiffFile(payload, form = "JUNK")
        val meta = extract(file)
        assertNotNull(meta)
        assertNull(meta.title)
        assertNull(meta.artist)
    }

    @Test
    fun t8_sample_rate_roundtrip_44100_48000_96000() {
        // 44100 verified in T1; here verify 48000 and 96000 via hand-built rate bytes.
        val rate48000 = byteArrayOf(0x40.toByte(), 0x0E.toByte(),
            0xBB.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0)
        val rate96000 = byteArrayOf(0x40.toByte(), 0x0F.toByte(),
            0xBB.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0)

        for ((rate, bytes) in listOf(48000 to rate48000, 96000 to rate96000)) {
            val body = ByteBuffer.allocate(18).order(ByteOrder.BIG_ENDIAN).apply {
                putShort(2)
                putInt(rate * 2)
                putShort(16)
                put(bytes)
            }.array()
            val payload = chunk("COMM", body) + chunk("SSND", ByteArray(0))
            val file = aiffFile(payload)
            val meta = extract(file)
            assertEquals("rate $rate must round-trip exactly", rate, meta.sampleRate)
        }
    }

    @Test
    fun t9_large_ssnd_body_skip_walks_in_bounded_time() {
        val largeSsndSize = 50L * 1024 * 1024  // 50 MiB sparse
        val file = tmp.newFile()
        RandomAccessFile(file, "rw").use { raf ->
            raf.write("FORM".toByteArray(Charsets.US_ASCII))
            raf.write(i32BeLong(4L + 8 + 18 + 8 + largeSsndSize))
            raf.write("AIFF".toByteArray(Charsets.US_ASCII))
            raf.write("COMM".toByteArray(Charsets.US_ASCII))
            raf.write(i32Be(18))
            raf.write(commBody())
            raf.write("SSND".toByteArray(Charsets.US_ASCII))
            raf.write(i32BeLong(largeSsndSize))
            raf.setLength(raf.filePointer + largeSsndSize)
        }
        val t0 = System.nanoTime()
        val meta = extract(file)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        assertNotNull(meta)
        assertEquals(44100, meta.sampleRate)
        assertTrue("extract took ${elapsedMs}ms — SSND body may have been read (I10)",
            elapsedMs < 1000)
    }

    @Test
    fun i3a_sweep_extract_never_returns_null() {
        val cases = listOf(
            // valid
            aiffFile(chunk("COMM", commBody()) + chunk("SSND", ByteArray(0))),
            // truncated comm
            aiffFile(chunk("COMM", ByteArray(10)) + chunk("SSND", ByteArray(0))),
            // bad magic
            aiffFile(chunk("COMM", commBody()), magic = "RIFF"),
            // bad form
            aiffFile(chunk("COMM", commBody()), form = "JUNK"),
            // empty body
            aiffFile(ByteArray(0)),
        )
        for ((idx, file) in cases.withIndex()) {
            val meta = extract(file)
            assertNotNull("case $idx must return non-null per I7", meta)
        }
    }

    @Test
    fun withPfdInput_invoked_exactly_once_per_extract() {
        val source = readSourceFromDisk()
        val invocations = countOccurrences(source, "withPfdInput(")
        assertEquals(
            "AiffExtractor.kt must contain exactly one `withPfdInput(` call site. Found: $invocations",
            1, invocations,
        )
    }

    private fun readSourceFromDisk(): String {
        // Anchor on `user.dir` so the test is CWD-robust across Gradle/IDE runners.
        // Walk upward from CWD looking for the project root (contains `app/`).
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player/audio/aiff/AiffExtractor.kt"
        var dir: File? = cwd
        while (dir != null) {
            // Try cwd/app/src/... and cwd/src/... (module-root vs project-root)
            val candidates = listOf(File(dir, "app/$rel"), File(dir, rel))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("AiffExtractor.kt not found from CWD=$cwd")
    }

    private fun countOccurrences(s: String, needle: String): Int {
        var count = 0
        var idx = 0
        while (true) {
            val next = s.indexOf(needle, idx)
            if (next < 0) break
            count++
            idx = next + needle.length
        }
        return count
    }
}
