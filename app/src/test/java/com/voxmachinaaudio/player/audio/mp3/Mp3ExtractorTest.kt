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

package com.voxmachinaaudio.player.audio.mp3

import com.voxmachinaaudio.player.data.ApeV2FrameDecoder
import com.voxmachinaaudio.player.data.FidelityProbeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * T1–T9 cascade + probe-thread + I/O-efficiency tests for [Mp3Extractor].
 *
 * The Context-bearing [Mp3Extractor.extract] cannot run pure-JVM without Robolectric
 * (not in test deps). Instead, the tests synthesize head + tail byte windows that
 * the production extractor would read inside its single PFD lifecycle, and drive
 * the pure [Mp3Extractor.decodeFromBuffers] entry point — the same cascade body the
 * production [Mp3Extractor.extract] dispatches into post-read.
 *
 * T9 (I/O efficiency: exactly one `withPfdInput` call per extract) is proven via
 * structural source-text assertion against `Mp3Extractor.kt` — counting the literal
 * `withPfdInput(` occurrences in the extract entry point body. This mirrors the
 * pattern established by [com.voxmachinaaudio.player.audio.wavpack.WavpackExtractorApeV2OverlayTest]'s
 * I3b carve-out test (G3 post-audit L-P1) and stays meaningful across future refactors
 * because the once-per-extract invariant is the load-bearing property.
 *
 * Campaign of the Honored Witnesses — G5.
 */
class Mp3ExtractorTest {

    private companion object {
        // Mirrors Mp3Extractor.TAIL_WINDOW_BYTES. Used by T11 to assert that the
        // emitted apicOffset is past the tail window — i.e. it is an absolute file
        // offset, not a tail-relative one.
        private const val TAIL_64K = 64L * 1024
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Fixture helpers — ID3v2.3 head
    // ─────────────────────────────────────────────────────────────────────────

    private fun synchsafe4(n: Int): ByteArray {
        require(n >= 0 && n <= 0x0FFFFFFF)
        return byteArrayOf(
            ((n shr 21) and 0x7F).toByte(),
            ((n shr 14) and 0x7F).toByte(),
            ((n shr 7) and 0x7F).toByte(),
            (n and 0x7F).toByte(),
        )
    }

    private fun be4(n: Int): ByteArray = byteArrayOf(
        ((n shr 24) and 0xFF).toByte(),
        ((n shr 16) and 0xFF).toByte(),
        ((n shr 8) and 0xFF).toByte(),
        (n and 0xFF).toByte(),
    )

    /** Build an ID3v2.3 frame: 4-char ID + 4-byte BE size + 2 flag bytes + body. */
    private fun id3v23Frame(id: String, body: ByteArray): ByteArray {
        require(id.length == 4)
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(be4(body.size))
        out.write(byteArrayOf(0, 0))
        out.write(body)
        return out.toByteArray()
    }

    /** ID3v2.3 text frame body: 1 encoding byte (0x00 = ISO-8859-1) + text. */
    private fun textBody(s: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x00)
        out.write(s.toByteArray(Charsets.ISO_8859_1))
        return out.toByteArray()
    }

    /** Build an ID3v2.3 head chunk with the given frames. */
    private fun id3v2Head(frames: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream()
        frames.forEach { body.write(it) }
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(3, 0))                  // major=3, minor=0
        out.write(0)                                  // flags
        out.write(synchsafe4(bodyBytes.size))
        out.write(bodyBytes)
        return out.toByteArray()
    }

    /** Build an APIC frame body: enc(1) + mime + 0 + pictureType(1) + desc + 0 + image. */
    private fun apicBody(mime: String, pictureType: Int, description: String, image: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x00)                               // encoding = ISO-8859-1
        out.write(mime.toByteArray(Charsets.ISO_8859_1))
        out.write(0)
        out.write(pictureType)
        out.write(description.toByteArray(Charsets.ISO_8859_1))
        out.write(0)
        out.write(image)
        return out.toByteArray()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Fixture helpers — APEv2 tail
    // ─────────────────────────────────────────────────────────────────────────

    private fun u32Le(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun apeTextItem(key: String, value: String): ByteArray {
        val v = value.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(u32Le(v.size))
        out.write(u32Le(0))                           // text type
        out.write(key.toByteArray(Charsets.US_ASCII))
        out.write(0)
        out.write(v)
        return out.toByteArray()
    }

    /**
     * APEv2 binary item: 4-byte LE valueSize + 4-byte LE flags (bit 1..2 = 0x2 binary)
     * + ASCII key + 0x00 + body. For `Cover Art (Front)` the body is
     * `description (UTF-8) + 0x00 + image bytes`.
     */
    private fun apeBinaryItem(key: String, description: String, image: ByteArray): ByteArray {
        val descBytes = description.toByteArray(Charsets.UTF_8)
        val body = ByteArrayOutputStream().apply {
            write(descBytes); write(0); write(image)
        }.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(u32Le(body.size))
        out.write(u32Le(0x2))                          // bits 1..2 = 0x2 = binary
        out.write(key.toByteArray(Charsets.US_ASCII))
        out.write(0)
        out.write(body)
        return out.toByteArray()
    }

    private fun apeFooterBlock(items: List<ByteArray>): ByteArray {
        val itemsBytes = ByteArrayOutputStream().apply { items.forEach { write(it) } }.toByteArray()
        val tagSize = itemsBytes.size + 32
        val out = ByteArrayOutputStream()
        out.write(itemsBytes)
        out.write("APETAGEX".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(2000))
        out.write(u32Le(tagSize))
        out.write(u32Le(items.size))
        out.write(u32Le(0))
        out.write(ByteArray(8))
        return out.toByteArray()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Fixture helpers — ID3v1 footer
    // ─────────────────────────────────────────────────────────────────────────

    private fun id3v1Footer(
        title: String = "",
        artist: String = "",
        album: String = "",
        year: String = "",
        comment: String = "",
        track: Int? = null,
        genre: Int = 255,
    ): ByteArray {
        val out = ByteArray(128)
        out[0] = 'T'.code.toByte(); out[1] = 'A'.code.toByte(); out[2] = 'G'.code.toByte()
        copyFixed(out, 3, 30, title)
        copyFixed(out, 33, 30, artist)
        copyFixed(out, 63, 30, album)
        copyFixed(out, 93, 4, year)
        copyFixed(out, 97, 28, comment)
        if (track != null) { out[97 + 28] = 0; out[97 + 29] = track.toByte() }
        out[127] = genre.toByte()
        return out
    }

    private fun copyFixed(dst: ByteArray, offset: Int, length: Int, text: String) {
        val enc = text.toByteArray(Charsets.ISO_8859_1)
        for (i in 0 until length) dst[offset + i] = if (i < enc.size) enc[i] else 0
    }

    /** A fabricated MP3 audio body (no real frame sync — we never decode audio). */
    private fun fakeAudioBody(bytes: Int): ByteArray = ByteArray(bytes) { (it and 0xFF).toByte() }

    /**
     * Assemble a head buffer + tail buffer reflecting how [Mp3Extractor.extract] would
     * pre-read them inside [Mp3Extractor.readHeadAndTail]. [headRegion] is the ID3v2
     * chunk (or empty); [audioPadding] is the simulated audio body; [tailRegion] is
     * the trailing APEv2 + optional ID3v1 footer. The returned `tail` is the last 64
     * KiB of the synthetic file (or the whole file if smaller).
     */
    private data class HeadTailFixture(
        val head: ByteArray,
        val tail: ByteArray,
        val tailFileOffset: Long = 0L,
        val full: ByteArray = ByteArray(0),
    )

    private fun assembleHeadTail(headRegion: ByteArray, audioPadding: ByteArray, tailRegion: ByteArray): HeadTailFixture {
        val full = ByteArrayOutputStream().apply {
            write(headRegion); write(audioPadding); write(tailRegion)
        }.toByteArray()
        val tailLen = minOf(full.size, 64 * 1024)
        val tail = full.copyOfRange(full.size - tailLen, full.size)
        val headLen = minOf(full.size, 1 * 1024 * 1024)
        val head = full.copyOfRange(0, headLen)
        val tailFileOffset = (full.size - tailLen).toLong()
        return HeadTailFixture(head, tail, tailFileOffset = tailFileOffset, full = full)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // T1–T8 cascade tests via decodeFromBuffers
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun t1_id3v2_present_tags_surface_from_id3v2() {
        val head = id3v2Head(listOf(
            id3v23Frame("TIT2", textBody("Mp3 Title v2")),
            id3v23Frame("TPE1", textBody("Mp3 Artist v2")),
            id3v23Frame("TALB", textBody("Mp3 Album v2")),
            id3v23Frame("TRCK", textBody("4/12")),
            id3v23Frame("TYER", textBody("1999")),
        ))
        val fx = assembleHeadTail(head, fakeAudioBody(2_000), ByteArray(0))
        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            stem = "stem-should-be-ignored",
            mimeType = "audio/mpeg",
            probeResult = null,
        )
        assertEquals("Mp3 Title v2", meta.title)
        assertEquals("Mp3 Artist v2", meta.artist)
        assertEquals("Mp3 Album v2", meta.album)
        assertEquals(1999, meta.year)
        assertEquals(4, meta.trackNumber)
        assertEquals("audio/mpeg", meta.mimeType)
        assertNull("bitDepth always null for lossy MP3", meta.bitDepth)
    }

    @Test
    fun t2_apev2_present_when_id3v2_absent_tags_surface_from_apev2_with_albumArtist() {
        val tail = apeFooterBlock(listOf(
            apeTextItem("Title", "APEv2 Title"),
            apeTextItem("Artist", "APEv2 Artist"),
            apeTextItem("Album", "APEv2 Album"),
            apeTextItem("Album Artist", "APEv2 AlbumArtist"),  // closes rev6 field-set claim
            apeTextItem("Track", "9/12"),
            apeTextItem("Disc", "2"),
            apeTextItem("Genre", "Indie"),
            apeTextItem("Year", "2010"),
        ))
        val fx = assembleHeadTail(ByteArray(0), fakeAudioBody(1_000), tail)
        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        assertEquals("APEv2 Title", meta.title)
        assertEquals("APEv2 Artist", meta.artist)
        assertEquals("APEv2 Album", meta.album)
        assertEquals("APEv2 AlbumArtist", meta.albumArtist)
        assertEquals(9, meta.trackNumber)
        assertEquals(2, meta.discNumber)
        assertEquals("Indie", meta.genre)
        assertEquals(2010, meta.year)
    }

    @Test
    fun t3_only_id3v1_present_tags_surface_with_track_on_v1_1() {
        val v1 = id3v1Footer(
            title = "v1 Title", artist = "v1 Artist", album = "v1 Album",
            year = "1989", comment = "cmt", track = 6, genre = 17, // Rock
        )
        val fx = assembleHeadTail(ByteArray(0), fakeAudioBody(1_000), v1)
        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        assertEquals("v1 Title", meta.title)
        assertEquals("v1 Artist", meta.artist)
        assertEquals("v1 Album", meta.album)
        assertEquals(1989, meta.year)
        assertEquals(6, meta.trackNumber)
        assertEquals("Rock", meta.genre)
    }

    @Test
    fun t4_tagless_mp3_blank_guard_returns_non_null_with_stem_and_unknowns() {
        val fx = assembleHeadTail(ByteArray(0), fakeAudioBody(4_096), ByteArray(0))
        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            stem = "My Song", mimeType = "audio/mpeg", probeResult = null,
        )
        assertNotNull("I3a: tagless MP3 returns non-null TrackMetadata", meta)
        // Phase 2 (Gilded Lineage): witness null on tagless; downstream sentinel synthesis.
        assertNull(meta.title)
        assertNull(meta.artist)
        assertNull(meta.album)
        assertNull(meta.year)
    }

    @Test
    fun t5_probe_thread_seam_tagless_mp3_with_probe_populates_sampleRate_and_durationMs() {
        val fx = assembleHeadTail(ByteArray(0), fakeAudioBody(2_000), ByteArray(0))
        val probe = FidelityProbeResult(
            sampleRateHz = 44_100,
            bitDepth = null,
            durationMs = 180_000L,
        )
        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            stem = "stem", mimeType = "audio/mpeg", probeResult = probe,
        )
        assertEquals(44_100, meta.sampleRate)
        assertEquals(180_000L, meta.durationMs)
        assertNull("bitDepth stays null for lossy MP3", meta.bitDepth)
    }

    @Test
    fun t6_id3v2_with_apic_only_and_no_text_falls_through_to_apev2() {
        // ID3v2 with APIC alone — !hasUsableTags() because no title/artist/album text.
        val image = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) // JPEG SOI
        val head = id3v2Head(listOf(
            id3v23Frame("APIC", apicBody("image/jpeg", pictureType = 3, description = "", image = image)),
        ))
        val tail = apeFooterBlock(listOf(
            apeTextItem("Title", "APEv2 wins"),
            apeTextItem("Artist", "Cascade Confirmed"),
            apeTextItem("Album", "Fallthrough Album"),
        ))
        val fx = assembleHeadTail(head, fakeAudioBody(500), tail)
        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        assertEquals("APEv2 wins", meta.title)
        assertEquals("Cascade Confirmed", meta.artist)
        assertEquals("Fallthrough Album", meta.album)
        // APIC plumbing: ID3v2 picture present and not unsync-tainted → ID3v2 wins APIC.
        assertNotNull("ID3v2 APIC wins when both ID3v2 and APEv2 supply", meta.apicOffset)
    }

    @Test
    fun t7_id3v2_and_apev2_both_present_id3v2_wins() {
        val head = id3v2Head(listOf(
            id3v23Frame("TIT2", textBody("ID3v2 Title")),
            id3v23Frame("TPE1", textBody("ID3v2 Artist")),
            id3v23Frame("TALB", textBody("ID3v2 Album")),
        ))
        val tail = apeFooterBlock(listOf(
            apeTextItem("Title", "APEv2 Title"),
            apeTextItem("Artist", "APEv2 Artist"),
            apeTextItem("Album", "APEv2 Album"),
        ))
        val fx = assembleHeadTail(head, fakeAudioBody(500), tail)
        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        assertEquals("ID3v2 Title", meta.title)
        assertEquals("ID3v2 Artist", meta.artist)
        assertEquals("ID3v2 Album", meta.album)
    }

    @Test
    fun t8_i3a_contract_extract_never_returns_null_across_cascade_paths() {
        // Sweep all four cascade outcomes; assert non-null. The decodeFromBuffers
        // signature is non-nullable so this is also a compile-time guarantee — but
        // explicit assertion documents intent.
        val cases = listOf(
            // ID3v2 only
            assembleHeadTail(id3v2Head(listOf(id3v23Frame("TIT2", textBody("a")))), fakeAudioBody(100), ByteArray(0)),
            // APEv2 only
            assembleHeadTail(ByteArray(0), fakeAudioBody(100), apeFooterBlock(listOf(apeTextItem("Title", "b")))),
            // ID3v1 only
            assembleHeadTail(ByteArray(0), fakeAudioBody(100), id3v1Footer(title = "c")),
            // Tagless
            assembleHeadTail(ByteArray(0), fakeAudioBody(100), ByteArray(0)),
            // null head + null tail — most degenerate case
            HeadTailFixture(head = ByteArray(0), tail = ByteArray(0)),
        )
        for ((idx, fx) in cases.withIndex()) {
            val meta = Mp3Extractor.decodeFromBuffers(
                head = fx.head, tail = fx.tail,
                stem = "case$idx", mimeType = "audio/mpeg", probeResult = null,
            )
            assertNotNull("I3a: case $idx must return non-null", meta)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // T11 — P0 closure: APEv2 cover-art apicOffset is absolute, not tail-relative.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun t11_mp3_with_apev2_only_cover_art_apicOffset_points_at_absolute_image_bytes() {
        // Synthesize an MP3 well over the 64 KiB tail window so tailFileOffset is
        // strictly positive. Pre-fix (tailFileOffset hard-coded to 0L) would emit a
        // tail-relative offset and this assertion would fail catastrophically.
        val image = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x00, 0x10, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
        )
        val tailRegion = apeFooterBlock(listOf(
            apeTextItem("Title", "Cover-Art Carrier"),
            apeTextItem("Artist", "Synth Engine"),
            apeTextItem("Album", "Absolute Offset Album"),
            apeBinaryItem("Cover Art (Front)", description = "front.jpg", image = image),
        ))
        // ≥ 128 KiB total so head and tail windows do not overlap.
        val audioPaddingBytes = 130 * 1024
        val fx = assembleHeadTail(
            headRegion = ByteArray(0),
            audioPadding = fakeAudioBody(audioPaddingBytes),
            tailRegion = tailRegion,
        )

        // Sanity: tail strictly past offset 0.
        assertTrue("synth file must exceed 64 KiB so tailFileOffset > 0", fx.tailFileOffset > 0)

        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            tailFileOffset = fx.tailFileOffset,
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )

        // The APEv2 path supplied the picture; offsetWithinChunk is absolute.
        val apicOffset = meta.apicOffset
        assertNotNull("APEv2-only cover art must surface as apicOffset", apicOffset)

        // Compute expected absolute offset by re-decoding the tail through ApeV2FrameDecoder
        // with the SAME tailFileOffset the extractor threads — the path under test must
        // match this contract exactly.
        @Suppress("DEPRECATION")  // Errant P2-a: legacy bulk decode retained for test fixtures.
        val recoveredApe = ApeV2FrameDecoder.decode(fx.tail, tailFileOffset = fx.tailFileOffset)
        val expectedAbsoluteOffset = recoveredApe?.picture?.offsetWithinChunk
        assertNotNull("ApeV2FrameDecoder must emit a picture for the synth fixture", expectedAbsoluteOffset)
        assertEquals(
            "Mp3Extractor must thread tailFileOffset into ApeV2FrameDecoder so apicOffset is absolute",
            expectedAbsoluteOffset, apicOffset,
        )

        // Round-trip: read 2 bytes at apicOffset from the synth file and assert JPEG magic.
        // Same defense pattern as G3's T4 + FLAC PICTURE closure.
        val offset = apicOffset!!.toInt()
        assertTrue("apicOffset within synth file bounds", offset >= 0 && offset + 2 <= fx.full.size)
        assertEquals(
            "byte at apicOffset must be JPEG SOI[0] = 0xFF",
            0xFF.toByte(), fx.full[offset],
        )
        assertEquals(
            "byte at apicOffset+1 must be JPEG SOI[1] = 0xD8",
            0xD8.toByte(), fx.full[offset + 1],
        )

        // And confirm apicOffset is NOT a small tail-relative number (the pre-fix bug).
        assertTrue(
            "apicOffset must reflect absolute file position, not tail-relative — got $apicOffset",
            apicOffset > TAIL_64K,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // T9 — I/O efficiency: withPfdInput is invoked exactly once per extract.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun t9_withPfdInput_invoked_exactly_once_per_extract() {
        // Structural source-text assertion: count the EXECUTABLE `withPfdInput(`
        // call sites inside Mp3Extractor.kt. Comments and string literals are stripped
        // first so KDoc prose mentioning `withPfdInput(` (e.g. the cursor-immunity
        // invariant on peekApeV2ForBpmAndKey) cannot inflate the count — only real
        // call sites survive. Mirrors the comment-stripping discipline of
        // ReleasedTrackTeardownSourceGrepTest.codeOnlySession().
        //
        // The standard `extract(Uri,...)` path MUST invoke withPfdInput at most once
        // per call so MP3 library scans pay one PFD-open per file — not three (ID3v2 /
        // APEv2 / ID3v1 would have cost three opens under a naive design).
        //
        // Rite of the Wider Witness C-I14 walker-path carve-out: the
        // `peekApeV2ForBpmAndKey` helper introduces a SECOND withPfdInput call site
        // used ONLY from `MediaAnnalist.extractTagsOnly` for the DJ-tagged MP3 cohort
        // (bpm/initialKey secondary-fill). Standard scan path is unchanged. The test
        // accordingly expects EXACTLY TWO call sites post-Wider-Witness: one in
        // `extract()` (standard scan) + one in `peekApeV2ForBpmAndKey` (walker carve-out).
        val source = codeOnlySource(readSourceFromDisk())
        val invocations = countOccurrences(source, "withPfdInput(")
        assertEquals(
            "Mp3Extractor.kt must contain exactly two executable `withPfdInput(` call sites " +
                "(extract() standard + peekApeV2ForBpmAndKey walker carve-out per " +
                "Rite of the Wider Witness C-I14). Found: $invocations",
            2, invocations,
        )

        // Defense-in-depth: the import line `withPfdInput` must remain present so
        // a future refactor cannot silently remove the call site without breaking
        // either this test OR the build (typed import resolution).
        assertTrue(
            "withPfdInput import must remain present",
            source.contains("import com.voxmachinaaudio.player.data.extractors.withPfdInput"),
        )
    }

    @Test
    fun head_only_decode_skips_apev2_and_id3v1_when_id3v2_usable() {
        // Sub-test of T1 — when ID3v2 has usable text tags, neither APEv2 nor ID3v1
        // is consulted. Build a tail with conflicting APEv2 + ID3v1; ID3v2 must win.
        val head = id3v2Head(listOf(id3v23Frame("TIT2", textBody("ID3v2 wins"))))
        val tail = ByteArrayOutputStream().apply {
            write(apeFooterBlock(listOf(apeTextItem("Title", "APEv2 should be ignored"))))
            write(id3v1Footer(title = "ID3v1 should be ignored"))
        }.toByteArray()
        val fx = assembleHeadTail(head, fakeAudioBody(500), tail)
        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            stem = "stem", mimeType = "audio/mpeg", probeResult = null,
        )
        assertEquals("ID3v2 wins", meta.title)
        assertFalse("APEv2 must not surface", meta.title!!.contains("APEv2"))
        assertFalse("ID3v1 must not surface", meta.title!!.contains("ID3v1"))
    }

    @Test
    fun apev2_consulted_when_id3v2_absent_and_id3v1_present_apev2_wins() {
        // Cascade order proof: APEv2 precedes ID3v1.
        val tail = ByteArrayOutputStream().apply {
            write(apeFooterBlock(listOf(apeTextItem("Title", "APEv2 wins over ID3v1"))))
            write(id3v1Footer(title = "v1 loser"))
        }.toByteArray()
        val fx = assembleHeadTail(ByteArray(0), fakeAudioBody(500), tail)
        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            stem = "stem", mimeType = "audio/mpeg", probeResult = null,
        )
        assertEquals("APEv2 wins over ID3v1", meta.title)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Helpers for T9 source-text assertion
    // ─────────────────────────────────────────────────────────────────────────

    private fun readSourceFromDisk(): String {
        val candidates = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/audio/mp3/Mp3Extractor.kt",
            "src/main/java/com/voxmachinaaudio/player/audio/mp3/Mp3Extractor.kt",
        )
        for (rel in candidates) {
            val f = java.io.File(rel)
            if (f.exists()) return f.readText()
        }
        throw IllegalStateException("Mp3Extractor.kt not found for structural T9 assertion")
    }

    /**
     * Strip block/KDoc comments (`/* … */`), line comments (`// …`), and double-quoted
     * string literals from [source] so that only executable Kotlin tokens remain.
     * Mirrors the discipline of [ReleasedTrackTeardownSourceGrepTest.codeOnlySession]:
     * KDoc prose that mentions a function name cannot be mistaken for a call site.
     */
    private fun codeOnlySource(source: String): String {
        // 1. Remove block/KDoc comments.
        val noBlock = source.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        // 2. Remove line comments.
        val noLineComments = noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
        // 3. Blank double-quoted string literals.
        return noLineComments.replace(Regex(""""(\\.|[^"\\])*""""), "\"\"")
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

    // ─────────────────────────────────────────────────────────────────────────
    // Six Closures HC-5 + HC-6 — picture-cascade tests
    // ─────────────────────────────────────────────────────────────────────────

    private fun jpegBytes(): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        0x00, 0x10,
        'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
    )

    /**
     * G3-T4 — MP3 with **tainted ID3v2 APIC** (unsync) + **clean APEv2 cover** emits
     * the APEv2 cover. Pre-fix the merger received only one witness and the tainted
     * ID3v2 suppressed all art. The cascade now picks the clean APEv2 picture.
     *
     * Tainting is structurally achieved by setting the ID3v2 tag-level unsync header
     * flag (top bit of byte 5 in the ID3v2 tag header). The decoder surfaces
     * `tagLevelUnsyncApplied=true` on the resulting [com.voxmachinaaudio.player.data.Id3v2Tags].
     */
    @Test
    fun `G3-T4 taintedId3v2PicSubmittedWithCleanApev2 emitsApev2Cover`() {
        val image = jpegBytes()
        // ID3v2 head with APIC + unsync flag set in the tag header.
        val frames = listOf(
            id3v23Frame("APIC", apicBody("image/jpeg", pictureType = 3, description = "", image = image)),
        )
        val body = ByteArrayOutputStream()
        frames.forEach { body.write(it) }
        val bodyBytes = body.toByteArray()
        val head = ByteArrayOutputStream().apply {
            write("ID3".toByteArray(Charsets.ISO_8859_1))
            write(byteArrayOf(3, 0))                   // version 2.3
            write(0x80)                                 // flags = unsync (taints picture)
            write(synchsafe4(bodyBytes.size))
            write(bodyBytes)
        }.toByteArray()

        val apeImage = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02)
        val tail = apeFooterBlock(listOf(
            apeBinaryItem("Cover Art (Front)", description = "ape.jpg", image = apeImage),
        ))
        val fx = assembleHeadTail(head, fakeAudioBody(100), tail)

        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            tailFileOffset = fx.tailFileOffset,
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        assertNotNull(
            "tainted ID3v2 APIC + clean APEv2 cover → APIC must come from APEv2",
            meta.apicOffset,
        )
        // The APEv2 offset is in the tail region — strictly past the head + audio body.
        assertTrue(
            "apicOffset must be in the tail region (APEv2-derived), not the head",
            (meta.apicOffset ?: 0L) >= fx.tailFileOffset,
        )
    }

    /**
     * G3-T5 — APEv2 cover survives unusable APEv2 text (HC-5 hoist). Pre-fix the
     * picture extraction sat inside `if (ape.hasUsableTags())`; an MP3 with APEv2
     * cover but no APEv2 text (and ID3v1 text wins) emitted null APIC.
     */
    @Test
    fun `G3-T5 apev2CoverSurvivesUnusableApev2Text`() {
        val apeImage = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xAA.toByte(), 0xBB.toByte())
        // APEv2 footer with ONLY the picture item — no title/artist/album → unusable.
        val apeBlock = apeFooterBlock(listOf(
            apeBinaryItem("Cover Art (Front)", description = "ape.jpg", image = apeImage),
        ))
        // ID3v1 footer to supply text (so the chosen overlay flows through to ID3v1).
        val id3v1 = id3v1Footer(title = "ID3v1 Title", artist = "ID3v1 Artist", album = "ID3v1 Album")
        // Order in the file: audio → APEv2 → ID3v1 (ID3v1 must be the trailing 128 bytes).
        val tail = ByteArrayOutputStream().apply {
            write(apeBlock); write(id3v1)
        }.toByteArray()
        val fx = assembleHeadTail(ByteArray(0), fakeAudioBody(100), tail)

        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            tailFileOffset = fx.tailFileOffset,
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        assertNotNull(
            "HC-5: APEv2 cover MUST survive even when APEv2 text is unusable",
            meta.apicOffset,
        )
        // Text comes from ID3v1, picture from APEv2 — orthogonal axes both honored.
        assertEquals("ID3v1 Title", meta.title)
    }

    /**
     * G3-T6 — clean ID3v2 APIC + clean APEv2 cover — precedence preserved
     * (ID3v2 wins). Pins that the cascade order is ID3v2 first, APEv2 second.
     */
    @Test
    fun `G3-T6 cleanId3v2PicWinsOverCleanApev2`() {
        val id3Image = jpegBytes()
        val head = id3v2Head(listOf(
            id3v23Frame("TIT2", textBody("ID3v2 Title")),
            id3v23Frame("APIC", apicBody("image/jpeg", pictureType = 3, description = "", image = id3Image)),
        ))
        val apeImage = byteArrayOf(0x55, 0x55, 0x55, 0x55)
        val tail = apeFooterBlock(listOf(
            apeTextItem("Title", "APEv2 Title"),
            apeBinaryItem("Cover Art (Front)", description = "ape.jpg", image = apeImage),
        ))
        val fx = assembleHeadTail(head, fakeAudioBody(100), tail)

        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            tailFileOffset = fx.tailFileOffset,
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        // ID3v2 is at file offset 0; APEv2 picture is past head + audio. Compare against
        // the ID3v2 chunk size — `fx.tailFileOffset` collapses to 0 when the synthetic
        // file is ≤ 64 KiB (tail-window covers the whole file), so an "apicOffset < tailFileOffset"
        // check is unsatisfiable for this fixture size and does not reflect doctrine.
        assertNotNull(meta.apicOffset)
        assertTrue(
            "ID3v2 APIC wins over APEv2 — apicOffset must land inside the ID3v2 chunk",
            (meta.apicOffset ?: Long.MAX_VALUE) < head.size.toLong(),
        )
    }

    /**
     * G3-T7 — no picture in either tag emits null APIC (no regression on the
     * empty-cascade case).
     */
    @Test
    fun `G3-T7 noPictureInEitherTag emitsNullApic`() {
        val head = id3v2Head(listOf(
            id3v23Frame("TIT2", textBody("Title-only")),
        ))
        val tail = apeFooterBlock(listOf(
            apeTextItem("Title", "Also Title-only"),
        ))
        val fx = assembleHeadTail(head, fakeAudioBody(100), tail)
        val meta = Mp3Extractor.decodeFromBuffers(
            head = fx.head, tail = fx.tail,
            tailFileOffset = fx.tailFileOffset,
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        assertNull(meta.apicOffset)
        assertNull(meta.apicSize)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Gate 2 Veritas cure round, Logis [P0] — back-frame unsync taint asymmetry.
    // perFrameUnsyncOnApic is front-scoped only; perFrameUnsyncOnBackApic gates the
    // back offset independently. These tests build a real ID3v2.4 head (per-frame
    // flags require v2.4) and drive it through decodeFromBuffers end-to-end.
    // ─────────────────────────────────────────────────────────────────────────

    private fun synchsafe4v24(n: Int): ByteArray = synchsafe4(n)

    /** Build an ID3v2.4 frame with an explicit flagsB2 (frame-status/format flags byte 2). */
    private fun id3v24Frame(id: String, body: ByteArray, flagsB2: Byte = 0): ByteArray {
        require(id.length == 4)
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(synchsafe4v24(body.size))
        out.write(byteArrayOf(0, flagsB2))
        out.write(body)
        return out.toByteArray()
    }

    /** Build an ID3v2.4 head chunk (major version 4) with the given frames. */
    private fun id3v24Head(frames: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream()
        frames.forEach { body.write(it) }
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(4, 0))                  // major=4, minor=0
        out.write(0)                                  // flags — no tag-level unsync
        out.write(synchsafe4v24(bodyBytes.size))
        out.write(bodyBytes)
        return out.toByteArray()
    }

    /** Apply ID3v2 unsynchronization stuffing (0xFF followed by >=0xE0 or 0x00 gets 0x00 stuffed). */
    private fun applyUnsync(data: ByteArray): ByteArray {
        val out = mutableListOf<Byte>()
        for (i in data.indices) {
            val b = data[i]
            out.add(b)
            if (b == 0xFF.toByte()) {
                val next = if (i + 1 < data.size) (data[i + 1].toInt() and 0xFF) else 0
                if (next >= 0xE0 || next == 0x00) out.add(0x00.toByte())
            }
        }
        return out.toByteArray()
    }

    private val fakeJpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

    @Test
    fun `gate 2 veritas cure — clean front, per-frame-unsync'd back — apicOffset survives, apicOffsetBack null`() {
        val frontBody = apicBody("image/jpeg", pictureType = 3, description = "", image = fakeJpegBytes)
        val rawBackBody = apicBody("image/jpeg", pictureType = 4, description = "", image = fakeJpegBytes)
        val unsyncedBackBody = applyUnsync(rawBackBody)

        val head = id3v24Head(
            listOf(
                id3v24Frame("APIC", frontBody, flagsB2 = 0x00),
                id3v24Frame("APIC", unsyncedBackBody, flagsB2 = 0x02), // per-frame unsync on BACK only
            ),
        )
        val meta = Mp3Extractor.decodeFromBuffers(
            head = head, tail = null, tailFileOffset = 0L,
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )

        assertNotNull("front offset must survive — front frame itself carries no per-frame unsync", meta.apicOffset)
        assertNull(
            "back offset must be null — perFrameUnsyncOnBackApic taints ONLY the back slot, " +
                "and must not be conflated with the front-scoped perFrameUnsyncOnApic",
            meta.apicOffsetBack,
        )
        assertNull(meta.apicSizeBack)
        assertTrue("back presence is still recorded even though the offset is taint-suppressed", meta.apicBackPresent)
    }

    @Test
    fun `gate 2 veritas cure — per-frame-unsync'd front, clean back — apicOffsetBack survives, apicOffset null`() {
        val rawFrontBody = apicBody("image/jpeg", pictureType = 3, description = "", image = fakeJpegBytes)
        val unsyncedFrontBody = applyUnsync(rawFrontBody)
        val backBody = apicBody("image/jpeg", pictureType = 4, description = "", image = fakeJpegBytes)

        val head = id3v24Head(
            listOf(
                id3v24Frame("APIC", unsyncedFrontBody, flagsB2 = 0x02), // per-frame unsync on FRONT only
                id3v24Frame("APIC", backBody, flagsB2 = 0x00),
            ),
        )
        val meta = Mp3Extractor.decodeFromBuffers(
            head = head, tail = null, tailFileOffset = 0L,
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )

        assertNull(
            "front offset must be null — the front frame's OWN per-frame unsync taints it",
            meta.apicOffset,
        )
        assertNotNull(
            "back offset must survive — the back frame itself carries no per-frame unsync, " +
                "and must not be conflated with the front's tainted perFrameUnsyncOnApic",
            meta.apicOffsetBack,
        )
        assertNotNull(meta.apicSizeBack)
    }
}
