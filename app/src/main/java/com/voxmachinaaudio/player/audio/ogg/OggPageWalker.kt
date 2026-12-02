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

import java.io.InputStream

/**
 * Minimal OGG page reader that reassembles logical-bitstream packets from OGG pages.
 *
 * Implements the Ogg framing layer (RFC 3533) at the subset needed for metadata extraction:
 *  - Reads OGG page headers to identify capture patterns (`OggS`).
 *  - Reassembles spanning packets (continued pages) into contiguous byte arrays.
 *  - Returns at most [maxPackets] complete packets from the first logical bitstream
 *    encountered (serial number of the first page is locked).
 *
 * The **first two packets** of an OGG stream carry identification and comment headers
 * for Vorbis, Opus and Ogg-FLAC, so [maxPackets]=2 is the minimum required for tag extraction.
 * For Vorbis the comment header is packet 2; for Opus it is also packet 2; for Ogg-FLAC
 * packet 1 is the mapping header holding STREAMINFO and packet 2 is, by the mapping's rule,
 * the VORBIS_COMMENT metadata block.
 *
 * **OGG page structure (per RFC 3533 §6):**
 * ```
 *   capture_pattern  (4 bytes)  "OggS"
 *   version          (1 byte)   0x00
 *   header_type      (1 byte)   flags: 0x01=continued, 0x02=bos, 0x04=eos
 *   granule_position (8 bytes)  LE int64
 *   bitstream_serial (4 bytes)  LE int32
 *   page_sequence    (4 bytes)  LE int32
 *   checksum         (4 bytes)  CRC32 (not verified here)
 *   segment_count    (1 byte)
 *   segment_table    (segment_count bytes) lace values
 *   page_body        (sum of segment_table bytes)
 * ```
 *
 * **Lacing:** segments of 255 bytes indicate continuation; a segment < 255 terminates a
 * packet. A segment of exactly 0 bytes terminates an empty (zero-length) packet.
 *
 * **Never throws.** Returns an empty list on any parse error or truncated stream.
 */
object OggPageWalker {

    private val CAPTURE = byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte())

    private const val HEADER_FLAG_CONTINUED = 0x01
    private const val HEADER_FLAG_BOS = 0x02

    /**
     * Read [maxPackets] complete OGG packets from [stream].
     *
     * @param stream     sequential [InputStream] positioned at the start of an OGG bitstream.
     * @param maxPackets maximum number of complete packets to collect and return.
     * @return list of complete packet byte arrays, up to [maxPackets] entries.
     *         Empty list on any error.
     */
    fun readPackets(stream: InputStream, maxPackets: Int = 2): List<ByteArray> {
        return try {
            readPacketsInternal(stream, maxPackets)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun readPacketsInternal(stream: InputStream, maxPackets: Int): List<ByteArray> {
        val packets = mutableListOf<ByteArray>()
        // Accumulates segments for the current (possibly spanning) packet.
        val currentPacket = mutableListOf<ByteArray>()
        // Serial number of the first BOS page; we lock onto it and ignore other streams.
        var lockedSerial: Int? = null

        while (packets.size < maxPackets) {
            val page = readPage(stream) ?: break

            // Lock onto the first serial seen.
            if (lockedSerial == null) {
                lockedSerial = page.serialNumber
            } else if (page.serialNumber != lockedSerial) {
                // Different logical bitstream — skip this page's body (already consumed).
                continue
            }

            // Distribute the page body into segments per lace table.
            var bodyOffset = 0
            for (i in page.segmentTable.indices) {
                val segLen = page.segmentTable[i].toInt() and 0xFF
                val seg = page.body.sliceArray(bodyOffset until bodyOffset + segLen)
                bodyOffset += segLen
                currentPacket.add(seg)

                if (segLen < 255) {
                    val fullPacket = if (currentPacket.size == 1) {
                        currentPacket[0]
                    } else {
                        val size = currentPacket.sumOf { it.size }
                        val buf = ByteArray(size)
                        var off = 0
                        for (s in currentPacket) {
                            s.copyInto(buf, off)
                            off += s.size
                        }
                        buf
                    }
                    currentPacket.clear()
                    packets.add(fullPacket)
                    if (packets.size >= maxPackets) break
                }
            }

            if (page.isEos) break
        }

        return packets
    }


    private data class OggPage(
        val serialNumber: Int,
        val isContinued: Boolean,
        val isBos: Boolean,
        val isEos: Boolean,
        val segmentTable: ByteArray,
        val body: ByteArray,
    )

    /**
     * Read and return the next OGG page from [stream], consuming all header + body bytes.
     * Returns null on truncation, bad magic, bad version, or I/O error.
     */
    private fun readPage(stream: InputStream): OggPage? {
        val capture = stream.readExact(4) ?: return null
        if (!capture.contentEquals(CAPTURE)) return null

        // version (1) + header_type (1) + granule_position (8) + serial (4) + sequence (4) + crc (4) + segment_count (1)
        val fixedRest = stream.readExact(23) ?: return null
        val version = fixedRest[0].toInt() and 0xFF
        if (version != 0) return null

        val headerType = fixedRest[1].toInt() and 0xFF
        val isContinued = (headerType and HEADER_FLAG_CONTINUED) != 0
        val isBos = (headerType and HEADER_FLAG_BOS) != 0
        val isEos = (headerType and 0x04) != 0

        // serial number at bytes [10:13] of fixedRest (after version+headerType+granule(8))
        val serial = leInt32(fixedRest, 10)
        val segmentCount = fixedRest[22].toInt() and 0xFF

        val segmentTable = stream.readExact(segmentCount) ?: return null

        val bodyLen = segmentTable.sumOf { it.toInt() and 0xFF }
        val body = stream.readExact(bodyLen) ?: return null

        return OggPage(
            serialNumber = serial,
            isContinued = isContinued,
            isBos = isBos,
            isEos = isEos,
            segmentTable = segmentTable,
            body = body,
        )
    }

    private fun leInt32(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)

    private fun InputStream.readExact(n: Int): ByteArray? {
        if (n == 0) return ByteArray(0)
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val read = read(buf, off, n - off)
            if (read < 0) return null
            off += read
        }
        return buf
    }
}
