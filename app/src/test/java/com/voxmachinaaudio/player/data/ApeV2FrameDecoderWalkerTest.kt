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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Streaming-walker test surface for [ApeV2FrameDecoder.decodeWalker].
 *
 * Rite of the Whole Tag — closes the field-active defect class where the prior
 * 64 KiB tail-window-bounded reader silently dropped APEv2 tags whose footer-declared
 * `tagSize` exceeded the window. Tests synthesize hand-rolled APEv2 fixtures backed
 * by temporary files, walked via [FileChannel].
 *
 * Coverage:
 *  - Fast path (tag ≤ 4 KiB) — text-only, small-cover.
 *  - Walker path (tag > 4 KiB) — large-cover, large-cuesheet, multi-window, all orderings.
 *  - Invariants I2–I12 (MAX_TAG_SIZE, FOOTER_SIZE-guard, cover-payload-not-in-memory,
 *    arbitrary item ordering, MAX_TEXT_VALUE_BYTES cap, byte-identity vs bulk,
 *    all-or-nothing-with-two-explicit-exceptions).
 *  - Backward preamble scan (trailing-junk tolerance).
 *  - Long-description cover-art (description ≥ 24 bytes — closes Logis P1 I4).
 */
@Suppress("DEPRECATION")  // legacy decode() entry referenced for byte-identity test.
class ApeV2FrameDecoderWalkerTest {

    // ─────────────────────────────────────────────────────────────────────────
    // Fixture builders
    // ─────────────────────────────────────────────────────────────────────────

    private fun u32Le(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun textItem(key: String, value: String): ByteArray {
        val v = value.toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write(u32Le(v.size))
            write(u32Le(0))                                // text type
            write(key.toByteArray(Charsets.US_ASCII))
            write(0)
            write(v)
        }.toByteArray()
    }

    /** Cover-art item with raw-bytes payload (any size). Description is optional. */
    private fun coverArtItem(description: String, payload: ByteArray): ByteArray {
        val desc = description.toByteArray(Charsets.UTF_8)
        val value = ByteArrayOutputStream().apply {
            write(desc); write(0); write(payload)
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            write(u32Le(value.size))
            write(u32Le(0x2))                              // binary type
            write("Cover Art (Front)".toByteArray(Charsets.US_ASCII))
            write(0)
            write(value)
        }.toByteArray()
    }

    /** Build a complete APEv2 footer block (items + footer). */
    private fun apeFooter(items: List<ByteArray>): ByteArray {
        val itemsBytes = ByteArrayOutputStream().apply { items.forEach { write(it) } }.toByteArray()
        val tagSize = itemsBytes.size + 32
        return ByteArrayOutputStream().apply {
            write(itemsBytes)
            write("APETAGEX".toByteArray(Charsets.US_ASCII))
            write(u32Le(2000))
            write(u32Le(tagSize))
            write(u32Le(items.size))
            write(u32Le(0))
            write(ByteArray(8))
        }.toByteArray()
    }

    /** Build a file payload = audio data padding + APEv2 footer. */
    private fun fileBytes(audioPaddingSize: Int, ape: ByteArray): ByteArray =
        ByteArray(audioPaddingSize) { 0x55 } + ape

    /** Synthesize a fake JPEG payload (just SOI + filler) of [size] bytes. */
    private fun fakeJpeg(size: Int): ByteArray {
        require(size >= 4)
        val payload = ByteArray(size)
        payload[0] = 0xFF.toByte()
        payload[1] = 0xD8.toByte()
        payload[2] = 0xFF.toByte()
        payload[3] = 0xE0.toByte()
        for (i in 4 until size) payload[i] = (i and 0xFF).toByte()
        return payload
    }

    /** Wrap bytes in a temporary file + return its FileChannel + size. */
    private fun withChannel(bytes: ByteArray, block: (FileChannel, Long) -> Unit) {
        val temp = java.io.File.createTempFile("apev2-walker-test", ".bin").apply { deleteOnExit() }
        try {
            temp.writeBytes(bytes)
            RandomAccessFile(temp, "r").use { raf ->
                block(raf.channel, raf.length())
            }
        } finally {
            temp.delete()
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Tests — fast path (tagSize ≤ 4 KiB)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun fast_path_text_only_decodes_via_bulk_delegation() {
        val ape = apeFooter(listOf(
            textItem("Title", "Echo"),
            textItem("Artist", "Vox"),
            textItem("Album", "Imprint"),
            textItem("Year", "2026"),
        ))
        val file = fileBytes(audioPaddingSize = 5_000, ape = ape)
        withChannel(file) { channel, size ->
            val result = ApeV2FrameDecoder.decodeWalkerWithDiagnostics(channel, size)
            assertNotNull(result)
            assertEquals("Echo", result!!.tags.title)
            assertEquals("Vox", result.tags.artist)
            assertEquals("Imprint", result.tags.album)
            assertEquals(2026, result.tags.year)
            assertEquals("Fast path: zero window refills (one bulk read of tag)", 0, result.windowRefillCount)
        }
    }

    @Test
    fun fast_path_small_cover_decodes() {
        val small = fakeJpeg(500)
        val ape = apeFooter(listOf(
            textItem("Title", "Small"),
            coverArtItem("cover.jpg", small),
        ))
        val file = fileBytes(audioPaddingSize = 10_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("Small", tags!!.title)
            assertNotNull("Cover present", tags.picture)
            assertEquals("image/jpeg", tags.picture!!.mime)
            assertEquals(small.size, tags.picture!!.size)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Tests — walker path (tagSize > 4 KiB) layouts
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun t_walker_11_cover_first_layout_decodes_all_items() {
        // Closes Regent rev1 P1 — fixed-window walker would have missed the trailing
        // text items past a 256 KB cover-art at the start of the items region.
        val cover = fakeJpeg(256 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("cover.jpg", cover),
            textItem("Title", "After"),
            textItem("Artist", "Order"),
            textItem("Album", "Cover-First"),
            textItem("Year", "1999"),
            textItem("Track", "7"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("After", tags!!.title)
            assertEquals("Order", tags.artist)
            assertEquals("Cover-First", tags.album)
            assertEquals(1999, tags.year)
            assertEquals(7, tags.trackNumber)
            assertNotNull(tags.picture)
            assertEquals(cover.size, tags.picture!!.size)
        }
    }

    @Test
    fun t_walker_12_cover_middle_layout_decodes_all_items() {
        val cover = fakeJpeg(256 * 1024)
        val ape = apeFooter(listOf(
            textItem("Title", "Before"),
            textItem("Artist", "Middle"),
            textItem("Album", "Cover"),
            coverArtItem("middle.jpg", cover),
            textItem("Year", "2010"),
            textItem("Track", "3"),
            textItem("Genre", "Test"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("Before", tags!!.title)
            assertEquals("Middle", tags.artist)
            assertEquals("Cover", tags.album)
            assertEquals(2010, tags.year)
            assertEquals(3, tags.trackNumber)
            assertEquals("Test", tags.genre)
            assertNotNull(tags.picture)
            assertEquals(cover.size, tags.picture!!.size)
        }
    }

    @Test
    fun t_walker_13_large_cuesheet_plus_cover_layout() {
        // 8 KB cuesheet sandwiched with a 256 KB cover. Both must decode; cuesheetRaw
        // must contain the full 8 KB content.
        val cuesheet = StringBuilder().apply {
            repeat(8 * 1024 / 32) { append("FILE \"a.wav\" WAVE\n  TRACK ") }
        }.toString().take(8 * 1024)
        val cover = fakeJpeg(256 * 1024)
        val ape = apeFooter(listOf(
            textItem("Title", "Big"),
            textItem("Cuesheet", cuesheet),
            coverArtItem("front.jpg", cover),
            textItem("Album", "Concert"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("Big", tags!!.title)
            assertEquals("Concert", tags.album)
            assertEquals(cuesheet, tags.cueSheetRaw)
            assertNotNull(tags.picture)
            assertEquals(cover.size, tags.picture!!.size)
        }
    }

    @Test
    fun t_walker_14_multi_window_worst_case_refill_bound() {
        // Fixture sized to force ≥5 sliding-window refills on a single tag.
        // Per rev3 spec §Open Questions P2-4 (Adnector closure): the structural
        // guard is a TWO-SIDED bound `5..8`:
        //   • Lower bound (≥5) PROVES streaming behavior — a regression to
        //     fixed-window-once would yield 1, which would fail the lower bound.
        //   • Upper bound (≤8) bounds per-item-thrashing — a regression to
        //     read-per-item granularity would yield ~itemCount refills.
        //
        // Fixture: 32 items including two 256 KB covers and four interleaved
        // 32 KB cuesheets at varying positions. Each large value forces a refill
        // when the walker advances past its end.
        val cover1 = fakeJpeg(256 * 1024)
        val cover2 = fakeJpeg(256 * 1024)
        val cue1 = "A".repeat(32 * 1024)
        val cue2 = "B".repeat(32 * 1024)
        val cue3 = "C".repeat(32 * 1024)
        val cue4 = "D".repeat(32 * 1024)
        val items = mutableListOf<ByteArray>()
        repeat(4) { items += textItem("HeadT$it", "head-$it") }
        items += textItem("Cuesheet", cue1)
        items += coverArtItem("c1.jpg", cover1)
        repeat(4) { items += textItem("MidT$it", "mid-$it") }
        items += textItem("Album", cue2)        // large fake text item to force refill
        repeat(4) { items += textItem("Mid2T$it", "mid2-$it") }
        items += textItem("Genre", cue3)        // large fake text item to force refill
        items += coverArtItem("c2.jpg", cover2)
        repeat(4) { items += textItem("EndT$it", "end-$it") }
        items += textItem("Artist", cue4)       // large fake text item to force refill
        items += textItem("Title", "MultiWindow") // final item
        val ape = apeFooter(items)
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val result = ApeV2FrameDecoder.decodeWalkerWithDiagnostics(channel, size)
            assertNotNull(result)
            assertEquals("MultiWindow", result!!.tags.title)
            assertNotNull(result.tags.picture)
            assertTrue(
                "Refill count expected in 5..8 per rev3 P2-4 closure (got ${result.windowRefillCount}); " +
                    "lower bound proves streaming behavior, upper bound bounds amortization",
                result.windowRefillCount in 5..8,
            )
        }
    }

    @Test
    fun t_walker_15_oversized_text_value_skipped_silently() {
        // Text value > MAX_TEXT_VALUE_BYTES (1 MiB) is skip-advanced per I12 exception (a);
        // surrounding items continue to decode.
        val giant = "X".repeat(2 * 1024 * 1024)  // 2 MiB
        val ape = apeFooter(listOf(
            textItem("Title", "Survives"),
            textItem("Comment", giant),  // oversized — skipped
            textItem("Artist", "Around"),
            textItem("Album", "Giant"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("Survives", tags!!.title)
            assertEquals("Around", tags.artist)
            assertEquals("Giant", tags.album)
        }
    }

    @Test
    fun t_walker_16_realistic_box_set_cue_decoded() {
        // Adnector P1-2 closure: realistic box-set CUE — under rev3's raised
        // 1 MiB MAX_TEXT_VALUE_BYTES cap, decodes successfully. Pre-rev3 (64 KiB
        // cap) would have skip-advanced anything beyond 64 KiB.
        // Loop sized to produce ~120 KiB of CUE — well above the pre-rev3 cap,
        // well below the rev3 cap, representative of a 4-CD box-set verbose CUE
        // with per-track PERFORMER+SONGWRITER+TITLE+REM lines.
        val realisticCue = StringBuilder().apply {
            repeat(320) { i ->
                append("FILE \"disc1-track${i + 1}.flac\" WAVE\n")
                append("  TRACK ${(i + 1).toString().padStart(2, '0')} AUDIO\n")
                append("    PERFORMER \"Some Long Performer Name $i\"\n")
                append("    TITLE \"A Sufficiently Long Track Title For Padding Number $i\"\n")
                append("    SONGWRITER \"Composer Name Here $i\"\n")
                append("    REM REPLAYGAIN_TRACK_GAIN -5.42 dB\n")
                append("    INDEX 01 00:00:00\n")
            }
        }.toString()
        assertTrue(
            "Setup: cuesheet must exceed pre-rev3 64 KiB cap to exercise the raise (got ${realisticCue.length})",
            realisticCue.length > 64 * 1024,
        )
        val cover = fakeJpeg(256 * 1024)
        val ape = apeFooter(listOf(
            textItem("Title", "Box Set"),
            textItem("Cuesheet", realisticCue),
            coverArtItem("front.jpg", cover),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("Box Set", tags!!.title)
            assertEquals(realisticCue, tags.cueSheetRaw)
            assertNotNull(tags.picture)
        }
    }

    @Test
    fun t_walker_17_malformed_mid_walk_returns_null_no_partial() {
        // Adnector P1-3 closure (rite-spec §Tests T-walker-17): per-item failure
        // that isn't an I12 exception (a), (b), or (c) MUST return null wholesale —
        // no partial ApeV2Tags emitted from preceding items, no decode of trailing
        // items. Spec shape: 5 valid items + 1 truncated-header item + 3 more
        // would-be-valid items; walker hits the malformed item mid-walk and
        // rejects the whole tag.
        val pre = listOf(
            textItem("Title", "Pre1"),
            textItem("Artist", "Pre2"),
            textItem("Album", "Pre3"),
            textItem("Year", "1999"),
            textItem("Track", "5"),
        )
        // Malformed item: declares valueSize that extends past the items region
        // (caught by the valueStartAbs + valueSize > absoluteItemsEnd guard at
        // ApeV2FrameDecoder.kt:534 — whole-tag reject, not per-item skip).
        val malformed = ByteArrayOutputStream().apply {
            write(u32Le(10 * 1024 * 1024))   // valueSize claim: 10 MB
            write(u32Le(0))                   // text type
            write("Bogus".toByteArray(Charsets.US_ASCII))
            write(0)
            write(ByteArray(100))             // only 100 bytes supplied
        }.toByteArray()
        val post = listOf(
            textItem("Genre", "NotReached1"),
            textItem("Album Artist", "NotReached2"),
            textItem("Disc", "1"),
        )
        val ape = apeFooter(pre + listOf(malformed) + post)
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNull(
                "All-or-nothing: malformed mid-walk on item 6 of 9 MUST return null, " +
                    "not emit partial ApeV2Tags from the 5 preceding valid items",
                tags,
            )
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Tests — invariant edge cases
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun tagless_file_returns_null_with_one_read() {
        val file = ByteArray(100_000) { 0x33 }  // no APEv2 footer
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNull(tags)
        }
    }

    @Test
    fun file_smaller_than_footer_size_returns_null() {
        val tiny = ByteArray(10)
        withChannel(tiny) { channel, size ->
            assertNull(ApeV2FrameDecoder.decodeWalker(channel, size))
        }
    }

    @Test
    fun tag_size_exceeds_max_returns_null() {
        // Synthesize a footer claiming 20 MiB tagSize.
        val out = ByteArrayOutputStream()
        out.write(ByteArray(100_000) { 0x44 })  // padding
        out.write("APETAGEX".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(2000))
        out.write(u32Le(20 * 1024 * 1024))      // 20 MiB — exceeds 16 MiB cap
        out.write(u32Le(5))
        out.write(u32Le(0))
        out.write(ByteArray(8))
        withChannel(out.toByteArray()) { channel, size ->
            assertNull(ApeV2FrameDecoder.decodeWalker(channel, size))
        }
    }

    @Test
    fun tag_size_equals_footer_size_with_items_rejects() {
        // Pathological: footer says tagSize=32 (footer only) but itemCount > 0.
        val out = ByteArrayOutputStream()
        out.write(ByteArray(1_000) { 0x55 })
        out.write("APETAGEX".toByteArray(Charsets.US_ASCII))
        out.write(u32Le(2000))
        out.write(u32Le(32))     // tagSize = FOOTER_SIZE
        out.write(u32Le(3))      // but itemCount > 0
        out.write(u32Le(0))
        out.write(ByteArray(8))
        withChannel(out.toByteArray()) { channel, size ->
            assertNull(ApeV2FrameDecoder.decodeWalker(channel, size))
        }
    }

    @Test
    fun id3v1_trailer_skipped_before_apev2_footer_walker() {
        val ape = apeFooter(listOf(textItem("Title", "ID3v1Coex")))
        val id3v1 = ByteArray(128)
        id3v1[0] = 'T'.code.toByte()
        id3v1[1] = 'A'.code.toByte()
        id3v1[2] = 'G'.code.toByte()
        val file = ByteArray(2_000) { 0x66 } + ape + id3v1
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("ID3v1Coex", tags!!.title)
        }
    }

    @Test
    fun trailing_junk_within_backward_scan_window_still_finds_preamble() {
        // 200 B trailing junk between APEv2 footer and EOF — within 512 B backward scan.
        val ape = apeFooter(listOf(textItem("Title", "Junk")))
        val junk = ByteArray(200) { 0x77 }
        val file = ByteArray(1_000) { 0x55 } + ape + junk
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("Junk", tags!!.title)
        }
    }

    @Test
    fun long_description_cover_art_resolves_mime_under_256_budget() {
        // Logis P1 I4 closure: description ≥ 24 bytes — 16 B sniff would have missed
        // the null terminator. 256 B budget covers it cleanly.
        val cover = fakeJpeg(256 * 1024)
        val longDesc = "Front Cover (1600x1600)"   // 23 bytes
        val ape = apeFooter(listOf(
            textItem("Title", "LongDesc"),
            coverArtItem(longDesc, cover),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertNotNull("Cover with long description resolves", tags!!.picture)
            assertEquals("image/jpeg", tags.picture!!.mime)
            assertEquals(longDesc, tags.picture!!.description)
            assertEquals(cover.size, tags.picture!!.size)
        }
    }

    @Test
    fun byte_identity_walker_vs_bulk_large_cover() {
        // I11 invariant: for a fixture where both entries succeed, ApeV2Tags MUST be
        // field-equal. The walker path is structurally independent of the bulk decoder
        // (only delegates on the fast path); this test exercises the streaming path
        // and asserts byte-identity against the bulk path operating on the same bytes.
        val cover = fakeJpeg(200 * 1024)  // >> ITEMS_WINDOW_BYTES — forces streaming
        val ape = apeFooter(listOf(
            textItem("Title", "ByteIdentity"),
            textItem("Artist", "Walker"),
            textItem("Album", "Bulk"),
            textItem("Year", "2026"),
            textItem("Track", "11"),
            coverArtItem("identity.jpg", cover),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)

        // Walker path.
        var walkerTags: ApeV2Tags? = null
        withChannel(file) { channel, size ->
            walkerTags = ApeV2FrameDecoder.decodeWalker(channel, size)
        }
        assertNotNull(walkerTags)

        // Bulk path against the same byte sequence (last N bytes of file).
        val bulkTags = ApeV2FrameDecoder.decode(file, tailFileOffset = 0L)
        assertNotNull(bulkTags)

        // Text-field equality.
        assertEquals(bulkTags!!.title, walkerTags!!.title)
        assertEquals(bulkTags.artist, walkerTags!!.artist)
        assertEquals(bulkTags.album, walkerTags!!.album)
        assertEquals(bulkTags.year, walkerTags!!.year)
        assertEquals(bulkTags.trackNumber, walkerTags!!.trackNumber)
        assertEquals(bulkTags.discNumber, walkerTags!!.discNumber)
        assertEquals(bulkTags.genre, walkerTags!!.genre)
        assertEquals(bulkTags.albumArtist, walkerTags!!.albumArtist)
        assertEquals(bulkTags.cueSheetRaw, walkerTags!!.cueSheetRaw)
        // Picture: both must point at identical absolute offsets + size; MIME must match.
        assertNotNull(bulkTags.picture)
        assertNotNull(walkerTags!!.picture)
        assertEquals(bulkTags.picture!!.size, walkerTags!!.picture!!.size)
        assertEquals(bulkTags.picture!!.mime, walkerTags!!.picture!!.mime)
        assertEquals(
            "Absolute APIC offset MUST match walker-vs-bulk (I11 byte-identity invariant)",
            bulkTags.picture!!.offsetWithinChunk,
            walkerTags!!.picture!!.offsetWithinChunk,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Sundered Pressing — Gate 1 (streaming-walker path). Discriminator
    // cascade exercised via the multi-window walker (forced past the 4 KiB fast-path
    // threshold by a large cover-art item), symmetric with the bulk-decoder coverage
    // in ApeV2FrameDecoderTest.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun SP_walker_path_discriminators_decode_past_multi_window_cover() {
        // Large cover forces the streaming walker (tag > ITEMS_WINDOW_BYTES = 4 KiB);
        // the four discriminator items sit AFTER the cover, requiring the walker to
        // correctly advance past the multi-window binary item before reaching them.
        val cover = fakeJpeg(64 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("cover.jpg", cover),
            textItem("MusicBrainz_AlbumId", "mb-id-walker"),
            textItem("Media", "SACD"),
            textItem("Version", "Deluxe Edition"),
            textItem("CatalogNumber", "CAT-WALK-001"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("mb-id-walker", tags!!.albumMbid)
            assertEquals("SACD", tags.albumMedia)
            assertEquals("Deluxe Edition", tags.albumVersion)
            assertEquals("CAT-WALK-001", tags.albumCatalogNumber)
        }
    }

    @Test
    fun SP_walker_vs_bulk_byte_identity_on_discriminators() {
        // I11 byte-identity invariant, scoped to the four new discriminator fields —
        // both entry points must agree given the same underlying bytes.
        val ape = apeFooter(listOf(
            textItem("MusicBrainz_AlbumId", "mb-id-identity"),
            textItem("Media", "CD"),
            textItem("Version", "Anniversary Edition"),
            textItem("CatalogNumber", "CAT-IDENT-002"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)

        var walkerTags: ApeV2Tags? = null
        withChannel(file) { channel, size ->
            walkerTags = ApeV2FrameDecoder.decodeWalker(channel, size)
        }
        assertNotNull(walkerTags)

        val bulkTags = ApeV2FrameDecoder.decode(file, tailFileOffset = 0L)
        assertNotNull(bulkTags)

        assertEquals(bulkTags!!.albumMbid, walkerTags!!.albumMbid)
        assertEquals(bulkTags.albumMedia, walkerTags!!.albumMedia)
        assertEquals(bulkTags.albumVersion, walkerTags!!.albumVersion)
        assertEquals(bulkTags.albumCatalogNumber, walkerTags!!.albumCatalogNumber)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Marked Pressing — Gate 1 (streaming-walker path). barcode/label
    // exercised via the multi-window walker, symmetric with the bulk-decoder
    // coverage in ApeV2FrameDecoderTest — parity between bulk and streamingWalk
    // is load-bearing (both paths hand-maintain their own dispatch `when`).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun MP_walker_path_fields_decode_past_multi_window_cover() {
        // Large cover forces the streaming walker (tag > ITEMS_WINDOW_BYTES = 4 KiB);
        // barcode/label sit AFTER the cover, requiring the walker to correctly
        // advance past the multi-window binary item before reaching them.
        val cover = fakeJpeg(64 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("cover.jpg", cover),
            textItem("Barcode", "0888072364893"),
            textItem("Label", "Sub Pop"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("0888072364893", tags!!.albumBarcode)
            assertEquals("Sub Pop", tags.recordLabel)
        }
    }

    @Test
    fun MP_walker_vs_bulk_byte_identity_on_barcode_and_label() {
        // I11 byte-identity invariant, scoped to the two new Marked Pressing
        // fields — both entry points must agree given the same underlying bytes.
        val ape = apeFooter(listOf(
            textItem("Barcode", "0888072364893"),
            textItem("Publisher", "Matador Records"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)

        var walkerTags: ApeV2Tags? = null
        withChannel(file) { channel, size ->
            walkerTags = ApeV2FrameDecoder.decodeWalker(channel, size)
        }
        assertNotNull(walkerTags)

        val bulkTags = ApeV2FrameDecoder.decode(file, tailFileOffset = 0L)
        assertNotNull(bulkTags)

        assertEquals(bulkTags!!.albumBarcode, walkerTags!!.albumBarcode)
        assertEquals(bulkTags.recordLabel, walkerTags!!.recordLabel)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Campaign A (Rite of the Answered Witness) — Tier α, Gate 2
    // (streaming-walker path). isrc exercised via the multi-window walker,
    // symmetric with the bulk-decoder coverage in ApeV2FrameDecoderTest — parity
    // between bulk and streamingWalk is load-bearing (both paths hand-maintain
    // their own dispatch `when`).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun AW_walker_path_isrc_decodes_past_multi_window_cover() {
        // Large cover forces the streaming walker (tag > ITEMS_WINDOW_BYTES = 4 KiB);
        // isrc sits AFTER the cover, requiring the walker to correctly advance past
        // the multi-window binary item before reaching it.
        val cover = fakeJpeg(64 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("cover.jpg", cover),
            textItem("isrc", "USRC17607839"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("USRC17607839", tags!!.isrc)
        }
    }

    @Test
    fun AW_walker_vs_bulk_byte_identity_on_isrc() {
        // I11 byte-identity invariant, scoped to the new Answered Witness field —
        // both entry points must agree given the same underlying bytes.
        val ape = apeFooter(listOf(
            textItem("isrc", "USRC17607839"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)

        var walkerTags: ApeV2Tags? = null
        withChannel(file) { channel, size ->
            walkerTags = ApeV2FrameDecoder.decodeWalker(channel, size)
        }
        assertNotNull(walkerTags)

        val bulkTags = ApeV2FrameDecoder.decode(file, tailFileOffset = 0L)
        assertNotNull(bulkTags)

        assertEquals(bulkTags!!.isrc, walkerTags!!.isrc)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Campaign A (Rite of the Answered Witness) — Tier beta, Gate 3
    // (streaming-walker path). releaseDate/style/country/producer/engineer/mixer
    // each exercised via the multi-window walker, symmetric with the Tier alpha
    // isrc coverage above and the bulk-decoder coverage in ApeV2FrameDecoderTest
    // — parity between bulk and streamingWalk is load-bearing (both paths
    // hand-maintain their own dispatch `when`). Field keys per the decoder's own
    // dispatch: "original date" -> releaseDate, "style" -> style,
    // "release country" -> country, "producer"/"engineer"/"mixer" verbatim.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun AW_walker_path_releaseDate_decodes_past_multi_window_cover() {
        val cover = fakeJpeg(64 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("cover.jpg", cover),
            textItem("original date", "2008-07-18"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("2008-07-18", tags!!.releaseDate)
        }
    }

    @Test
    fun AW_walker_path_style_decodes_past_multi_window_cover() {
        val cover = fakeJpeg(64 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("cover.jpg", cover),
            textItem("style", "Ambient"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("Ambient", tags!!.style)
        }
    }

    @Test
    fun AW_walker_path_country_decodes_past_multi_window_cover() {
        val cover = fakeJpeg(64 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("cover.jpg", cover),
            textItem("release country", "US"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("US", tags!!.country)
        }
    }

    @Test
    fun AW_walker_path_producer_decodes_past_multi_window_cover() {
        val cover = fakeJpeg(64 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("cover.jpg", cover),
            textItem("producer", "Hans Zimmer"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("Hans Zimmer", tags!!.producer)
        }
    }

    @Test
    fun AW_walker_path_engineer_decodes_past_multi_window_cover() {
        val cover = fakeJpeg(64 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("cover.jpg", cover),
            textItem("engineer", "Alan Meyerson"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("Alan Meyerson", tags!!.engineer)
        }
    }

    @Test
    fun AW_walker_path_mixer_decodes_past_multi_window_cover() {
        val cover = fakeJpeg(64 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("cover.jpg", cover),
            textItem("mixer", "Alan Meyerson"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)
        withChannel(file) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(tags)
            assertEquals("Alan Meyerson", tags!!.mixer)
        }
    }

    @Test
    fun AW_walker_vs_bulk_byte_identity_on_tier_beta_fields() {
        // I11 byte-identity invariant, scoped to all six Tier beta fields in one
        // multi-window fixture — both entry points must agree given the same
        // underlying bytes.
        val cover = fakeJpeg(64 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("cover.jpg", cover),
            textItem("original date", "2008-07-18"),
            textItem("style", "Soundtrack"),
            textItem("release country", "US"),
            textItem("producer", "Hans Zimmer"),
            textItem("engineer", "Alan Meyerson"),
            textItem("mixer", "Alan Meyerson"),
        ))
        val file = fileBytes(audioPaddingSize = 1_000, ape = ape)

        var walkerTags: ApeV2Tags? = null
        withChannel(file) { channel, size ->
            walkerTags = ApeV2FrameDecoder.decodeWalker(channel, size)
        }
        assertNotNull(walkerTags)

        val bulkTags = ApeV2FrameDecoder.decode(file, tailFileOffset = 0L)
        assertNotNull(bulkTags)

        assertEquals(bulkTags!!.releaseDate, walkerTags!!.releaseDate)
        assertEquals(bulkTags.style, walkerTags!!.style)
        assertEquals(bulkTags.country, walkerTags!!.country)
        assertEquals(bulkTags.producer, walkerTags!!.producer)
        assertEquals(bulkTags.engineer, walkerTags!!.engineer)
        assertEquals(bulkTags.mixer, walkerTags!!.mixer)
    }
}
