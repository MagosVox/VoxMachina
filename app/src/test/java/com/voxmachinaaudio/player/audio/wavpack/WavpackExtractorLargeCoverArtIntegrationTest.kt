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

package com.voxmachinaaudio.player.audio.wavpack

import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.data.ApeV2FrameDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Integration test for the streaming-walker path through [WavpackExtractor.buildMetadata]
 * — proves the chain `decodeWalker → ApeV2Tags → buildMetadata → TrackMetadata` on
 * real PFD-style I/O (temporary file + [FileChannel]) across the three load-bearing
 * cover-art layouts that rev1's fixed-window walker would have failed on:
 *
 *  - **Cover at end** (John Mayer corpus shape): 5 text items + 256 KB cover.
 *  - **Cover at start**: 256 KB cover + 5 text items (foobar2000 some configurations).
 *  - **Cover in middle**: 3 text + cover + 3 text (mp3tag round-trip).
 *
 * All three were silently broken pre-rite (the 64 KiB tail window dropped everything
 * once the cover-bearing tagSize exceeded 64 KiB). Post-rite, the streaming walker
 * handles all three identically.
 *
 * Rite of the Whole Tag — closes the field-active defect on John Mayer DSD-WavPack
 * album (2026-05-16 Regent surfacing).
 */
class WavpackExtractorLargeCoverArtIntegrationTest {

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

    private fun dsdProbe() = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = 2,
        sampleCountPerChannel = 81_360_384L * 8L,
        dsdRate = DsdRate.DSD64,
        durationMs = 230_613L,
        blockSizePerChannel = 4096,
        dataOffset = 0L,
        dataSize = 0L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        bitOrder = DsdBitOrder.MSB_FIRST,
        compressionType = "WVDSD",
    )

    private fun withChannel(bytes: ByteArray, block: (FileChannel, Long) -> Unit) {
        val temp = java.io.File.createTempFile("wv-integ", ".wv").apply { deleteOnExit() }
        try {
            temp.writeBytes(bytes)
            RandomAccessFile(temp, "r").use { raf -> block(raf.channel, raf.length()) }
        } finally {
            temp.delete()
        }
    }

    @Test
    fun layout_cover_at_end_john_mayer_corpus_shape() {
        // 5 text items followed by 256 KB cover — the John Mayer corpus shape that
        // surfaced the defect 2026-05-16.
        val cover = fakeJpeg(256 * 1024)
        val ape = apeFooter(listOf(
            textItem("Title", "No Such Thing"),
            textItem("Artist", "John Mayer"),
            textItem("Album", "Room For Squares"),
            textItem("Year", "2001"),
            textItem("Track", "1"),
            coverArtItem("cover.jpg", cover),
        ))
        val fileBytes = ByteArray(1_000) { 0x55 } + ape
        withChannel(fileBytes) { channel, size ->
            val apeTags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull("Walker decodes John Mayer corpus shape", apeTags)
            val meta = WavpackExtractor.buildMetadata(
                streamInfo = dsdProbe(),
                ape = apeTags,
                mmr = null,
                stem = "01 No Such Thing",
                mimeType = "audio/x-wavpack",
            )
            assertEquals("No Such Thing", meta.title)
            assertEquals("John Mayer", meta.artist)
            assertEquals("Room For Squares", meta.album)
            assertEquals(2001, meta.year)
            assertEquals(1, meta.trackNumber)
            assertNotNull("Cover APIC offset resolves", meta.apicOffset)
            assertEquals(cover.size, meta.apicSize)
            assertEquals("WVDSD", meta.compressionType)
        }
    }

    @Test
    fun layout_cover_at_start_decodes_trailing_text() {
        val cover = fakeJpeg(256 * 1024)
        val ape = apeFooter(listOf(
            coverArtItem("front.jpg", cover),
            textItem("Title", "First Cover"),
            textItem("Artist", "Then Text"),
            textItem("Album", "Layout B"),
            textItem("Year", "2020"),
        ))
        val fileBytes = ByteArray(1_000) { 0x55 } + ape
        withChannel(fileBytes) { channel, size ->
            val apeTags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(apeTags)
            val meta = WavpackExtractor.buildMetadata(
                streamInfo = dsdProbe(), ape = apeTags, mmr = null,
                stem = "x", mimeType = "audio/x-wavpack",
            )
            assertEquals("First Cover", meta.title)
            assertEquals("Then Text", meta.artist)
            assertEquals("Layout B", meta.album)
            assertEquals(2020, meta.year)
            assertNotNull(meta.apicOffset)
            assertEquals(cover.size, meta.apicSize)
        }
    }

    @Test
    fun layout_cover_in_middle_decodes_text_on_both_sides() {
        val cover = fakeJpeg(256 * 1024)
        val ape = apeFooter(listOf(
            textItem("Title", "Before Cover"),
            textItem("Artist", "Middle"),
            textItem("Album", "Layout C"),
            coverArtItem("middle.jpg", cover),
            textItem("Year", "2015"),
            textItem("Track", "9"),
        ))
        val fileBytes = ByteArray(1_000) { 0x55 } + ape
        withChannel(fileBytes) { channel, size ->
            val apeTags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNotNull(apeTags)
            val meta = WavpackExtractor.buildMetadata(
                streamInfo = dsdProbe(), ape = apeTags, mmr = null,
                stem = "y", mimeType = "audio/x-wavpack",
            )
            assertEquals("Before Cover", meta.title)
            assertEquals("Middle", meta.artist)
            assertEquals("Layout C", meta.album)
            assertEquals(2015, meta.year)
            assertEquals(9, meta.trackNumber)
            assertNotNull(meta.apicOffset)
            assertEquals(cover.size, meta.apicSize)
        }
    }
}
