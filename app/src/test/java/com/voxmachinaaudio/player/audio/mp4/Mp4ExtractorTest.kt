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

package com.voxmachinaaudio.player.audio.mp4

import com.voxmachinaaudio.player.data.FidelityProbeResult
import com.voxmachinaaudio.player.data.Mp4IlstDecoder
import com.voxmachinaaudio.player.data.Mp4Mp4aFidelity
import com.voxmachinaaudio.player.data.Mp4StsdDecoder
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
 * T1–T10 tests for [Mp4Extractor].
 *
 * Mirrors [com.voxmachinaaudio.player.audio.aiff.AiffExtractorTest] discipline:
 * pure-JVM tests synthesize MP4 files on disk and drive
 * [Mp4AtomWalker.walk] + [Mp4IlstDecoder.decode] + [Mp4StsdDecoder.decode] +
 * [Mp4Extractor.buildMetadata] — the same internal seams the production
 * [Mp4Extractor.extract] dispatches into post-PFD-open.
 *
 * Campaign of the Honored Witnesses — G8.
 */
class Mp4ExtractorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ─────────────────────────────────────────────────── byte helpers

    private fun be4(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun be4Long(n: Long): ByteArray {
        require(n in 0L..Int.MAX_VALUE.toLong()) { "be4 would truncate: $n" }
        return be4(n.toInt())
    }

    private fun atom(type: String, body: ByteArray): ByteArray {
        require(type.length == 4)
        val out = ByteArrayOutputStream()
        out.write(be4(8 + body.size))
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    private fun dataAtom(typeIndicator: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(be4(16 + payload.size))
        out.write("data".toByteArray(Charsets.US_ASCII))
        out.write(be4(typeIndicator))
        out.write(be4(0))
        out.write(payload)
        return out.toByteArray()
    }

    private fun textLeaf(type: String, text: String): ByteArray =
        atom(type, dataAtom(1, text.toByteArray(Charsets.UTF_8)))

    private fun trknLeaf(num: Int): ByteArray {
        val body = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        body.putShort(0)
        body.putShort(num.toShort())
        body.putShort(0)
        body.putShort(0)
        return atom("trkn", dataAtom(0, body.array()))
    }

    private fun audioSampleEntry(codec: String, sampleRateInt: Int = 44100, sampleSize: Int = 16): ByteArray {
        val ase = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN)
        ase.put(ByteArray(6))
        ase.putShort(1)
        ase.put(ByteArray(8))
        ase.putShort(2)
        ase.putShort(sampleSize.toShort())
        ase.put(ByteArray(4))
        ase.putShort(sampleRateInt.toShort())
        ase.putShort(0)
        return atom(codec, ase.array())
    }

    private fun stsd(entries: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0))
        out.write(be4(1))
        out.write(entries)
        return out.toByteArray()
    }

    private fun mdhdV0(timeScale: Int, duration: Int): ByteArray {
        val out = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
        out.put(byteArrayOf(0, 0, 0, 0))
        out.putInt(0)
        out.putInt(0)
        out.putInt(timeScale)
        out.putInt(duration)
        out.putShort(0)
        out.putShort(0)
        return out.array()
    }

    private fun ftypBody(): ByteArray =
        "M4A ".toByteArray(Charsets.US_ASCII) + be4(0) +
            "M4A mp42isom".toByteArray(Charsets.US_ASCII)

    /** Build a full moov with ilst (text leaves) + mdhd + stsd. */
    private fun moovBytes(
        ilstLeaves: List<ByteArray>,
        codec: String = "mp4a",
        sampleRate: Int = 44100,
        sampleSize: Int = 16,
        timeScale: Int = 44100,
        duration: Int = 44100 * 3,
        covrPayload: ByteArray? = null,
    ): ByteArray {
        val ilstBody = ByteArrayOutputStream().apply {
            ilstLeaves.forEach { write(it) }
            if (covrPayload != null) {
                write(atom("covr", dataAtom(13, covrPayload)))
            }
        }.toByteArray()
        val ilst = atom("ilst", ilstBody)
        val meta = atom("meta", byteArrayOf(0, 0, 0, 0) + ilst)
        val udta = atom("udta", meta)

        val stsdBody = stsd(audioSampleEntry(codec, sampleRate, sampleSize))
        val stbl = atom("stbl", atom("stsd", stsdBody))
        val minf = atom("minf", stbl)
        val mdia = atom("mdia", atom("mdhd", mdhdV0(timeScale, duration)) + minf)
        val trak = atom("trak", mdia)
        return atom("moov", trak + udta)
    }

    private fun mp4File(payload: ByteArray): File {
        val f = tmp.newFile()
        f.writeBytes(payload)
        return f
    }

    private fun walk(file: File) = RandomAccessFile(file, "r").use { raf ->
        Mp4AtomWalker.walk(raf.channel, file.length())
    }

    /** End-to-end walker → decoders → buildMetadata pipeline matching [Mp4Extractor.extract]. */
    private fun extract(
        file: File,
        mimeType: String = "audio/mp4",
        probe: FidelityProbeResult? = null,
    ): TrackMetadata {
        val stem = file.nameWithoutExtension
        val r = walk(file)
        val ilst = r?.ilstBody?.let { Mp4IlstDecoder.decode(it) }
        val fid: Mp4Mp4aFidelity? = r?.let { Mp4StsdDecoder.decode(it.stsdBody, it.mdhdBody) }
        val recognized = setOf("mp4a", "alac", "fLaC")
        val useProbe = r == null || fid == null || fid.codec4cc !in recognized

        val sampleRate = fid?.sampleRate ?: if (useProbe) probe?.sampleRateHz else null
        val bitDepth: Int? = when (fid?.codec4cc) {
            "mp4a" -> null
            "alac", "fLaC" -> fid.bitDepth
            else -> probe?.bitDepth
        }
        val durationMs = when {
            fid != null && fid.durationMs > 0L -> fid.durationMs
            else -> probe?.durationMs ?: 0L
        }
        return Mp4Extractor.buildMetadata(
            stem = stem,
            mimeType = mimeType,
            ilst = ilst,
            walkResult = r,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            durationMs = durationMs,
        )
    }

    // ──────────────────────────────────────────────────── tests

    @Test
    fun t1_ilst_bearing_m4a_surfaces_all_text_fields() {
        val leaves = listOf(
            textLeaf("©nam", "Title"),
            textLeaf("©ART", "Artist"),
            textLeaf("©alb", "Album"),
            textLeaf("aART", "Album-Artist"),
            textLeaf("©day", "2003"),
            trknLeaf(5),
            textLeaf("©gen", "Rock"),
        )
        val payload = atom("ftyp", ftypBody()) + moovBytes(leaves)
        val file = mp4File(payload)
        val meta = extract(file)
        assertEquals("Title", meta.title)
        assertEquals("Artist", meta.artist)
        assertEquals("Album", meta.album)
        assertEquals("Album-Artist", meta.albumArtist)
        assertEquals(2003, meta.year.also(::println))
        assertEquals(5, meta.trackNumber)
        assertEquals("Rock", meta.genre)
        assertEquals(44100, meta.sampleRate)
        assertEquals(3000L, meta.durationMs)
        assertNull("AAC bitDepth must be null per I16", meta.bitDepth)
    }

    @Test
    fun t2_covr_absolute_offset_numeric_equality_with_jpeg_round_trip() {
        // I5 load-bearing — same hazard class missed three times at G5/G6/G7 `tailFileOffset`.
        // Use a JPEG-magic preamble distinctive enough that it can ONLY occur at the payload
        // location (a synthesized 12-byte SOI+JFIF+marker prefix has Hamming distance from
        // zero-bytes / atom-header bytes large enough that brute-force scanning the file
        // bytes for the prefix returns exactly one match — the true payload start).
        val jpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),                           // SOI
            0xFF.toByte(), 0xE0.toByte(), 0, 0x10,                  // APP0 marker + length
            'J'.code.toByte(), 'F'.code.toByte(),
            'I'.code.toByte(), 'F'.code.toByte(),
            0x00, 0x01,                                              // JFIF version
        )
        val moov = moovBytes(
            ilstLeaves = listOf(textLeaf("©nam", "T")),
            covrPayload = jpeg,
        )
        val payload = atom("ftyp", ftypBody()) +
            atom("mdat", ByteArray(2048)) +
            moov
        val file = mp4File(payload)

        val bytes = file.readBytes()
        // Ground-truth payload offset: scan the file for the unique JPEG preamble.
        val expectedAbsoluteOffset = run {
            var found = -1L
            outer@ for (i in 0..bytes.size - jpeg.size) {
                for (j in jpeg.indices) if (bytes[i + j] != jpeg[j]) continue@outer
                found = i.toLong(); break
            }
            require(found >= 0L) { "JPEG preamble not present in synthesized file — fixture bug" }
            found
        }

        val meta = extract(file)
        assertNotNull("apicOffset must be captured", meta.apicOffset)
        assertEquals(jpeg.size, meta.apicSize)
        // I5 / T2 contract: NUMERIC EQUALITY (not lower-bound).
        assertEquals(
            "I5: meta.apicOffset must equal the absolute file offset of the JPEG payload byte 0",
            expectedAbsoluteOffset, meta.apicOffset,
        )
        assertTrue("Payload must sit past the mdat (sanity)", expectedAbsoluteOffset > 2048L)
        assertEquals("JPEG SOI[0]", 0xFF.toByte(), bytes[meta.apicOffset!!.toInt()])
        assertEquals("JPEG SOI[1]", 0xD8.toByte(), bytes[meta.apicOffset!!.toInt() + 1])
    }

    @Test
    fun t3_extended_size_negative_through_extractor_blank_guards() {
        // I4: synthesize an MP4 whose first atom uses extended-size (size32==1) with
        // extended-size bytes 0xFF×8 — sign-extends to -1L on JVM. Walker MUST reject
        // (negative guard before magnitude); extractor MUST blank-guard, NOT throw.
        // Drives the I4 path end-to-end through Mp4Extractor.buildMetadata.
        val out = ByteArrayOutputStream()
        out.write(be4(1))                                              // size32 = 1 sentinel
        out.write("ftyp".toByteArray(Charsets.US_ASCII))               // any 4CC
        out.write(byteArrayOf(                                         // u64 extended-size
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        ))
        // Pad the file out so it has bytes past the malformed header.
        out.write(ByteArray(64))
        val file = mp4File(out.toByteArray())

        val meta = extract(file)
        // I3a (I7): blank-guarded TrackMetadata; never null.
        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.album)
        assertNull("compressionType must remain null on malformed MP4", meta.compressionType)
    }

    @Test
    fun t3b_no_moov_extractor_blank_guards() {
        // Ancillary I7 coverage — file with only ftyp + mdat (no moov at all).
        val payload = atom("ftyp", ftypBody()) + atom("mdat", ByteArray(64))
        val file = mp4File(payload)
        val meta = extract(file)
        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.album)
    }

    @Test
    fun t5_empty_ilst_with_stsd_and_mdhd_surfaces_fidelity_blank_tags() {
        // moov with mdhd + stsd but ilst body is empty.
        val moov = moovBytes(
            ilstLeaves = emptyList(),
            codec = "mp4a",
            sampleRate = 48000,
            timeScale = 48000,
            duration = 48000 * 2,
        )
        val payload = atom("ftyp", ftypBody()) + moov
        val file = mp4File(payload)
        val meta = extract(file)
        assertNull(meta.title)
        assertNull(meta.artist)
        assertEquals(48000, meta.sampleRate)
        assertEquals(2000L, meta.durationMs)
        assertNull(meta.bitDepth)
    }

    @Test
    fun t7_gnre_and_cgen_precedence_via_full_pipeline() {
        // gnre value 18 → "Rock"; ©gen="Custom" → wins.
        val gnreBody = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(18).array()
        val gnreLeaf = atom("gnre", dataAtom(0, gnreBody))
        val payload = atom("ftyp", ftypBody()) + moovBytes(listOf(
            gnreLeaf,
            textLeaf("©gen", "Custom"),
        ))
        val file = mp4File(payload)
        assertEquals("Custom", extract(file).genre)
    }

    @Test
    fun t8_compressionType_null_for_all_codec_variants() {
        for (codec in listOf("mp4a", "alac", "fLaC")) {
            val payload = atom("ftyp", ftypBody()) + moovBytes(
                listOf(textLeaf("©nam", "T")),
                codec = codec,
            )
            val file = mp4File(payload)
            val meta = extract(file)
            assertNull("compressionType must be null for codec=$codec (I9)", meta.compressionType)
        }
    }

    @Test
    fun t9_raw_adts_aac_walker_null_extractor_blank_guards() {
        // Raw ADTS frame (12-byte sync + body) — no top-level MP4 atoms.
        val adts = byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(), 0x4C.toByte(), 0x80.toByte(),
            0x00.toByte(), 0x1F.toByte(), 0xFC.toByte(),
        ) + ByteArray(64)
        val file = tmp.newFile()
        file.writeBytes(adts)
        val r = walk(file)
        assertNull("raw ADTS yields no moov — walker returns null", r)
        // Drive blank-guard via probe-threaded fidelity.
        val probe = FidelityProbeResult(sampleRateHz = 44100, bitDepth = null, durationMs = 1500L)
        val meta = extract(file, mimeType = "audio/aac", probe = probe)
        assertNull(meta.title)
        assertNull(meta.artist)
        assertEquals(44100, meta.sampleRate)
        assertEquals(1500L, meta.durationMs)
        assertNull(meta.bitDepth)
        assertNull(meta.compressionType)
    }
}
