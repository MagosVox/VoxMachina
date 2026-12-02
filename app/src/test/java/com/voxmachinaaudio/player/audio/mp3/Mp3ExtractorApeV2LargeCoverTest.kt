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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * MP3-side tests for the latent niche corpus where APEv2 carries large embedded
 * cover-art AND ID3v2 is absent or unusable — the conditions under which
 * [Mp3Extractor]'s lazy-tail cascade reaches the APEv2 walker. Rev2 walker
 * resolves; pre-rite 64 KiB tail would silently drop.
 *
 * Exercises the new `ape: ApeV2Tags?` parameter on [Mp3Extractor.decodeFromBuffers]
 * (OQ5 option-(a)-extended): production path supplies the pre-decoded walker
 * output directly.
 *
 * Rite of the Whole Tag — 2026-05-16.
 */
class Mp3ExtractorApeV2LargeCoverTest {

    private fun u32Le(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun textItem(key: String, value: String): ByteArray {
        val v = value.toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write(u32Le(v.size)); write(u32Le(0))
            write(key.toByteArray(Charsets.US_ASCII)); write(0); write(v)
        }.toByteArray()
    }

    private fun coverArtItem(description: String, payload: ByteArray): ByteArray {
        val desc = description.toByteArray(Charsets.UTF_8)
        val value = ByteArrayOutputStream().apply { write(desc); write(0); write(payload) }.toByteArray()
        return ByteArrayOutputStream().apply {
            write(u32Le(value.size)); write(u32Le(0x2))
            write("Cover Art (Front)".toByteArray(Charsets.US_ASCII)); write(0); write(value)
        }.toByteArray()
    }

    private fun apeFooter(items: List<ByteArray>): ByteArray {
        val itemsBytes = ByteArrayOutputStream().apply { items.forEach { write(it) } }.toByteArray()
        val tagSize = itemsBytes.size + 32
        return ByteArrayOutputStream().apply {
            write(itemsBytes)
            write("APETAGEX".toByteArray(Charsets.US_ASCII))
            write(u32Le(2000)); write(u32Le(tagSize)); write(u32Le(items.size)); write(u32Le(0))
            write(ByteArray(8))
        }.toByteArray()
    }

    private fun fakeJpeg(size: Int): ByteArray {
        val p = ByteArray(size)
        p[0] = 0xFF.toByte(); p[1] = 0xD8.toByte(); p[2] = 0xFF.toByte(); p[3] = 0xE0.toByte()
        for (i in 4 until size) p[i] = (i and 0xFF).toByte()
        return p
    }

    private fun withChannel(bytes: ByteArray, block: (FileChannel, Long) -> Unit) {
        val temp = java.io.File.createTempFile("mp3-walker", ".bin").apply { deleteOnExit() }
        try {
            temp.writeBytes(bytes)
            RandomAccessFile(temp, "r").use { raf -> block(raf.channel, raf.length()) }
        } finally {
            temp.delete()
        }
    }

    private val noProbe: FidelityProbeResult? = null

    @Test
    fun apev2_only_mp3_large_cover_resolves_text_and_picture() {
        // Pre-rite: tagSize > 64 KiB → itemsStart < 0 → null → MP3 reported blank.
        // Post-rite: walker resolves; picture witness records absolute offset.
        val cover = fakeJpeg(256 * 1024)
        val ape = apeFooter(listOf(
            textItem("Title", "APE Tagged"),
            textItem("Artist", "Foobar Output"),
            textItem("Album", "Niche Cohort"),
            textItem("Year", "2024"),
            coverArtItem("cover.jpg", cover),
        ))
        val mp3Bytes = ByteArray(50_000) { 0x33 } + ape  // fake audio + ape footer
        withChannel(mp3Bytes) { channel, size ->
            val apeTags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(apeTags)
            val meta = Mp3Extractor.decodeFromBuffers(
                head = null,           // no ID3v2
                tail = null,           // production path: ape supplied directly
                tailFileOffset = 0L,
                stem = "test-track",
                mimeType = "audio/mpeg",
                probeResult = noProbe,
                ape = apeTags,
                id3v1 = null,
            )
            assertEquals("APE Tagged", meta.title)
            assertEquals("Foobar Output", meta.artist)
            assertEquals("Niche Cohort", meta.album)
            assertEquals(2024, meta.year)
            assertNotNull(meta.apicOffset)
            assertEquals(cover.size, meta.apicSize)
        }
    }

    @Test
    fun apev2_text_only_no_cover_resolves_walker_path() {
        // Walker path for APEv2-only-text MP3. ID3v2 absent; ID3v1 absent.
        val ape = apeFooter(listOf(
            textItem("Title", "Text-Only APE"),
            textItem("Artist", "Tagger"),
        ))
        val mp3Bytes = ByteArray(10_000) { 0x44 } + ape
        withChannel(mp3Bytes) { channel, size ->
            val apeTags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(apeTags)
            val meta = Mp3Extractor.decodeFromBuffers(
                head = null, tail = null, tailFileOffset = 0L,
                stem = "t", mimeType = "audio/mpeg", probeResult = noProbe,
                ape = apeTags, id3v1 = null,
            )
            assertEquals("Text-Only APE", meta.title)
            assertEquals("Tagger", meta.artist)
            assertNull("No cover present", meta.apicOffset)
        }
    }

    @Test
    fun backward_compat_tail_path_still_works_for_existing_test_fixtures() {
        // OQ5 option-(a)-extended: existing test fixtures pass `tail` byte arrays;
        // decodeFromBuffers must continue to decode via the bulk path when ape == null.
        @Suppress("DEPRECATION")
        val ape = apeFooter(listOf(
            textItem("Title", "Bulk-Path"),
            textItem("Artist", "Legacy"),
        ))
        // Construct a "tail" containing just the APEv2 block — emulates the pre-rite
        // 64 KiB tail-window read pattern.
        val tail = ape
        val meta = Mp3Extractor.decodeFromBuffers(
            head = null, tail = tail, tailFileOffset = 0L,
            stem = "x", mimeType = "audio/mpeg", probeResult = noProbe,
            // Critically: ape = null + id3v1 = null → backward-compat tail path fires.
        )
        assertEquals("Bulk-Path", meta.title)
        assertEquals("Legacy", meta.artist)
    }

    @Test
    fun production_path_pre_decoded_takes_precedence_over_tail_when_both_supplied() {
        // Defense-in-depth: if a caller supplies both `ape` and `tail`, the pre-decoded
        // `ape` wins (production callers always supply `ape`; test fixtures supply
        // `tail`; mixed should never happen but the contract is "ape wins").
        val productionApe = apeFooter(listOf(textItem("Title", "Production")))
        val testTail = apeFooter(listOf(textItem("Title", "TestFixture")))
        val productionApeTags = withChannelAndDecode(productionApe)
        assertNotNull(productionApeTags)
        val meta = Mp3Extractor.decodeFromBuffers(
            head = null,
            tail = testTail,
            tailFileOffset = 0L,
            stem = "x", mimeType = "audio/mpeg", probeResult = noProbe,
            ape = productionApeTags,
            id3v1 = null,
        )
        assertEquals(
            "Pre-decoded `ape` parameter takes precedence over `tail` byte-array",
            "Production",
            meta.title,
        )
    }

    private fun withChannelAndDecode(apeBytes: ByteArray): com.voxmachinaaudio.player.data.ApeV2Tags? {
        var tags: com.voxmachinaaudio.player.data.ApeV2Tags? = null
        withChannel(ByteArray(100) { 0x77 } + apeBytes) { channel, size ->
            tags = ApeV2FrameDecoder.decodeWalker(channel, size)
        }
        return tags
    }
}
