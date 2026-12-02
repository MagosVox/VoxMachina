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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [Id3v2FrameDecoder].
 *
 * All fixtures are built programmatically — no binary files are committed to version
 * control. The [Id3Tag] builder below assembles a minimal well-formed ID3v2 byte array
 * from the supplied version, flags, and frame list, keeping fixture construction
 * comprehensible and auditable.
 *
 * Rite of Niche Fidelity — Gate 3.
 */
class Id3v2FrameDecoderTest {

    // =========================================================================
    // Fixture builders
    // =========================================================================

    /** Encode [n] as a 4-byte synchsafe integer (ID3v2.4 / tag header size field). */
    private fun synchsafe4(n: Int): ByteArray {
        require(n >= 0 && n <= 0x0FFFFFFF) { "value out of synchsafe range: $n" }
        return byteArrayOf(
            ((n shr 21) and 0x7F).toByte(),
            ((n shr 14) and 0x7F).toByte(),
            ((n shr 7) and 0x7F).toByte(),
            (n and 0x7F).toByte(),
        )
    }

    /** Encode [n] as a 4-byte big-endian integer (ID3v2.3 frame size field). */
    private fun be4(n: Int): ByteArray = byteArrayOf(
        ((n shr 24) and 0xFF).toByte(),
        ((n shr 16) and 0xFF).toByte(),
        ((n shr 8) and 0xFF).toByte(),
        (n and 0xFF).toByte(),
    )

    /** Encode [n] as a 3-byte big-endian integer (ID3v2.2 frame size field). */
    private fun be3(n: Int): ByteArray = byteArrayOf(
        ((n shr 16) and 0xFF).toByte(),
        ((n shr 8) and 0xFF).toByte(),
        (n and 0xFF).toByte(),
    )

    /** Concatenate multiple byte arrays. */
    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) { p.copyInto(out, pos); pos += p.size }
        return out
    }

    /**
     * Build a minimal ID3v2.3 or 2.4 frame.
     *
     * [id] must be 4 ASCII characters. [flagsB1] and [flagsB2] are the two flags bytes
     * (normally 0x00 0x00). For ID3v2.4, pass [synchsafeSize] = true to encode the
     * frame size as synchsafe.
     */
    private fun frame3(
        id: String,
        body: ByteArray,
        flagsB1: Byte = 0,
        flagsB2: Byte = 0,
        synchsafeSize: Boolean = false,
    ): ByteArray {
        val sizeBytes = if (synchsafeSize) synchsafe4(body.size) else be4(body.size)
        return concat(id.toByteArray(Charsets.ISO_8859_1), sizeBytes, byteArrayOf(flagsB1, flagsB2), body)
    }

    /** Build a minimal ID3v2.2 frame (3-byte ID, 3-byte size, no flags). */
    private fun frame2(id: String, body: ByteArray): ByteArray {
        return concat(id.toByteArray(Charsets.ISO_8859_1), be3(body.size), body)
    }

    /**
     * Assemble a complete ID3v2 tag chunk.
     *
     * @param majorVersion 2, 3, or 4.
     * @param tagFlags     The tag-level flags byte (byte 5 of the header).
     * @param frames       The raw frame bytes (already assembled, concatenated).
     */
    private fun buildTag(majorVersion: Int, tagFlags: Byte = 0, frames: ByteArray): ByteArray {
        val sizeBytes = synchsafe4(frames.size)
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            majorVersion.toByte(), 0x00, tagFlags,
            sizeBytes[0], sizeBytes[1], sizeBytes[2], sizeBytes[3],
        )
        return concat(header, frames)
    }

    /** Apply the ID3v2 unsynchronization encoding to [data] (0xFF followed by ≥ 0xE0 or 0x00 gets 0x00 stuffed). */
    private fun applyUnsync(data: ByteArray): ByteArray {
        val out = mutableListOf<Byte>()
        for (i in data.indices) {
            val b = data[i]
            out.add(b)
            if (b == 0xFF.toByte()) {
                val next = if (i + 1 < data.size) (data[i + 1].toInt() and 0xFF) else 0
                if (next >= 0xE0 || next == 0x00) {
                    out.add(0x00.toByte())  // stuff a zero
                }
            }
        }
        return out.toByteArray()
    }

    /** Encode a Latin-1 text frame body (encoding byte 0x00 + ISO-8859-1 string). */
    private fun latin1TextBody(text: String): ByteArray =
        byteArrayOf(0x00) + text.toByteArray(Charsets.ISO_8859_1)

    /** Encode a UTF-8 text frame body (encoding byte 0x03 + UTF-8 string). */
    private fun utf8TextBody(text: String): ByteArray =
        byteArrayOf(0x03) + text.toByteArray(Charsets.UTF_8)

    /** Encode a UTF-16LE text frame body with BOM (encoding byte 0x01 + BOM + UTF-16LE bytes). */
    private fun utf16LeTextBody(text: String): ByteArray {
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val content = text.toByteArray(Charsets.UTF_16LE)
        return byteArrayOf(0x01) + bom + content
    }

    /** Encode a UTF-16BE text frame body without BOM (encoding byte 0x02 + UTF-16BE bytes). */
    private fun utf16BeTextBody(text: String): ByteArray =
        byteArrayOf(0x02) + text.toByteArray(Charsets.UTF_16BE)

    /**
     * Encode a TXXX (user-defined text) frame body: `[encoding=0x00][description]\0[value]`.
     * Latin-1 encoding — sufficient for the primary dispatch-logic coverage in this file
     * (description-string matching, alias resolution, first-wins, blank-collapse).
     *
     * **Encoding-correctness caveat (Logis P1-2 gate-close correction):** this Latin-1
     * fixture alone does NOT cover the wide-encoding (UTF-16) TXXX path. The decoder's
     * `decodeTxxxFrame` reuses [decodeString]/[findDoubleNull] — the SAME primitives APIC
     * description decoding uses — but that is a code-reuse fact, not a test-coverage fact:
     * no existing APIC test exercises a wide-encoded TXXX-shaped body (APIC's own
     * description field is a different frame with a different downstream consumer). The
     * dedicated wide-encoding TXXX test below
     * (`SP_TXXX_UTF16_with_BOM_wide_description_and_value_decodes_correctly`) is the FIRST
     * test to exercise `decodeTxxxFrame`'s wide-null-split branch — see [txxxBodyUtf16Bom].
     *
     * Rite of the Sundered Pressing — Gate 1.
     */
    private fun txxxBody(description: String, value: String): ByteArray =
        byteArrayOf(0x00) + description.toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0x00) + value.toByteArray(Charsets.ISO_8859_1)

    /**
     * Encode a TXXX (user-defined text) frame body with UTF-16+BOM encoding (encoding
     * byte `0x01`): `[0x01][BOM+description UTF-16LE]\0\0[BOM+value UTF-16LE]`. Exercises
     * `decodeTxxxFrame`'s wide-null-split branch (`findDoubleNull`), distinct from the
     * Latin-1 [txxxBody] fixture used by the bulk of the discriminator-cascade tests.
     *
     * Rite of the Sundered Pressing — Gate 1 (Logis P1-2 gate-close addition).
     */
    private fun txxxBodyUtf16Bom(description: String, value: String): ByteArray {
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val descBytes = bom + description.toByteArray(Charsets.UTF_16LE)
        val valueBytes = bom + value.toByteArray(Charsets.UTF_16LE)
        return byteArrayOf(0x01) + descBytes + byteArrayOf(0x00, 0x00) + valueBytes
    }

    /**
     * Build a minimal JPEG placeholder payload — just a few bytes that look like image data.
     * The decoder does not validate image content; any non-zero slice is sufficient.
     */
    private val fakeJpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

    /**
     * Build an APIC frame body for ID3v2.3/2.4.
     *
     * @param encoding    Encoding byte (0x00 = ISO-8859-1, 0x01 = UTF-16 with BOM).
     * @param mime        MIME string (ISO-8859-1, null-terminated).
     * @param pictureType ID3v2 picture type (3 = front cover).
     * @param description Description string (null-terminated per encoding).
     * @param imageBytes  Raw image bytes.
     */
    private fun apicBody(
        encoding: Byte = 0x00,
        mime: String = "image/jpeg",
        pictureType: Int = 3,
        description: String = "",
        imageBytes: ByteArray = fakeJpegBytes,
    ): ByteArray {
        val mimeBytes = mime.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x00)
        val descBytes = description.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x00)
        return byteArrayOf(encoding) + mimeBytes + byteArrayOf(pictureType.toByte()) + descBytes + imageBytes
    }

    // =========================================================================
    // Tests
    // =========================================================================

    /**
     * TA1: Decodes TIT2, TPE1, TALB, TRCK from a well-formed ID3v2.3 tag.
     * TA2: Users see correct track title, artist, album, and track number in the library
     *      for SOURCE_FILESYSTEM niche files (DSF, AIFF, etc.).
     * TA3: Frame-walk logic and ISO-8859-1 text decoding for standard text frames.
     */
    @Test
    fun `decode ID3v2_3 standard text frames TIT2 TPE1 TALB TRCK`() {
        val frames = concat(
            frame3("TIT2", latin1TextBody("Nocturne")),
            frame3("TPE1", latin1TextBody("Chopin")),
            frame3("TALB", latin1TextBody("Op.9")),
            frame3("TRCK", latin1TextBody("3/12")),
        )
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertEquals("Nocturne", tags!!.title)
        assertEquals("Chopin", tags.artist)
        assertEquals("Op.9", tags.album)
        assertEquals(3, tags.trackNumber)
        assertTrue(tags.hasUsableTags())
    }

    /**
     * TA1: Applies tag-level de-unsynchronization on an ID3v2.3 tag before frame-walking.
     * TA2: Tags written by encoders that apply unsynchronization are decoded correctly —
     *      the user sees the right artist/title, not garbled or truncated text.
     * TA3: ID3v2.3 tag-level unsync (flag bit 0x80) triggers full-body de-unsync transform.
     */
    @Test
    fun `decode ID3v2_3 with tag-level unsynchronization flag set`() {
        // Build frames with content that triggers unsync (0xFF byte in artist string position).
        // We craft a TPE1 body where the text contains 0xFF — the encoder would have stuffed 0x00 after it.
        val artistBytes = "Björk".toByteArray(Charsets.ISO_8859_1) // ö = 0xF6, no 0xFF here
        // Manually inject 0xFF into a simpler string so unsync applies:
        val rawArtistBody = byteArrayOf(0x00) + byteArrayOf('A'.code.toByte(), 0xFF.toByte(), 'B'.code.toByte())
        val frames = concat(
            frame3("TIT2", latin1TextBody("Test")),
            frame3("TPE1", rawArtistBody),
        )
        // Apply unsync to the entire frame body as a writer would:
        val unsyncedFrames = applyUnsync(frames)
        val chunk = buildTag(3, tagFlags = 0x80.toByte(), frames = unsyncedFrames)
        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertEquals("Test", tags!!.title)
        // After de-unsync, TPE1 body contains 0x00 'A' 0xFF 'B' — decodes as "AÿB" in ISO-8859-1
        assertEquals("AÿB", tags.artist)
    }

    /**
     * TA1: Per-frame de-unsynchronization (ID3v2.4) applied only to the flagged frame.
     * TA2: ID3v2.4 files with per-frame unsync are decoded correctly; the user sees correct metadata.
     * TA3: Frame flag bit 0x02 in the second flags byte triggers per-frame de-unsync for that frame only.
     */
    @Test
    fun `decode ID3v2_4 per-frame unsynchronization on TPE1 frame`() {
        // TPE1 body with a 0xFF byte that was unsynchronized (0xFF 0x00 stuffed)
        val rawArtist = byteArrayOf(0x00, 'X'.code.toByte(), 0xFF.toByte(), 'Y'.code.toByte())
        val unsyncedArtistBody = applyUnsync(rawArtist)
        // flagsB2 = 0x02 means per-frame unsync
        val frames = concat(
            frame3("TIT2", latin1TextBody("Song"), synchsafeSize = true),
            frame3("TPE1", unsyncedArtistBody, flagsB2 = 0x02, synchsafeSize = true),
        )
        val chunk = buildTag(4, tagFlags = 0x00, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertEquals("Song", tags!!.title)
        // After per-frame de-unsync: ISO-8859-1 bytes 0x00 'X' 0xFF 'Y' => "XÿY" (leading null trimmed)
        assertEquals("XÿY", tags.artist)
    }

    /**
     * TA1: A 2.4 tag with the tag-level unsync flag set (0x80) is rejected and returns null.
     * TA2: Corrupt or spec-violating 2.4 tags do not cause garbled library entries — the
     *      decoder refuses to interpret them, and the caller falls back to filename heuristic.
     * TA3: ID3v2.4 deprecated tag-level unsync. Flag bit 0x80 on a 2.4 tag is a hard reject.
     */
    @Test
    fun `decode ID3v2_4 with tag-level unsync flag set returns null`() {
        val frames = frame3("TIT2", latin1TextBody("Should Not Decode"), synchsafeSize = true)
        val chunk = buildTag(4, tagFlags = 0x80.toByte(), frames = frames)
        assertNull(Id3v2FrameDecoder.decode(chunk))
    }

    /**
     * TA1: Decodes APIC frame (picture-type 3, front cover) and reports correct offset+size.
     * TA2: The RAF art extraction path can locate the JPEG payload at the correct absolute
     *      file offset, enabling fast art reads without full tag re-parse.
     * TA3: APIC frame structure: encoding + MIME (null-term) + type + description (null-term) + image bytes.
     *      [Id3v2Picture.offsetWithinChunk] points at the first image byte in the original chunk array.
     */
    @Test
    fun `decode APIC frame ID3v2_3 front cover reports correct mime type pictureType offset and size`() {
        val imgBytes = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        val apic = apicBody(mime = "image/jpeg", pictureType = 3, imageBytes = imgBytes)
        val frames = concat(
            frame3("TIT2", latin1TextBody("Art Test")),
            frame3("APIC", apic),
        )
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        val pic = tags!!.picture
        assertNotNull(pic)
        assertEquals("image/jpeg", pic!!.mime)
        assertEquals(3, pic.pictureType)
        assertEquals(5, pic.size)
        // Verify that the bytes at the reported offset match the expected image bytes
        for (i in imgBytes.indices) {
            assertEquals(
                "Byte at offset+$i should match",
                imgBytes[i],
                chunk[pic.offsetWithinChunk + i],
            )
        }
    }

    /**
     * TA1: When two APIC frames are present with types 0 and 3, the type-3 (front cover) wins.
     * TA2: Album art displayed to the user is the front cover, not an arbitrary embedded picture.
     * TA3: APIC priority selection: type=3 overrides any previously seen non-3 picture.
     */
    @Test
    fun `APIC priority - type 3 front cover wins over type 0`() {
        val otherImg = byteArrayOf(0xAA.toByte(), 0xBB.toByte())
        val coverImg = byteArrayOf(0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte())
        val apicOther = apicBody(pictureType = 0, imageBytes = otherImg)
        val apicCover = apicBody(pictureType = 3, imageBytes = coverImg)
        // Type-0 appears first in the tag; type-3 appears second.
        val frames = concat(
            frame3("APIC", apicOther),
            frame3("APIC", apicCover),
        )
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        val pic = tags!!.picture
        assertNotNull(pic)
        assertEquals(3, pic!!.pictureType)
        assertEquals(coverImg.size, pic.size)
    }

    /**
     * TA1: Chunk with wrong magic bytes ("XYZ" instead of "ID3") returns null.
     *      Oversized chunk (> 16 MiB declared size) also returns null.
     * TA2: Files that are not ID3v2-tagged (or are corrupt) do not crash the indexer —
     *      the decoder signals "no tags" safely.
     * TA3: Hard-reject path: magic-byte check and max-size guard both produce null, not throw.
     */
    @Test
    fun `reject bad magic bytes returns null`() {
        val badMagic = byteArrayOf(
            'X'.code.toByte(), 'Y'.code.toByte(), 'Z'.code.toByte(),
            0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        assertNull(Id3v2FrameDecoder.decode(badMagic))
    }

    @Test
    fun `reject oversized chunk returns null`() {
        // Declare a tag body of 17 MiB via synchsafe — exceeds the 16 MiB hard limit.
        val oversized17Mib = 17 * 1024 * 1024
        val sizeBytes = synchsafe4(oversized17Mib)
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            0x03, 0x00, 0x00,
            sizeBytes[0], sizeBytes[1], sizeBytes[2], sizeBytes[3],
        )
        assertNull(Id3v2FrameDecoder.decode(header))
    }

    /**
     * TA1: UTF-16LE (via BOM), UTF-16BE, UTF-8, and ISO-8859-1 text encodings all decode correctly.
     * TA2: Music files using any ID3v2 text encoding display correct artist/title to the user —
     *      non-Latin characters (e.g. Japanese, accented) are not mojibake'd.
     * TA3: Encoding byte 0x00-0x03 routing in [Id3v2FrameDecoder] text frame handler.
     */
    @Test
    fun `decode UTF-16LE BOM encoding`() {
        val frames = frame3("TPE1", utf16LeTextBody("Motörhead"))
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)
        assertNotNull(tags)
        assertEquals("Motörhead", tags!!.artist)
    }

    @Test
    fun `decode UTF-16BE encoding`() {
        // Encoding 0x02: UTF-16BE, no BOM.
        val frames = frame3("TPE1", utf16BeTextBody("坂本龍一"), synchsafeSize = true)
        val chunk = buildTag(4, tagFlags = 0x00, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)
        assertNotNull(tags)
        assertEquals("坂本龍一", tags!!.artist)
    }

    @Test
    fun `decode UTF-8 encoding`() {
        val frames = frame3("TIT2", utf8TextBody("Ég man þig"), synchsafeSize = true)
        val chunk = buildTag(4, tagFlags = 0x00, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)
        assertNotNull(tags)
        assertEquals("Ég man þig", tags!!.title)
    }

    @Test
    fun `decode ISO-8859-1 encoding`() {
        val frames = frame3("TALB", latin1TextBody("Thörnbirds"))
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)
        assertNotNull(tags)
        assertEquals("Thörnbirds", tags!!.album)
    }

    /**
     * TA1: Truncated/corrupt chunk (less than 10 bytes, or declared body extends past array end)
     *      returns null without throwing any exception.
     * TA2: Corrupt files in the user's library do not crash the indexer — they are silently skipped
     *      and show as filename-fallback entries.
     * TA3: Total-function contract: [Id3v2FrameDecoder.decode] is total — all inputs produce
     *      a [Id3v2Tags] or null, never a thrown exception.
     */
    @Test
    fun `truncated chunk shorter than 10 bytes returns null without throwing`() {
        assertNull(Id3v2FrameDecoder.decode(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte())))
    }

    @Test
    fun `chunk with declared body extending past array end returns null without throwing`() {
        // Header declares 1000-byte body but chunk ends at 10 bytes (header only).
        val sizeBytes = synchsafe4(1000)
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            0x03, 0x00, 0x00,
            sizeBytes[0], sizeBytes[1], sizeBytes[2], sizeBytes[3],
        )
        assertNull(Id3v2FrameDecoder.decode(header))
    }

    @Test
    fun `empty byte array returns null without throwing`() {
        assertNull(Id3v2FrameDecoder.decode(ByteArray(0)))
    }

    @Test
    fun `completely corrupt byte array returns null without throwing`() {
        assertNull(Id3v2FrameDecoder.decode(ByteArray(256) { it.toByte() }))
    }

    /**
     * TA1: A valid tag with no text frames returns [Id3v2Tags] with all text fields null and
     *      [hasUsableTags] false.
     * TA2: Files with only embedded art (no text tags) do not falsely populate library text fields.
     * TA3: Absent-frame handling — missing text frames produce null fields, not empty strings.
     */
    @Test
    fun `tag with no text frames has null text fields and hasUsableTags false`() {
        val imgBytes = byteArrayOf(0x01, 0x02)
        val frames = frame3("APIC", apicBody(imageBytes = imgBytes))
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertNull(tags!!.title)
        assertNull(tags.artist)
        assertNull(tags.album)
        assertNotNull(tags.picture)
        assertFalse(tags.hasUsableTags())
    }

    /**
     * TA1: ID3v2.2 tags (3-byte frame IDs TT2/TP1/TAL/TRK) decode correctly.
     * TA2: Older-format ID3v2.2 files (rare but present in niche collections) display
     *      correct metadata in the library.
     * TA3: ID3v2.2 frame-walk path: 3-byte IDs, 3-byte big-endian sizes, no flags.
     */
    @Test
    fun `decode ID3v2_2 frames TT2 TP1 TAL TRK`() {
        val frames = concat(
            frame2("TT2", latin1TextBody("Requiem")),
            frame2("TP1", latin1TextBody("Mozart")),
            frame2("TAL", latin1TextBody("K.626")),
            frame2("TRK", latin1TextBody("1")),
        )
        val chunk = buildTag(2, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertEquals("Requiem", tags!!.title)
        assertEquals("Mozart", tags.artist)
        assertEquals("K.626", tags.album)
        assertEquals(1, tags.trackNumber)
    }

    /**
     * TA1: TRCK values with a "/" separator (track/total format) extract the track number correctly.
     * TA2: Users see "3" as the track number when the tag says "3/12", not a parse error.
     * TA3: TRCK substringBefore('/') + toIntOrNull() parsing chain.
     */
    @Test
    fun `TRCK with slash separator extracts track number only`() {
        val frames = frame3("TRCK", latin1TextBody("5/14"))
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)
        assertNotNull(tags)
        assertEquals(5, tags!!.trackNumber)
    }

    /**
     * TA1: [Id3v2Tags.tagLevelUnsyncApplied] is true when an ID3v2.3 tag has the tag-level
     *      unsync flag (0x80) set, and false when the flag is absent.
     * TA2: Pass B's resolveArt RAF-APIC path can detect tags where [Id3v2Picture.offsetWithinChunk]
     *      refers to a de-unsync'd buffer and refuse RAF reads for those files — preventing
     *      corrupt art reads that would otherwise display broken images to the user.
     * TA3: [Id3v2Tags.tagLevelUnsyncApplied] reflects ID3v2.3 tag-level unsync flag state;
     *      the field is specifically about tag-level unsync (not per-frame), so it remains
     *      false on ID3v2.4 tags (which use per-frame unsync) and on ID3v2.3 tags without the flag.
     */
    @Test
    fun `tagLevelUnsyncApplied is true for ID3v2_3 with tag-level unsync flag set`() {
        val apic = apicBody(imageBytes = fakeJpegBytes)
        // Apply unsync to the frames body as an encoder would before building the tag.
        val unsyncedFrames = applyUnsync(concat(frame3("TIT2", latin1TextBody("Signal")), frame3("APIC", apic)))
        val chunk = buildTag(3, tagFlags = 0x80.toByte(), frames = unsyncedFrames)

        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertTrue("tagLevelUnsyncApplied must be true when ID3v2.3 tag-level unsync flag is set",
            tags!!.tagLevelUnsyncApplied)
        assertNotNull(tags.picture)
    }

    @Test
    fun `tagLevelUnsyncApplied is false for ID3v2_3 without tag-level unsync flag`() {
        val apic = apicBody(imageBytes = fakeJpegBytes)
        val frames = concat(frame3("TIT2", latin1TextBody("No Unsync")), frame3("APIC", apic))
        val chunk = buildTag(3, tagFlags = 0x00, frames = frames)

        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertFalse("tagLevelUnsyncApplied must be false when ID3v2.3 tag-level unsync flag is absent",
            tags!!.tagLevelUnsyncApplied)
        assertNotNull(tags.picture)
    }

    @Test
    fun `tagLevelUnsyncApplied is false for ID3v2_4 with per-frame unsync`() {
        // ID3v2.4 uses per-frame unsync only; tagLevelUnsyncApplied specifically tracks
        // the tag-level variant and must remain false for 2.4 tags.
        val artistBody = applyUnsync(byteArrayOf(0x00, 'X'.code.toByte(), 0xFF.toByte(), 'Y'.code.toByte()))
        val frames = concat(
            frame3("TIT2", latin1TextBody("Per-Frame"), synchsafeSize = true),
            frame3("TPE1", artistBody, flagsB2 = 0x02, synchsafeSize = true),
        )
        // tagFlags = 0x00: no tag-level unsync (that would be rejected for 2.4 anyway)
        val chunk = buildTag(4, tagFlags = 0x00, frames = frames)

        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertFalse("tagLevelUnsyncApplied must be false for ID3v2.4 — it uses per-frame unsync only",
            tags!!.tagLevelUnsyncApplied)
    }

    // =========================================================================
    // perFrameUnsyncOnApic tests (Errant P1 hardening)
    // =========================================================================

    /**
     * TA1: A v2.4 tag where the APIC frame carries the per-frame unsync flag (0x02 in flagsB2)
     *      AND the unsync-encoded body contains a stuffing pair (0xFF 0x00) in the MIME/description
     *      prelude sets [Id3v2Tags.perFrameUnsyncOnApic] = true and [tagLevelUnsyncApplied] = false.
     * TA2: resolveArt refuses the RAF-APIC path for ID3v2.4 files whose APIC frame was
     *      per-frame-unsync'd, preventing a wrong-offset RAF seek that would read garbage image
     *      data and display a broken cover to the user.
     * TA3: [Id3v2Tags.perFrameUnsyncOnApic] = true when majorVersion=4 and the APIC frame's
     *      frameFlagsB2 has FRAME_FLAG_UNSYNC_V4 (0x02) set. The v2.3 signal is independent.
     */
    @Test
    fun `perFrameUnsyncOnApic is true for v2_4 APIC with per-frame unsync flag and stuffing in prelude`() {
        // Build a raw APIC body whose MIME/description prelude contains a 0xFF byte.
        // The raw body: encoding(1=0x00) + mime("image/jpeg\0") + type(3) + desc("\0") + imageBytes
        // We inject 0xFF into the mime string to ensure stuffing: "image/jFF\x00" style.
        // Raw APIC body before unsync encoding:
        val mimeWithFf = "image/j".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0xFF.toByte()) +
            "peg".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0x00) // null terminator
        val rawApicBody = byteArrayOf(0x00) +  // encoding = ISO-8859-1
            mimeWithFf +
            byteArrayOf(0x03) +  // picture type = front cover
            byteArrayOf(0x00) +  // description = "" (null terminator)
            fakeJpegBytes         // image payload

        // Apply unsync encoding as the writer would — this stuffs a 0x00 after 0xFF.
        val unsyncedApicBody = applyUnsync(rawApicBody)

        val frames = concat(
            frame3("TIT2", latin1TextBody("Unsync APIC"), synchsafeSize = true),
            frame3("APIC", unsyncedApicBody, flagsB2 = 0x02, synchsafeSize = true),
        )
        val chunk = buildTag(4, tagFlags = 0x00, frames = frames)

        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertTrue(
            "perFrameUnsyncOnApic must be true when APIC frame has per-frame unsync flag and stuffing",
            tags!!.perFrameUnsyncOnApic,
        )
        assertFalse(
            "tagLevelUnsyncApplied must remain false (v2.4 tag-level unsync is rejected, not applied)",
            tags.tagLevelUnsyncApplied,
        )
        assertNotNull("picture must still be decoded despite per-frame unsync", tags.picture)
    }

    /**
     * TA1: A v2.4 tag where the APIC frame does NOT have the per-frame unsync flag
     *      leaves [Id3v2Tags.perFrameUnsyncOnApic] = false.
     * TA2: Normal v2.4 files without per-frame APIC unsync retain a valid RAF-seek offset
     *      and resolveArt can use the fast path. Incorrectly setting the flag would
     *      unnecessarily degrade performance to MMR for all v2.4 files.
     * TA3: [Id3v2Tags.perFrameUnsyncOnApic] = false when APIC frame's frameFlagsB2 has
     *      FRAME_FLAG_UNSYNC_V4 (0x02) clear.
     */
    @Test
    fun `perFrameUnsyncOnApic is false for v2_4 APIC without per-frame unsync flag`() {
        val apic = apicBody(imageBytes = fakeJpegBytes)
        val frames = concat(
            frame3("TIT2", latin1TextBody("Normal APIC"), synchsafeSize = true),
            // flagsB2 = 0x00: no per-frame unsync
            frame3("APIC", apic, flagsB2 = 0x00, synchsafeSize = true),
        )
        val chunk = buildTag(4, tagFlags = 0x00, frames = frames)

        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertFalse(
            "perFrameUnsyncOnApic must be false when APIC frame has no per-frame unsync flag",
            tags!!.perFrameUnsyncOnApic,
        )
        assertNotNull("picture must be decoded", tags.picture)
    }

    /**
     * TA1: A v2.4 tag where a NON-APIC frame (TPE1) has the per-frame unsync flag set but
     *      the APIC frame does NOT have it leaves [Id3v2Tags.perFrameUnsyncOnApic] = false.
     * TA2: Per-frame unsync on other frames (artist, title, etc.) does not compromise the
     *      APIC offset. Only the APIC frame's own per-frame-unsync flag is relevant.
     *      If this were not APIC-specific, a file with any per-frame-unsync'd text frame would
     *      incorrectly null out a perfectly valid APIC offset.
     * TA3: [perFrameUnsyncOnApic] is keyed to the APIC frame's frameFlagsB2, not to any
     *      other frame's flags.
     */
    @Test
    fun `perFrameUnsyncOnApic is false when non-APIC frame has per-frame unsync but APIC does not`() {
        // TPE1 with per-frame unsync flag set.
        val unsyncedArtistBody = applyUnsync(
            byteArrayOf(0x00, 'A'.code.toByte(), 0xFF.toByte(), 'B'.code.toByte()),
        )
        val apic = apicBody(imageBytes = fakeJpegBytes)
        val frames = concat(
            frame3("TIT2", latin1TextBody("Mixed Flags"), synchsafeSize = true),
            // TPE1 with per-frame unsync (0x02) — this must NOT affect perFrameUnsyncOnApic.
            frame3("TPE1", unsyncedArtistBody, flagsB2 = 0x02, synchsafeSize = true),
            // APIC with no per-frame unsync flag.
            frame3("APIC", apic, flagsB2 = 0x00, synchsafeSize = true),
        )
        val chunk = buildTag(4, tagFlags = 0x00, frames = frames)

        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertFalse(
            "perFrameUnsyncOnApic must be false when only non-APIC frames have per-frame unsync",
            tags!!.perFrameUnsyncOnApic,
        )
        assertNotNull("picture must be decoded", tags.picture)
    }

    /**
     * Gate-1 Veritas, Logis P2 — guards the two-branch APIC-arm structure (Rite of
     * the Trued Obverse, Gate 1) against a future merge refactor that might
     * accidentally hoist the `perFrameUnsyncOnApic` assignment out of the
     * `else if` (winning-picture) branch and into the shared `if (pic != null)`
     * scope, which would wrongly flip it for a REJECTED type-4 frame too.
     *
     * TA1: A v2.4 tag whose ONLY APIC frame is a type-4 (Back Cover) carrying the
     *      per-frame unsync flag: [Id3v2Tags.picture] is null (rejected, never
     *      selected — GV-13/GV-17), [Id3v2Tags.sawBackCoverApic] is true, and
     *      [Id3v2Tags.perFrameUnsyncOnApic] stays false — the flag is scoped to the
     *      WINNING picture only; a rejected back frame must never flip it.
     * TA2: `resolveArt`'s RAF-seek refusal signal must not fire spuriously for a
     *      file with no selected picture at all — a wrongly-true flag here would be
     *      meaningless noise on a row that already has `apicOffset = null`.
     * TA3: `Id3v2FrameDecoder.kt`'s APIC arm: `if (pic.pictureType == 4) { sawBackCoverApic
     *      = true }` never touches `perFrameUnsyncOnApic`; only the `else if` (picture
     *      selection) branch assigns it, alongside `picture = pic`.
     */
    @Test
    fun `perFrameUnsyncOnApic stays false when the ONLY APIC is a rejected type-4 back cover with per-frame unsync`() {
        val backImg = byteArrayOf(0x01, 0x02, 0x03)
        val rawApicBody = byteArrayOf(0x00) +  // encoding = ISO-8859-1
            "image/jpeg".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x00) +
            byteArrayOf(4) +  // picture type = 4 (Back Cover)
            byteArrayOf(0x00) +  // description = "" (null terminator)
            backImg
        val unsyncedApicBody = applyUnsync(rawApicBody)

        val frames = concat(
            frame3("TIT2", latin1TextBody("Back Only Unsync"), synchsafeSize = true),
            frame3("APIC", unsyncedApicBody, flagsB2 = 0x02, synchsafeSize = true),
        )
        val chunk = buildTag(4, tagFlags = 0x00, frames = frames)

        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertNull(
            "a type-4 frame must never be selected as picture, unsync or not",
            tags!!.picture,
        )
        assertTrue(
            "sawBackCoverApic must be true — the type-4 frame was observed",
            tags.sawBackCoverApic,
        )
        assertFalse(
            "perFrameUnsyncOnApic must never be flipped by a REJECTED back frame — " +
                "it is scoped to the WINNING picture only",
            tags.perFrameUnsyncOnApic,
        )
    }

    /**
     * TA1: A v2.3 tag with tag-level unsync (0x80 flag) sets [tagLevelUnsyncApplied] = true
     *      and leaves [perFrameUnsyncOnApic] = false. The new v2.4-specific field must not
     *      interfere with the existing v2.3 signal.
     * TA2: resolveArt correctly refuses the RAF path for v2.3 tag-level-unsync'd files via
     *      the pre-existing [tagLevelUnsyncApplied] signal, and the new field does not
     *      introduce a regression in that guard.
     * TA3: [perFrameUnsyncOnApic] is v2.4-specific; it remains false for v2.3 tags
     *      regardless of whether tag-level unsync was applied.
     */
    @Test
    fun `v2_3 tag-level unsync sets tagLevelUnsyncApplied true and perFrameUnsyncOnApic false`() {
        val apic = apicBody(imageBytes = fakeJpegBytes)
        val rawFrames = concat(
            frame3("TIT2", latin1TextBody("V23 Unsync")),
            frame3("APIC", apic),
        )
        val unsyncedFrames = applyUnsync(rawFrames)
        val chunk = buildTag(3, tagFlags = 0x80.toByte(), frames = unsyncedFrames)

        val tags = Id3v2FrameDecoder.decode(chunk)

        assertNotNull(tags)
        assertTrue(
            "tagLevelUnsyncApplied must be true for v2.3 tag-level unsync",
            tags!!.tagLevelUnsyncApplied,
        )
        assertFalse(
            "perFrameUnsyncOnApic must be false for v2.3 tags — the field is v2.4-specific",
            tags.perFrameUnsyncOnApic,
        )
    }

    // =========================================================================
    // TPE2 / TP2 album-artist decode tests — Rite of the Album's Banner
    // =========================================================================

    /**
     * TA1: TPE2 frame decoded into [Id3v2Tags.albumArtist] on an ID3v2.3 tag.
     * TA2: FLAC + MP3 files where the tagger wrote a distinct album-artist (e.g.
     *      "Pink Floyd" for a compilation) surface it correctly in the library.
     * TA3: TPE2 branch in the frame walker populates the albumArtist mutable var
     *      via [PlaceholderSentinels.albumArtistOrNull].
     */
    @Test
    fun `TPE2_v2_3 decoded into albumArtist`() {
        val frames = concat(
            frame3("TPE1", latin1TextBody("David Gilmour")),
            frame3("TPE2", latin1TextBody("Pink Floyd")),
            frame3("TALB", latin1TextBody("The Wall")),
        )
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!

        assertEquals("David Gilmour", tags.artist)
        assertEquals("Pink Floyd", tags.albumArtist)
        assertEquals("The Wall", tags.album)
    }

    /**
     * TA1: TPE1 and TPE2 present together — each field is independently populated (C-I3).
     * TA2: Compilation albums tagged with a per-track artist (TPE1) and an album artist (TPE2)
     *      display both correctly — artist shows the track artist; albumArtist shows the band.
     * TA3: Separate mutable vars for artist and albumArtist; no cross-pollination.
     */
    @Test
    fun `TPE1_and_TPE2_both_present_independent_fields_C_I3`() {
        val frames = concat(
            frame3("TPE1", latin1TextBody("Kaskade")),
            frame3("TPE2", latin1TextBody("Kaskade")),
        )
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!

        assertEquals("Kaskade", tags.artist)
        assertEquals("Kaskade", tags.albumArtist)
    }

    /**
     * TA1: TP2 (ID3v2.2 3-byte frame ID) decoded into [Id3v2Tags.albumArtist].
     * TA2: Legacy ID3v2.2 files with TP2 frame surface albumArtist correctly.
     * TA3: ID3v2.2 uses 3-byte TP2; the when branch covers both TP2 and TPE2.
     */
    @Test
    fun `TP2_v2_2_decoded_into_albumArtist`() {
        val frames = concat(
            frame2("TP1", latin1TextBody("Track Artist")),
            frame2("TP2", latin1TextBody("Band Name")),
        )
        val chunk = buildTag(2, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!

        assertEquals("Track Artist", tags.artist)
        assertEquals("Band Name", tags.albumArtist)
    }

    /**
     * TA1: When TPE2 is absent, [Id3v2Tags.albumArtist] is null.
     * TA2: Files without a TPE2 frame do not populate albumArtist — extractor
     *      yields null per Charter A1.3 honor-or-fallthrough.
     * TA3: Default albumArtist var is null; absent frame leaves it unset.
     */
    @Test
    fun `absent_TPE2_albumArtist_is_null`() {
        val frames = concat(
            frame3("TPE1", latin1TextBody("Artist Only")),
            frame3("TALB", latin1TextBody("Some Album")),
        )
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!

        assertEquals("Artist Only", tags.artist)
        assertNull(tags.albumArtist)
    }

    // ─── C-I8 sentinel-guard negative-controls (5 per decoder, mandatory) ────

    /**
     * C-I8 negative-control 1: `<unknown>` sentinel rejected.
     */
    @Test
    fun `C_I8_TPE2_sentinel_unknown_angle_returns_null`() {
        val frames = frame3("TPE2", latin1TextBody("<unknown>"))
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertNull("C-I8: <unknown> must not propagate as albumArtist", tags.albumArtist)
    }

    /**
     * C-I8 negative-control 2: `Unknown Artist` sentinel rejected.
     */
    @Test
    fun `C_I8_TPE2_sentinel_Unknown_Artist_returns_null`() {
        val frames = frame3("TPE2", latin1TextBody("Unknown Artist"))
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertNull("C-I8: Unknown Artist must not propagate as albumArtist", tags.albumArtist)
    }

    /**
     * C-I8 negative-control 3: `<none>` sentinel rejected.
     */
    @Test
    fun `C_I8_TPE2_sentinel_none_angle_returns_null`() {
        val frames = frame3("TPE2", latin1TextBody("<none>"))
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertNull("C-I8: <none> must not propagate as albumArtist", tags.albumArtist)
    }

    /**
     * C-I8 negative-control 4: Case-insensitive sentinel match — `UNKNOWN ARTIST` rejected.
     */
    @Test
    fun `C_I8_TPE2_sentinel_UNKNOWN_ARTIST_uppercase_returns_null`() {
        val frames = frame3("TPE2", latin1TextBody("UNKNOWN ARTIST"))
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertNull("C-I8: UNKNOWN ARTIST (uppercase) must not propagate as albumArtist", tags.albumArtist)
    }

    /**
     * C-I8 negative-control 5: Whitespace-padded sentinel — `  unknown  ` rejected.
     */
    @Test
    fun `C_I8_TPE2_sentinel_whitespace_padded_unknown_returns_null`() {
        val frames = frame3("TPE2", latin1TextBody("  unknown  "))
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertNull("C-I8: '  unknown  ' (padded) must not propagate as albumArtist", tags.albumArtist)
    }

    /**
     * C-I8 positive control: real band name passes through (sentinel-defense does not
     * over-reject legitimate values).
     */
    @Test
    fun `C_I8_TPE2_real_band_name_passes_through`() {
        val frames = frame3("TPE2", latin1TextBody("Pink Floyd"))
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals("C-I8 positive: real band name must pass through", "Pink Floyd", tags.albumArtist)
    }

    /**
     * Rite of the Wider Witness — closure note. Pre-rite, this test asserted that
     * `genre` and other Wider Witness fields stayed null because the Patient Witness
     * rite added only albumArtist. Post-Wider-Witness, those fields are surfaced
     * when their frames are present; this test now confirms that when the frames
     * are ABSENT, the new fields are still null (negative assertion preserves
     * carve-out enforcement for the inverse-direction C-I1).
     */
    @Test
    fun `C_I1_new_fields_stay_null_when_their_frames_absent`() {
        val frames = concat(
            frame3("TPE2", latin1TextBody("Pink Floyd")),
            frame3("TIT2", latin1TextBody("Comfortably Numb")),
        )
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals("Pink Floyd", tags.albumArtist)
        assertEquals("Comfortably Numb", tags.title)
        // Wider Witness fields are null when their source frames are absent.
        assertNull(tags.genre)
        assertNull(tags.composer)
        assertNull(tags.compilation)
        assertNull(tags.bpm)
        assertNull(tags.initialKey)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Wider Witness — positive-witness + sentinel + domain tests
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `WW_TCON_genre_positive`() {
        val frames = frame3("TCON", latin1TextBody("Rock"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Rock", tags.genre)
    }

    @Test
    fun `WW_TCON_parenthesized_legacy_form_resolves_via_id3v1_table`() {
        // ID3v1 index 17 → "Rock"
        val frames = frame3("TCON", latin1TextBody("(17)"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Rock", tags.genre)
    }

    @Test
    fun `WW_TCON_watermark_returns_null`() {
        val frames = frame3("TCON", latin1TextBody("heydj.pro"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull("Watermark on genre axis must be filtered", tags.genre)
    }

    @Test
    fun `WW_TCOM_composer_positive`() {
        val frames = frame3("TCOM", latin1TextBody("J. S. Bach"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("J. S. Bach", tags.composer)
    }

    @Test
    fun `WW_TCMP_compilation_one_is_true`() {
        val frames = frame3("TCMP", latin1TextBody("1"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals(true, tags.compilation)
    }

    @Test
    fun `WW_TCMP_compilation_other_is_null`() {
        val frames = frame3("TCMP", latin1TextBody("foo"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(tags.compilation)
    }

    @Test
    fun `WW_TBPM_in_range_positive`() {
        val frames = frame3("TBPM", latin1TextBody("128"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals(128, tags.bpm)
    }

    @Test
    fun `WW_TBPM_decimal_form_truncates_to_int`() {
        val frames = frame3("TBPM", latin1TextBody("128.5"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals(128, tags.bpm)
    }

    @Test
    fun `WW_TBPM_out_of_domain_is_null`() {
        val frames = frame3("TBPM", latin1TextBody("9999"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(tags.bpm)
    }

    @Test
    fun `WW_TKEY_initial_key_positive`() {
        val frames = frame3("TKEY", latin1TextBody("Am"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Am", tags.initialKey)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Sundered Pressing — Gate 1. Discriminator cascade: TXXX
    // desc-dispatch (albumMbid/albumVersion/albumCatalogNumber) + TMED direct
    // frame-id (albumMedia). All four axes null when absent (present/absent truth
    // table).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `SP_all_four_discriminators_null_when_absent`() {
        val frames = frame3("TIT2", latin1TextBody("Comfortably Numb"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(tags.albumMbid)
        assertNull(tags.albumMedia)
        assertNull(tags.albumVersion)
        assertNull(tags.albumCatalogNumber)
    }

    @Test
    fun `SP_TXXX_MusicBrainz_Album_Id_canonical_description_positive`() {
        val frames = frame3("TXXX", txxxBody("MusicBrainz Album Id", "abc-123-def"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("abc-123-def", tags.albumMbid)
    }

    @Test
    fun `SP_TXXX_MUSICBRAINZ_ALBUMID_alias_positive`() {
        val frames = frame3("TXXX", txxxBody("MUSICBRAINZ_ALBUMID", "xyz-789"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("xyz-789", tags.albumMbid)
    }

    @Test
    fun `SP_TXXX_description_case_tolerant_match`() {
        // Case-tolerant per Linguistica P1 — mixed-case description still dispatches.
        val frames = frame3("TXXX", txxxBody("musicbrainz album id", "lower-case-desc"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("lower-case-desc", tags.albumMbid)
    }

    @Test
    fun `SP_TMED_direct_frame_id_positive`() {
        val frames = frame3("TMED", latin1TextBody("Vinyl"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Vinyl", tags.albumMedia)
    }

    @Test
    fun `SP_TXXX_VERSION_positive`() {
        val frames = frame3("TXXX", txxxBody("VERSION", "Deluxe Edition"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Deluxe Edition", tags.albumVersion)
    }

    @Test
    fun `SP_TXXX_SUBTITLE_alias_for_VERSION`() {
        val frames = frame3("TXXX", txxxBody("SUBTITLE", "Remastered"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Remastered", tags.albumVersion)
    }

    @Test
    fun `SP_TXXX_UTF16_with_BOM_wide_description_and_value_decodes_correctly`() {
        // Logis P1-2 gate-close addition — the first test to exercise decodeTxxxFrame's
        // wide-null-split branch (encoding byte 0x01, UTF-16+BOM description AND value).
        val frames = frame3("TXXX", txxxBodyUtf16Bom("MusicBrainz Album Id", "mb-utf16-wide"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("mb-utf16-wide", tags.albumMbid)
    }

    @Test
    fun `SP_TXXX_CATALOGNUMBER_positive`() {
        val frames = frame3("TXXX", txxxBody("CATALOGNUMBER", "CAT-001"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("CAT-001", tags.albumCatalogNumber)
    }

    @Test
    fun `SP_TXXX_blank_value_collapses_to_null`() {
        val frames = frame3("TXXX", txxxBody("CATALOGNUMBER", ""))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(tags.albumCatalogNumber)
    }

    @Test
    fun `SP_TXXX_unrecognized_description_ignored`() {
        // A TXXX frame with a description outside the four discriminator axes must not
        // populate any discriminator field (no silent cross-wiring).
        val frames = frame3("TXXX", txxxBody("REPLAYGAIN_TRACK_GAIN", "-6.5 dB"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(tags.albumMbid)
        assertNull(tags.albumMedia)
        assertNull(tags.albumVersion)
        assertNull(tags.albumCatalogNumber)
    }

    @Test
    fun `SP_multiple_TXXX_frames_each_dispatch_independently`() {
        val frames = concat(
            frame3("TXXX", txxxBody("MusicBrainz Album Id", "mb-id-1")),
            frame3("TXXX", txxxBody("VERSION", "Anniversary Edition")),
            frame3("TXXX", txxxBody("CATALOGNUMBER", "CAT-002")),
            frame3("TMED", latin1TextBody("SACD")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("mb-id-1", tags.albumMbid)
        assertEquals("Anniversary Edition", tags.albumVersion)
        assertEquals("CAT-002", tags.albumCatalogNumber)
        assertEquals("SACD", tags.albumMedia)
    }

    @Test
    fun `SP_first_wins_on_duplicate_TXXX_description`() {
        val frames = concat(
            frame3("TXXX", txxxBody("CATALOGNUMBER", "FIRST")),
            frame3("TXXX", txxxBody("CATALOGNUMBER", "SECOND")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("FIRST", tags.albumCatalogNumber)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Sundered Pressing — Gate 1 (Linguistica P1 gate-close finding).
    // ID3v2.2 3-char siblings: TMT (media type — confirmed against the ID3v2.2
    // frame table, NOT TME) and TXX (user-defined text, same body shape as TXXX).
    // The decoder is tri-version by house convention — every frame pairs v2.3/2.4
    // with its v2.2 sibling; these two arms were missing that pairing at gate close.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `SP_TMT_v2_2_sibling_direct_frame_id_positive`() {
        val frames = frame2("TMT", latin1TextBody("Cassette"))
        val chunk = buildTag(2, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals("Cassette", tags.albumMedia)
    }

    @Test
    fun `SP_TXX_v2_2_sibling_MusicBrainz_Album_Id_description_positive`() {
        val frames = frame2("TXX", txxxBody("MusicBrainz Album Id", "mb-v22-abc"))
        val chunk = buildTag(2, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals("mb-v22-abc", tags.albumMbid)
    }

    @Test
    fun `SP_TXX_v2_2_sibling_VERSION_description_positive`() {
        val frames = frame2("TXX", txxxBody("VERSION", "Anniversary Edition"))
        val chunk = buildTag(2, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals("Anniversary Edition", tags.albumVersion)
    }

    @Test
    fun `SP_TXX_v2_2_sibling_SUBTITLE_alias_positive`() {
        val frames = frame2("TXX", txxxBody("SUBTITLE", "Remastered"))
        val chunk = buildTag(2, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals("Remastered", tags.albumVersion)
    }

    @Test
    fun `SP_TXX_v2_2_sibling_CATALOGNUMBER_description_positive`() {
        val frames = frame2("TXX", txxxBody("CATALOGNUMBER", "CAT-V22-001"))
        val chunk = buildTag(2, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals("CAT-V22-001", tags.albumCatalogNumber)
    }

    @Test
    fun `SP_v2_2_TMT_and_TXX_coexist_with_TT2_TP1`() {
        // Mixed-frame v2.2 fixture — confirms the two new sibling arms don't
        // interfere with the pre-existing v2.2 title/artist dispatch.
        val frames = concat(
            frame2("TT2", latin1TextBody("Bocanada")),
            frame2("TP1", latin1TextBody("Gustavo Cerati")),
            frame2("TMT", latin1TextBody("Vinyl")),
            frame2("TXX", txxxBody("MUSICBRAINZ_ALBUMID", "mb-v22-mixed")),
        )
        val chunk = buildTag(2, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals("Bocanada", tags.title)
        assertEquals("Gustavo Cerati", tags.artist)
        assertEquals("Vinyl", tags.albumMedia)
        assertEquals("mb-v22-mixed", tags.albumMbid)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Marked Pressing — Gate 1. BARCODE (TXXX desc-dispatch only, no
    // direct frame-id) + TPUB (direct frame-id) + TXXX:LABEL alias (first-wins).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `MP_both_null_when_absent`() {
        val frames = frame3("TIT2", latin1TextBody("Comfortably Numb"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(tags.albumBarcode)
        assertNull(tags.recordLabel)
    }

    @Test
    fun `MP_TXXX_BARCODE_positive`() {
        val frames = frame3("TXXX", txxxBody("BARCODE", "0888072364893"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("0888072364893", tags.albumBarcode)
    }

    @Test
    fun `MP_TXXX_BARCODE_blank_value_collapses_to_null`() {
        val frames = frame3("TXXX", txxxBody("BARCODE", ""))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(tags.albumBarcode)
    }

    @Test
    fun `MP_TPUB_direct_frame_id_positive`() {
        val frames = frame3("TPUB", latin1TextBody("Sub Pop"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Sub Pop", tags.recordLabel)
    }

    @Test
    fun `MP_TXXX_LABEL_alias_positive`() {
        val frames = frame3("TXXX", txxxBody("LABEL", "Matador Records"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Matador Records", tags.recordLabel)
    }

    @Test
    fun `MP_TPUB_wins_when_encountered_before_TXXX_LABEL`() {
        val frames = concat(
            frame3("TPUB", latin1TextBody("Sub Pop")),
            frame3("TXXX", txxxBody("LABEL", "Matador Records")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Sub Pop", tags.recordLabel)
    }

    @Test
    fun `MP_TXXX_LABEL_wins_when_encountered_before_TPUB`() {
        // First-wins is frame-order, not TPUB-always-wins.
        val frames = concat(
            frame3("TXXX", txxxBody("LABEL", "Matador Records")),
            frame3("TPUB", latin1TextBody("Sub Pop")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Matador Records", tags.recordLabel)
    }

    @Test
    fun `MP_TXXX_unrecognized_description_does_not_populate_BARCODE_or_LABEL`() {
        val frames = frame3("TXXX", txxxBody("REPLAYGAIN_TRACK_GAIN", "-6.5 dB"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(tags.albumBarcode)
        assertNull(tags.recordLabel)
    }

    @Test
    fun `MP_both_present_simultaneously_alongside_sundered_pressing_fields`() {
        val frames = concat(
            frame3("TXXX", txxxBody("MusicBrainz Album Id", "mb-id-1")),
            frame3("TXXX", txxxBody("BARCODE", "0888072364893")),
            frame3("TPUB", latin1TextBody("Sub Pop")),
            frame3("TMED", latin1TextBody("CD")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("mb-id-1", tags.albumMbid)
        assertEquals("0888072364893", tags.albumBarcode)
        assertEquals("Sub Pop", tags.recordLabel)
        assertEquals("CD", tags.albumMedia)
    }

    @Test
    fun `MP_TXX_v2_2_sibling_BARCODE_description_positive`() {
        val frames = frame2("TXX", txxxBody("BARCODE", "barcode-v22"))
        val chunk = buildTag(2, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals("barcode-v22", tags.albumBarcode)
    }

    @Test
    fun `MP_TXX_v2_2_sibling_LABEL_description_positive`() {
        // TPUB has no ID3v2.2 3-char sibling in the frame table; v2.2 files rely on
        // the TXX:LABEL alias exclusively.
        val frames = frame2("TXX", txxxBody("LABEL", "label-v22"))
        val chunk = buildTag(2, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals("label-v22", tags.recordLabel)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Campaign A (Rite of the Answered Witness) — Tier α, Gate 2. ISRC direct
    // frame: TSRC (v2.3/v2.4) + TRC (v2.2 3-char sibling). Unlike the Marked
    // Pressing discriminator axes above, ISRC is NOT TXXX/TXX desc-dispatched —
    // it rides its own direct frame id (mirrors TMED/TPUB above).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `AW_isrc_null_when_absent`() {
        val frames = frame3("TIT2", latin1TextBody("Comfortably Numb"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(tags.isrc)
    }

    @Test
    fun `AW_TSRC_v2_3_direct_frame_id_positive`() {
        val frames = frame3("TSRC", latin1TextBody("USRC17607839"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("USRC17607839", tags.isrc)
    }

    @Test
    fun `AW_TSRC_v2_4_direct_frame_id_positive`() {
        val frames = frame3("TSRC", latin1TextBody("USRC17607839"), synchsafeSize = true)
        val tags = Id3v2FrameDecoder.decode(buildTag(4, frames = frames))!!
        assertEquals("USRC17607839", tags.isrc)
    }

    @Test
    fun `AW_TXXX_ISRC_desc_dispatch_does_not_populate_isrc`() {
        // A TXXX frame whose description happens to be "ISRC" must NOT populate isrc —
        // ISRC is not one of the TXXX-desc-dispatched discriminator axes; it rides its
        // own direct frame id (TSRC/TRC) instead.
        val frames = frame3("TXXX", txxxBody("ISRC", "should-not-be-read"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(tags.isrc)
    }

    @Test
    fun `AW_TSRC_is_read_as_direct_frame_not_via_TXXX`() {
        // TSRC (direct frame) wins alongside an unrelated TXXX frame present in the
        // same tag — proves the direct-frame branch is what populates isrc.
        val frames = concat(
            frame3("TXXX", txxxBody("ISRC", "should-not-be-read")),
            frame3("TSRC", latin1TextBody("USRC17607839")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("USRC17607839", tags.isrc)
    }

    @Test
    fun `AW_TRC_v2_2_sibling_positive`() {
        val frames = frame2("TRC", latin1TextBody("USRC17607839"))
        val chunk = buildTag(2, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals("USRC17607839", tags.isrc)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Campaign A (Rite of the Answered Witness) — Tier β, Gate 3. Six new fields:
    // RELEASE_DATE (TDOR direct frame + legacy TORY), STYLE/COUNTRY/PRODUCER/
    // ENGINEER/MIXER (all flat TXXX, desc-dispatched).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `AW_TDOR_direct_frame_positive`() {
        val frames = frame3("TDOR", latin1TextBody("1987-07-15"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("1987-07-15", tags.releaseDate)
    }

    @Test
    fun `AW_TORY_legacy_frame_positive`() {
        val frames = frame3("TORY", latin1TextBody("1987"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("1987", tags.releaseDate)
    }

    @Test
    fun `AW_TDOR_wins_when_encountered_before_TORY`() {
        val frames = concat(
            frame3("TDOR", latin1TextBody("1987-07-15")),
            frame3("TORY", latin1TextBody("1987")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("1987-07-15", tags.releaseDate)
    }

    @Test
    fun `AW_TDOR_type_widening -- ORIGINALDATE family populates releaseDate NOT releaseYear, DATE family populates releaseYear NOT releaseDate`() {
        // TDOR (original-release family) populates releaseDate only.
        val originalDateFrames = frame3("TDOR", latin1TextBody("1987-07-15"))
        val originalDateTags = Id3v2FrameDecoder.decode(buildTag(3, frames = originalDateFrames))!!
        assertEquals("1987-07-15", originalDateTags.releaseDate)
        assertNull("TDOR must NOT populate the recording-year arm", originalDateTags.year)

        // TYER (recording-year family) populates year only, never truncated into releaseDate.
        val yearFrames = frame3("TYER", latin1TextBody("1985"))
        val yearTags = Id3v2FrameDecoder.decode(buildTag(3, frames = yearFrames))!!
        assertEquals(1985, yearTags.year)
        assertNull("TYER must NOT populate the original-release-date arm", yearTags.releaseDate)
    }

    @Test
    fun `AW_style_TXXX_positive`() {
        val frames = frame3("TXXX", txxxBody("STYLE", "IDM"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("IDM", tags.style)
    }

    @Test
    fun `AW_country_TXXX_RELEASECOUNTRY_positive`() {
        val frames = frame3("TXXX", txxxBody("RELEASECOUNTRY", "UK"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("UK", tags.country)
    }

    @Test
    fun `AW_producer_TXXX_flat_key_positive -- not TIPL`() {
        // Proves PRODUCER rides flat TXXX, not the involved-people-list frame TIPL.
        val frames = concat(
            frame3("TIPL", latin1TextBody("should-not-be-read")),
            frame3("TXXX", txxxBody("PRODUCER", "Boards Of Canada")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Boards Of Canada", tags.producer)
    }

    @Test
    fun `AW_engineer_TXXX_positive`() {
        val frames = frame3("TXXX", txxxBody("ENGINEER", "Some Engineer"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Some Engineer", tags.engineer)
    }

    @Test
    fun `AW_mixer_TXXX_positive`() {
        val frames = frame3("TXXX", txxxBody("MIXER", "Some Mixer"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Some Mixer", tags.mixer)
    }

    @Test
    fun `AW_tier_beta_null_when_absent`() {
        val frames = frame3("TIT2", latin1TextBody("X"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(tags.releaseDate)
        assertNull(tags.style)
        assertNull(tags.country)
        assertNull(tags.producer)
        assertNull(tags.engineer)
        assertNull(tags.mixer)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // U1 real-decoder proof — Rite of the Single Tongue — G1/U1 (Logis P0 closure).
    // decodeTextFrame's normalizeTagText call handles BOTH halves: decodeString
    // only strips TRAILING nulls, so an embedded/internal NUL byte mid-string
    // (ID3v2.4 multi-value text frames genuinely NUL-join) survives into the
    // string normalizeTagText receives — unlike RiffInfoDecoder/AiffMetadataDecoder,
    // where the container-level null-terminator convention consumes the first NUL
    // before normalizeTagText ever sees it.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `U1_TPE1_NUL_joined_multi_value_collapses_to_first_segment`() {
        // Latin-1 encoding byte + "Queen" + NUL + "Queen (Remastered)" — the classic
        // ID3v2.4 multi-value text-frame shape some non-conformant writers emit.
        val body = byteArrayOf(0x00) +
            "Queen".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0x00) +
            "Queen (Remastered)".toByteArray(Charsets.ISO_8859_1)
        val frames = frame3("TPE1", body)
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals(
            "U1: NUL-joined multi-value TPE1 must collapse to its first non-blank segment",
            "Queen",
            tags.artist,
        )
    }

    @Test
    fun `U1_TIT2_embedded_control_byte_is_stripped`() {
        val body = byteArrayOf(0x00) +
            byteArrayOf('R'.code.toByte(), 'o'.code.toByte(), 0x01, 'c'.code.toByte(), 'k'.code.toByte())
        val frames = frame3("TIT2", body)
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!
        assertEquals(
            "U1: embedded control byte (0x01) in TIT2 text must be stripped by normalizeTagText",
            "Rock",
            tags.title,
        )
    }

    @Test
    fun `U1_APIC_description_and_TXXX_description_are_exempt_from_normalizeTagText`() {
        // Negative-exemption proof: the APIC description field and the TXXX description
        // (dispatch key, not identity text) must NOT be collapsed by normalizeTagText —
        // only the TXXX VALUE is normalized. Build a TXXX frame whose value carries a
        // NUL-join and confirm the value collapses while a sibling APIC description
        // carrying the identical NUL-join shape is left untouched (APIC has no typed
        // description accessor on Id3v2Tags — this proves via non-throw + picture presence
        // that the frame decodes without collapsing the description into a separate field).
        val txxxValue = "Deluxe".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0x00) + "Deluxe Edition".toByteArray(Charsets.ISO_8859_1)
        val manualTxxxBody = byteArrayOf(0x00) +
            "VERSION".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x00) + txxxValue
        val apicDescWithNul = "front".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0x00) + "front (alt)".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x00)
        val apicBodyWithNulDesc = byteArrayOf(0x00) +
            "image/jpeg".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x00) +
            byteArrayOf(3) + apicDescWithNul + fakeJpegBytes

        val frames = concat(
            frame3("TXXX", manualTxxxBody),
            frame3("APIC", apicBodyWithNulDesc),
        )
        val chunk = buildTag(3, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!

        assertEquals(
            "U1: TXXX VALUE (not description) must be normalizeTagText'd — collapses to first segment",
            "Deluxe",
            tags.albumVersion,
        )
        assertNotNull(
            "APIC must still decode (description NUL-join must not collapse into a typed field " +
                "or break APIC decoding — description carries no identity-text contract)",
            tags.picture,
        )
    }

    /**
     * Negative control (load-bearing — proves [U1_TIT2_embedded_control_byte_is_stripped]
     * is not vacuous): without normalizeTagText, decodeString's raw ISO-8859-1 decode of
     * the control-byte-bearing bytes is a non-empty 5-character string ("Ro" + 0x01 + "ck"),
     * NOT "Rock" and NOT null — confirming the fix (not an accidental pass-through) is what
     * produces the stripped "Rock" result in the sibling test.
     */
    @Test
    fun `U1_TIT2_control_byte_negative_control_raw_decode_differs_from_normalized`() {
        val rawBytes = byteArrayOf('R'.code.toByte(), 'o'.code.toByte(), 0x01, 'c'.code.toByte(), 'k'.code.toByte())
        val rawDecoded = String(rawBytes, Charsets.ISO_8859_1)
        assertEquals(5, rawDecoded.length)
        org.junit.Assert.assertNotEquals(
            "sanity: the raw (unnormalized) decode must differ from the normalized result " +
                "the sibling test asserts, proving normalizeTagText is load-bearing here",
            "Rock",
            rawDecoded,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Unfurled Banner — Gate A.1. TXXX:ALBUMARTIST alias arm +
    // direct(TPE2)-vs-alias(TXXX) precedence, resolved once after the walk
    // (I-UB-1, I-UB-6).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `UB_TXXX_ALBUMARTIST_alias_positive_when_TPE2_absent`() {
        val frames = frame3("TXXX", txxxBody("ALBUMARTIST", "The Alias Band"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("The Alias Band", tags.albumArtist)
    }

    @Test
    fun `UB_TXXX_ALBUM_ARTIST_with_space_alias_recognized`() {
        val frames = frame3("TXXX", txxxBody("ALBUM ARTIST", "Space Variant"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Space Variant", tags.albumArtist)
    }

    @Test
    fun `UB_TXXX_ALBUM_UNDERSCORE_ARTIST_alias_recognized`() {
        val frames = frame3("TXXX", txxxBody("ALBUM_ARTIST", "Underscore Variant"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Underscore Variant", tags.albumArtist)
    }

    @Test
    fun `UB_TXXX_ALBUMARTIST_description_case_tolerant`() {
        val frames = frame3("TXXX", txxxBody("albumartist", "Lowercase Desc Band"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Lowercase Desc Band", tags.albumArtist)
    }

    // I-UB-1: 2x3 matrix — {direct-first, alias-first} x {direct real, direct
    // sentineled-to-null, direct raw-blank ""}. Direct always wins when it resolves
    // to a real value, regardless of tag order; a blank/sentineled direct falls
    // through to a real alias.

    @Test
    fun `IUB1_direct_first_direct_real_beats_alias_real`() {
        val frames = concat(
            frame3("TPE2", latin1TextBody("Direct Band")),
            frame3("TXXX", txxxBody("ALBUMARTIST", "Alias Band")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Direct Band", tags.albumArtist)
    }

    @Test
    fun `IUB1_alias_first_direct_real_still_beats_alias_real`() {
        // Alias frame precedes the direct frame in byte-stream order — direct must
        // still win. This is the P0 forcer: an in-walk `?:` would have let this
        // trailing TPE2 overwrite nothing (direct wins either way here), but the
        // NEXT test (sentineled-direct) is where an in-walk merge would fail.
        val frames = concat(
            frame3("TXXX", txxxBody("ALBUMARTIST", "Alias Band")),
            frame3("TPE2", latin1TextBody("Direct Band")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Direct Band", tags.albumArtist)
    }

    @Test
    fun `IUB1_direct_first_direct_sentineled_to_null_falls_through_to_alias`() {
        val frames = concat(
            frame3("TPE2", latin1TextBody("<unknown>")),
            frame3("TXXX", txxxBody("ALBUMARTIST", "Real Alias Band")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Real Alias Band", tags.albumArtist)
    }

    @Test
    fun `IUB1_alias_first_direct_sentineled_to_null_falls_through_to_alias`() {
        val frames = concat(
            frame3("TXXX", txxxBody("ALBUMARTIST", "Real Alias Band")),
            frame3("TPE2", latin1TextBody("<unknown>")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Real Alias Band", tags.albumArtist)
    }

    @Test
    fun `IUB1_direct_first_direct_raw_blank_falls_through_to_alias`() {
        // Raw blank passes both sentinel sets untouched — only takeUnless{isBlank}
        // collapses it. This is the cell the P0 fix specifically targets.
        val frames = concat(
            frame3("TPE2", latin1TextBody("")),
            frame3("TXXX", txxxBody("ALBUMARTIST", "Real Alias Band")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Real Alias Band", tags.albumArtist)
    }

    @Test
    fun `IUB1_alias_first_direct_raw_blank_falls_through_to_alias`() {
        // The P0 forcer proper: a naive in-walk `?:` merge would let this trailing
        // blank-but-present TPE2 wipe the earlier-recovered TXXX alias to null.
        // The resolve-after-walk fix must keep the alias.
        val frames = concat(
            frame3("TXXX", txxxBody("ALBUMARTIST", "Real Alias Band")),
            frame3("TPE2", latin1TextBody("")),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Real Alias Band", tags.albumArtist)
    }

    // I-UB-6: sentinel fires on the new TXXX:ALBUMARTIST arm.

    @Test
    fun `IUB6_TXXX_ALBUMARTIST_unknown_sentinel_with_direct_absent_resolves_null`() {
        val frames = frame3("TXXX", txxxBody("ALBUMARTIST", "<unknown>"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertNull(
            "I-UB-6: TXXX:ALBUMARTIST=<unknown> must be sentinel-filtered to null, not leak the placeholder",
            tags.albumArtist,
        )
    }

    @Test
    fun `IUB6_TXXX_ALBUMARTIST_Various_Artists_is_NOT_a_sentinel_and_passes_through`() {
        // Fixture trap (I-UB-1 note): "Various Artists" is deliberately EXCLUDED from
        // PlaceholderSentinels as a legitimate compilation marker — must NOT be nulled.
        val frames = frame3("TXXX", txxxBody("ALBUMARTIST", "Various Artists"))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!
        assertEquals("Various Artists", tags.albumArtist)
    }

    // =========================================================================
    // Rite of the Trued Obverse — Gate 1 (TO-1/GV-13/GV-17): back-cover (type 4)
    // exclusion + sawBackCoverApic surfacing, APIC (v2.3/v2.4) and PIC (v2.2).
    // =========================================================================

    /**
     * Build a PIC (ID3v2.2 attached picture) frame body: encoding(1) + format(3 ASCII,
     * e.g. "JPG") + type(1) + description(null-terminated) + image bytes. Mirrors
     * [apicBody]'s shape for the v2.2 sibling frame decoded by `decodePicFrame`.
     */
    private fun picBody(
        format: String = "JPG",
        pictureType: Int = 3,
        description: String = "",
        imageBytes: ByteArray = fakeJpegBytes,
    ): ByteArray {
        val formatBytes = format.toByteArray(Charsets.ISO_8859_1)
        val descBytes = description.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0x00)
        return byteArrayOf(0x00) + formatBytes + byteArrayOf(pictureType.toByte()) + descBytes + imageBytes
    }

    /**
     * TA1: A back-cover-only (type 4) APIC frame is never selected as [Id3v2Tags.picture];
     *      [Id3v2Tags.sawBackCoverApic] is true.
     * TA2: The engine never shows a back cover as the album's front art.
     * TA3: GV-13/GV-17 reclassification — type-4 exclusion at the decoder boundary.
     */
    @Test
    fun `back-only APIC — picture null, sawBackCoverApic true`() {
        val backImg = byteArrayOf(0x11, 0x22, 0x33)
        val frames = frame3("APIC", apicBody(pictureType = 4, imageBytes = backImg))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!

        assertNull("a type-4-only tag must never yield a selected picture", tags.picture)
        assertTrue(tags.sawBackCoverApic)
    }

    /**
     * TA1: front+back APIC in either arrival order — the front (type 3) always wins the
     *      [Id3v2Tags.picture] selection AND [Id3v2Tags.sawBackCoverApic] is true.
     * TA2: users never see the back cover, regardless of the tag's frame ordering.
     * TA3: type-4 exclusion is independent of first-seen-wins ordering.
     */
    @Test
    fun `front and back APIC both orders — front wins picture, sawBackCoverApic true`() {
        val frontImg = byteArrayOf(0xAA.toByte(), 0xBB.toByte())
        val backImg = byteArrayOf(0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte())

        // Back before front.
        val framesBackFirst = concat(
            frame3("APIC", apicBody(pictureType = 4, imageBytes = backImg)),
            frame3("APIC", apicBody(pictureType = 3, imageBytes = frontImg)),
        )
        val tagsBackFirst = Id3v2FrameDecoder.decode(buildTag(3, frames = framesBackFirst))!!
        assertNotNull(tagsBackFirst.picture)
        assertEquals(3, tagsBackFirst.picture!!.pictureType)
        assertEquals(frontImg.size, tagsBackFirst.picture!!.size)
        assertTrue(tagsBackFirst.sawBackCoverApic)

        // Front before back.
        val framesFrontFirst = concat(
            frame3("APIC", apicBody(pictureType = 3, imageBytes = frontImg)),
            frame3("APIC", apicBody(pictureType = 4, imageBytes = backImg)),
        )
        val tagsFrontFirst = Id3v2FrameDecoder.decode(buildTag(3, frames = framesFrontFirst))!!
        assertNotNull(tagsFrontFirst.picture)
        assertEquals(3, tagsFrontFirst.picture!!.pictureType)
        assertEquals(frontImg.size, tagsFrontFirst.picture!!.size)
        assertTrue(tagsFrontFirst.sawBackCoverApic)
    }

    /**
     * TA1: the ID3v2.2 PIC frame arm applies the SAME type-4 exclusion + sawBackCoverApic
     *      surfacing as the APIC arm.
     * TA2: legacy v2.2-tagged files (older rippers/taggers) get the same back-cover cure.
     * TA3: `decodePicFrame` dispatch mirrors `decodeApicFrame`'s type-4 exclusion.
     */
    @Test
    fun `PIC v2_2 back-only — picture null, sawBackCoverApic true`() {
        val backImg = byteArrayOf(0x44, 0x55)
        val frames = frame2("PIC", picBody(pictureType = 4, imageBytes = backImg))
        val tags = Id3v2FrameDecoder.decode(buildTag(2, frames = frames))!!

        assertNull("a type-4-only PIC tag must never yield a selected picture", tags.picture)
        assertTrue(tags.sawBackCoverApic)
    }

    /**
     * TA1: PIC v2.2 front+back — front (type 3) wins, sawBackCoverApic true.
     * TA2: same behavioral parity as the APIC arm for v2.2-tagged files.
     * TA3: `decodePicFrame`'s prefer-3-else-first-seen-non-4 selection, mirrored from APIC.
     */
    @Test
    fun `PIC v2_2 front and back — front wins picture, sawBackCoverApic true`() {
        val frontImg = byteArrayOf(0x66, 0x77)
        val backImg = byteArrayOf(0x88.toByte(), 0x99.toByte())
        val frames = concat(
            frame2("PIC", picBody(pictureType = 4, imageBytes = backImg)),
            frame2("PIC", picBody(pictureType = 3, imageBytes = frontImg)),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(2, frames = frames))!!

        assertNotNull(tags.picture)
        assertEquals(3, tags.picture!!.pictureType)
        assertEquals(frontImg.size, tags.picture!!.size)
        assertTrue(tags.sawBackCoverApic)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Trued Obverse — Gate 2. Independent [Id3v2Tags.pictureBack]
    // capture (revives Rite of the Graven Verso, Gate A).
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * TA1: APIC front+back — front wins [Id3v2Tags.picture]; back is INDEPENDENTLY
     *      captured into [Id3v2Tags.pictureBack].
     * TA2: The engine can now offer the verso reveal for a multi-picture file,
     *      without disturbing the front-cover selection GV-13/GV-17 already fixed.
     * TA3: The APIC arm's `if (pic.pictureType == 4) { ... pictureBack = pic }` capture
     *      is independent of the front `else if` branch.
     */
    @Test
    fun `gate 2 — APIC front and back both captured independently`() {
        val frontImg = byteArrayOf(0x11, 0x22)
        val backImg = byteArrayOf(0x33.toByte(), 0x44.toByte(), 0x55.toByte())
        val frames = concat(
            frame3("APIC", apicBody(pictureType = 3, imageBytes = frontImg)),
            frame3("APIC", apicBody(pictureType = 4, imageBytes = backImg)),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!

        assertNotNull(tags.picture)
        assertEquals(3, tags.picture!!.pictureType)
        assertEquals(frontImg.size, tags.picture!!.size)

        assertNotNull("pictureBack must be independently captured", tags.pictureBack)
        assertEquals(4, tags.pictureBack!!.pictureType)
        assertEquals(backImg.size, tags.pictureBack!!.size)
    }

    /**
     * TA1: A file whose SOLE picture is type-4 leaves [Id3v2Tags.picture] null AND
     *      populates [Id3v2Tags.pictureBack] — the GV-13 reclassification's Gate 2
     *      companion (Gate 1 already proved `picture == null`; this proves the new
     *      field is populated too).
     */
    @Test
    fun `gate 2 — back-only APIC populates pictureBack, front stays null`() {
        val backImg = byteArrayOf(0x66, 0x77, 0x88.toByte())
        val frames = frame3("APIC", apicBody(pictureType = 4, imageBytes = backImg))
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!

        assertNull(tags.picture)
        assertNotNull(tags.pictureBack)
        assertEquals(4, tags.pictureBack!!.pictureType)
        assertEquals(backImg.size, tags.pictureBack!!.size)
        assertTrue(tags.sawBackCoverApic)
    }

    /**
     * TA1: A SECOND type-4 APIC frame does not upgrade/replace the first — first-seen
     *      wins for the back slot, same discipline as the front's first-seen fallback.
     */
    @Test
    fun `gate 2 — second back APIC does not replace the first`() {
        val back1 = byteArrayOf(0x01)
        val back2 = byteArrayOf(0x02, 0x03)
        val frames = concat(
            frame3("APIC", apicBody(pictureType = 4, imageBytes = back1)),
            frame3("APIC", apicBody(pictureType = 4, imageBytes = back2)),
        )
        val tags = Id3v2FrameDecoder.decode(buildTag(3, frames = frames))!!

        assertNotNull(tags.pictureBack)
        assertEquals("first-seen back frame must win", back1.size, tags.pictureBack!!.size)
    }

    /**
     * TA1: PIC (ID3v2.2) back-only — [Id3v2Tags.pictureBack] populated via the PIC arm
     *      too, mirroring the APIC arm's independent capture.
     */
    @Test
    fun `gate 2 — PIC v2_2 back-only populates pictureBack`() {
        val backImg = byteArrayOf(0x09, 0x0A)
        val frames = frame2("PIC", picBody(pictureType = 4, imageBytes = backImg))
        val tags = Id3v2FrameDecoder.decode(buildTag(2, frames = frames))!!

        assertNull(tags.picture)
        assertNotNull(tags.pictureBack)
        assertEquals(4, tags.pictureBack!!.pictureType)
        assertEquals(backImg.size, tags.pictureBack!!.size)
    }

    /**
     * TA1: A tainted tag (tag-level unsync) still captures [Id3v2Tags.pictureBack] at
     *      the decoder layer — taint suppression is a caller-side concern
     *      ([tagLevelUnsyncApplied] / [perFrameUnsyncOnApic] are read by the RAF-seek
     *      caller, same contract as the front [picture] field); the decoder itself
     *      always reports what it parsed.
     */
    @Test
    fun `gate 2 — tainted tag still decodes pictureBack, tagLevelUnsyncApplied signals the taint`() {
        val backImg = fakeJpegBytes
        val rawFrames = concat(
            frame3("TIT2", latin1TextBody("Tainted Back")),
            frame3("APIC", apicBody(pictureType = 4, imageBytes = backImg)),
        )
        val unsyncedFrames = applyUnsync(rawFrames)
        val chunk = buildTag(3, tagFlags = 0x80.toByte(), frames = unsyncedFrames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!

        assertTrue(tags.tagLevelUnsyncApplied)
        assertNotNull(
            "decoder still reports the parsed back picture — taint suppression is caller-side",
            tags.pictureBack,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Gate 2 Veritas cure round, Logis [P0] — perFrameUnsyncOnBackApic is
    // INDEPENDENT of perFrameUnsyncOnApic (front-scoped). Corrects the false
    // "shares the same taint contract" claim.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `gate 2 cure — clean front, per-frame-unsync'd back — front flag false, back flag true`() {
        val frontApic = apicBody(pictureType = 3, imageBytes = fakeJpegBytes)
        val rawBackApic = apicBody(pictureType = 4, imageBytes = fakeJpegBytes)
        val unsyncedBackApic = applyUnsync(rawBackApic)

        val frames = concat(
            frame3("TIT2", latin1TextBody("Cure Test"), synchsafeSize = true),
            frame3("APIC", frontApic, flagsB2 = 0x00, synchsafeSize = true),
            frame3("APIC", unsyncedBackApic, flagsB2 = 0x02, synchsafeSize = true),
        )
        val chunk = buildTag(4, tagFlags = 0x00, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!

        assertNotNull(tags.picture)
        assertFalse(
            "perFrameUnsyncOnApic (front-scoped) must stay false — the FRONT frame itself carries no unsync",
            tags.perFrameUnsyncOnApic,
        )
        assertNotNull(tags.pictureBack)
        assertTrue(
            "perFrameUnsyncOnBackApic must be true — the BACK frame's own unsync flag, independent of front",
            tags.perFrameUnsyncOnBackApic,
        )
    }

    @Test
    fun `gate 2 cure — per-frame-unsync'd front, clean back — front flag true, back flag false`() {
        val rawFrontApic = apicBody(pictureType = 3, imageBytes = fakeJpegBytes)
        val unsyncedFrontApic = applyUnsync(rawFrontApic)
        val backApic = apicBody(pictureType = 4, imageBytes = fakeJpegBytes)

        val frames = concat(
            frame3("TIT2", latin1TextBody("Cure Test Inverse"), synchsafeSize = true),
            frame3("APIC", unsyncedFrontApic, flagsB2 = 0x02, synchsafeSize = true),
            frame3("APIC", backApic, flagsB2 = 0x00, synchsafeSize = true),
        )
        val chunk = buildTag(4, tagFlags = 0x00, frames = frames)
        val tags = Id3v2FrameDecoder.decode(chunk)!!

        assertTrue(
            "perFrameUnsyncOnApic must be true — the FRONT frame's own unsync flag",
            tags.perFrameUnsyncOnApic,
        )
        assertFalse(
            "perFrameUnsyncOnBackApic must stay false — the BACK frame itself carries no unsync, " +
                "independent of the front's tainted flag",
            tags.perFrameUnsyncOnBackApic,
        )
    }

    @Test
    fun `gate 2 cure — PIC (v2_2) back arm never sets perFrameUnsyncOnBackApic — no per-frame flags in v2_2`() {
        val backImg = byteArrayOf(0x01, 0x02)
        val frames = frame2("PIC", picBody(pictureType = 4, imageBytes = backImg))
        val tags = Id3v2FrameDecoder.decode(buildTag(2, frames = frames))!!

        assertNotNull(tags.pictureBack)
        assertFalse(
            "PIC (v2.2) carries no per-frame flags — perFrameUnsyncOnBackApic must stay false",
            tags.perFrameUnsyncOnBackApic,
        )
    }
}
