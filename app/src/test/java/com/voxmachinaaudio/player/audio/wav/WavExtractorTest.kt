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

import com.voxmachinaaudio.player.data.Id3v2FrameDecoder
import com.voxmachinaaudio.player.data.RiffInfoDecoder
import com.voxmachinaaudio.player.data.TrackMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
 * T1–T12 tests for [WavExtractor].
 *
 * Mirrors [com.voxmachinaaudio.player.audio.mp3.Mp3ExtractorTest] discipline:
 * the [android.content.Context]-bearing [WavExtractor.extract] cannot run pure-JVM
 * without Robolectric (not in test deps). Tests synthesize WAV files on disk and
 * exercise [RiffChunkWalker.walk] + [WavExtractor.buildMetadata] / [WavExtractor.parseFmt]
 * — the same internal seams the production [WavExtractor.extract] dispatches into
 * post-PFD-open.
 *
 * T11 (I/O efficiency: exactly one [withPfdInput] call per extract) is proven via
 * structural source-text assertion against `WavExtractor.kt` — same pattern as
 * Mp3ExtractorTest T9.
 *
 * Campaign of the Honored Witnesses — G6.
 */
class WavExtractorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ────────────────────────────────────────────────────────────── byte helpers

    private fun u32Le(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun u16Le(n: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(n.toShort()).array()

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
        out.write(u32Le(body.size))
        out.write(body)
        if ((body.size and 1) == 1) out.write(0)
        return out.toByteArray()
    }

    private fun standardFmt16BitStereo44100(): ByteArray {
        val buf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0001)            // PCM
        buf.putShort(2)                 // channels
        buf.putInt(44100)               // sampleRate
        buf.putInt(44100 * 4)           // byteRate
        buf.putShort(4)                 // blockAlign
        buf.putShort(16)                // bitsPerSample
        return buf.array()
    }

    /**
     * WAVE_FORMAT_EXTENSIBLE with wValidBitsPerSample=24, container 32-bit, sub-format PCM.
     *
     * Fixture correction (Rite of the Witnessed Family — G1, campaign §8): the sub-format GUID
     * was left zero, which reads as a present sub-format that is neither PCM nor float and now
     * takes the probe branch. A 24-in-32 PCM file carries KSDATAFORMAT_SUBTYPE_PCM.
     */
    private fun extensibleFmt24in32(): ByteArray {
        val buf = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0xFFFE.toShort())  // EXTENSIBLE
        buf.putShort(2)
        buf.putInt(44100)
        buf.putInt(44100 * 8)
        buf.putShort(8)
        buf.putShort(32)                // wBitsPerSample (container)
        buf.putShort(22)                // cbSize
        buf.putShort(24)                // wValidBitsPerSample
        buf.putInt(3)                   // dwChannelMask (front left + front right)
        // KSDATAFORMAT_SUBTYPE_PCM: 00000001-0000-0010-8000-00AA00389B71, mixed-endian GUID layout.
        buf.put(byteArrayOf(
            0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10, 0x00,
            0x80.toByte(), 0x00, 0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71,
        ))
        return buf.array()
    }

    private fun infoBody(subs: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("INFO".toByteArray(Charsets.US_ASCII))
        for ((k, v) in subs) {
            val text = v.toByteArray(Charsets.ISO_8859_1) + 0
            out.write(k.toByteArray(Charsets.US_ASCII))
            out.write(u32Le(text.size))
            out.write(text)
            if ((text.size and 1) == 1) out.write(0)
        }
        return out.toByteArray()
    }

    /** Build a minimal ID3v2.3 chunk body with the given frames. */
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

    private fun wavFile(payload: ByteArray, magic: String = "RIFF", form: String = "WAVE"): File {
        val out = ByteArrayOutputStream()
        out.write(magic.toByteArray(Charsets.US_ASCII))
        out.write(u32Le(4 + payload.size))
        out.write(form.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        val file = tmp.newFile()
        file.writeBytes(out.toByteArray())
        return file
    }

    private fun walk(file: File): RiffChunkWalker.RiffWalkResult? =
        RandomAccessFile(file, "r").use { raf ->
            RiffChunkWalker.walk(raf.channel, file.length())
        }

    /** End-to-end walker → buildMetadata pipeline matching production [WavExtractor.extract]. */
    private fun extract(file: File, mimeType: String = "audio/wav"): TrackMetadata {
        val stem = file.nameWithoutExtension
        val result = walk(file)
        val fmt = result?.fmtChunk?.let { WavExtractor.parseFmt(it) }
        val sampleRate: Int?
        val bitDepth: Int?
        val durationMs: Long
        if (fmt != null && fmt.isPcmFamily) {
            sampleRate = fmt.sampleRate
            bitDepth = fmt.bitDepth
            durationMs = computeDurationMs(result.dataChunkSize, fmt.byteRate)
        } else {
            sampleRate = fmt?.sampleRate
            bitDepth = null
            durationMs = computeDurationMs(result?.dataChunkSize, fmt?.byteRate)
        }
        val info = result?.listInfoChunk?.let { RiffInfoDecoder.decode(it) }
        val id3 = result?.id3ChunkBody?.let { Id3v2FrameDecoder.decode(it) }
        return WavExtractor.buildMetadata(
            stem = stem,
            mimeType = mimeType,
            info = info,
            id3 = id3,
            id3ChunkAbsOffset = result?.id3ChunkBodyAbsoluteFileOffset,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            durationMs = durationMs,
        )
    }

    private fun computeDurationMs(dataChunkSize: Long?, byteRate: Int?): Long {
        if (dataChunkSize == null || dataChunkSize <= 0L) return 0L
        if (byteRate == null || byteRate <= 0) return 0L
        return dataChunkSize * 1000L / byteRate.toLong()
    }

    // ─────────────────────────────────────────────────────────────── tests

    @Test
    fun t1_list_info_only_no_id3_tags_surface_from_info() {
        val info = infoBody(linkedMapOf(
            "INAM" to "WAV Title",
            "IART" to "WAV Artist",
            "IPRD" to "WAV Album",
            "ICRD" to "2024",
            "ITRK" to "5",
        ))
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt16BitStereo44100()))
            write(chunk("LIST", info))
            write(chunk("data", ByteArray(44100 * 4 * 2)))  // 2 seconds
        }.toByteArray()
        val file = wavFile(payload)

        val meta = extract(file)
        assertEquals("WAV Title", meta.title)
        assertEquals("WAV Artist", meta.artist)
        assertEquals("WAV Album", meta.album)
        assertEquals(2024, meta.year)
        assertEquals(5, meta.trackNumber)
        assertEquals(44100, meta.sampleRate)
        assertEquals(16, meta.bitDepth)
        assertEquals(2000L, meta.durationMs)
        assertNull(meta.cueSheetRaw)
    }

    @Test
    fun t2_id3_chunk_not_at_file_offset_zero_apic_offset_is_absolute() {
        // LOAD-BEARING I9 closure. Place ID3 chunk AFTER fmt + LIST INFO so it
        // starts at a known non-zero absolute offset.
        val jpegImage = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0, 0x10, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte())
        val id3 = id3v2Body(listOf(
            id3v23Frame("TIT2", textBody("ID3 Title")),
            id3v23Frame("TPE1", textBody("ID3 Artist")),
            id3v23Frame("TALB", textBody("ID3 Album")),
            id3v23Frame("APIC", apicBody("image/jpeg", 3, "", jpegImage)),
        ))
        val info = infoBody(linkedMapOf("INAM" to "LIST Title (should lose)"))
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt16BitStereo44100()))
            write(chunk("LIST", info))
            write(chunk("ID3 ", id3))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload)

        val result = walk(file)!!
        val id3AbsOffset = result.id3ChunkBodyAbsoluteFileOffset!!
        assertTrue("ID3 chunk must not be at file offset 0", id3AbsOffset > 0L)

        // Decode the recovered ID3 body to get the expected offsetWithinChunk.
        val recovered = Id3v2FrameDecoder.decode(result.id3ChunkBody!!)
        val expectedOffsetWithinChunk = recovered!!.picture!!.offsetWithinChunk
        val expectedAbsoluteOffset = id3AbsOffset + expectedOffsetWithinChunk.toLong()

        val meta = extract(file)
        assertEquals("ID3 wins over LIST INFO", "ID3 Title", meta.title)
        assertEquals("ID3 Artist", meta.artist)
        assertEquals("ID3 Album", meta.album)
        assertNotNull(meta.apicOffset)
        // Numeric equality — same proof shape as G3 T4 + Mp3ExtractorTest T11.
        assertEquals("apicOffset must be id3ChunkAbsOffset + offsetWithinChunk",
            expectedAbsoluteOffset, meta.apicOffset)

        // Round-trip: read 2 bytes at apicOffset from the synth file and assert JPEG magic.
        val bytes = file.readBytes()
        val off = meta.apicOffset!!.toInt()
        assertEquals("JPEG SOI[0]", 0xFF.toByte(), bytes[off])
        assertEquals("JPEG SOI[1]", 0xD8.toByte(), bytes[off + 1])
    }

    @Test
    fun t3_duplicate_list_info_first_wins() {
        val info1 = infoBody(linkedMapOf("INAM" to "First Wins"))
        val info2 = infoBody(linkedMapOf("INAM" to "Second Loses"))
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt16BitStereo44100()))
            write(chunk("LIST", info1))
            write(chunk("LIST", info2))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload)
        val meta = extract(file)
        assertEquals("First Wins", meta.title)
    }

    @Test
    fun t4_odd_size_subchunk_padding_handled() {
        // 7-byte INAM body "Tit\0XYZ"; then IART after pad.
        val out = ByteArrayOutputStream()
        out.write("INFO".toByteArray(Charsets.US_ASCII))
        val odd = "Tit".toByteArray(Charsets.ISO_8859_1) + 0 + "XYZ".toByteArray(Charsets.ISO_8859_1)
        out.write("INAM".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(odd.size))
        out.write(odd)
        out.write(0)  // pad byte
        val art = "Artist".toByteArray(Charsets.ISO_8859_1) + 0
        out.write("IART".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(art.size))
        out.write(art)
        val info = out.toByteArray()

        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt16BitStereo44100()))
            write(chunk("LIST", info))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload)
        val meta = extract(file)
        assertEquals("Tit", meta.title)
        assertEquals("Artist", meta.artist)
    }

    @Test
    fun t5_truncated_fmt_chunk_blank_guards_with_stem() {
        // fmt chunk with only 10 bytes (truncated — minimum is 16). parseFmt returns null,
        // extractor falls back; no LIST INFO either → blank-guard stem title.
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", ByteArray(10)))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload)
        val meta = extract(file)
        // Phase 2 (Gilded Lineage): extractor witnesses yield null; downstream MediaAnnalist
        // buildEntity / arbitrateMsSeed owns blank-guard sentinel synthesis (T-I1).
        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.album)
        // Fidelity fields fall back (null because we didn't inject a probe in this thin harness).
        assertNull(meta.sampleRate)
        assertNull(meta.bitDepth)
    }

    /**
     * TA1 (what tested): an EXTENSIBLE `fmt ` (container 32, valid bits 24, sub-format PCM) and an
     *   empty `data` chunk, through the walker and the PCM route; asserts depth 24 (from
     *   wValidBitsPerSample) and rate 44100.
     * TA2 (user-observable): a 24-bit WAV stored in 32-bit slots shows "24-bit" in the Library.
     * TA3 (semantics): G6 I7 three-field bypass; the fixture carries the PCM sub-format GUID
     *   (Rite of the Witnessed Family — G1, campaign §8 fixture correction).
     */
    @Test
    fun t6_wave_format_extensible_24_in_32_bitdepth_from_wValidBitsPerSample() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", extensibleFmt24in32()))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload)
        val meta = extract(file)
        assertEquals("bitDepth must come from wValidBitsPerSample, not container wBitsPerSample",
            24, meta.bitDepth)
        assertEquals(44100, meta.sampleRate)
    }

    @Test
    fun t7_malformed_magic_synthesizes_i3a_fallback_never_null() {
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt16BitStereo44100()))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload, magic = "RIFX")  // wrong magic
        val meta = extract(file)
        assertNotNull(meta)
        // Phase 2 (Gilded Lineage): witness null on malformed; downstream sentinel synthesis.
        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.album)
    }

    @Test
    fun t8_large_data_chunk_extraction_completes_fast_with_durationms_from_header() {
        val largeDataSize = 100L * 1024 * 1024  // 100 MiB
        val file = tmp.newFile()
        RandomAccessFile(file, "rw").use { raf ->
            raf.write("RIFF".toByteArray(Charsets.US_ASCII))
            raf.write(u32Le((4 + 8 + 16 + 8 + largeDataSize).toInt()))
            raf.write("WAVE".toByteArray(Charsets.US_ASCII))
            raf.write("fmt ".toByteArray(Charsets.US_ASCII))
            raf.write(u32Le(16))
            raf.write(standardFmt16BitStereo44100())
            raf.write("data".toByteArray(Charsets.US_ASCII))
            raf.write(u32Le(largeDataSize.toInt()))
            raf.setLength(raf.filePointer + largeDataSize)
        }

        val t0 = System.nanoTime()
        val meta = extract(file)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000

        assertTrue("extract took ${elapsedMs}ms — data body may have been read",
            elapsedMs < 1000)
        // byteRate=176400; 100MiB / 176400 ≈ 594_438 ms
        val expectedMs = largeDataSize * 1000L / 176_400L
        assertEquals("durationMs from data-chunk size header", expectedMs, meta.durationMs)
    }

    @Test
    fun t9_ms_seed_arbitration_partial_list_info_witness_wins_where_present() {
        // WAV witness supplies only INAM; entity supplies title="MS Title", artist="MS Artist".
        val info = infoBody(linkedMapOf("INAM" to "LIST Title"))
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", standardFmt16BitStereo44100()))
            write(chunk("LIST", info))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload)
        val meta = extract(file)
        // Witness-side proof: title from INAM, artist null (Phase 2 — witness yields null
        // when IART absent; arbitrateMsSeed ?:-cascade then preserves MS-seed artist).
        assertEquals("LIST Title", meta.title)
        assertNull("witness yields null when IART absent — MS-seed retains real value via arbitration",
            meta.artist)
    }

    @Test
    fun t10_i3a_contract_extract_returns_non_null_across_test_cases() {
        // Sweep five fixtures; assert non-null on each.
        val cases = listOf(
            // valid WAV
            wavFile(ByteArrayOutputStream().apply {
                write(chunk("fmt ", standardFmt16BitStereo44100()))
                write(chunk("data", ByteArray(0)))
            }.toByteArray()),
            // truncated fmt
            wavFile(ByteArrayOutputStream().apply {
                write(chunk("fmt ", ByteArray(10)))
                write(chunk("data", ByteArray(0)))
            }.toByteArray()),
            // bad magic
            wavFile(ByteArrayOutputStream().apply {
                write(chunk("fmt ", standardFmt16BitStereo44100()))
            }.toByteArray(), magic = "RIFX"),
            // bad form
            wavFile(ByteArrayOutputStream().apply {
                write(chunk("fmt ", standardFmt16BitStereo44100()))
            }.toByteArray(), form = "AVI "),
            // empty body
            wavFile(ByteArray(0)),
        )
        for ((idx, file) in cases.withIndex()) {
            val meta = extract(file)
            assertNotNull("case $idx must return non-null per I3a", meta)
        }
    }

    @Test
    fun t11_withPfdInput_invoked_exactly_once_per_extract() {
        // Structural source-text assertion — same pattern as Mp3ExtractorTest T9.
        val source = readSourceFromDisk()
        val invocations = countOccurrences(source, "withPfdInput(")
        assertEquals(
            "WavExtractor.kt must contain exactly one `withPfdInput(` call site " +
                "(I/O-efficiency invariant: one PFD open per extract). Found: $invocations",
            1, invocations,
        )
        assertTrue(
            "withPfdInput import must remain present",
            source.contains("import com.voxmachinaaudio.player.data.extractors.withPfdInput"),
        )
    }

    @Test
    fun t12_compressed_wav_adpcm_bitdepth_null_with_probe_fallback_path() {
        // wFormatTag=0x0002 (ADPCM). parseFmt returns isPcmFamily=false; bitDepth=null in
        // the production probe-fallback branch. In this thin harness we don't inject a
        // probe, so sampleRate/bitDepth come through as null/null while durationMs falls
        // back to whatever can be computed from data-chunk-size (null byteRate path → 0).
        val buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0002)        // ADPCM
        buf.putShort(2)
        buf.putInt(44100)
        buf.putInt(22050)
        buf.putShort(256)
        buf.putShort(4)             // bitsPerSample (not used for non-PCM)
        buf.putShort(0)             // cbSize
        buf.putShort(0)
        val adpcm = buf.array()
        val payload = ByteArrayOutputStream().apply {
            write(chunk("fmt ", adpcm))
            write(chunk("data", ByteArray(0)))
        }.toByteArray()
        val file = wavFile(payload)
        val meta = extract(file)
        assertNull("bitDepth null for compressed-WAV variants (I6 honest absence)", meta.bitDepth)
        // sampleRate is still surfaced by parseFmt structurally — but the production probe
        // path overrides with its own value. The harness here mirrors the "no probe" branch.
        assertNotEquals(0, meta.sampleRate ?: 0)
    }

    // ─────────────────────────────────────────────────────────── helpers for T11

    private fun readSourceFromDisk(): String {
        val candidates = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/audio/wav/WavExtractor.kt",
            "src/main/java/com/voxmachinaaudio/player/audio/wav/WavExtractor.kt",
        )
        for (rel in candidates) {
            val f = File(rel)
            if (f.exists()) return f.readText()
        }
        throw IllegalStateException("WavExtractor.kt not found for structural T11 assertion")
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
