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

package com.voxmachinaaudio.player.data.lyrics

import com.voxmachinaaudio.player.data.ApeV2FrameDecoder
import com.voxmachinaaudio.player.data.Mp4IlstDecoder
import com.voxmachinaaudio.player.data.VorbisCommentDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The lyric arms of the Vorbis, MP4 `ilst` and APEv2 decoders, and the APEv2 twin-site parity
 * pin — Rite of the Inscribed Verse, G2 (b). Pure JVM; every fixture synthesised.
 */
@Suppress("DEPRECATION") // the bulk APEv2 entry is the parity pin's reference site
class LyricTagDecodersTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ── byte builders ────────────────────────────────────────────────────────

    private fun leU32(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun be4(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun vorbisBlock(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "test".toByteArray()
        out.write(leU32(vendor.size)); out.write(vendor); out.write(leU32(entries.size))
        for (e in entries) { val b = e.toByteArray(Charsets.UTF_8); out.write(leU32(b.size)); out.write(b) }
        return out.toByteArray()
    }

    private fun apeTextItem(key: String, value: String): ByteArray {
        val v = value.toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write(leU32(v.size)); write(leU32(0)); write(key.toByteArray(Charsets.US_ASCII)); write(0); write(v)
        }.toByteArray()
    }

    private fun apeTag(items: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream().apply { items.forEach { write(it) } }.toByteArray()
        return ByteArrayOutputStream().apply {
            write(body)
            write("APETAGEX".toByteArray(Charsets.US_ASCII))
            write(leU32(2000)); write(leU32(body.size + 32)); write(leU32(items.size)); write(leU32(0)); write(ByteArray(8))
        }.toByteArray()
    }

    private fun ilstLeaf(type: String, text: String): ByteArray {
        val payload = text.toByteArray(Charsets.UTF_8)
        val data = ByteArrayOutputStream().apply {
            write(be4(16 + payload.size)); write("data".toByteArray(Charsets.US_ASCII)); write(be4(1)); write(be4(0)); write(payload)
        }.toByteArray()
        return be4(8 + data.size) + type.toByteArray(Charsets.ISO_8859_1) + data
    }

    // ── Vorbis ───────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): decodes Vorbis comment blocks and projects them through
     * `lyricCandidates()`: `LYRICS` yields a `VORBIS_LYRICS` candidate and `UNSYNCEDLYRICS` a
     * `VORBIS_UNSYNCEDLYRICS` candidate, in that order, keys matched case-insensitively, newlines
     * kept verbatim; a blank value and a block with neither key yield nothing; a null result
     * yields an empty list.
     *
     * TA2 (user-observable): lyrics tagged by FLAC/Ogg/Opus taggers under either common key are
     * found, whichever case the tagger wrote the key in.
     *
     * TA3 (semantics): preserves campaign §2 Vorbis rows and PL-2 (the comment `raw` list keeps
     * every key verbatim, lower-cased; the decoder itself is unchanged).
     */
    @Test
    fun vorbis_lyrics_and_unsyncedlyrics_candidates() {
        val both = VorbisCommentDecoder.decode(
            vorbisBlock("TITLE=T", "unsyncedlyrics=plain\nwords", "LyRiCs=[00:01.00]a\n[00:02.00]b"),
        )
        assertEquals(
            listOf(
                LyricCandidate(LyricCarrier.VORBIS_LYRICS, "[00:01.00]a\n[00:02.00]b"),
                LyricCandidate(LyricCarrier.VORBIS_UNSYNCEDLYRICS, "plain\nwords"),
            ),
            both.lyricCandidates(),
        )
        assertTrue(VorbisCommentDecoder.decode(vorbisBlock("TITLE=T", "LYRICS=  ")).lyricCandidates().isEmpty())
        assertTrue(VorbisCommentDecoder.decode(vorbisBlock("TITLE=T")).lyricCandidates().isEmpty())
        assertTrue((null as VorbisCommentDecoder.VorbisCommentResult?).lyricCandidates().isEmpty())
    }

    // ── MP4 ilst ─────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): decodes an `ilst` carrying `©lyr` beside `©nam`; asserts one
     * `MP4_LYR` candidate with the text verbatim (newlines intact) and the title unaffected; an
     * `ilst` holding only `©lyr` is still decoded (non-null); a blank `©lyr` yields no
     * candidate; an `ilst` without it yields none.
     *
     * TA2 (user-observable): lyrics iTunes wrote into an M4A show with their line breaks, even
     * for a file whose only tag is the lyric.
     *
     * TA3 (semantics): preserves campaign §2 MP4 row (`©lyr`, verbatim leaf) and INV-IV-2
     * (the new field never alters the identity fields decoded beside it).
     */
    @Test
    fun mp4_lyr_candidate_is_verbatim() {
        val tags = Mp4IlstDecoder.decode(ilstLeaf("©nam", "Title") + ilstLeaf("©lyr", "one\ntwo  three"))!!
        assertEquals("Title", tags.title)
        assertEquals(listOf(LyricCandidate(LyricCarrier.MP4_LYR, "one\ntwo  three")), tags.lyricCandidates)

        val only = Mp4IlstDecoder.decode(ilstLeaf("©lyr", "alone"))
        assertNotNull(only)
        assertEquals(listOf(LyricCandidate(LyricCarrier.MP4_LYR, "alone")), only!!.lyricCandidates)

        assertTrue(Mp4IlstDecoder.decode(ilstLeaf("©nam", "T") + ilstLeaf("©lyr", " \n "))!!.lyricCandidates.isEmpty())
        assertTrue(Mp4IlstDecoder.decode(ilstLeaf("©nam", "T"))!!.lyricCandidates.isEmpty())
    }

    // ── APEv2 twin sites ─────────────────────────────────────────────────────

    /**
     * TA1 (what tested): TWIN-SITE PARITY. The same APEv2 tag (a `Lyrics` text item beside a
     * `Title`, key spelled `Lyrics`, `LYRICS` and `lyrics`) is decoded by the bulk entry and by
     * the streaming walker, at a small size (whole-tag fast path, which delegates to the bulk
     * site) and at a size above the 4 KiB items window (the walker's own `Lyrics` arm); asserts
     * bulk and walker agree on the candidate list and that it is one `APE_LYRICS` candidate with
     * the text verbatim, and that a blank `Lyrics` yields none at both sites.
     *
     * TA2 (user-observable): lyrics in an MP3 or WavPack's APE tag are found no matter how
     * large the tag is (a tag with embedded cover art takes the other code path).
     *
     * TA3 (semantics): preserves campaign §2 APE row and the twin-site discipline of the decoder
     * (an arm added at one site must exist at the other); PL-2.
     */
    @Test
    fun ape_lyrics_bulk_and_walker_sites_agree() {
        val small = "line one\nline two"
        val large = (1..400).joinToString("\n") { "verse line number $it with some padding words" }
        assertTrue("large lyric must exceed the 4 KiB window", large.length > 8 * 1024)

        for ((label, text, key) in listOf(
            Triple("small", small, "Lyrics"),
            Triple("small-upper", small, "LYRICS"),
            Triple("large", large, "lyrics"),
        )) {
            val tail = apeTag(listOf(apeTextItem("Title", "T"), apeTextItem(key, text)))
            val expected = listOf(LyricCandidate(LyricCarrier.APE_LYRICS, text))

            val bulk = ApeV2FrameDecoder.decode(tail)!!
            assertEquals("$label bulk", expected, bulk.lyricCandidates)

            val file = tmp.newFile("$label.wv").apply { writeBytes(ByteArray(1_000) { 0x55 } + tail) }
            RandomAccessFile(file, "r").use { raf ->
                val walked = ApeV2FrameDecoder.decodeWalker(raf.channel, file.length())!!
                assertEquals("$label walker", expected, walked.lyricCandidates)
                assertEquals("$label parity", bulk.lyricCandidates, walked.lyricCandidates)
            }
        }

        val blank = apeTag(listOf(apeTextItem("Title", "T"), apeTextItem("Lyrics", "  ")))
        assertTrue(ApeV2FrameDecoder.decode(blank)!!.lyricCandidates.isEmpty())
        val blankFile = tmp.newFile("blank.wv").apply { writeBytes(ByteArray(10) + blank) }
        RandomAccessFile(blankFile, "r").use {
            assertTrue(ApeV2FrameDecoder.decodeWalker(it.channel, blankFile.length())!!.lyricCandidates.isEmpty())
        }
    }
}
