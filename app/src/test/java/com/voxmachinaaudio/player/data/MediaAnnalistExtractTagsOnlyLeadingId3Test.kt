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

import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * I-UB-2(ii) — the MANDATORY enrichment-path forcer for Rite of the Unfurled Banner
 * Gate C.
 *
 * **Why this class exists, separately from the File-overload forcers** (
 * [com.voxmachinaaudio.player.audio.flac.FlacExtractorLeadingId3Test],
 * [com.voxmachinaaudio.player.audio.ogg.OggExtractorLeadingId3Test],
 * [com.voxmachinaaudio.player.audio.ogg.OpusExtractorLeadingId3Test]): Gate C's
 * rev5 review caught a SECOND [P0] of identical class to the first — the naive reshape
 * patched only the `File` overload's `walk(...) ?: return fileFallback` short-circuit,
 * leaving the **Uri** overload (the one [MediaAnnalist.extractTagsOnly] actually calls
 * for the enrichment path — the API-29 FLAC-compilation cohort's ONLY recovery route)
 * running the still-dead naive-walk shape. A single "drive it through `extract()`"
 * forcer would have passed against the File overload while the Uri path shipped dead —
 * exactly the ambiguity the review flagged. This class forces the **Uri overload BY
 * NAME**, through the real [MediaAnnalist.extractTagsOnly] → format-native `extract(uri,
 * ...)` dispatch, reaching the real decode boundary — mirroring
 * [MediaAnnalistExtractTagsOnlyRealInvocationTest]'s established Robolectric pattern
 * (`ContentResolver.openFileDescriptor` resolves real `file://` URIs under Robolectric's
 * default shadow; no `ShadowContentResolver` registration needed).
 *
 * Repeated for all three Vorbis formats (FLAC/OGG/Opus) per I-UB-2's requirement.
 *
 * Rite of the Unfurled Banner — Gate C.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MediaAnnalistExtractTagsOnlyLeadingId3Test {

    // ─────────────────────────────────────────────────────────────────────────
    // Shared little-endian / synchsafe / ID3v2.3 fixture helpers
    // ─────────────────────────────────────────────────────────────────────────

    private fun leU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun leI64(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

    private fun beU24(n: Int): ByteArray =
        byteArrayOf(((n shr 16) and 0xFF).toByte(), ((n shr 8) and 0xFF).toByte(), (n and 0xFF).toByte())

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    private fun synchsafe4(n: Int): ByteArray = byteArrayOf(
        ((n shr 21) and 0x7F).toByte(),
        ((n shr 14) and 0x7F).toByte(),
        ((n shr 7) and 0x7F).toByte(),
        (n and 0x7F).toByte(),
    )

    private fun be4(n: Int): ByteArray = byteArrayOf(
        ((n shr 24) and 0xFF).toByte(),
        ((n shr 16) and 0xFF).toByte(),
        ((n shr 8) and 0xFF).toByte(),
        (n and 0xFF).toByte(),
    )

    private fun id3v23Frame(id: String, body: ByteArray): ByteArray {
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

    /** A leading ID3v2.3 tag carrying a single `TPE2=Recovered` frame. */
    private fun leadingId3TagRecovered(): ByteArray {
        val frame = id3v23Frame("TPE2", textBody("Recovered"))
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(3, 0))
        out.write(0)
        out.write(synchsafe4(frame.size))
        out.write(frame)
        return out.toByteArray()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // FLAC container fixture
    // ─────────────────────────────────────────────────────────────────────────

    private fun encodeFlacStreamInfo(): ByteArray {
        val b = ByteArray(34)
        val sr = 44_100L; val ch = 1L; val bm1 = 15L; val totalSamples = 44_100L
        b[10] = ((sr shr 12) and 0xFF).toByte()
        b[11] = ((sr shr 4) and 0xFF).toByte()
        b[12] = (((sr and 0x0F) shl 4) or (ch shl 1) or (bm1 shr 4)).toByte()
        b[13] = (((bm1 and 0x0F) shl 4) or (totalSamples shr 32)).toByte()
        b[14] = ((totalSamples shr 24) and 0xFF).toByte()
        b[15] = ((totalSamples shr 16) and 0xFF).toByte()
        b[16] = ((totalSamples shr 8) and 0xFF).toByte()
        b[17] = (totalSamples and 0xFF).toByte()
        return b
    }

    private fun buildVorbisCommentBody(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "test-encoder".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size)); out.write(vendor)
        out.write(leU32(entries.size))
        for (e in entries) { val eb = e.toByteArray(Charsets.UTF_8); out.write(leU32(eb.size)); out.write(eb) }
        return out.toByteArray()
    }

    private fun buildFlacBytes(vararg vorbisEntries: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("fLaC"))
        val si = encodeFlacStreamInfo()
        out.write(0x00); out.write(beU24(si.size)); out.write(si)
        val vc = buildVorbisCommentBody(*vorbisEntries)
        out.write(0x80 or 4); out.write(beU24(vc.size)); out.write(vc)
        return out.toByteArray()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // OGG/Vorbis container fixture
    // ─────────────────────────────────────────────────────────────────────────

    private fun buildOggPage(headerType: Int, seqno: Int, segments: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("OggS")); out.write(0); out.write(headerType)
        out.write(leI64(0L)); out.write(leU32(1)); out.write(leU32(seqno))
        out.write(ByteArray(4)); out.write(segments.size)
        for (s in segments) out.write(s.size)
        for (s in segments) out.write(s)
        return out.toByteArray()
    }

    private fun buildOggBytes(vararg entries: String): ByteArray {
        val id = ByteArrayOutputStream().apply {
            write(0x01); write(ascii("vorbis"))
            write(leU32(0)); write(2); write(leU32(44100))
            write(leU32(0)); write(leU32(128000)); write(leU32(0))
            write(0x99); write(0x01)
        }.toByteArray()
        val cmt = ByteArrayOutputStream().apply {
            write(0x03); write(ascii("vorbis"))
            val vendor = "test".toByteArray(Charsets.UTF_8)
            write(leU32(vendor.size)); write(vendor)
            write(leU32(entries.size))
            for (e in entries) { val eb = e.toByteArray(Charsets.UTF_8); write(leU32(eb.size)); write(eb) }
        }.toByteArray()
        return buildOggPage(0x02, 0, listOf(id)) + buildOggPage(0x00, 1, listOf(cmt))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Opus container fixture
    // ─────────────────────────────────────────────────────────────────────────

    private fun buildOpusBytes(vararg entries: String): ByteArray {
        val head = ByteArrayOutputStream().apply {
            write(ascii("OpusHead")); write(1); write(2)
            write(leU32(312).sliceArray(0..1)); write(leU32(48000))
            write(leU32(0).sliceArray(0..1)); write(0)
        }.toByteArray()
        val tags = ByteArrayOutputStream().apply {
            write(ascii("OpusTags"))
            val vendor = "test".toByteArray(Charsets.UTF_8)
            write(leU32(vendor.size)); write(vendor)
            write(leU32(entries.size))
            for (e in entries) { val eb = e.toByteArray(Charsets.UTF_8); write(leU32(eb.size)); write(eb) }
        }.toByteArray()
        return buildOggPage(0x02, 0, listOf(head)) + buildOggPage(0x00, 1, listOf(tags))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // I-UB-2(ii) — real-invocation, enrichment-path (Uri overload) forcers
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `extractTagsOnly reaches FlacExtractor's Uri overload and recovers a leading ID3v2 albumArtist`() {
        val bytes = leadingId3TagRecovered() + buildFlacBytes("TITLE=Bocanada")
        val file = File.createTempFile("unfurled-banner-flac", ".flac")
        file.writeBytes(bytes)
        try {
            val annalist = MediaAnnalist(context = RuntimeEnvironment.getApplication())
            val uri = Uri.fromFile(file)
            val result = runBlocking { annalist.extractTagsOnly(uri, file.name, "audio/flac") }
            assertEquals(
                "extractTagsOnly must reach FlacExtractor's Uri overload (the enrichment " +
                    "path's ONLY route) and recover the leading ID3v2 TPE2 value — this is " +
                    "the exact cohort Gate C's [P0] #2 left dead against.",
                "Recovered",
                result.albumArtist,
            )
        } finally {
            file.delete()
        }
    }

    @Test
    fun `extractTagsOnly on a FLAC file with no leading tag yields null albumArtist unchanged`() {
        val bytes = buildFlacBytes("TITLE=Bocanada")
        val file = File.createTempFile("unfurled-banner-flac-plain", ".flac")
        file.writeBytes(bytes)
        try {
            val annalist = MediaAnnalist(context = RuntimeEnvironment.getApplication())
            val uri = Uri.fromFile(file)
            val result = runBlocking { annalist.extractTagsOnly(uri, file.name, "audio/flac") }
            assertNull(result.albumArtist)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `extractTagsOnly reaches OggExtractor's Uri overload and recovers a leading ID3v2 albumArtist`() {
        val bytes = leadingId3TagRecovered() + buildOggBytes("TITLE=T")
        val file = File.createTempFile("unfurled-banner-ogg", ".ogg")
        file.writeBytes(bytes)
        try {
            val annalist = MediaAnnalist(context = RuntimeEnvironment.getApplication())
            val uri = Uri.fromFile(file)
            val result = runBlocking { annalist.extractTagsOnly(uri, file.name, "audio/ogg") }
            assertEquals("Recovered", result.albumArtist)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `extractTagsOnly reaches OpusExtractor's Uri overload and recovers a leading ID3v2 albumArtist`() {
        val bytes = leadingId3TagRecovered() + buildOpusBytes("TITLE=T")
        val file = File.createTempFile("unfurled-banner-opus", ".opus")
        file.writeBytes(bytes)
        try {
            val annalist = MediaAnnalist(context = RuntimeEnvironment.getApplication())
            val uri = Uri.fromFile(file)
            val result = runBlocking { annalist.extractTagsOnly(uri, file.name, "audio/opus") }
            assertEquals("Recovered", result.albumArtist)
        } finally {
            file.delete()
        }
    }
}
