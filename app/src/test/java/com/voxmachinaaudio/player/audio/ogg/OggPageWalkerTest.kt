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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Unit tests for [OggPageWalker].
 *
 * All OGG streams are synthesized inline per RFC 3533 §6.
 * OGG page header layout:
 *   "OggS" (4) | version=0 (1) | headerType (1) | granule (8 LE) | serial (4 LE) |
 *   seqno (4 LE) | crc (4 LE) | segmentCount (1) | segmentTable (segmentCount bytes) |
 *   body (sum-of-segments bytes)
 *
 * Coverage:
 *  - EMPTY           : no pages → empty list.
 *  - SINGLE_PAGE     : single page with one complete packet.
 *  - TWO_PACKETS     : two packets on one page (two segments each < 255).
 *  - SPANNING_PACKET : packet spans two pages (segment=255 continuation).
 *  - MAX_PACKETS     : stops after [maxPackets] packets.
 *  - BAD_MAGIC       : returns empty list on capture-pattern mismatch.
 *  - BAD_VERSION     : returns empty list on version != 0.
 *  - MULTI_SEGMENT   : single packet split across multiple segments on one page.
 *
 * Campaign of the Honored Witnesses — G2.
 */
class OggPageWalkerTest {

    // -------------------------------------------------------------------------
    // Page builder
    // -------------------------------------------------------------------------

    private fun leI32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun leI64(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

    /**
     * Build a single OGG page.
     *
     * [segments] is a list of byte arrays — each array is one segment.
     * Each segment longer than 254 bytes will be split at 255-byte boundaries automatically
     * if [autoLace] is true; otherwise each element is treated as exactly one segment
     * (caller must pre-split manually or keep under 255 bytes).
     *
     * For simplicity in tests, pass [segments] with each < 255 bytes unless you want a
     * spanning scenario.
     *
     * To terminate a packet: last segment in the packet must be < 255 bytes.
     * To continue a packet onto the next page: last segment must be 255 bytes.
     */
    private fun buildPage(
        headerType: Int = 0x02,  // BOS by default
        serial: Int = 1,
        granule: Long = 0L,
        seqno: Int = 0,
        segments: List<ByteArray>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        // Capture
        out.write("OggS".toByteArray(Charsets.US_ASCII))
        // version + headerType
        out.write(0)
        out.write(headerType)
        // granule (8 bytes LE)
        out.write(leI64(granule))
        // serial (4 bytes LE)
        out.write(leI32(serial))
        // seqno (4 bytes LE)
        out.write(leI32(seqno))
        // crc (4 bytes, zero — walker does not verify CRC)
        out.write(ByteArray(4))
        // segment count
        out.write(segments.size)
        // segment table: length of each segment
        for (s in segments) out.write(s.size)
        // body
        for (s in segments) out.write(s)
        return out.toByteArray()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return out.toByteArray()
    }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun EMPTY_stream_returnsEmptyList() {
        val result = OggPageWalker.readPackets(ByteArrayInputStream(ByteArray(0)), 2)
        assertTrue(result.isEmpty())
    }

    @Test
    fun SINGLE_PAGE_single_packet() {
        val packetData = "hello-ogg".toByteArray(Charsets.US_ASCII)
        val stream = buildPage(segments = listOf(packetData))
        val packets = OggPageWalker.readPackets(ByteArrayInputStream(stream), 1)
        assertEquals(1, packets.size)
        assertTrue(packets[0].contentEquals(packetData))
    }

    @Test
    fun TWO_PACKETS_on_single_page() {
        val p1 = "packet-one".toByteArray(Charsets.US_ASCII)
        val p2 = "packet-two".toByteArray(Charsets.US_ASCII)
        val stream = buildPage(segments = listOf(p1, p2))
        val packets = OggPageWalker.readPackets(ByteArrayInputStream(stream), 2)
        assertEquals(2, packets.size)
        assertTrue(packets[0].contentEquals(p1))
        assertTrue(packets[1].contentEquals(p2))
    }

    @Test
    fun MAX_PACKETS_stops_after_limit() {
        val p1 = "packet-one".toByteArray(Charsets.US_ASCII)
        val p2 = "packet-two".toByteArray(Charsets.US_ASCII)
        val p3 = "packet-three".toByteArray(Charsets.US_ASCII)
        val stream = buildPage(segments = listOf(p1, p2, p3))
        val packets = OggPageWalker.readPackets(ByteArrayInputStream(stream), 2)
        assertEquals(2, packets.size)
    }

    @Test
    fun SPANNING_PACKET_two_pages_reassembled() {
        // A packet that spans two pages:
        // Page 1: one segment of exactly 255 bytes (continuation indicator)
        // Page 2: one segment of < 255 bytes (packet terminator)
        val part1 = ByteArray(255) { it.toByte() }  // continuation segment
        val part2 = "END".toByteArray(Charsets.US_ASCII)  // terminator segment
        val page1 = buildPage(headerType = 0x02, serial = 1, seqno = 0, segments = listOf(part1))
        val page2 = buildPage(headerType = 0x01, serial = 1, seqno = 1, granule = 0L, segments = listOf(part2))
        val stream = concat(page1, page2)
        val packets = OggPageWalker.readPackets(ByteArrayInputStream(stream), 1)
        assertEquals(1, packets.size)
        val expected = part1 + part2
        assertTrue(packets[0].contentEquals(expected))
    }

    @Test
    fun BAD_MAGIC_returnsEmptyList() {
        val bad = "BADD".toByteArray(Charsets.US_ASCII) + ByteArray(60)
        val result = OggPageWalker.readPackets(ByteArrayInputStream(bad), 2)
        assertTrue(result.isEmpty())
    }

    @Test
    fun BAD_VERSION_returnsEmptyList() {
        val out = ByteArrayOutputStream()
        out.write("OggS".toByteArray(Charsets.US_ASCII))
        out.write(1)  // version = 1, invalid (must be 0)
        out.write(ByteArray(100))
        val result = OggPageWalker.readPackets(ByteArrayInputStream(out.toByteArray()), 2)
        assertTrue(result.isEmpty())
    }

    @Test
    fun MULTI_SEGMENT_packet_merged() {
        // A single packet delivered as 3 segments (100 + 100 + 50 bytes)
        // Since 100 < 255, each segment terminates a packet separately — 3 separate packets
        // unless we use a segment of 255 to signal continuation.
        // For merging, we need: seg1=255 (continuation), seg2=255 (continuation), seg3=50 (terminator)
        val seg1 = ByteArray(255) { 0x01 }
        val seg2 = ByteArray(255) { 0x02 }
        val seg3 = ByteArray(50)  { 0x03 }
        val stream = buildPage(segments = listOf(seg1, seg2, seg3))
        val packets = OggPageWalker.readPackets(ByteArrayInputStream(stream), 1)
        assertEquals(1, packets.size)
        assertEquals(255 + 255 + 50, packets[0].size)
        // Verify content: first 255 bytes = 0x01, next 255 = 0x02, last 50 = 0x03
        assertTrue(packets[0].slice(0..254).all { it == 0x01.toByte() })
        assertTrue(packets[0].slice(255..509).all { it == 0x02.toByte() })
        assertTrue(packets[0].slice(510..559).all { it == 0x03.toByte() })
    }

    @Test
    fun EMPTY_SEGMENT_produces_empty_packet() {
        // A segment of 0 bytes terminates an empty packet
        val p1 = "real-packet".toByteArray(Charsets.US_ASCII)
        val stream = buildPage(segments = listOf(ByteArray(0), p1))
        val packets = OggPageWalker.readPackets(ByteArrayInputStream(stream), 2)
        assertEquals(2, packets.size)
        assertEquals(0, packets[0].size)
        assertTrue(packets[1].contentEquals(p1))
    }
}
