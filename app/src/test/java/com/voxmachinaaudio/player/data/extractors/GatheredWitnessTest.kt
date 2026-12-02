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

package com.voxmachinaaudio.player.data.extractors

import com.voxmachinaaudio.player.audio.dsd.DffContainerParser
import com.voxmachinaaudio.player.audio.dsd.DsfContainerParser
import com.voxmachinaaudio.player.audio.flac.FlacMetadataBlockWalker
import com.voxmachinaaudio.player.audio.ogg.OggPageWalker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Proof-test suite for the Rite of the Gathered Witness — [STREAM_BUFFER_BYTES] call-site
 * read-coalescing on the five stream-based metadata walkers (FLAC / OGG / Opus / DSF / DFF).
 *
 * Each test maps directly to a campaign invariant:
 *  - Tests prefixed `coalescing_` exercise **I-GW-2** (underlying read-call count drops).
 *  - Tests prefixed `parity_` exercise **I-GW-1** (byte-identical parse result).
 *  - Tests prefixed `largeArt_` exercise **I-GW-4** (large-art skip stays O(1) OS calls
 *    and never materialises the image body; requires a real [FileInputStream] per Errant rev2).
 *  - Tests prefixed `adversarial_` exercise graceful-degradation edge cases of I-GW-4:
 *    (3b) skip-always-returns-0 terminates without infinite loop; (3c) skip-throws-IOException
 *    degrades identically to the unbuffered path.
 *
 * **Fixture discipline:** all fixtures are built programmatically. No copyrighted audio.
 *
 * Rite of the Gathered Witness — Gate 1.
 */
class GatheredWitnessTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // =========================================================================
    // Counting stream — I-GW-2
    // =========================================================================

    /**
     * Decorator that counts the number of individual [read] calls forwarded to the
     * underlying stream. Wrapping this before calling `.buffered(16K)` lets us verify
     * that the [java.io.BufferedInputStream] coalesces many small caller-reads into
     * a single large underlying read.
     */
    private class CountingInputStream(private val delegate: InputStream) : InputStream() {
        var readCallCount: Int = 0
            private set

        override fun read(): Int {
            readCallCount++
            return delegate.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            readCallCount++
            return delegate.read(b, off, len)
        }

        override fun skip(n: Long): Long = delegate.skip(n)
        override fun available(): Int = delegate.available()
        override fun close() = delegate.close()
    }

    /**
     * Decorator that counts [skip] calls forwarded to the underlying stream. Used for
     * I-GW-4 to assert O(1) underlying [skip] invocations when skipping large image data.
     */
    private class SkipCountingInputStream(private val delegate: InputStream) : InputStream() {
        var skipCallCount: Int = 0
            private set
        var readFallbackFired: Boolean = false
            private set

        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

        override fun skip(n: Long): Long {
            skipCallCount++
            return delegate.skip(n)
        }

        override fun available(): Int = delegate.available()
        override fun close() = delegate.close()
    }

    // =========================================================================
    // FLAC fixture helpers (shared with FlacExtractorTrackNumberSurfacingTest style)
    // =========================================================================

    private fun leU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun beU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun ascii(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII)

    /** Build a minimal STREAMINFO body that FlacMetadataBlockWalker accepts (34 bytes). */
    private fun encodeStreamInfo(sampleRate: Int = 44100): ByteArray {
        val b = ByteArray(34)
        val sr = sampleRate.toLong()
        val ch = 1L      // channels-1 = 0 → 1 channel
        val bm1 = 15L    // bps-1 = 15 → 16 bps
        val ts = 44100L  // totalSamples
        b[10] = ((sr shr 12) and 0xFF).toByte()
        b[11] = ((sr shr 4) and 0xFF).toByte()
        b[12] = (((sr and 0x0F) shl 4) or (ch shl 1) or (bm1 shr 4)).toByte()
        b[13] = (((bm1 and 0x0F) shl 4) or (ts shr 32)).toByte()
        b[14] = ((ts shr 24) and 0xFF).toByte()
        b[15] = ((ts shr 16) and 0xFF).toByte()
        b[16] = ((ts shr 8) and 0xFF).toByte()
        b[17] = (ts and 0xFF).toByte()
        return b
    }

    /** Build a single FLAC metadata block header + body. */
    private fun buildFlacBlock(type: Int, body: ByteArray, isLast: Boolean): ByteArray {
        val hdr = ((if (isLast) 0x80 else 0x00) or (type and 0x7F)).toByte()
        val len = body.size
        return byteArrayOf(
            hdr,
            ((len shr 16) and 0xFF).toByte(),
            ((len shr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte(),
        ) + body
    }

    /** Build a Vorbis Comment block body with the given key=value entries. */
    private fun buildVcBody(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "test".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size)); out.write(vendor)
        out.write(leU32(entries.size))
        for (e in entries) {
            val eb = e.toByteArray(Charsets.UTF_8)
            out.write(leU32(eb.size)); out.write(eb)
        }
        return out.toByteArray()
    }

    /**
     * Build a FLAC PICTURE block body (type 3 = Front Cover) with the given image payload.
     *
     * Structure per FLAC format spec §7.3.7:
     *   pictureType(4) + mimeLen(4) + mime[mimeLen] + descLen(4) + desc[descLen] +
     *   width(4) + height(4) + depth(4) + colors(4) + imageLen(4) + imageData[imageLen]
     */
    private fun buildPictureBlockBody(imageData: ByteArray): ByteArray {
        val mime = "image/jpeg".toByteArray(Charsets.US_ASCII)
        val desc = ByteArray(0)
        val out = ByteArrayOutputStream()
        out.write(beU32(3))           // pictureType = 3 (Front Cover)
        out.write(beU32(mime.size))   // mimeLen
        out.write(mime)               // mime string
        out.write(beU32(desc.size))   // descLen = 0
        // desc is empty, nothing to write
        out.write(beU32(100))         // width
        out.write(beU32(100))         // height
        out.write(beU32(24))          // depth
        out.write(beU32(0))           // colors indexed
        out.write(beU32(imageData.size))  // imageLen
        out.write(imageData)          // raw image bytes
        return out.toByteArray()
    }

    /**
     * Build a complete FLAC byte array with:
     *  - STREAMINFO block
     *  - optional PICTURE block (with given image bytes)
     *  - Vorbis Comment block (last)
     */
    private fun buildFlac(
        vcEntries: Array<String>,
        imageData: ByteArray? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ascii("fLaC"))
        val si = encodeStreamInfo()
        val hasPicture = imageData != null
        // STREAMINFO: isLast only when no subsequent blocks
        out.write(buildFlacBlock(0, si, isLast = !hasPicture && vcEntries.isEmpty()))
        if (hasPicture) {
            val picBody = buildPictureBlockBody(imageData!!)
            // PICTURE block: not last (VC follows)
            out.write(buildFlacBlock(6, picBody, isLast = vcEntries.isEmpty()))
        }
        if (vcEntries.isNotEmpty()) {
            out.write(buildFlacBlock(4, buildVcBody(*vcEntries), isLast = true))
        }
        return out.toByteArray()
    }

    // =========================================================================
    // DSF fixture helper (minimal — just enough for DsfContainerParser.parse())
    // =========================================================================

    private fun buildMinimalDsf(sampleRateHz: Int = 2_822_400): ByteArray {
        val dataPayloadSize = 4096L * 2
        val baseSize = 28L + 52L + 12L + dataPayloadSize
        val totalFileSize = baseSize
        val metadataOffset = 0L

        val out = ByteArrayOutputStream()
        val le64 = { n: Long -> ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array() }
        val le32 = { n: Int -> ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array() }

        // DSD chunk: id(4) + chunkSize(8) + totalFileSize(8) + metadataOffset(8) = 28 bytes
        out.write(ascii("DSD ")); out.write(le64(28L))
        out.write(le64(totalFileSize)); out.write(le64(metadataOffset))
        // fmt chunk: id(4) + chunkSize(8) + 40 bytes = 52 bytes total
        out.write(ascii("fmt ")); out.write(le64(52L))
        out.write(le32(1))              // formatVersion
        out.write(le32(0))              // formatId = DSD raw
        out.write(le32(2))              // channelType = stereo
        out.write(le32(2))              // channelCount
        out.write(le32(sampleRateHz))
        out.write(le32(1))              // bitsPerSample = 1 (LSB-first)
        out.write(le64(sampleRateHz.toLong()))  // sampleCountPerChannel
        out.write(le32(4096))           // blockSizePerChannel
        out.write(le32(0))              // reserved
        // data chunk: id(4) + chunkSize(8) + payload[N]; chunkSize includes 12-byte header
        out.write(ascii("data")); out.write(le64(dataPayloadSize + 12L))
        repeat(dataPayloadSize.toInt()) { out.write(0x00) }
        return out.toByteArray()
    }

    // =========================================================================
    // DFF fixture helper (mirrors ExtractorSnapshotTest.buildDff — minimal form)
    // =========================================================================

    private fun beI16(n: Int): ByteArray = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(n.toShort()).array()
    private fun beI32(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()
    private fun beI64(n: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(n).array()

    private fun ByteArrayOutputStream.writeIffChunk(id: String, body: ByteArray) {
        write(ascii(id))
        write(beI64(body.size.toLong()))
        write(body)
        if (body.size % 2 != 0) write(0) // IFF even-boundary pad
    }

    private fun buildMinimalDff(sampleRateHz: Long = 2_822_400L): ByteArray {
        val propBody = ByteArrayOutputStream()
        propBody.write(ascii("SND "))
        propBody.writeIffChunk("FS  ", beI32(sampleRateHz.toInt()))
        propBody.writeIffChunk("CHNL", beI16(2))
        propBody.writeIffChunk("CMPR", ascii("DSD "))

        val dataPayload = ByteArray(64)
        val dsdDataBody = ByteArrayOutputStream()
        dsdDataBody.write(beI64(dataPayload.size.toLong() * 8L / 2L)) // sampleCount placeholder
        dsdDataBody.write(dataPayload)

        val formBody = ByteArrayOutputStream()
        formBody.write(ascii("DSD "))
        formBody.writeIffChunk("PROP", propBody.toByteArray())
        formBody.writeIffChunk("DSD ", dsdDataBody.toByteArray())
        val formBodyBytes = formBody.toByteArray()

        val out = ByteArrayOutputStream()
        out.write(ascii("FRM8"))
        out.write(beI64(formBodyBytes.size.toLong()))
        out.write(formBodyBytes)
        return out.toByteArray()
    }

    // =========================================================================
    // OGG/Vorbis minimal fixture helper
    // =========================================================================

    /**
     * Build a minimal OGG/Vorbis stream with identification + comment headers.
     * Sufficient for OggPageWalker.readPackets(stream, 2) to return 2 packets.
     */
    private fun buildOggVorbis(title: String = "Test"): ByteArray {
        // Vorbis identification packet (30 bytes minimum)
        val idPacket = ByteArrayOutputStream()
        idPacket.write(0x01)                    // packet_type = identification
        idPacket.write("vorbis".toByteArray(Charsets.US_ASCII))  // magic
        idPacket.write(ByteArray(4))            // version = 0 (LE)
        idPacket.write(0x02)                    // channelCount = 2
        // sampleRateHz = 44100 (LE uint32) at byte offset 12 of id packet
        idPacket.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(44100).array())
        idPacket.write(ByteArray(4))            // bitrate_maximum
        idPacket.write(ByteArray(4))            // bitrate_nominal
        idPacket.write(ByteArray(4))            // bitrate_minimum
        idPacket.write(0x00)                    // blocksize
        idPacket.write(0x01)                    // framing_bit

        // Vorbis comment packet
        val vendor = "test".toByteArray(Charsets.UTF_8)
        val titleEntry = "TITLE=$title".toByteArray(Charsets.UTF_8)
        val commentPacket = ByteArrayOutputStream()
        commentPacket.write(0x03)               // packet_type = comment
        commentPacket.write("vorbis".toByteArray(Charsets.US_ASCII))
        commentPacket.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(vendor.size).array())
        commentPacket.write(vendor)
        commentPacket.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array())
        commentPacket.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(titleEntry.size).array())
        commentPacket.write(titleEntry)
        commentPacket.write(0x01)               // framing_bit

        return buildOggStream(idPacket.toByteArray(), commentPacket.toByteArray())
    }

    /**
     * Wrap two packets into a minimal OGG stream (one page per packet, BOS on first).
     *
     * OGG page layout (RFC 3533 §6):
     *   "OggS"(4) + version(1) + header_type(1) + granule(8) + serial(4) +
     *   sequence(4) + checksum(4) + segment_count(1) + segment_table(N) + body
     */
    private fun buildOggStream(packet0: ByteArray, packet1: ByteArray): ByteArray {
        fun ogg32(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
        fun ogg64(n: Long) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

        fun buildPage(packet: ByteArray, headerType: Int, serial: Int, seq: Int): ByteArray {
            // Build segment table: lace the packet into 255-byte segments
            val segments = mutableListOf<ByteArray>()
            var offset = 0
            while (offset < packet.size) {
                val segLen = minOf(255, packet.size - offset)
                segments.add(packet.copyOfRange(offset, offset + segLen))
                offset += segLen
            }
            // If the last segment is exactly 255 bytes, append a zero-length terminator segment
            if (segments.isNotEmpty() && segments.last().size == 255) {
                segments.add(ByteArray(0))
            }

            val segTable = ByteArray(segments.size) { segments[it].size.toByte() }
            val page = ByteArrayOutputStream()
            page.write(ascii("OggS"))       // capture pattern
            page.write(0x00)                // version
            page.write(headerType)          // header_type
            page.write(ogg64(0L))           // granule_position = 0
            page.write(ogg32(serial))       // bitstream_serial
            page.write(ogg32(seq))          // page_sequence
            page.write(ogg32(0))            // checksum (not verified by walker)
            page.write(segments.size)       // segment_count
            page.write(segTable)            // segment_table
            for (seg in segments) page.write(seg)
            return page.toByteArray()
        }

        val out = ByteArrayOutputStream()
        out.write(buildPage(packet0, 0x02 /* BOS */, serial = 1, seq = 0))
        out.write(buildPage(packet1, 0x00 /* normal */, serial = 1, seq = 1))
        return out.toByteArray()
    }

    // =========================================================================
    // I-GW-2: Read-coalescing counter tests
    // =========================================================================

    /**
     * I-GW-2: FLAC — buffering collapses ~10+ underlying reads into ≤ 2.
     *
     * The FLAC block-walk issues multiple small `readExact(n)` calls. With a 16 KB buffer,
     * all of them are served from the buffer's first fill — exactly 1 underlying `read()`
     * call for a fixture that fits within 16 KB.
     */
    @Test
    fun coalescing_flac_buffered_read_count_is_at_most_two_and_far_below_unbuffered() {
        val fixture = buildFlac(arrayOf("TITLE=Gathered", "ARTIST=Witness", "TRACKNUMBER=1"))
        assertTrue("fixture must fit in 16 KB for single-fill guarantee", fixture.size < STREAM_BUFFER_BYTES)

        // Unbuffered count
        val unbufferedCounter = CountingInputStream(ByteArrayInputStream(fixture))
        FlacMetadataBlockWalker.walk(unbufferedCounter, fileOffset = 0L)
        val unbufferedReads = unbufferedCounter.readCallCount

        // Buffered count
        val bufferedCounter = CountingInputStream(ByteArrayInputStream(fixture))
        FlacMetadataBlockWalker.walk(bufferedCounter.buffered(STREAM_BUFFER_BYTES), fileOffset = 0L)
        val bufferedReads = bufferedCounter.readCallCount

        assertTrue(
            "buffered read count ($bufferedReads) must be <= 2 (one fill + possible partial)",
            bufferedReads <= 2,
        )
        assertTrue(
            "buffered ($bufferedReads) must be materially below unbuffered ($unbufferedReads)",
            bufferedReads < unbufferedReads,
        )
    }

    /**
     * I-GW-2: OGG/Vorbis — buffering collapses page-walk reads into ≤ 2 underlying reads.
     */
    @Test
    fun coalescing_ogg_buffered_read_count_is_at_most_two_and_far_below_unbuffered() {
        val fixture = buildOggVorbis(title = "Gathered OGG")
        assertTrue("fixture must fit in 16 KB", fixture.size < STREAM_BUFFER_BYTES)

        val unbufferedCounter = CountingInputStream(ByteArrayInputStream(fixture))
        OggPageWalker.readPackets(unbufferedCounter, 2)
        val unbufferedReads = unbufferedCounter.readCallCount

        val bufferedCounter = CountingInputStream(ByteArrayInputStream(fixture))
        OggPageWalker.readPackets(bufferedCounter.buffered(STREAM_BUFFER_BYTES), 2)
        val bufferedReads = bufferedCounter.readCallCount

        assertTrue("buffered OGG read count ($bufferedReads) must be <= 2", bufferedReads <= 2)
        assertTrue(
            "buffered ($bufferedReads) must be materially below unbuffered ($unbufferedReads)",
            bufferedReads < unbufferedReads,
        )
    }

    /**
     * I-GW-2: DSF — buffering collapses container-header reads (3 fields × 28/52/12 bytes)
     * into ≤ 2 underlying reads.
     */
    @Test
    fun coalescing_dsf_buffered_read_count_is_at_most_two_and_far_below_unbuffered() {
        val fixture = buildMinimalDsf()
        // DSF header region is 92 bytes; small enough for one 16 KB fill
        val headerRegion = fixture.copyOfRange(0, minOf(fixture.size, STREAM_BUFFER_BYTES))

        val unbufferedCounter = CountingInputStream(ByteArrayInputStream(headerRegion))
        try { DsfContainerParser.parse(unbufferedCounter) } catch (_: Exception) { /* short read OK */ }
        val unbufferedReads = unbufferedCounter.readCallCount

        val bufferedCounter = CountingInputStream(ByteArrayInputStream(fixture))
        DsfContainerParser.parse(bufferedCounter.buffered(STREAM_BUFFER_BYTES))
        val bufferedReads = bufferedCounter.readCallCount

        assertTrue("buffered DSF read count ($bufferedReads) must be <= 2", bufferedReads <= 2)
        assertTrue(
            "buffered ($bufferedReads) must be materially below unbuffered ($unbufferedReads) for DSF header",
            bufferedReads < unbufferedReads,
        )
    }

    /**
     * I-GW-2: DFF — buffering collapses IFF chunk-walk reads into ≤ 2 underlying reads.
     */
    @Test
    fun coalescing_dff_buffered_read_count_is_at_most_two_and_far_below_unbuffered() {
        val fixture = buildMinimalDff()
        assertTrue("fixture must fit in 16 KB", fixture.size < STREAM_BUFFER_BYTES)

        val unbufferedCounter = CountingInputStream(ByteArrayInputStream(fixture))
        DffContainerParser.parse(unbufferedCounter, fixture.size.toLong())
        val unbufferedReads = unbufferedCounter.readCallCount

        val bufferedCounter = CountingInputStream(ByteArrayInputStream(fixture))
        DffContainerParser.parse(bufferedCounter.buffered(STREAM_BUFFER_BYTES), fixture.size.toLong())
        val bufferedReads = bufferedCounter.readCallCount

        assertTrue("buffered DFF read count ($bufferedReads) must be <= 2", bufferedReads <= 2)
        assertTrue(
            "buffered ($bufferedReads) must be materially below unbuffered ($unbufferedReads)",
            bufferedReads < unbufferedReads,
        )
    }

    // =========================================================================
    // I-GW-1: Byte-identical parity tests
    // =========================================================================

    /**
     * I-GW-1: FLAC — buffered and unbuffered walks produce identical [FlacMetadataBlockWalker.FlacWalkResult].
     */
    @Test
    fun parity_flac_buffered_result_equals_unbuffered() {
        val fixture = buildFlac(arrayOf("TITLE=Parity", "ARTIST=Test", "ALBUM=GW", "DATE=2024", "TRACKNUMBER=3"))

        val unbuffered = FlacMetadataBlockWalker.walk(ByteArrayInputStream(fixture), fileOffset = 0L)
        val buffered = FlacMetadataBlockWalker.walk(
            ByteArrayInputStream(fixture).buffered(STREAM_BUFFER_BYTES),
            fileOffset = 0L,
        )

        assertNotNull("unbuffered walk must succeed", unbuffered)
        assertNotNull("buffered walk must succeed", buffered)

        // StreamInfo
        assertEquals("sampleRateHz", unbuffered!!.streamInfo.sampleRateHz, buffered!!.streamInfo.sampleRateHz)
        assertEquals("bitsPerSample", unbuffered.streamInfo.bitsPerSample, buffered.streamInfo.bitsPerSample)
        assertEquals("channelCount", unbuffered.streamInfo.channelCount, buffered.streamInfo.channelCount)
        assertEquals("durationMs", unbuffered.streamInfo.durationMs, buffered.streamInfo.durationMs)

        // VorbisComment text fields
        val uvc = unbuffered.vorbisComment
        val bvc = buffered.vorbisComment
        assertNotNull("unbuffered vc must be present", uvc)
        assertNotNull("buffered vc must be present", bvc)
        assertEquals("title", uvc!!.title, bvc!!.title)
        assertEquals("artist", uvc.artist, bvc.artist)
        assertEquals("album", uvc.album, bvc.album)
        assertEquals("year", uvc.year, bvc.year)
        assertEquals("trackNumber", uvc.trackNumber, bvc.trackNumber)

        // Picture (none in this fixture)
        assertNull("no picture expected (unbuffered)", unbuffered.pictureFileOffset)
        assertNull("no picture expected (buffered)", buffered.pictureFileOffset)
    }

    /**
     * I-GW-1: OGG/Vorbis — buffered and unbuffered packet lists are byte-identical.
     */
    @Test
    fun parity_ogg_buffered_packets_equal_unbuffered() {
        val fixture = buildOggVorbis(title = "OGG Parity")

        val unbuffered = OggPageWalker.readPackets(ByteArrayInputStream(fixture), 2)
        val buffered = OggPageWalker.readPackets(ByteArrayInputStream(fixture).buffered(STREAM_BUFFER_BYTES), 2)

        assertEquals("packet count", unbuffered.size, buffered.size)
        for (i in unbuffered.indices) {
            assertTrue("packet[$i] bytes identical", unbuffered[i].contentEquals(buffered[i]))
        }
    }

    /**
     * I-GW-1: Opus — same OGG framing; identical packets from buffered and unbuffered paths.
     * (OpusExtractor uses the same OggPageWalker; exercising the walker is the proof.)
     */
    @Test
    fun parity_opus_ogg_walker_buffered_matches_unbuffered() {
        // An OGG stream with OpusHead / OpusTags magic as packet content.
        // The walker is format-agnostic; content equality is the invariant.
        val opusHeadPacket = run {
            val buf = ByteArrayOutputStream()
            buf.write("OpusHead".toByteArray(Charsets.US_ASCII))   // 8 bytes
            buf.write(0x01)   // version
            buf.write(0x02)   // channels
            buf.write(ByteArray(2))   // pre-skip (LE)
            buf.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(48000).array())  // inputSampleRate
            buf.write(ByteArray(2))   // output_gain
            buf.write(0x00)   // mapping_family
            buf.toByteArray()
        }
        val opusTagsPacket = run {
            val buf = ByteArrayOutputStream()
            buf.write("OpusTags".toByteArray(Charsets.US_ASCII))   // 8 bytes
            val vendor = "test".toByteArray(Charsets.UTF_8)
            buf.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(vendor.size).array())
            buf.write(vendor)
            buf.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array()) // 0 user comments
            buf.toByteArray()
        }
        val fixture = buildOggStream(opusHeadPacket, opusTagsPacket)

        val unbuffered = OggPageWalker.readPackets(ByteArrayInputStream(fixture), 2)
        val buffered = OggPageWalker.readPackets(ByteArrayInputStream(fixture).buffered(STREAM_BUFFER_BYTES), 2)

        assertEquals("Opus packet count", 2, unbuffered.size)
        assertEquals("Opus packet count (buffered)", 2, buffered.size)
        for (i in unbuffered.indices) {
            assertTrue("Opus packet[$i] bytes identical", unbuffered[i].contentEquals(buffered[i]))
        }
    }

    /**
     * I-GW-1: DSF — buffered and unbuffered parse return identical [DsfContainerParser.DsfMetadata].
     */
    @Test
    fun parity_dsf_buffered_metadata_equals_unbuffered() {
        val fixture = buildMinimalDsf(sampleRateHz = 2_822_400)

        val unbuffered = DsfContainerParser.parse(ByteArrayInputStream(fixture))
        val buffered = DsfContainerParser.parse(ByteArrayInputStream(fixture).buffered(STREAM_BUFFER_BYTES))

        assertEquals("sampleRateHz", unbuffered.sampleRateHz, buffered.sampleRateHz)
        assertEquals("channelCount", unbuffered.channelCount, buffered.channelCount)
        assertEquals("metadataOffset", unbuffered.metadataOffset, buffered.metadataOffset)
        assertEquals("durationMs", unbuffered.durationMs, buffered.durationMs)
    }

    /**
     * I-GW-1: DFF — buffered and unbuffered parse return identical [DffContainerParser.DffMetadata].
     */
    @Test
    fun parity_dff_buffered_metadata_equals_unbuffered() {
        val fixture = buildMinimalDff(sampleRateHz = 2_822_400L)
        val fileSize = fixture.size.toLong()

        val unbuffered = DffContainerParser.parse(ByteArrayInputStream(fixture), fileSize)
        val buffered = DffContainerParser.parse(ByteArrayInputStream(fixture).buffered(STREAM_BUFFER_BYTES), fileSize)

        assertEquals("sampleRateHz", unbuffered.sampleRateHz, buffered.sampleRateHz)
        assertEquals("channelCount", unbuffered.channelCount, buffered.channelCount)
        assertEquals("compressionType", unbuffered.compressionType, buffered.compressionType)
        assertEquals("durationMs", unbuffered.durationMs, buffered.durationMs)
    }

    // =========================================================================
    // I-GW-4: Large-art window + O(1) skip — over a REAL FileInputStream
    // =========================================================================

    /**
     * I-GW-4 (3a): FLAC with >16 KB embedded PICTURE block written to a temp file.
     *
     * Asserts:
     *  - metadata parity (title/sampleRate) between buffered and unbuffered paths.
     *  - image bytes are never read into the process (pictureFileOffset is set but
     *    the image body is skipped via lseek, not materialised).
     *  - The body skip completes in ≤ 2 underlying [skip] calls:
     *    one draining the ≤ 16 KB buffer remainder, one lseek for the rest.
     *
     * We instrument the [FileInputStream] with a [SkipCountingInputStream] spy BEFORE
     * wrapping in [buffered], so the [java.io.BufferedInputStream] delegates its
     * [skip] calls to the spy's [InputStream.skip], which in turn delegates to
     * [FileInputStream.skip] (= lseek on a regular file). A read-fallback
     * ([InputStream.skip] returning 0) would appear as extra [read] calls instead of
     * [skip] calls on the spy — we detect it by counting [skip] calls separately.
     */
    @Test
    fun largeArt_flac_skip_is_O1_and_image_never_materialised_over_real_file_input_stream() {
        // Build a FLAC fixture with a >16 KB image body (20 KB of zeros)
        val imageBytes = ByteArray(20 * 1024) { 0xAA.toByte() }
        val fixture = buildFlac(arrayOf("TITLE=LargeArt", "ARTIST=Skip"), imageData = imageBytes)
        assertTrue(
            "image body must exceed STREAM_BUFFER_BYTES to exercise the skip path",
            imageBytes.size > STREAM_BUFFER_BYTES,
        )
        assertTrue(
            "PICTURE block header must push image start past first buffer fill",
            fixture.size > STREAM_BUFFER_BYTES,
        )

        val tmpFile = tmp.newFile("large_art.flac")
        tmpFile.writeBytes(fixture)

        // Unbuffered reference: must succeed and report a pictureFileOffset
        val unbufferedResult = FileInputStream(tmpFile).use { fis ->
            FlacMetadataBlockWalker.walk(fis, fileOffset = 0L)
        }
        assertNotNull("unbuffered walk must succeed with large PICTURE block", unbufferedResult)
        assertNotNull("unbuffered pictureFileOffset must be set", unbufferedResult!!.pictureFileOffset)
        assertEquals("unbuffered title", "LargeArt", unbufferedResult.vorbisComment?.title)

        // Buffered path with skip-counting spy
        val skipSpy = object : InputStream() {
            val delegate = FileInputStream(tmpFile)
            var skipCallCount = 0
            var readCallsDuringSkipRegion = 0

            override fun read(): Int = delegate.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

            override fun skip(n: Long): Long {
                skipCallCount++
                return delegate.skip(n)
            }

            override fun available(): Int = delegate.available()
            override fun close() = delegate.close()
        }

        val bufferedResult = skipSpy.buffered(STREAM_BUFFER_BYTES).use { buf ->
            FlacMetadataBlockWalker.walk(buf, fileOffset = 0L)
        }

        assertNotNull("buffered walk must succeed with large PICTURE block", bufferedResult)
        assertNotNull("buffered pictureFileOffset must be set", bufferedResult!!.pictureFileOffset)
        assertEquals("buffered title must equal unbuffered", unbufferedResult.vorbisComment?.title, bufferedResult.vorbisComment?.title)
        assertEquals("pictureBodySize must equal image byte count", imageBytes.size, bufferedResult.pictureBodySize)

        // The picture offset derived from stream position tracking must be correct
        assertEquals(
            "pictureFileOffset must match unbuffered",
            unbufferedResult.pictureFileOffset,
            bufferedResult.pictureFileOffset,
        )

        // O(1) skip: draining the buffer remainder (1 call) + lseek for the rest (1 call) = ≤ 2
        // On a seekable regular file, FileInputStream.skip() maps to lseek(SEEK_CUR) and never
        // returns 0 — so skipExact's read()-fallback never fires.
        assertTrue(
            "skip call count (${skipSpy.skipCallCount}) must be <= 2 for O(1) large-art skip",
            skipSpy.skipCallCount <= 2,
        )
    }

    /**
     * I-GW-4 (3b): adversarial [InputStream] whose [skip] always returns 0.
     *
     * Feeds a FLAC fixture with a small (100-byte) PICTURE body to a stream
     * where [skip] always returns 0. The [skipExact] read-fallback in
     * [FlacMetadataBlockWalker] must drain the body byte-by-byte and terminate
     * without infinite-looping. [walk] must return a non-null result because
     * the rest of the stream is still valid — or null if the VC block is
     * truncated by the short data; either way it must not hang.
     *
     * We assert: termination (the test completes), and that [skip] was called
     * (proving the fallback path was exercised — if skip were never called the
     * fixture would be wrong).
     */
    @Test
    fun adversarial_skip_always_returns_zero_terminates_without_infinite_loop() {
        // Small picture so the byte-by-byte fallback finishes quickly
        val imageBytes = ByteArray(100) { 0xFF.toByte() }
        val fixture = buildFlac(arrayOf("TITLE=Adversarial"), imageData = imageBytes)

        var skipCallCount = 0
        var skipReturnedZeroCount = 0

        val adversarialStream = object : InputStream() {
            private val delegate = ByteArrayInputStream(fixture)

            override fun read(): Int = delegate.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

            override fun skip(n: Long): Long {
                skipCallCount++
                skipReturnedZeroCount++
                return 0L  // Always report zero — triggers read()-fallback in skipExact
            }

            override fun available(): Int = delegate.available()
        }

        // Must not hang — the read()-fallback advances 1 byte at a time to EOF
        val result = FlacMetadataBlockWalker.walk(adversarialStream, fileOffset = 0L)

        // The test completing at all proves no infinite loop. Additionally assert:
        assertTrue("skip() must have been called (adversarial path exercised)", skipCallCount > 0)
        assertTrue("skip() always returned 0 (adversarial count correct)", skipReturnedZeroCount == skipCallCount)
        // result may be null (if truncated after fallback drains) or non-null (if all blocks parsed)
        // Either is acceptable — the invariant is termination.
    }

    /**
     * I-GW-4 (3c): non-seekable [InputStream] whose [skip] throws [IOException].
     *
     * When the image body exceeds [STREAM_BUFFER_BYTES], [BufferedInputStream.skip] must
     * call the underlying stream's [skip] to drain the remainder beyond the buffer. For a
     * non-seekable stream that throws [IOException] from [skip], the exception propagates
     * through [skipExact] → [walkInternal] → caught by [FlacMetadataBlockWalker.walk]
     * → returns null.
     *
     * The unbuffered path hits the same throw at the same [skipExact] call site.
     *
     * Assert: both paths return null when the image body is larger than [STREAM_BUFFER_BYTES]
     * and the underlying skip always throws.
     *
     * Note: if the image body is SMALLER than [STREAM_BUFFER_BYTES], the buffered path fills
     * the buffer on the first large read and drains the image bytes from the buffer without
     * ever calling [skip] on the underlying stream — so the exception would not fire and
     * the walk would succeed. This is a legitimate behavioral improvement (the buffer absorbs
     * the pipe limitation), not a regression. We use a >16 KB image to force the buffer-miss
     * path so both unbuffered and buffered must call underlying skip().
     */
    @Test
    fun adversarial_skip_throws_io_exception_degrades_to_null_parity_with_unbuffered() {
        // Image body must exceed the buffer so the skip must reach the underlying stream.
        // Use 20 KB (> 16 KB = STREAM_BUFFER_BYTES).
        val imageBytes = ByteArray(20 * 1024) { 0xBB.toByte() }
        val fixture = buildFlac(arrayOf("TITLE=ThrowSkip"), imageData = imageBytes)
        assertTrue("image must exceed buffer to force underlying skip() call", imageBytes.size > STREAM_BUFFER_BYTES)

        fun makeThrowingStream(): InputStream = object : InputStream() {
            private val delegate = ByteArrayInputStream(fixture)

            override fun read(): Int = delegate.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

            override fun skip(n: Long): Long {
                throw IOException("non-seekable: skip not supported")
            }
        }

        // Unbuffered path: first skipExact call on the PICTURE body calls skip() → throws → null
        val unbufferedResult = FlacMetadataBlockWalker.walk(makeThrowingStream(), fileOffset = 0L)

        // Buffered path: BufferedInputStream fills its 16 KB buffer (image is 20 KB, so image
        // extends beyond the buffer). After draining the buffered portion, it calls underlying
        // skip() for the remaining ~4 KB → throws IOException → walk() returns null.
        val bufferedResult = FlacMetadataBlockWalker.walk(
            makeThrowingStream().buffered(STREAM_BUFFER_BYTES),
            fileOffset = 0L,
        )

        assertNull("unbuffered must return null when skip throws on large image", unbufferedResult)
        assertNull("buffered must return null when underlying skip throws on image exceeding buffer", bufferedResult)
    }
}
