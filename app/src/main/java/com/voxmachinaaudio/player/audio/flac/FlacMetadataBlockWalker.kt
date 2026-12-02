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
import java.io.InputStream

/**
 * Pure-Kotlin FLAC metadata-block chain walker.
 *
 * Reads the 4-byte magic `fLaC` and the linked list of metadata blocks per
 * FLAC format specification §7.1:
 *
 *  - Each block header: 1 byte (isLast: bit 7, blockType: bits 6–0) + 3 bytes (body length, BE).
 *  - Block types decoded:
 *    - **0 — STREAMINFO** (mandatory first block): sampleRate(20 bits) + channelCount(3 bits) +
 *      bitsPerSample(5 bits) + totalSamples(36 bits) → computes [FlacStreamInfo].
 *    - **4 — VORBIS_COMMENT**: body bytes passed to [VorbisCommentDecoder.decode].
 *    - **5 — CUESHEET**: raw body bytes captured as ISO-8859-1 byte passthrough
 *      ([FlacWalkResult.cueSheetRaw]). ISO-8859-1 is a lossless single-byte codec;
 *      any byte sequence round-trips correctly. Downstream Folder Witnesses CUE
 *      parser owns charset detection.
 *    - **6 — PICTURE**: offset of the raw image bytes (JPEG/PNG, suitable for
 *      direct RAF read by LibrarySyncManager) and the image data length, captured as
 *      [FlacWalkResult.pictureFileOffset] / [FlacWalkResult.pictureBodySize].
 *      The PICTURE block structured header (type+MIME+description+dimensions) is
 *      parsed internally; stored offsets point at the raw image bytes.
 *  - All other block types are read and discarded (their bodies are skipped).
 *
 * **Byte-budget:** reads only the metadata block chain. Does NOT read audio frames.
 * Input [InputStream] may be backed by a SAF [java.io.FileInputStream] obtained
 * from a [android.os.ParcelFileDescriptor]; the walker uses sequential read only
 * (no seek / mark / reset), so any non-marking stream is accepted.
 *
 * **Never throws.** Returns null on magic mismatch, truncated read, or any exception.
 *
 * **File-offset accounting:** the walker tracks the running byte position to compute
 * [FlacWalkResult.pictureFileOffset]. The caller passes [fileOffset] — the number of
 * bytes consumed from the file BEFORE the first byte of the stream slice passed here.
 * For full-file streams, pass `fileOffset = 0L` (the default).
 *
 */
object FlacMetadataBlockWalker {

    private const val MAGIC = "fLaC"
    private const val BLOCK_STREAMINFO = 0
    private const val BLOCK_VORBIS_COMMENT = 4
    private const val BLOCK_CUESHEET = 5
    private const val BLOCK_PICTURE = 6

    // FLAC PICTURE block picture-type codes (same registry as ID3v2 APIC — spec §7.3.7).
    private const val PICTURE_TYPE_FRONT_COVER = 3
    private const val PICTURE_TYPE_BACK_COVER = 4

    /** Maximum acceptable body size per block — guards against corrupt length fields. */
    private const val MAX_BLOCK_BODY_BYTES = 64 * 1024 * 1024  // 64 MiB hard limit

    /**
     * Decoded audio properties from the STREAMINFO block.
     *
     * @param sampleRateHz    sample rate in Hz (1..655350).
     * @param channelCount    number of channels (1..8).
     * @param bitsPerSample   bits per sample (4..32).
     * @param totalSamples    total inter-channel samples. 0 = unknown (degenerate STREAMINFO).
     * @param durationMs      computed as `totalSamples * 1000 / sampleRateHz`; 0 when
     *                        [totalSamples] = 0 or [sampleRateHz] = 0.
     */
    data class FlacStreamInfo(
        val sampleRateHz: Int,
        val channelCount: Int,
        val bitsPerSample: Int,
        val totalSamples: Long,
        val durationMs: Long,
    )

    /**
     * Aggregate result of a successful metadata-chain walk.
     *
     * @param streamInfo        always present for a valid FLAC file (STREAMINFO is mandatory).
     * @param vorbisComment     decoded Vorbis Comment block, or null if absent.
     * @param pictureFileOffset absolute byte offset of the raw image bytes (JPEG/PNG) in
     *                          the file, or null if no front-eligible PICTURE block was
     *                          found. Points past the PICTURE block structured header
     *                          directly at image data. **Front-preferred:**
     *                          a type-3 (Front Cover) block wins
     *                          over any other; absent a type-3, the first block whose type
     *                          is not 4 (Back Cover) wins — parity with
     *                          [com.voxmachinaaudio.player.data.Id3v2FrameDecoder]'s
     *                          APIC selection. **A type-4 block is NEVER captured here**
     *                          (GV-13/GV-17 reclassification: a back cover is not a front).
     * @param pictureBodySize   byte length of the raw image data, or null.
     * @param backPicturePresent true when at least one type-4 (Back Cover) PICTURE block
     *                          was observed during the walk, independent of what (if
     *                          anything) was captured as the front. Consumed by the
     *                          GV-19 nullify decision —
     *                          "a back is present and no valid front art landed."
     * @param cueSheetRaw       raw CUE-sheet passthrough from the CUESHEET metadata block
     *                          (binary bytes decoded as ISO-8859-1 for lossless round-trip),
     *                          or from a VORBIS_COMMENT `CUESHEET=` tag value. Block form
     *                          wins over tag form per FLAC spec precedence. Null if absent.
     * @param pictureFileOffsetBack absolute byte offset of the raw back-cover (type 4)
     *                          image bytes — the back-slot twin of [pictureFileOffset].
     *                          First-seen-wins among type-4 blocks, independent of the
     *                          front selection. Null when no type-4 block was found.
     * @param pictureBodySizeBack byte length of the back-cover image data, or null.
     */
    data class FlacWalkResult(
        val streamInfo: FlacStreamInfo,
        val vorbisComment: VorbisCommentDecoder.VorbisCommentResult?,
        val pictureFileOffset: Long?,
        val pictureBodySize: Int?,
        val cueSheetRaw: String?,
        val backPicturePresent: Boolean = false,
        val pictureFileOffsetBack: Long? = null,
        val pictureBodySizeBack: Int? = null,
    )

    /**
     * Walk the FLAC metadata block chain starting at [fileOffset] bytes into the file.
     *
     * @param stream     sequential [InputStream] positioned at the start of the FLAC stream
     *                   (first byte should be `f` of the `fLaC` magic).
     * @param fileOffset number of bytes already consumed from the underlying file before this
     *                   stream slice. Used to compute absolute [FlacWalkResult.pictureFileOffset].
     *                   Pass `0L` for a full-file stream.
     * @return [FlacWalkResult] on success; null on magic mismatch, malformed structure, or I/O error.
     */
    fun walk(stream: InputStream, fileOffset: Long = 0L): FlacWalkResult? {
        return try {
            walkInternal(stream, fileOffset)
        } catch (_: Exception) {
            null
        }
    }

    private fun walkInternal(stream: InputStream, fileOffset: Long): FlacWalkResult? {
        // Track position from the start of this stream slice (not the file).
        var pos = 0L

        // Verify 4-byte magic "fLaC"
        val magic = stream.readExact(4) ?: return null
        pos += 4
        if (String(magic, Charsets.US_ASCII) != MAGIC) return null

        var streamInfo: FlacStreamInfo? = null
        var vorbisComment: VorbisCommentDecoder.VorbisCommentResult? = null
        var pictureFileOffset: Long? = null
        var pictureBodySize: Int? = null
        // front-preference state. capturedIsFront
        // tracks whether the captured picture is a type-3 (Front Cover); a later type-3
        // block may upgrade a non-front capture. backPicturePresent records that a
        // type-4 (Back Cover) block exists anywhere in the chain.
        var capturedIsFront = false
        var backPicturePresent = false
        // back-slot capture state, independent of
        // the front cascade above. First-seen type-4 wins (no "prefer" semantics needed
        // — there is only one back-cover type).
        var pictureFileOffsetBack: Long? = null
        var pictureBodySizeBack: Int? = null
        var cueSheetRaw: String? = null
        var blockCueSheetRaw: String? = null  // CUESHEET block wins over tag

        var done = false
        while (!done) {
            // 4-byte block header: [isLast(1) | type(7)] + 3-byte BE body length
            val headerBytes = stream.readExact(4) ?: return null
            pos += 4

            val isLast = (headerBytes[0].toInt() and 0x80) != 0
            val blockType = headerBytes[0].toInt() and 0x7F
            val bodyLen = ((headerBytes[1].toInt() and 0xFF) shl 16) or
                ((headerBytes[2].toInt() and 0xFF) shl 8) or
                (headerBytes[3].toInt() and 0xFF)

            if (bodyLen < 0 || bodyLen > MAX_BLOCK_BODY_BYTES) return null

            when (blockType) {
                BLOCK_STREAMINFO -> {
                    if (bodyLen < 34) return null  // STREAMINFO is always 34 bytes per spec
                    val body = stream.readExact(bodyLen) ?: return null
                    pos += bodyLen
                    streamInfo = parseStreamInfo(body)
                }

                BLOCK_VORBIS_COMMENT -> {
                    val body = stream.readExact(bodyLen) ?: return null
                    pos += bodyLen
                    if (vorbisComment == null) {
                        vorbisComment = VorbisCommentDecoder.decode(body)
                    }
                }

                BLOCK_CUESHEET -> {
                    val body = stream.readExact(bodyLen) ?: return null
                    pos += bodyLen
                    // FLAC CUESHEET block is a binary structure. Capture as ISO-8859-1
                    // for lossless byte passthrough to downstream CUE parser.
                    if (blockCueSheetRaw == null) {
                        blockCueSheetRaw = String(body, Charsets.ISO_8859_1)
                    }
                }

                BLOCK_PICTURE -> {
                    // Parse the PICTURE block body header to locate the raw image bytes.
                    // Structure (per FLAC format spec §7.3.7):
                    //   4 bytes: picture type (e.g. 3 = Front Cover)
                    //   4 bytes: MIME string length (BE uint32)
                    //   N bytes: MIME string
                    //   4 bytes: description string length (BE uint32)
                    //   M bytes: description string (UTF-8)
                    //   4 bytes: image width  (BE uint32)
                    //   4 bytes: image height (BE uint32)
                    //   4 bytes: color depth  (BE uint32)
                    //   4 bytes: colors indexed (BE uint32)
                    //   4 bytes: image data length (BE uint32)
                    //   K bytes: raw image bytes (JPEG/PNG — what RAF consumer expects)
                    //
                    // pictureFileOffset is set to the start of the raw image bytes, not
                    // the start of the PICTURE block body. LibrarySyncManager.readApicBytesViaPfd
                    // expects raw image bytes (JPEG FF D8 / PNG 89 50 4E 47).
                    //
                    // sequential-skip walk.
                    // Sequentially skip through PICTURE block header fields without materializing
                    // the body; compute pictureFileOffset and pictureBodySize from the running
                    // stream position. Per-field bounds guards expressed against bytesRemainingInBlock.
                    // Image bytes are never materialized.
                    //
                    // The picture type (first 4 bytes)
                    // is now READ, not skipped, and drives a front-preference selection
                    // (parity with Id3v2FrameDecoder's APIC arm): type 3 wins over any
                    // capture; absent a type 3, the first non-type-4 block wins; a type-4
                    // (Back Cover) is never captured as the front (GV-13/GV-17) — its
                    // presence is recorded in backPicturePresent for the GV-19 decision.
                    // Every PICTURE block's type is inspected: a first-block-wins early skip would
                    // be wrong, since a non-front capture can be upgraded by a later type-3.
                    if (bodyLen >= 32) {
                        val bodyStartPos = pos  // stream-relative position at body start
                        var bytesConsumedInBlock = 0  // running counter from PICTURE-block entry

                        // Helper: skip any remaining body bytes to advance stream to next block boundary.
                        fun skipRemainder() {
                            val rem = bodyLen - bytesConsumedInBlock
                            if (rem > 0) {
                                val skipped = stream.skipExact(rem.toLong())
                                pos += skipped
                                bytesConsumedInBlock += skipped.toInt()
                            }
                        }

                        // Read picture type (4 bytes BE).
                        val typeHeader = stream.readExact(4) ?: run { skipRemainder(); return null }
                        pos += 4
                        bytesConsumedInBlock += 4
                        val pictureType = ((typeHeader[0].toInt() and 0xFF) shl 24) or
                            ((typeHeader[1].toInt() and 0xFF) shl 16) or
                            ((typeHeader[2].toInt() and 0xFF) shl 8) or
                            (typeHeader[3].toInt() and 0xFF)

                        if (pictureType == PICTURE_TYPE_BACK_COVER) {
                            backPicturePresent = true
                        }

                        // Capture-eligibility: front slot — never a type-4; a type-3
                        // upgrades a non-front capture; otherwise first-seen-wins
                        // Back slot
                        // — a type-4 block is eligible exactly once, first-seen.
                        val frontCaptureEligible = pictureType != PICTURE_TYPE_BACK_COVER &&
                            (pictureFileOffset == null ||
                                (!capturedIsFront && pictureType == PICTURE_TYPE_FRONT_COVER))
                        val backCaptureEligible =
                            pictureType == PICTURE_TYPE_BACK_COVER && pictureFileOffsetBack == null
                        val captureEligible = frontCaptureEligible || backCaptureEligible

                        if (!captureEligible) {
                            skipRemainder()
                        } else {

                        // MIME string length (4 bytes BE) — bounds guard
                        val mimeHeader = stream.readExact(4) ?: run { skipRemainder(); return null }
                        pos += 4
                        bytesConsumedInBlock += 4
                        val mimeLen = ((mimeHeader[0].toInt() and 0xFF) shl 24) or
                            ((mimeHeader[1].toInt() and 0xFF) shl 16) or
                            ((mimeHeader[2].toInt() and 0xFF) shl 8) or
                            (mimeHeader[3].toInt() and 0xFF)
                        if (mimeLen !in 0..(bodyLen - bytesConsumedInBlock)) {
                            // mimeLen out of bounds — skip remainder, continue to next block
                            skipRemainder()
                        } else {
                            // Skip MIME string
                            val skipMime = stream.skipExact(mimeLen.toLong())
                            pos += skipMime
                            bytesConsumedInBlock += skipMime.toInt()

                            // Description length (4 bytes BE) — bounds guard
                            val descHeader = stream.readExact(4) ?: run { skipRemainder(); null }
                            if (descHeader != null) {
                                pos += 4
                                bytesConsumedInBlock += 4
                                val descLen = ((descHeader[0].toInt() and 0xFF) shl 24) or
                                    ((descHeader[1].toInt() and 0xFF) shl 16) or
                                    ((descHeader[2].toInt() and 0xFF) shl 8) or
                                    (descHeader[3].toInt() and 0xFF)
                                if (descLen !in 0..(bodyLen - bytesConsumedInBlock)) {
                                    // descLen out of bounds — skip remainder, continue
                                    skipRemainder()
                                } else {
                                    // Skip description string
                                    val skipDesc = stream.skipExact(descLen.toLong())
                                    pos += skipDesc
                                    bytesConsumedInBlock += skipDesc.toInt()

                                    // Skip width(4)+height(4)+depth(4)+colors(4) = 16 bytes
                                    val skipDims = stream.skipExact(16L)
                                    pos += skipDims
                                    bytesConsumedInBlock += skipDims.toInt()

                                    // Image data length (4 bytes BE) — bounds guard (load-bearing)
                                    val imgHeader = stream.readExact(4)
                                    if (imgHeader != null) {
                                        pos += 4
                                        bytesConsumedInBlock += 4
                                        val imageDataLen = ((imgHeader[0].toInt() and 0xFF) shl 24) or
                                            ((imgHeader[1].toInt() and 0xFF) shl 16) or
                                            ((imgHeader[2].toInt() and 0xFF) shl 8) or
                                            (imgHeader[3].toInt() and 0xFF)
                                        val bytesRemainingInBlock = bodyLen - bytesConsumedInBlock
                                        // imageDataLen guard is load-bearing — omitting it
                                        // produces a phantom valid-looking pictureFileOffset pointing
                                        // past block end into audio-frame data.
                                        // imageDataLen > 0 guard preserved (zero-byte image
                                        // → pictureFileOffset = null).
                                        if (imageDataLen > 0 && imageDataLen <= bytesRemainingInBlock) {
                                            // pos now points at the first byte of raw image data.
                                            // fileOffset + bodyStartPos + bytesConsumedInBlock = absolute file offset.
                                            // Overwrite-on-success only: a failed upgrade attempt
                                            // (malformed later type-3) leaves a prior capture intact.
                                            val absOffset = fileOffset + bodyStartPos + bytesConsumedInBlock.toLong()
                                            // route by pictureType.
                                            // Back (type 4) is INDEPENDENT and never touches the front
                                            // slot — but the two FAILURE MODES that can leave the back
                                            // slot null behave differently, honestly stated here:
                                            //   - BOUNDS-malformed (descLen/imageDataLen out of range
                                            //     against this block's OWN declared bodyLen, the
                                            //     `!in 0..bytesRemainingInBlock` guards above/below) —
                                            //     an ISOLATED null. skipRemainder() still has exactly
                                            //     the bytes this block's own length promised, so the
                                            //     stream lands correctly at the next block boundary;
                                            //     an already-captured front (or a later block) is
                                            //     genuinely undisturbed (GV-6).
                                            //   - STREAM-truncation (a `readExact` above returning null
                                            //     — descHeader/imgHeader — the underlying stream is
                                            //     physically shorter than what the file's own declared
                                            //     lengths promise) — NOT isolated: skipRemainder()'s own
                                            //     skipExact then falls short too, the stream is left at
                                            //     genuine EOF, and the OUTER while loop's next block-
                                            //     header readExact (line ~181) also returns null,
                                            //     aborting the WHOLE walk (`walkInternal` returns null) —
                                            //     discarding even an already-captured front from an
                                            //     earlier block in this SAME call. Contained only by
                                            //     [com.voxmachinaaudio.player.audio.flac.FlacExtractor]'s
                                            //     own never-null fallback one layer up (a null
                                            //     [FlacWalkResult] degrades to the pre-typed-walk
                                            //     behavior, never a crash) — never isolated at THIS
                                            //     layer the way a bounds-malformed picture is.
                                            if (pictureType == PICTURE_TYPE_BACK_COVER) {
                                                pictureFileOffsetBack = absOffset
                                                pictureBodySizeBack = imageDataLen
                                            } else {
                                                pictureFileOffset = absOffset
                                                pictureBodySize = imageDataLen
                                                capturedIsFront = pictureType == PICTURE_TYPE_FRONT_COVER
                                            }
                                        }
                                        // Skip image bytes + any remaining block bytes.
                                        skipRemainder()
                                    } else {
                                        skipRemainder()
                                    }
                                }
                            }
                        }
                        }
                        // Invariant: after the block, pos = bodyStartPos + bodyLen (stream at next block boundary).
                        // skipRemainder() above ensures this in all normal paths. Defensive final alignment:
                        val bodyConsumed = (pos - bodyStartPos).toInt()
                        if (bodyConsumed < bodyLen) {
                            val skipped = stream.skipExact((bodyLen - bodyConsumed).toLong())
                            pos += skipped
                        }
                    } else {
                        // Body too small for a structurally valid PICTURE block — skip.
                        val skipped = stream.skipExact(bodyLen.toLong())
                        pos += skipped
                        if (skipped < bodyLen) return null
                    }
                }

                else -> {
                    // Unknown or unneeded block type — skip body.
                    val skipped = stream.skipExact(bodyLen.toLong())
                    pos += skipped
                    if (skipped < bodyLen) return null
                }
            }

            if (isLast) done = true
        }

        val si = streamInfo ?: return null  // STREAMINFO is mandatory

        // CUESHEET block wins over vorbis-comment CUESHEET= tag.
        val resolvedCueSheet = blockCueSheetRaw ?: vorbisComment?.cueSheetRaw

        return FlacWalkResult(
            streamInfo = si,
            vorbisComment = vorbisComment,
            pictureFileOffset = pictureFileOffset,
            pictureBodySize = pictureBodySize,
            cueSheetRaw = resolvedCueSheet,
            backPicturePresent = backPicturePresent,
            pictureFileOffsetBack = pictureFileOffsetBack,
            pictureBodySizeBack = pictureBodySizeBack,
        )
    }


    /**
     * Parse a 34-byte STREAMINFO body.
     *
     * FLAC STREAMINFO bit layout (MSB-first):
     *   bits  0–13 : minBlockSize (16 bits)
     *   bits 14–27 : maxBlockSize (16 bits)
     *   bits 28–51 : minFrameSize (24 bits)
     *   bits 52–75 : maxFrameSize (24 bits)
     *   bits 76–95 : sampleRateHz (20 bits)
     *   bits 96–98 : channelCount − 1 (3 bits)
     *   bits 99–103: bitsPerSample − 1 (5 bits)
     *   bits 104–139: totalSamples (36 bits)
     *   bits 140–267: MD5 signature (128 bits / 16 bytes)
     *
     * We extract only: sampleRateHz, channelCount, bitsPerSample, totalSamples.
     */
    private fun parseStreamInfo(body: ByteArray): FlacStreamInfo? {
        if (body.size < 34) return null

        // Bytes 10–13 (offset 10 = 80 bits from start):
        // Bits 76–95 span bytes 9[4:7] + bytes 10–12 + byte 13[7:5].
        // More precisely, byte offsets 9–12 hold the 20-bit sampleRate in their upper bits:
        //   byte 9 bits[3:0] | byte 10 bits[7:0] | byte 11 bits[7:2] (top 2 bits only for rate)
        // Let's use a bit-stream approach on the relevant bytes.
        //
        // Bytes 9–17 in big-endian contain sampleRate(20) + channels(3) + bps(5) + totalSamples(36).
        // We can extract them by reading 8 bytes starting at offset 9 and shifting.
        //
        // byte 9  = bits [79:72]
        // byte 10 = bits [71:64]
        // byte 11 = bits [63:56]
        // byte 12 = bits [55:48]
        // byte 13 = bits [47:40]
        // ...
        //
        // sampleRate: bits [95:76] = byte9[3:0] | byte10 | byte11[7:4] → 20 bits
        // Wait — the standard FLAC STREAMINFO bit layout counting from bit 0:
        //   [0:15]   = minBlockSize  (byte 0, 1)
        //   [16:31]  = maxBlockSize  (byte 2, 3)
        //   [32:55]  = minFrameSize  (bytes 4,5,6)
        //   [56:79]  = maxFrameSize  (bytes 7,8,9)
        //   [80:99]  = sampleRate    (bytes 10[7:0], 11[7:0], 12[7:4])  — 20 bits
        //   [100:102] = channels-1   (byte 12[3:1])                     — 3 bits
        //   [103:107] = bps-1        (byte 12[0:0] | byte 13[7:4])      — 5 bits
        //   [108:143] = totalSamples (byte 13[3:0] | bytes 14-17)       — 36 bits
        //   [144:271] = MD5 (16 bytes, bytes 18–33)

        val b10 = body[10].toLong() and 0xFF
        val b11 = body[11].toLong() and 0xFF
        val b12 = body[12].toLong() and 0xFF
        val b13 = body[13].toLong() and 0xFF
        val b14 = body[14].toLong() and 0xFF
        val b15 = body[15].toLong() and 0xFF
        val b16 = body[16].toLong() and 0xFF
        val b17 = body[17].toLong() and 0xFF

        // sampleRate: bits [80:99] → top 20 bits of [b10 | b11 | b12 upper nibble]
        val sampleRateHz = ((b10 shl 12) or (b11 shl 4) or (b12 shr 4)).toInt()

        // channelCount-1: bits [100:102] → lower nibble of b12 bits [3:1]
        val channelCountM1 = ((b12 shr 1) and 0x07).toInt()

        // bitsPerSample-1: bits [103:107] → b12 bit0 || b13 bits [7:4]
        val bpsM1 = (((b12 and 0x01) shl 4) or (b13 shr 4)).toInt()

        // totalSamples: bits [108:143] → b13 bits[3:0] | b14 | b15 | b16 | b17
        val totalSamples = ((b13 and 0x0F) shl 32) or
            (b14 shl 24) or (b15 shl 16) or (b16 shl 8) or b17

        if (sampleRateHz <= 0) return null

        val durationMs = if (totalSamples > 0L) {
            totalSamples * 1000L / sampleRateHz.toLong()
        } else 0L

        return FlacStreamInfo(
            sampleRateHz = sampleRateHz,
            channelCount = channelCountM1 + 1,
            bitsPerSample = bpsM1 + 1,
            totalSamples = totalSamples,
            durationMs = durationMs,
        )
    }


    /** Read exactly [n] bytes, returning null on short read or I/O error. */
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

    /**
     * Skip exactly [n] bytes. Returns number of bytes actually skipped; caller checks
     * for short-skip as an EOF/truncation signal.
     */
    private fun InputStream.skipExact(n: Long): Long {
        var remaining = n
        while (remaining > 0L) {
            val skipped = skip(remaining)
            if (skipped <= 0L) {
                // skip() returned 0 or negative — try reading one byte to advance.
                val b = read()
                if (b < 0) break  // EOF
                remaining -= 1L
            } else {
                remaining -= skipped
            }
        }
        return n - remaining
    }
}
