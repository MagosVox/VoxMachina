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

package com.voxmachinaaudio.player.audio.flac

import com.voxmachinaaudio.player.data.VorbisCommentDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Unit tests for [FlacMetadataBlockWalker].
 *
 * All fixtures are synthesized inline. FLAC binary layout per spec §7.1:
 *   - 4-byte magic `fLaC`
 *   - Sequence of metadata blocks: [isLast(1)|type(7)][bodyLen(24-BE)][body...]
 *   - STREAMINFO block type 0 is mandatory and must be first.
 *
 * STREAMINFO field layout (34 bytes, MSB-first):
 *   [0:1]   minBlockSize (16 bits)
 *   [2:3]   maxBlockSize (16 bits)
 *   [4:6]   minFrameSize (24 bits)
 *   [7:9]   maxFrameSize (24 bits)
 *   [10:12+nibble] sampleRate (20 bits)
 *   [nibble+3bits] channels-1 (3 bits)
 *   [5bits] bitsPerSample-1 (5 bits)
 *   [36bits] totalSamples (36 bits)
 *   [16 bytes] MD5
 *
 * Coverage:
 *  - MAGIC_MISMATCH  : returns null on bad magic.
 *  - STREAMINFO_ONLY : walks a single-block FLAC; extracts sampleRate/channels/bps/duration.
 *  - VORBIS_COMMENT  : walks STREAMINFO + VORBIS_COMMENT; tags extracted.
 *  - NO_VORBIS_COMMENT: vorbisComment field is null when no VC block present.
 *  - PICTURE_OFFSET  : pictureFileOffset correctly computed.
 *  - CUESHEET_BLOCK  : cueSheetRaw from block type 5 (ISO-8859-1 passthrough).
 *  - CUESHEET_WINS   : CUESHEET block overrides VC CUESHEET= tag.
 *  - TRUNCATED       : returns null on mid-stream truncation.
 *  - DURATION_MATH   : durationMs = totalSamples * 1000 / sampleRate.
 *
 * Rite of the Lean Census — G2 additions:
 *  - G2-T1 (flac_picture_walker_output_bit_identical): 2 MiB synthetic JPEG, offset matches golden.
 *  - G2-T2 (flac_picture_walker_no_full_body_read_on_large_payload): 8 MiB body, assertions A+B+C+D.
 *  - G2-T3 (flac_picture_walker_mime_overflow_guard_fires): mimeLen > bytesRemaining → null.
 *  - G2-T4 (flac_picture_walker_desc_overflow_guard_fires): descLen > bytesRemaining → null.
 *  - G2-T5 (flac_picture_walker_imagedata_overflow_guard_fires): imageDataLen > bytesRemaining → null.
 *  - G2-T6 (flac_picture_walker_two_picture_blocks_first_wins): block1=type0, block2=type3; records block1.
 *
 * Campaign of the Honored Witnesses — G2.
 */
class FlacMetadataBlockWalkerTest {

    // -------------------------------------------------------------------------
    // STREAMINFO fixture encoding
    // -------------------------------------------------------------------------

    /**
     * Encode a STREAMINFO body (34 bytes) for the given audio properties.
     * Supports sampleRate up to 655350, channelCount 1..8, bitsPerSample 4..32,
     * totalSamples up to 2^36-1.
     */
    private fun encodeStreamInfo(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        totalSamples: Long,
    ): ByteArray {
        // 34 bytes, all zero-initialized (minBlockSize=maxBlockSize=minFrame=maxFrame=MD5=0)
        val b = ByteArray(34)
        // bytes 10-12+nibble: sampleRate (20 bits), channels-1 (3 bits), bps-1 (5 bits)
        // Layout bytes 10..17 (bigrams of bit fields):
        // byte10 = sr[19:12]
        // byte11 = sr[11:4]
        // byte12 = sr[3:0]<<4 | ch-1 <<1 | bps-1>>4
        // byte13 = (bps-1 & 0x0F)<<4 | totalSamples>>32
        // bytes14-17 = totalSamples lower 32 bits (BE)
        val sr = sampleRate.toLong()
        val ch = (channels - 1).toLong()
        val bm1 = (bitsPerSample - 1).toLong()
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

    // -------------------------------------------------------------------------
    // FLAC stream builder
    // -------------------------------------------------------------------------

    private inner class FlacBuilder {
        private val out = ByteArrayOutputStream()
        private var lastBlockSealed = false

        init {
            out.write("fLaC".toByteArray(Charsets.US_ASCII))
        }

        /** Append a metadata block. [isLast] marks the final block in the chain. */
        fun block(type: Int, body: ByteArray, isLast: Boolean = false): FlacBuilder {
            check(!lastBlockSealed) { "Cannot add blocks after isLast=true" }
            val headerByte = ((if (isLast) 0x80 else 0x00) or (type and 0x7F)).toByte()
            val len = body.size
            out.write(headerByte.toInt())
            out.write((len shr 16) and 0xFF)
            out.write((len shr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(body)
            if (isLast) lastBlockSealed = true
            return this
        }

        fun streamInfo(
            sampleRate: Int = 44100,
            channels: Int = 2,
            bitsPerSample: Int = 16,
            totalSamples: Long = 44100L,  // 1 second default
            isLast: Boolean = false,
        ) = block(0, encodeStreamInfo(sampleRate, channels, bitsPerSample, totalSamples), isLast)

        fun vorbisComment(vararg entries: String, isLast: Boolean = false): FlacBuilder {
            val body = buildVorbisCommentBody(*entries)
            return block(4, body, isLast)
        }

        fun cuesheetBlock(data: ByteArray, isLast: Boolean = false) = block(5, data, isLast)

        fun pictureBlock(body: ByteArray, isLast: Boolean = false) = block(6, body, isLast)

        /**
         * Append a PICTURE block with a properly-structured header per FLAC spec §7.3.7:
         *   4 bytes: pictureType
         *   4 bytes: mimeLen (BE) + mimeBytes
         *   4 bytes: descLen (BE) + descBytes
         *   16 bytes: width(4)+height(4)+depth(4)+colors(4)
         *   4 bytes: imageDataLen (BE) + imageBytes
         *
         * [imageBytes] must be the raw image content (e.g. JPEG/PNG magic bytes).
         * [FlacMetadataBlockWalker] walks this header to compute the exact offset of [imageBytes].
         */
        fun pictureBlockStructured(
            imageBytes: ByteArray,
            mime: String = "image/jpeg",
            pictureType: Int = 3,
            isLast: Boolean = false,
        ): FlacBuilder {
            val mimeB = mime.toByteArray(Charsets.US_ASCII)
            val out = ByteArrayOutputStream()
            // picture type (4 bytes BE)
            out.write(byteArrayOf(
                ((pictureType shr 24) and 0xFF).toByte(),
                ((pictureType shr 16) and 0xFF).toByte(),
                ((pictureType shr 8) and 0xFF).toByte(),
                (pictureType and 0xFF).toByte(),
            ))
            // MIME length (4 bytes BE) + MIME
            out.write(byteArrayOf(
                ((mimeB.size shr 24) and 0xFF).toByte(),
                ((mimeB.size shr 16) and 0xFF).toByte(),
                ((mimeB.size shr 8) and 0xFF).toByte(),
                (mimeB.size and 0xFF).toByte(),
            ))
            out.write(mimeB)
            // description length (4 bytes BE) = 0 (no description)
            out.write(byteArrayOf(0, 0, 0, 0))
            // width + height + color depth + indexed-colors (4×4 bytes, all zero)
            out.write(ByteArray(16))
            // image data length (4 bytes BE)
            out.write(byteArrayOf(
                ((imageBytes.size shr 24) and 0xFF).toByte(),
                ((imageBytes.size shr 16) and 0xFF).toByte(),
                ((imageBytes.size shr 8) and 0xFF).toByte(),
                (imageBytes.size and 0xFF).toByte(),
            ))
            out.write(imageBytes)
            return block(6, out.toByteArray(), isLast)
        }

        fun build(): ByteArray = out.toByteArray()
    }

    private fun buildVorbisCommentBody(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "test-encoder".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size))
        out.write(vendor)
        out.write(leU32(entries.size))
        for (e in entries) {
            val eb = e.toByteArray(Charsets.UTF_8)
            out.write(leU32(eb.size))
            out.write(eb)
        }
        return out.toByteArray()
    }

    private fun leU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun MAGIC_MISMATCH_returnsNull() {
        val bytes = "NOPE".toByteArray(Charsets.US_ASCII) + ByteArray(64)
        assertNull(FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes)))
    }

    @Test
    fun STREAMINFO_ONLY_extractsAudioProperties() {
        val bytes = FlacBuilder()
            .streamInfo(sampleRate = 44100, channels = 2, bitsPerSample = 16, totalSamples = 44100L, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        val si = result!!.streamInfo
        assertEquals(44100, si.sampleRateHz)
        assertEquals(2, si.channelCount)
        assertEquals(16, si.bitsPerSample)
        assertEquals(44100L, si.totalSamples)
        assertEquals(1000L, si.durationMs)
        assertNull(result.vorbisComment)
        assertNull(result.pictureFileOffset)
        assertNull(result.cueSheetRaw)
    }

    @Test
    fun VORBIS_COMMENT_tagsExtracted() {
        val bytes = FlacBuilder()
            .streamInfo(sampleRate = 48000, channels = 1, bitsPerSample = 24, totalSamples = 480000L)
            .vorbisComment(
                "TITLE=Sacred Data",
                "ARTIST=Archmagos",
                "ALBUM=Litanies",
                "DATE=2024",
                isLast = true,
            )
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        val vc = result!!.vorbisComment
        assertNotNull(vc)
        assertEquals("Sacred Data", vc!!.title)
        assertEquals("Archmagos", vc.artist)
        assertEquals("Litanies", vc.album)
        assertEquals(2024, vc.year)
    }

    @Test
    fun NO_VORBIS_COMMENT_vorbisCommentIsNull() {
        val bytes = FlacBuilder()
            .streamInfo(isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertNull(result!!.vorbisComment)
    }

    @Test
    fun PICTURE_OFFSET_computed_correctlyRelativeToFileOffset() {
        // Use a properly-structured PICTURE block with a 32-byte synthetic image payload.
        // pictureBlockStructured writes a FLAC §7.3.7 header (type+MIME+desc+dims+dataLen)
        // followed by the raw image bytes. FlacMetadataBlockWalker must walk the header and
        // return pictureFileOffset pointing at the first byte of the 32-byte payload.
        //
        // Offset arithmetic (fileOffset=0):
        //   4 bytes  magic
        //   4+34     STREAMINFO (header + body)      → pos = 42 after STREAMINFO
        //   4        PICTURE block header             → pos = 46 = bodyStartPos
        //   cursor after header fields:
        //     4 (pictureType) + 4+10 (mimeLen+mime) + 4+0 (descLen+desc) + 16 (dims) + 4 (dataLen)
        //     = 42
        //   pictureFileOffset = fileOffset(0) + bodyStartPos(46) + cursor(42) = 88
        val imagePayload = ByteArray(32) { it.toByte() }
        val bytes = FlacBuilder()
            .streamInfo()
            .pictureBlockStructured(imageBytes = imagePayload, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes), fileOffset = 0L)
        assertNotNull(result)
        assertEquals(88L, result!!.pictureFileOffset)
        assertEquals(32, result.pictureBodySize)
    }

    @Test
    fun PICTURE_OFFSET_withNonZeroFileOffset_shifted() {
        // Same layout as PICTURE_OFFSET test but fileOffset=1000 → pictureFileOffset = 1088.
        val imagePayload = ByteArray(32)
        val bytes = FlacBuilder()
            .streamInfo()
            .pictureBlockStructured(imageBytes = imagePayload, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes), fileOffset = 1000L)
        assertNotNull(result)
        assertEquals(1088L, result!!.pictureFileOffset)
    }

    @Test
    fun PICTURE_OFFSET_points_at_JPEG_magic_bytes() {
        // P0-1 regression test: verify that pictureFileOffset points at raw JPEG bytes,
        // not at the PICTURE block body start (which would point at the 4-byte pictureType).
        //
        // We embed a JPEG magic header (FF D8 FF E0) as the first bytes of the image payload.
        // If pictureFileOffset is correctly computed, the bytes at that offset are FF D8.
        // If it mistakenly points at the block body start, it would read the pictureType bytes
        // (00 00 00 03) — a detectable P0-1 failure mode.
        val jpegMagic = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
            ByteArray(28)  // 32 bytes total: JPEG SOI + APP0 marker prefix
        val bytes = FlacBuilder()
            .streamInfo()
            .pictureBlockStructured(imageBytes = jpegMagic, mime = "image/jpeg", isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes), fileOffset = 0L)
        assertNotNull(result)
        val offset = result!!.pictureFileOffset
        assertNotNull("pictureFileOffset must be non-null for a valid structured PICTURE block", offset)

        // Verify: bytes at the computed offset are JPEG magic (FF D8), not pictureType (00 00 00 03).
        val offsetInt = offset!!.toInt()
        assertEquals("byte at pictureFileOffset must be JPEG SOI FF", 0xFF.toByte(), bytes[offsetInt])
        assertEquals("byte at pictureFileOffset+1 must be JPEG SOI D8", 0xD8.toByte(), bytes[offsetInt + 1])
        assertEquals(32, result.pictureBodySize)
    }

    @Test
    fun CUESHEET_BLOCK_capturedAsIso8859() {
        // A simple synthetic cuesheet byte payload
        val cuesheetData = "REM GENRE Test\nTRACK 01 AUDIO\n".toByteArray(Charsets.ISO_8859_1)
        val bytes = FlacBuilder()
            .streamInfo()
            .cuesheetBlock(cuesheetData, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertEquals(
            String(cuesheetData, Charsets.ISO_8859_1),
            result!!.cueSheetRaw,
        )
    }

    @Test
    fun CUESHEET_BLOCK_wins_over_vc_tag() {
        val blockCue = "BLOCK_CUE_DATA".toByteArray(Charsets.ISO_8859_1)
        val bytes = FlacBuilder()
            .streamInfo()
            .cuesheetBlock(blockCue)  // block type 5
            .vorbisComment("CUESHEET=TAG_CUE_DATA", isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        // Block form must win over tag form
        assertEquals(String(blockCue, Charsets.ISO_8859_1), result!!.cueSheetRaw)
    }

    @Test
    fun VORBIS_COMMENT_cueSheetTag_used_when_no_cuesheet_block() {
        val cue = "REM COMMENT from VC tag\n"
        val bytes = FlacBuilder()
            .streamInfo()
            .vorbisComment("CUESHEET=$cue", isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertEquals(cue, result!!.cueSheetRaw)
    }

    @Test
    fun TRUNCATED_stream_returnsNull() {
        // 4-byte magic + partial block header (only 2 bytes)
        val bytes = "fLaC".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00, 0x00)
        assertNull(FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes)))
    }

    @Test
    fun DURATION_MATH_1000seconds() {
        // 44100 Hz, 44100000 total samples → 1000000 ms = 1000 seconds
        val bytes = FlacBuilder()
            .streamInfo(sampleRate = 44100, totalSamples = 44_100_000L, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))!!
        assertEquals(1_000_000L, result.streamInfo.durationMs)
    }

    @Test
    fun DURATION_MATH_zero_totalSamples_gives_zero_duration() {
        val bytes = FlacBuilder()
            .streamInfo(sampleRate = 44100, totalSamples = 0L, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))!!
        assertEquals(0L, result.streamInfo.durationMs)
    }

    @Test
    fun UNKNOWN_BLOCK_TYPE_skipped_gracefully() {
        // Block type 127 (reserved/unknown) should be skipped, not cause a null result.
        val unknownBody = ByteArray(16)
        val bytes = FlacBuilder()
            .streamInfo()
            .block(127, unknownBody, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
    }

    @Test
    fun MULTIPLE_BLOCKS_all_processed() {
        // Use pictureBlockStructured so the walker can locate the image data offset.
        // A 20-byte image payload is embedded in the structured block.
        val imagePayload = ByteArray(20) { 0x42.toByte() }
        val bytes = FlacBuilder()
            .streamInfo(sampleRate = 96000, channels = 2, bitsPerSample = 24, totalSamples = 96000L)
            .vorbisComment("TITLE=Multi-Block Title", "ARTIST=Test Artist")
            .pictureBlockStructured(imageBytes = imagePayload, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertEquals(96000, result!!.streamInfo.sampleRateHz)
        assertEquals("Multi-Block Title", result.vorbisComment!!.title)
        assertNotNull(result.pictureFileOffset)
        assertEquals(20, result.pictureBodySize)
    }

    // =========================================================================
    // Rite of the Lean Census — G2 tests
    // =========================================================================

    /**
     * G2-T1: flac_picture_walker_output_bit_identical
     *
     * Synthetic FLAC with a 2 MiB embedded JPEG. Pre-rite golden offset must
     * match post-rite output exactly. The 2 MiB payload is chosen to be large
     * enough to exercise the sequential-skip path meaningfully — the body would
     * have been a 2 MiB allocation pre-rite but is now never materialized.
     *
     * Offset arithmetic for mime="image/jpeg" (10 bytes), desc="" (0 bytes):
     *   4 magic + (4+34) STREAMINFO + 4 PICTURE-header = 46 = bodyStartPos
     *   cursor: 4(type)+4(mimeLen)+10(mime)+4(descLen)+0(desc)+16(dims)+4(imgLen) = 42
     *   pictureFileOffset = 0 + 46 + 42 = 88
     *
     * Rite of the Lean Census — G2.
     */
    @Test
    fun flac_picture_walker_output_bit_identical() {
        val imageSize = 2 * 1024 * 1024  // 2 MiB
        val imagePayload = ByteArray(imageSize) { (it and 0xFF).toByte() }
        val bytes = FlacBuilder()
            .streamInfo()
            .pictureBlockStructured(imageBytes = imagePayload, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes), fileOffset = 0L)
        assertNotNull("Walker must return a result for a valid FLAC with 2 MiB PICTURE", result)
        // Golden offset: 88 (same arithmetic as PICTURE_OFFSET_computed_correctlyRelativeToFileOffset)
        assertEquals("pictureFileOffset must match golden pre-rite value", 88L, result!!.pictureFileOffset)
        assertEquals("pictureBodySize must match image payload size", imageSize, result.pictureBodySize)
    }

    /**
     * G2-T2: flac_picture_walker_no_full_body_read_on_large_payload
     *
     * Drives walker against a synthetic FLAC with an 8 MiB embedded JPEG PICTURE block.
     * Pre-rite implementation would call stream.readExact(bodyLen) for an 8 MiB allocation;
     * post-rite must not.
     *
     * Assertion A: emitted (pictureFileOffset, pictureBodySize) exactly matches precomputed
     *   offset table — catches off-by-N cursor drift on large payloads.
     * Assertion B: walker stream consumption position after the block = blockStartPos + 4 + bodyLen
     *   (header + declared body length) — confirms sequential-skip advanced the stream correctly.
     * Assertion C (required): bytes delivered to the underlying stream via individual read()
     *   calls must be small (header-only); confirms the body was not materialized byte-by-byte.
     *   Threshold: < 1 KiB of individual read() calls (header parsing only, no body traversal).
     * Assertion D: a [BodyMaterializationGuardStream] wraps the fixture bytes; any single
     *   read(b, off, len) call requesting more than 64 bytes fires an AssertionError immediately.
     *   A regression that materializes the body via readExact(8MiB) would request ~8 MiB in one
     *   call and be caught here regardless of whether A+B+C pass.
     *
     * Adnector P2-β closure — Rite of the Lean Census post-audit (2026-05).
     * Rite of the Lean Census — G2.
     */
    @Test
    fun flac_picture_walker_no_full_body_read_on_large_payload() {
        val imageSize = 8 * 1024 * 1024  // 8 MiB
        val imagePayload = ByteArray(imageSize) { 0x00.toByte() }
        val bytes = FlacBuilder()
            .streamInfo()
            .pictureBlockStructured(imageBytes = imagePayload, isLast = true)
            .build()

        // Assertion A: offset arithmetic — same golden as G2-T1 (88) plus different bodySize.
        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes), fileOffset = 0L)
        assertNotNull("Walker must return a result for a valid FLAC with 8 MiB PICTURE", result)
        assertEquals(
            "Assertion A: pictureFileOffset must equal 88 for standard mime=image/jpeg layout",
            88L,
            result!!.pictureFileOffset,
        )
        assertEquals(
            "Assertion A: pictureBodySize must match 8 MiB image payload",
            imageSize,
            result.pictureBodySize,
        )

        // Assertion B: total stream bytes consumed = full bytes array length (magic + all blocks).
        // The walker must advance the stream cursor through all blocks including the 8 MiB body.
        val counter = CountingInputStream(ByteArrayInputStream(bytes))
        val resultB = FlacMetadataBlockWalker.walk(counter, fileOffset = 0L)
        assertNotNull("Walker must succeed on counting-stream pass", resultB)
        // blockStartPos = 42 (after magic + STREAMINFO); block header = 4; bodyLen = PICTURE body size
        // PICTURE bodyLen = 4(type)+4(mimeLen)+10(mime)+4(descLen)+0+16(dims)+4(imgLen)+8MiB
        val pictureBodyLen = 42 + imageSize
        val expectedConsumed = 4 + (4 + 34) + (4 + pictureBodyLen)  // magic + STREAMINFO + PICTURE
        assertEquals(
            "Assertion B: walker must consume exactly blockStartPos + 4 + bodyLen bytes from stream",
            expectedConsumed.toLong(),
            counter.bytesRead,
        )

        // Assertion C: the CountingInputStream tracks all individual read() calls (not skip()).
        // Header parsing reads only small fields (4-byte big-endian integers, short MIME string).
        // The image body is advanced via skip(), which does not increment readCallBytes.
        // If the body were read byte-by-byte, readCallBytes would be ~8 MiB; it must be < 1 KiB.
        assert(counter.readCallBytes < 1024L) {
            "Assertion C: individual read() calls must total < 1 KiB (header only); " +
                "got ${counter.readCallBytes} bytes — body may have been materialized via read()"
        }

        // Assertion D: body-materialization guard — any single read() requesting > 64 bytes fires
        // immediately. A regression calling readExact(8MiB) would request ~8 MiB in one call.
        // This is the single most legible test of the cure shape: if the guard trips, the walker
        // is materializing the body instead of skipping it.
        val guardStream = BodyMaterializationGuardStream(ByteArrayInputStream(bytes), maxSingleReadBytes = 64)
        // Must not throw; if a body-materializing read occurs the stream itself throws AssertionError.
        val resultD = FlacMetadataBlockWalker.walk(guardStream, fileOffset = 0L)
        assertNotNull("Assertion D: walker must succeed without triggering body-materialization guard", resultD)
    }

    /**
     * G2-T3: flac_picture_walker_mime_overflow_guard_fires
     *
     * Synthetic FLAC with a malformed PICTURE block where mimeLen > bytesRemainingInBlock.
     * Walker must reject the block cleanly: pictureFileOffset = null (same as pre-rite).
     *
     * Rite of the Lean Census — G2.
     */
    @Test
    fun flac_picture_walker_mime_overflow_guard_fires() {
        // Build a malformed PICTURE block where mimeLen declares more bytes than remain in block.
        val malformedBody = buildMalformedPictureBody(
            pictureType = 3,
            mimeLen = Int.MAX_VALUE,  // clearly out of bounds
            descLen = 0,
            imageDataLen = 32,
            imageSize = 32,
        )
        val bytes = FlacBuilder()
            .streamInfo()
            .pictureBlock(malformedBody, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        // Walker must not crash; must return a valid result with pictureFileOffset = null
        // (block rejected cleanly — same outcome as pre-rite).
        assertNotNull("Walker must return a non-null FlacWalkResult even when PICTURE block is malformed", result)
        assertNull(
            "pictureFileOffset must be null when mimeLen overflows bytesRemainingInBlock",
            result!!.pictureFileOffset,
        )
    }

    /**
     * G2-T4: flac_picture_walker_desc_overflow_guard_fires
     *
     * Symmetric to G2-T3 for the description-length field.
     *
     * Rite of the Lean Census — G2.
     */
    @Test
    fun flac_picture_walker_desc_overflow_guard_fires() {
        // Valid mimeLen=10, but descLen declares more bytes than remain.
        val malformedBody = buildMalformedPictureBody(
            pictureType = 3,
            mimeLen = 10,
            descLen = Int.MAX_VALUE,  // overflows remaining block
            imageDataLen = 32,
            imageSize = 32,
        )
        val bytes = FlacBuilder()
            .streamInfo()
            .pictureBlock(malformedBody, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull("Walker must return a non-null result when desc overflows", result)
        assertNull(
            "pictureFileOffset must be null when descLen overflows bytesRemainingInBlock",
            result!!.pictureFileOffset,
        )
    }

    /**
     * G2-T5: flac_picture_walker_imagedata_overflow_guard_fires
     *
     * Synthetic FLAC with imageDataLen > bytesRemainingInBlock. This is the load-bearing
     * test — without the imageDataLen guard, the walker would produce a phantom valid-looking
     * pictureFileOffset pointing past block end into audio-frame data.
     *
     * Rite of the Lean Census — G2 (Logis preflight P1 closure).
     */
    @Test
    fun flac_picture_walker_imagedata_overflow_guard_fires() {
        // Valid mime and desc, but imageDataLen declares more bytes than remain in block.
        // Block body actual size = 4+4+10+4+0+16+4+32 = 74 bytes.
        // imageDataLen set to Int.MAX_VALUE — vastly exceeds the 32 remaining bytes.
        val malformedBody = buildMalformedPictureBody(
            pictureType = 3,
            mimeLen = 10,
            descLen = 0,
            imageDataLen = Int.MAX_VALUE,  // overflows — 32 real bytes in block, not 2^31
            imageSize = 32,
        )
        val bytes = FlacBuilder()
            .streamInfo()
            .pictureBlock(malformedBody, isLast = true)
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull("Walker must return a non-null result when imageDataLen overflows", result)
        assertNull(
            "pictureFileOffset must be null when imageDataLen > bytesRemainingInBlock — no phantom offset",
            result!!.pictureFileOffset,
        )
    }

    /**
     * G2-T6: flac_picture_walker_two_picture_blocks_type3_upgrades_type0
     *
     * Synthetic FLAC with two structured PICTURE blocks. Block 1 = pictureType 0 (Other),
     * block 2 = pictureType 3 (Front Cover). SUPERSEDED by Rite of the Trued Obverse,
     * Gate 1: the walker is no longer type-blind — a later type-3 block now UPGRADES a
     * non-front capture (TO-1, walker front-preference parity with
     * [com.voxmachinaaudio.player.data.Id3v2FrameDecoder]'s APIC selection). Pre-rite
     * this asserted first-wins (block 1); post-rite the correct, intended behavior is
     * block 2 (the typed front) winning.
     *
     * Rite of the Lean Census — G2 (original). Rite of the Trued Obverse — Gate 1
     * (behavior-change update).
     */
    @Test
    fun flac_picture_walker_two_picture_blocks_type3_upgrades_type0() {
        val image1 = ByteArray(32) { 0x11.toByte() }  // block 1: pictureType 0 (Other)
        val image2 = ByteArray(64) { 0x22.toByte() }  // block 2: pictureType 3 (Front Cover)

        val bytes = FlacBuilder()
            .streamInfo()
            .pictureBlockStructured(imageBytes = image1, pictureType = 0)  // first — no longer wins
            .pictureBlockStructured(imageBytes = image2, pictureType = 3, isLast = true)  // typed front — upgrades
            .build()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes), fileOffset = 0L)
        assertNotNull("Walker must return a result for FLAC with two PICTURE blocks", result)

        // pictureBodySize distinguishes block 1 (32 bytes) from block 2 (64 bytes).
        assertEquals(
            "Front-preference: pictureBodySize must equal block 2 (typed front) image size (64), not block 1 (32)",
            64,
            result!!.pictureBodySize,
        )
        assertEquals(
            "Front-preference: backPicturePresent must be false — neither block is type-4",
            false,
            result.backPicturePresent,
        )

        // Verify offset points to block 2's image data.
        // Block 1 total on-wire size (header 4 + body 74) = 78; pos after block 1 = 46 + 74 = 120.
        // Block 2 bodyStartPos = 120 + 4(header) = 124; cursor to image data = 42 (same as block 1).
        // offset2 = 124 + 42 = 166.
        assertEquals(
            "Front-preference: pictureFileOffset must equal block 2 (typed front) image offset (166)",
            166L,
            result.pictureFileOffset,
        )
    }

    // =========================================================================
    // Helper: build a malformed PICTURE block body with explicit field values
    // =========================================================================

    /**
     * Build a raw PICTURE block body with explicit [mimeLen], [descLen], [imageDataLen]
     * values and [imageSize] actual image bytes. The [mimeLen]/[descLen]/[imageDataLen] fields
     * are written as given (potentially incoherent with the actual content size) to create
     * overflow conditions for G2-T3/T4/T5.
     *
     * For G2-T3: mimeLen = Int.MAX_VALUE causes mimeLen > bytesRemainingInBlock.
     * For G2-T4: descLen = Int.MAX_VALUE causes descLen > bytesRemainingInBlock.
     * For G2-T5: imageDataLen = Int.MAX_VALUE causes imageDataLen > bytesRemainingInBlock.
     *
     * [mimeLen] affects how many MIME bytes are actually written (clamped to [mimeLen]
     * for valid cases, or written as a fixed 10-byte "image/jpeg" for overflow cases where
     * the declared vs actual are intentionally incoherent).
     */
    private fun buildMalformedPictureBody(
        pictureType: Int,
        mimeLen: Int,
        descLen: Int,
        imageDataLen: Int,
        imageSize: Int,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()

        // picture type (4 bytes BE)
        out.write(byteArrayOf(
            ((pictureType shr 24) and 0xFF).toByte(),
            ((pictureType shr 16) and 0xFF).toByte(),
            ((pictureType shr 8) and 0xFF).toByte(),
            (pictureType and 0xFF).toByte(),
        ))

        // mimeLen as declared (possibly incoherent)
        out.write(byteArrayOf(
            ((mimeLen.toLong() shr 24 and 0xFF).toInt()).toByte(),
            ((mimeLen.toLong() shr 16 and 0xFF).toInt()).toByte(),
            ((mimeLen.toLong() shr 8 and 0xFF).toInt()).toByte(),
            (mimeLen.toLong() and 0xFF).toInt().toByte(),
        ))
        // Write 10 actual MIME bytes ("image/jpeg") regardless of declared mimeLen.
        // For overflow cases, the walker will reject on mimeLen > remaining before reading these.
        out.write("image/jpeg".toByteArray(Charsets.US_ASCII))

        // descLen as declared (possibly incoherent)
        out.write(byteArrayOf(
            ((descLen.toLong() shr 24 and 0xFF).toInt()).toByte(),
            ((descLen.toLong() shr 16 and 0xFF).toInt()).toByte(),
            ((descLen.toLong() shr 8 and 0xFF).toInt()).toByte(),
            (descLen.toLong() and 0xFF).toInt().toByte(),
        ))
        // 0 actual description bytes.

        // dims: width(4)+height(4)+depth(4)+colors(4) = 16 bytes, all zero
        out.write(ByteArray(16))

        // imageDataLen as declared (possibly incoherent)
        out.write(byteArrayOf(
            ((imageDataLen.toLong() shr 24 and 0xFF).toInt()).toByte(),
            ((imageDataLen.toLong() shr 16 and 0xFF).toInt()).toByte(),
            ((imageDataLen.toLong() shr 8 and 0xFF).toInt()).toByte(),
            (imageDataLen.toLong() and 0xFF).toInt().toByte(),
        ))
        // imageSize actual image bytes.
        out.write(ByteArray(imageSize))

        return out.toByteArray()
    }

    /**
     * Counting InputStream wrapper for G2-T2 Assertions B and C.
     *
     * [bytesRead] tracks total stream position advancement (read + skip).
     * [readCallBytes] tracks bytes delivered exclusively via [read] overrides (not [skip]) —
     * used by Assertion C to verify the walker does not traverse the image body byte-by-byte.
     */
    private class CountingInputStream(private val delegate: java.io.InputStream) : java.io.InputStream() {
        var bytesRead: Long = 0L
        var readCallBytes: Long = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) {
                bytesRead++
                readCallBytes++
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) {
                bytesRead += n
                readCallBytes += n
            }
            return n
        }

        override fun skip(n: Long): Long {
            val skipped = delegate.skip(n)
            bytesRead += skipped
            return skipped
        }
    }

    /**
     * InputStream wrapper for G2-T2 Assertion D.
     *
     * Throws [AssertionError] if any single [read(ByteArray, Int, Int)] call requests
     * more than [maxSingleReadBytes] bytes. A pre-rite regression that called
     * `stream.readExact(bodyLen)` with bodyLen = 8 MiB would request ~8 MiB in one call
     * and be caught immediately — regardless of whether Assertions A/B/C pass.
     *
     * Single-byte [read] and [skip] are not guarded; only bulk array reads are checked,
     * since readExact/bulk-read is the body-materialization pattern under test.
     */
    private class BodyMaterializationGuardStream(
        private val delegate: java.io.InputStream,
        private val maxSingleReadBytes: Int,
    ) : java.io.InputStream() {

        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len > maxSingleReadBytes) {
                throw AssertionError(
                    "BodyMaterializationGuard: single read() requested $len bytes " +
                        "(limit $maxSingleReadBytes) — body materialization detected",
                )
            }
            return delegate.read(b, off, len)
        }

        override fun skip(n: Long): Long = delegate.skip(n)
    }
}
