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

package com.voxmachinaaudio.player.audio.ogg

import android.net.Uri
import android.os.ParcelFileDescriptor
import com.voxmachinaaudio.player.audio.ogg.OggFlacFixtures.ascii
import com.voxmachinaaudio.player.audio.ogg.OggFlacFixtures.be24
import com.voxmachinaaudio.player.audio.ogg.OggFlacFixtures.commentBlock
import com.voxmachinaaudio.player.audio.ogg.OggFlacFixtures.fullTags
import com.voxmachinaaudio.player.audio.ogg.OggFlacFixtures.leU32
import com.voxmachinaaudio.player.audio.ogg.OggFlacFixtures.mappingHeader
import com.voxmachinaaudio.player.audio.ogg.OggFlacFixtures.oggFlac
import com.voxmachinaaudio.player.audio.ogg.OggFlacFixtures.page
import com.voxmachinaaudio.player.audio.ogg.OggFlacFixtures.streamInfoBody
import com.voxmachinaaudio.player.data.FidelityProbeResult
import com.voxmachinaaudio.player.data.MediaAnnalist
import com.voxmachinaaudio.player.data.SourceFidelityProbe
import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Ogg-FLAC through [OggExtractor] and the Patient Witness — Rite of the Kept Witness, G2. Every
 * fixture is built as bytes ([OggFlacFixtures]).
 *
 * TA1: an Ogg-FLAC file (mapping header 1.0 + a VORBIS_COMMENT packet) yields its tags, bit depth,
 *      sample rate and STREAMINFO duration and the codec `flac`; packet 1 not a comment block, or
 *      a comment block not of its declared length → a STREAMINFO-only row; a mapping header whose
 *      STREAMINFO length is not 34 → not Ogg-FLAC (the nameless fallback, no codec); a leading
 *      ID3v2 with a back-cover APIC → back presence still false (the Ogg art posture); a truncated
 *      file → the nameless fallback; a Vorbis file → its row as before, codec `vorbis`; the
 *      pre-2004 layout → the nameless fallback with no codec, the probe not consulted (as at
 *      base). Through the URI overload the row keeps its own depth and rate against a probe that
 *      reports others, and a positive probe duration wins over STREAMINFO's. On the Patient
 *      Witness path ([MediaAnnalist.extractTagsOnly], ruling F5): Ogg-FLAC → codec `flac`,
 *      `tagsRead` false, every tag field null; pre-2004 → as at base; Vorbis and FLAC-in-MP4 →
 *      their tags taken, `tagsRead` true.
 * TA2: without the mapping branch an Ogg-FLAC file is nameless and carries no codec; without F5 the
 *      Patient Witness would write the file's album artist and genre over the stored ones; an F5
 *      keyed on the codec alone would drop a FLAC-in-MP4 file's tags.
 * TA3: exact field equality.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OggFlacExtractorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val nullCtx = ExtractorContext(
        context = null,
        sourceFidelityProbe = null,
        probeMmr = null,
        probeMmrUri = null,
        readAndDecodeId3v2 = null,
        readAndDecodeId3v2Uri = null,
        probeUriFor = null,
    )

    // ── fixtures (the Ogg-FLAC builders live in OggFlacFixtures) ──

    /** The pre-2004 layout: the native "fLaC" stream framed in pages, with no 0x7F mapping header. */
    private fun pre2004(): ByteArray =
        page(0x02, 0, listOf(ascii("fLaC"))) +
            page(0x00, 1, listOf(byteArrayOf(0x80.toByte()) + be24(34) + streamInfoBody(44_100, 16, 44_100L)))

    /** A Vorbis file whose comment header carries a title, an album artist and a genre. */
    private fun vorbisOgg(): ByteArray {
        val id = ByteArrayOutputStream().apply {
            write(0x01); write(ascii("vorbis"))
            write(leU32(0)); write(2); write(leU32(44_100))
            write(leU32(0)); write(leU32(128_000)); write(leU32(0))
            write(0x99); write(0x01)
        }.toByteArray()
        val cmt = ByteArrayOutputStream().apply {
            write(0x03); write(ascii("vorbis"))
            write(leU32(4)); write(ascii("test"))
            val entries = listOf("TITLE=Lossy", "ALBUMARTIST=Lossy Master", "GENRE=Plainsong").map(::ascii)
            write(leU32(entries.size))
            for (e in entries) { write(leU32(e.size)); write(e) }
        }.toByteArray()
        return page(0x02, 0, listOf(id)) + page(0x00, 1, listOf(cmt))
    }

    private fun synchsafe4(n: Int) = byteArrayOf(
        ((n shr 21) and 0x7F).toByte(), ((n shr 14) and 0x7F).toByte(), ((n shr 7) and 0x7F).toByte(), (n and 0x7F).toByte(),
    )

    /** ID3v2.3 tag holding a TPE2 (album artist) frame and one back-cover (type 4) APIC frame. */
    private fun id3WithBackApic(): ByteArray {
        val apic = ByteArrayOutputStream().apply {
            write(0x00); write(ascii("image/jpeg")); write(0); write(0x04); write(0)
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x11, 0x22))
        }.toByteArray()
        val tpe2Body = byteArrayOf(0x00) + ascii("Id3 Master")
        val tpe2 = ascii("TPE2") + ByteBuffer.allocate(4).putInt(tpe2Body.size).array() + byteArrayOf(0, 0) + tpe2Body
        val frames = tpe2 + ascii("APIC") + ByteBuffer.allocate(4).putInt(apic.size).array() + byteArrayOf(0, 0) + apic
        return ascii("ID3") + byteArrayOf(3, 0, 0) + synchsafe4(frames.size) + frames
    }

    private fun write(name: String, bytes: ByteArray): File = tmp.newFile(name).apply { writeBytes(bytes) }

    // ── File overload ──

    @Test
    fun `an Ogg-FLAC file yields its tags, depth, rate, duration and the flac codec`() {
        val meta = OggExtractor.extract(write("a.oga", oggFlac()), "audio/ogg", nullCtx)
        assertEquals("Sibling", meta.title)
        assertEquals("Voice", meta.artist)
        assertEquals("Choir", meta.album)
        assertEquals("Choir Master", meta.albumArtist)
        assertEquals("Chant", meta.genre)
        assertEquals(24, meta.bitDepth)
        assertEquals(96_000, meta.sampleRate)
        assertEquals(3_000L, meta.durationMs)
        assertEquals("flac", meta.codec)
        assertNull(meta.apicOffset)
        assertFalse(meta.apicBackPresent)
    }

    @Test
    fun `packet 1 not a comment block gives a STREAMINFO-only row`() {
        val notComment = byteArrayOf(0x01) + be24(4) + ByteArray(4) // a PADDING block, not VORBIS_COMMENT
        val meta = OggExtractor.extract(write("b.oga", oggFlac(second = notComment)), "audio/ogg", nullCtx)
        assertEquals(24, meta.bitDepth)
        assertEquals(96_000, meta.sampleRate)
        assertEquals(3_000L, meta.durationMs)
        assertEquals("flac", meta.codec)
        assertNull(meta.title)
        assertNull(meta.artist)
    }

    @Test
    fun `a comment packet whose length is not its declared length gives a STREAMINFO-only row`() {
        val overlong = commentBlock(*fullTags) + byteArrayOf(0x00) // one byte past the declared body
        val meta = OggExtractor.extract(write("b2.oga", oggFlac(second = overlong)), "audio/ogg", nullCtx)
        assertEquals(24, meta.bitDepth)
        assertEquals(96_000, meta.sampleRate)
        assertEquals(3_000L, meta.durationMs)
        assertEquals("flac", meta.codec)
        assertNull(meta.title)
        assertNull(meta.albumArtist)
        assertNull(meta.genre)
    }

    @Test
    fun `a mapping header whose STREAMINFO length is not 34 is not Ogg-FLAC`() {
        val meta = OggExtractor.extract(
            write("b3.oga", oggFlac(header = mappingHeader(declaredStreamInfoLength = 33))),
            "audio/ogg",
            nullCtx,
        )
        assertNull(meta.codec)
        assertNull(meta.title)
        assertNull(meta.bitDepth)
        assertNull(meta.sampleRate)
        assertEquals(0L, meta.durationMs)
    }

    @Test
    fun `a leading ID3v2 back-cover APIC leaves back presence false`() {
        val meta = OggExtractor.extract(
            write("c.oga", id3WithBackApic() + oggFlac(second = commentBlock("TITLE=Sibling"))),
            "audio/ogg",
            nullCtx,
        )
        assertEquals("Sibling", meta.title)
        // The leading tag was read (its TPE2 fills the album artist the comment block lacks), so its
        // back APIC was seen; the Ogg art posture still forces back presence off.
        assertEquals("Id3 Master", meta.albumArtist)
        assertFalse(meta.apicBackPresent)
        assertNull(meta.apicOffsetBack)
        assertNull(meta.apicSizeBack)
    }

    @Test
    fun `a truncated Ogg-FLAC file falls back`() {
        val meta = OggExtractor.extract(write("d.oga", oggFlac().copyOf(40)), "audio/ogg", nullCtx)
        assertNull(meta.title)
        assertNull(meta.bitDepth)
        assertNull(meta.sampleRate)
        assertEquals(0L, meta.durationMs)
        assertNull(meta.codec)
    }

    @Test
    fun `a Vorbis file reads as before and carries the vorbis codec`() {
        val meta = OggExtractor.extract(write("e.ogg", vorbisOgg()), "audio/ogg", nullCtx)
        assertEquals("Lossy", meta.title)
        assertEquals(44_100, meta.sampleRate)
        assertNull(meta.bitDepth)
        assertEquals(0L, meta.durationMs)
        assertEquals("vorbis", meta.codec)
    }

    // ── URI overload ──

    private class FakeProbe(private val result: FidelityProbeResult?) : SourceFidelityProbe(null) {
        var calls = 0
        override suspend fun probe(uri: Uri?, mimeType: String?): FidelityProbeResult? {
            calls++
            return result
        }
    }

    private fun uriCtx(probe: SourceFidelityProbe) = ExtractorContext(
        context = RuntimeEnvironment.getApplication(),
        sourceFidelityProbe = probe,
        probeMmr = null,
        probeMmrUri = null,
        readAndDecodeId3v2 = null,
        readAndDecodeId3v2Uri = null,
        probeUriFor = null,
    )

    @Test
    fun `the pre-2004 layout through the URI overload stays the nameless fallback with no codec, as at base`() = runBlocking {
        val file = write("f.oga", pre2004())
        val probe = FakeProbe(FidelityProbeResult(sampleRateHz = 44_100, bitDepth = 16, codecName = "flac"))
        val meta = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            OggExtractor.extract(Uri.fromFile(file), "f.oga", "audio/ogg", uriCtx(probe), pfd = pfd)
        }
        assertEquals("the fallback arm consults no probe", 0, probe.calls)
        assertNull(meta.codec)
        assertNull(meta.title)
        assertNull(meta.bitDepth)
        assertEquals(0L, meta.durationMs)
    }

    @Test
    fun `a recognised Ogg-FLAC file through the URI overload keeps its own codec, depth and rate`() = runBlocking {
        val file = write("g.oga", oggFlac())
        // The probe reports another depth, rate and codec than the file's: the row keeps the file's.
        val probe = FakeProbe(FidelityProbeResult(sampleRateHz = 44_100, bitDepth = 16, durationMs = 0L, codecName = "opus"))
        val meta = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            OggExtractor.extract(Uri.fromFile(file), "g.oga", "audio/ogg", uriCtx(probe), pfd = pfd)
        }
        assertEquals("flac", meta.codec)
        assertEquals("Sibling", meta.title)
        assertEquals(24, meta.bitDepth)
        assertEquals(96_000, meta.sampleRate)
        assertEquals("a zero probe duration leaves STREAMINFO's", 3_000L, meta.durationMs)
    }

    @Test
    fun `a positive probe duration wins over STREAMINFO's through the URI overload`() = runBlocking {
        val file = write("g2.oga", oggFlac())
        val probe = FakeProbe(FidelityProbeResult(sampleRateHz = 44_100, bitDepth = 16, durationMs = 7_000L, codecName = "opus"))
        val meta = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            OggExtractor.extract(Uri.fromFile(file), "g2.oga", "audio/ogg", uriCtx(probe), pfd = pfd)
        }
        assertEquals(7_000L, meta.durationMs)
        assertEquals(24, meta.bitDepth)
        assertEquals(96_000, meta.sampleRate)
        assertEquals("flac", meta.codec)
    }

    // ── Patient Witness path (ruling F5) ──

    @Test
    fun `extractTagsOnly on an Ogg-FLAC file yields the flac codec and no tags`() = runBlocking {
        for (name in listOf("h.ogg", "h.oga")) {
            val file = write(name, oggFlac())
            val result = MediaAnnalist(context = RuntimeEnvironment.getApplication())
                .extractTagsOnly(Uri.fromFile(file), file.name, "audio/ogg")
            assertEquals(name, "flac", result.codec)
            assertFalse(name, result.tagsRead)
            assertNull(name, result.albumArtist)
            assertNull(name, result.genre)
            assertNull(name, result.composer)
            assertNull(name, result.isrc)
        }
    }

    @Test
    fun `extractTagsOnly on a pre-2004 Ogg-FLAC file returns as at base`() = runBlocking {
        val file = write("i.oga", pre2004())
        val result = MediaAnnalist(context = RuntimeEnvironment.getApplication())
            .extractTagsOnly(Uri.fromFile(file), file.name, "audio/ogg")
        assertNull(result.codec)
        assertTrue("a reader ran and yielded its fallback row", result.tagsRead)
        assertNull(result.albumArtist)
        assertNull(result.genre)
    }

    @Test
    fun `extractTagsOnly on a Vorbis file still takes its tags`() = runBlocking {
        val file = write("j.ogg", vorbisOgg())
        val result = MediaAnnalist(context = RuntimeEnvironment.getApplication())
            .extractTagsOnly(Uri.fromFile(file), file.name, "audio/ogg")
        assertEquals("vorbis", result.codec)
        assertTrue(result.tagsRead)
        assertEquals("Lossy Master", result.albumArtist)
        assertEquals("Plainsong", result.genre)
    }

    // ── a minimal FLAC-in-MP4 .m4a (the layout of Mp4ExtractorTest's moovBytes, codec fLaC) ──

    private fun be4(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun atom(type: String, body: ByteArray): ByteArray =
        be4(8 + body.size) + type.toByteArray(Charsets.ISO_8859_1) + body

    private fun textLeaf(type: String, text: String): ByteArray {
        val payload = text.toByteArray(Charsets.UTF_8)
        return atom(type, be4(16 + payload.size) + ascii("data") + be4(1) + be4(0) + payload)
    }

    private fun flacInMp4(): ByteArray {
        val ase = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN)
            .put(ByteArray(6)).putShort(1).put(ByteArray(8)).putShort(2).putShort(16)
            .put(ByteArray(4)).putShort(44_100.toShort()).putShort(0).array()
        val stsd = byteArrayOf(0, 0, 0, 0) + be4(1) + atom("fLaC", ase)
        val mdhd = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
            .put(byteArrayOf(0, 0, 0, 0)).putInt(0).putInt(0).putInt(44_100).putInt(44_100 * 3)
            .putShort(0).putShort(0).array()
        val minf = atom("minf", atom("stbl", atom("stsd", stsd)))
        val trak = atom("trak", atom("mdia", atom("mdhd", mdhd) + minf))
        val ilst = atom("ilst", textLeaf("aART", "Mp4 Master") + textLeaf("©gen", "Motet"))
        val udta = atom("udta", atom("meta", byteArrayOf(0, 0, 0, 0) + ilst))
        val ftyp = atom("ftyp", ascii("M4A ") + be4(0) + ascii("M4A mp42isom"))
        return ftyp + atom("moov", trak + udta)
    }

    @Test
    fun `extractTagsOnly on a FLAC-in-MP4 file still takes its tags`() = runBlocking {
        val file = write("k.m4a", flacInMp4())
        val result = MediaAnnalist(context = RuntimeEnvironment.getApplication())
            .extractTagsOnly(Uri.fromFile(file), file.name, "audio/mp4")
        assertEquals("flac", result.codec)
        assertTrue("F5 applies to the Ogg extensions only", result.tagsRead)
        assertEquals("Mp4 Master", result.albumArtist)
        assertEquals("Motet", result.genre)
    }
}
