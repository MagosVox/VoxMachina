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

package com.voxmachinaaudio.player.audio.dsd

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Parses DSDIFF (DSD Interchange File Format) container headers (.dff files).
 *
 * DSDIFF uses IFF-style chunks with big-endian byte order (unlike DSF which is
 * little-endian). The format is: FRM8 envelope → DSD form type → property/data chunks.
 *
 * Extracts metadata and data chunk offset. Does not decode DSD audio.
 *
 * Charter Law A1: source truth explicit.
 */
object DffContainerParser {

    data class DffMetadata(
        /** Total form data size (from FRM8 chunk, excludes 12-byte header). */
        val formDataSize: Long,
        /** DSD sample rate in Hz (from FS property). */
        val sampleRateHz: Long,
        /** Number of audio channels (from CHNL property). */
        val channelCount: Int,
        /** Compression type: "DSD " = uncompressed, "DST " = DST compressed. */
        val compressionType: String,
        /** Total sample count per channel (from DSD data chunk). */
        val sampleCountPerChannel: Long,
        /** Byte offset where DSD audio data begins. */
        val dataOffset: Long,
        /** Size of the DSD data payload in bytes. */
        val dataSize: Long,
        /** Resolved DSD rate enum. Null if sample rate is unrecognized. */
        val dsdRate: DsdRate?,
        /** Duration in milliseconds. */
        val durationMs: Long,
        /**
         * Track title from DSDIFF-native DIIN/DITI chunk (ISO-8859-1 encoded).
         * Null when no DIIN form or no DITI chunk was present.
         *
         */
        val title: String? = null,
        /**
         * Track artist from DSDIFF-native DIIN/DIAR chunk (ISO-8859-1 encoded).
         * Null when no DIIN form or no DIAR chunk was present.
         *
         */
        val artist: String? = null,
        /**
         * Absolute file offset of the embedded ID3v2 chunk body (the byte immediately
         * after the 12-byte IFF chunk header). Present only when a top-level [ID3_CHUNK]
         * chunk was encountered; null otherwise.
         *
         * The chunk ID is "ID3 " (4 bytes with trailing space) as per the IFF layout used
         * by Sonore/Tascam encoders that embed ID3v2 metadata in DFF files.
         *
         * Consumers (e.g. [MediaAnnalist.extractDff]) should pass this offset
         * to [Id3v2FrameDecoder] via a [RandomAccessFile.seek] call. The offset points
         * to byte 0 of the ID3v2 tag (the "ID3" magic bytes), not the IFF chunk header.
         *
         */
        val id3v2ChunkOffset: Long? = null,
        /**
         * Byte count of the embedded ID3v2 chunk body (i.e. [id3v2ChunkOffset] + this many
         * bytes covers the entire ID3v2 tag). Does NOT include the 12-byte IFF chunk header.
         * Null when [id3v2ChunkOffset] is null.
         *
         */
        val id3v2ChunkSize: Long? = null,
        /**
         * Total number of DST frames (from FRTE sub-chunk of the DST top-level chunk).
         *
         * **Non-null iff the source is DST-compressed** (`compressionType == "DST "`); null
         * for uncompressed DSD input. Per DSDIFF Philips 1.5 §5.4, this is the `numFrames`
         * uint32 field (4 bytes) of the FRTE Frame Information chunk.
         *
         * **Charter A1 discriminator role:** consumers reading either [numFrames] or
         * [frameRate] MUST treat non-null as the unambiguous signal of DST-compressed source.
         * The presence of FRTE is what materializes "this is DST" as data, not the magic of
         * the `compressionType` string alone.
         *
         */
        val numFrames: Long? = null,
        /**
         * Audio-frame rate of DST encoding (Hz; typically 75 fps for SACD-derived material).
         *
         * **Non-null iff the source is DST-compressed**; null for uncompressed DSD input.
         * Per DSDIFF Philips 1.5 §5.4, this is the `frameRate` uint16 field (2 bytes) of FRTE.
         *
         */
        val frameRate: Int? = null,
        /**
         * Parsed COMT (Comments) chunk entries per DSDIFF Philips 1.5 §3.6.
         *
         * Null when no COMT chunk was present in the file. `emptyList()` when COMT was
         * present but `numComments == 0` — distinguishes "no metadata" from "explicitly
         * empty metadata."
         *
         * Album extraction from sacd_extract-convention provenance comments
         * (`"Material ripped from SACD: <album>"`) is a `MediaAnnalist` concern, not a
         * parser concern — the parser captures comments verbatim per spec.
         */
        val comments: List<DffComment>? = null,
        /**
         * File-declared CHNL 4CC channel-ID list, in file interleave order (one 4-char
         * ASCII code per channel — e.g. `["SLFT", "SRGT", "C   ", "LFE ", "LS  ", "RS  "]`).
         * Per DSDIFF Philips 1.5 §3.2.2, the CHNL chunk body is `uint16 numChannels`
         * followed by `numChannels × 4-byte channel-ID`; the ID order *is* the file's
         * declared interleave order (file-declared, ripper-chosen — see charter root-cause
         * discussion).
         *
         * **Null means "no declared order was witnessed"** — either the CHNL body was too
         * short to hold `numChannels` worth of 4-byte IDs (fail-SOFT, not fail-closed: a
         * hard reject here would change live admission behavior, and the witness is strictly
         * additive to the data model — see [DffContainerParser] CHNL-branch KDoc), or the
         * file simply carries no CHNL beyond the count. A null value means the resolver
         * ([com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolver])
         * is not consulted and the WAVEX assumption
         * ([com.voxmachinaaudio.player.audio.transform.ChannelLayout.inferFromChannelCount])
         * stands unchanged.
         *
         * Resolution into a canonical `{layout, permutation}` is NOT this parser's job —
         * see [DsdiffChannelOrderResolver][com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolver].
         * This field only witnesses what the file declared.
         *
         * witnessed (data-model only);
         * consulted live by the resolver + reorder wrapper.
         */
        val declaredChannelIds: List<String>? = null,
    )

    /**
     * Single COMT comment entry per DSDIFF Philips 1.5 §3.6 fixed-size header
     * (`ushort year + uchar month + uchar day + uchar hour + uchar minutes + ushort cmtType
     * + ushort cmtRef + ulong count` = **14 bytes**) followed by `count` text bytes.
     *
     * Field byte widths per spec literal struct layout (empirically verified against the
     * `01 - EXP.dff` test fixture's comment[0] which decodes cleanly as cmtType=3 (file
     * history) + count=45 + "Material ripped from SACD: Axis: Bold As Love"):
     * - [timeStampYear]    0..65535  (ushort)
     * - [timeStampMonth]   0..12     (uchar — spec range)
     * - [timeStampDay]     0..31     (uchar — spec range)
     * - [timeStampHour]    0..23     (uchar — spec range)
     * - [timeStampMinutes] 0..59     (uchar — spec range)
     * - [cmtType]          0..65535  (ushort; 0..3 defined per §3.6 table, 4..65535 reserved)
     * - [cmtRef]           0..65535  (ushort)
     */
    data class DffComment(
        val timeStampYear: Int,
        val timeStampMonth: Int,
        val timeStampDay: Int,
        val timeStampHour: Int,
        val timeStampMinutes: Int,
        val cmtType: Int,
        val cmtRef: Int,
        val text: String,
    )

    private const val FRM8_MAGIC = "FRM8"
    private const val DSD_FORM_TYPE = "DSD "
    private const val PROP_CHUNK = "PROP"
    private const val DSD_DATA_CHUNK = "DSD "
    private const val DST_FRAME_CHUNK = "DST "

    // DST Frame Recognition. Sub-chunk inside DST top-level chunk that carries
    // the frame-count + frame-rate metadata per DSDIFF Philips 1.5 §5.4. Mandatory and
    // (by spec) MUST be the first sub-chunk of DST.
    private const val FRTE_CHUNK = "FRTE"
    /** FRTE body size: numFrames (uint32) + frameRate (uint16) = 6 bytes per DSDIFF §5.4. */
    private const val FRTE_BODY_SIZE = 6L
    private const val FS_CHUNK = "FS  "
    private const val CHNL_CHUNK = "CHNL"
    private const val CMPR_CHUNK = "CMPR"

    // DIIN metadata form and its nested chunks.
    // Per DSDIFF Philips 1.5 §3.7 the DIIN container holds exactly four local chunks:
    // EMID, MARK, DIAR (Artist), DITI (Title). DICT is NOT a DSDIFF 1.5 chunk.
    // There is no DICT_CHUNK constant.
    private const val DIIN_CHUNK = "DIIN"
    private const val DITI_CHUNK = "DITI" // title — count-prefixed ISO-8859-1 string per §3.7.4
    private const val DIAR_CHUNK = "DIAR" // artist — count-prefixed ISO-8859-1 string per §3.7.3

    // Comments Chunk per §3.6.
    // Top-level COMT chunk carries `numComments` followed by that many Comment records.
    private const val COMT_CHUNK = "COMT"

    // Optional embedded ID3v2 chunk written by Sonore/Tascam encoders.
    // IFF chunk ID is "ID3 " (4 bytes, trailing space).
    private const val ID3_CHUNK = "ID3 "

    /** Maximum accepted body size for an embedded ID3v2 chunk (16 MiB). Mirrors DSF path. */
    private const val MAX_ID3_CHUNK_BYTES = 16_000_000L

    /**
     * Parse DSDIFF container from an [InputStream].
     *
     * Reads header chunks to extract metadata. Does not read audio data.
     * The stream is not closed — caller owns lifecycle.
     *
     * Post-condition: a
     * returned [DffMetadata] is well-formed within bounds — top-level `chunkSize`
     * non-negative, `dataSize * 8` does not overflow, `formDataSize` strictly positive
     * and not so large that `12 + formDataSize` overflows.
     *
     * Top-level chunk order is not constrained by the DSDIFF spec; this parser handles
     * any ordering of PROP/DSD /DST /DIIN/ID3  top-level chunks correctly. The
     * `compressionType` discriminator is read from PROP/CMPR and cross-checked against
     * which data chunk was actually observed in a post-walk consistency pass.
     *
     * **DST-compressed input is admitted unconditionally.** DST DFFs flow through the
     * standard parser path; the resulting `compressionType="DST "` discriminator
     * routes downstream to [DstDecodingDsdByteSource] via
     * [DsdStreamUtils.chooseDsdByteSource]. (Charter A1.)
     *
     * **CMPR-absent reclassify:** when the CMPR
     * sub-chunk is absent, `compressionType` defaults to `"DSD "` at parse-init.
     * If the post-walk state reveals a top-level DST frame chunk without a genuine
     * uncompressed DSD data chunk, the `"DSD "` label is a lie introduced by the
     * absent CMPR. The parser reclassifies `compressionType` to `"DST "` in the
     * post-walk consistency pass — before the dual-chunk and FRTE guards — so the
     * discriminator is truth-bearing on all production paths regardless of stream
     * mark-support or content-resolver pre-positioning. The secondary defence-in-depth
     * guard [DsdByteSource.assertContainerShape] is not load-bearing on
     * production paths (see its KDoc for the layering rationale).
     *
     * @throws DffParseException on malformed or unsupported file. Specific rejections:
     *   - magic mismatch (not `"FRM8"`); unsupported form type (not `"DSD "`)
     *   - missing required `FS` (sample rate), `CHNL` (channel count)
     *   - missing data chunk: for `compressionType == "DSD "`, missing top-level `DSD `;
     *     for `compressionType == "DST "`, missing top-level `DST `. Error messages branch
     *     on CMPR to be truth-bearing (Charter B2)
     *   - **DFF-1**: top-level `chunkSize < 0`
     *   - **DFF-2**: `dataSize > Long.MAX_VALUE / 8` (multiplication-overflow
     *     guard). **Scope note:** applies to the uncompressed-DSD branch only; the DST
     *     branch derives sample count from frame count × frame rate (not from byte size ×
     *     8 / channelCount), so the DFF-2 multiplication does not occur on the DST path
     *   - **DFF-3**: `formDataSize <= 0` or `formDataSize > Long.MAX_VALUE - 12`
     *   - **DST FRTE**: missing/malformed FRTE sub-chunk inside DST (size ≠ 6,
     *     `numFrames == 0`, `frameRate == 0`)
     *   - **Post-reclassify**: a CMPR-absent file with a DST frame chunk but no
     *     DSD data chunk is reclassified to `compressionType="DST "` in the post-walk
     *     pass; the subsequent FRTE guard (`numFrames == null`) then rejects if FRTE
     *     was malformed or absent despite the DST chunk header being present
     */
    /**
     * Required [fileSize] parameter.
     *
     * @param fileSize Actual file size in bytes. Used to clamp the FRM8 walk against
     *   real EOF when an encoder over-declares `formDataSize` (Bug 2: sacd_extract writes
     *   formDataSize 1024 bytes longer than the file body). Pass the real size when known
     *   (`File.length()` / `ParcelFileDescriptor.statSize`).
     *
     *   **Unknown-size sentinel:** `fileSize <= 0L` means "unknown — trust formDataSize
     *   unconditionally." This is the documented carve-out for SAF/content-provider FDs
     *   where `statSize` returns `-1L`. On the unknown-size path the Bug 2 hazard returns
     *   for over-declaring encoders; named explicitly, not hidden.
     */
    fun parse(stream: InputStream, fileSize: Long): DffMetadata {
        // FRM8 header: "FRM8" (4) + data size (8) + form type (4) — shared prologue
        // (parseFrm8Header), byte-identical guards to the pre-extraction inline form.
        val formDataSize = parseFrm8Header(stream)

        var sampleRateHz = 0L
        var channelCount = 0
        var compressionType = "DSD "
        // Witnessed CHNL 4CC channel-ID
        // list, file interleave order. See [DffMetadata.declaredChannelIds] KDoc.
        var declaredChannelIds: List<String>? = null
        var dataOffset = 0L
        var dataSize = 0L
        var sampleCountPerChannel = 0L
        var position = 16L // bytes consumed so far

        // DIIN metadata fields.
        var diinTitle: String? = null
        var diinArtist: String? = null
        // Embedded ID3v2 chunk locator (Sonore/Tascam encoder variant).
        var id3ChunkOffset: Long? = null
        var id3ChunkSize: Long? = null

        // DST frame-information fields (populated from FRTE inside DST chunk).
        // Non-null on DST input; null on uncompressed DSD input. See FRTE invariants below.
        var numFrames: Long? = null
        var frameRate: Int? = null

        // Track whether a top-level uncompressed DSD data
        // chunk was observed. Used in the post-walk consistency pass to detect the
        // CMPR='DST ' + DSD-body conflict shape with a truth-bearing Charter B2 message
        // (instead of falling through to the generic FRTE-missing branch).
        var sawDsdDataChunk = false
        // Symmetric tracker for top-level DST chunk
        // observation. Without this, a malformed file containing BOTH a top-level `DST `
        // chunk (which populates numFrames via FRTE) AND a top-level `DSD ` data chunk
        // would silently pass the existing consistency check (which only fires when
        // numFrames == null) — `dataOffset`/`dataSize` would be unconditionally overwritten
        // by whichever chunk parsed last. Rejecting on (sawDsdDataChunk && sawDstFrameChunk)
        // closes that hazard regardless of FRTE state.
        var sawDstFrameChunk = false

        // Amended clamp.
        // Spec-declared end = 12 (FRM8 header) + formDataSize. Sized callers clamp against
        // actual EOF; unknown-size callers (fileSize <= 0) trust spec-declared end (the
        // documented unknown-size carve-out, retains the existing behavior for that cohort).
        var dffComments: List<DffComment>? = null
        val endPosition = if (fileSize > 0L) {
            kotlin.math.min(12L + formDataSize, fileSize)
        } else {
            12L + formDataSize
        }
        while (position < endPosition) {
            if (position + 12 > endPosition) break // not enough room for a chunk header

            val chunkHeader = readExact(stream, 12)
            val chunkId = ascii(chunkHeader, 0, 4)
            val chunkSize = beInt64(chunkHeader, 4)
            // DFF-1: top-level chunkSize must be non-negative.
            // Negative chunkSize would exit skipExact's loop with a corrupted position
            // tracker, then read garbage from the wrong file offset.
            if (chunkSize < 0) {
                throw DffParseException.structural(
                    "DSDIFF top-level chunk '$chunkId' has negative chunkSize: $chunkSize"
                )
            }
            position += 12

            when (chunkId) {
                PROP_CHUNK -> {
                    // PROP chunk contains sub-properties: FS, CHNL, CMPR, etc.
                    val propType = readExact(stream, 4)
                    position += 4
                    val propEnd = position + chunkSize - 4 // -4 for the propType we just read

                    while (position < propEnd) {
                        val subHeader = readExact(stream, 12)
                        val subId = ascii(subHeader, 0, 4)
                        val subSize = beInt64(subHeader, 4)
                        requireNonNegativeSubSize(subId, subSize)
                        position += 12

                        when (subId) {
                            FS_CHUNK -> {
                                val fsData = readPropBody(stream, subId, subSize, 4)
                                sampleRateHz = beUInt32(fsData, 0)
                                position += subSize
                            }
                            CHNL_CHUNK -> {
                                val chnlData = readPropBody(stream, subId, subSize, 2)
                                channelCount = beUInt16(chnlData, 0)
                                // Per DSDIFF
                                // Philips 1.5 §3.2.2 the CHNL body is `uint16 numChannels`
                                // followed by `numChannels × 4-byte channel-ID`. Witness the
                                // declared IDs in file interleave order.
                                //
                                // FAIL-SOFT, not fail-closed, on a short/malformed body: a
                                // hard reject here would change LIVE admission behavior, and
                                // this parser is not the resolver — witnessing stays strictly
                                // additive to the data model. Recording
                                // null defers entirely to the WAVEX assumption
                                // downstream (zero main-line regression on this cohort). The
                                // resolver (audio/transform/DsdiffChannelOrderResolver) IS
                                // wired into the live chain for the non-null
                                // cohort — a witnessed-but-unrecognized declared order now
                                // actively refuses rather than falling through to WAVEX.
                                val expectedIdBytes = channelCount * 4
                                declaredChannelIds = if (channelCount > 0 && chnlData.size - 2 >= expectedIdBytes) {
                                    (0 until channelCount).map { i -> ascii(chnlData, 2 + i * 4, 4) }
                                } else {
                                    null
                                }
                                position += subSize
                            }
                            CMPR_CHUNK -> {
                                val cmprData = readPropBody(stream, subId, subSize, 4)
                                // Validation extracted to [decodeCmprChunk],
                                // shared with [locateDataChunk]'s
                                // CMPR decode; guards byte-identical to the pre-extraction
                                // inline form (printable-ASCII + name-length).
                                compressionType = decodeCmprChunk(cmprData, subSize)
                                position += subSize
                            }
                            else -> {
                                // Skip unknown property
                                skipExact(stream, subSize)
                                position += subSize
                            }
                        }
                        // Pad to even boundary
                        if (subSize % 2 != 0L) {
                            skipExact(stream, 1)
                            position += 1
                        }
                    }
                }
                DSD_DATA_CHUNK -> {
                    // DSD sound data: chunk contains raw DSD bytes
                    sawDsdDataChunk = true
                    dataOffset = position
                    dataSize = chunkSize
                    // Derived-quantity math extracted to the shared
                    // [uncompressedSampleCountPerChannel] helper, so [DffSelfWitness.toStreamInfo]
                    // does not reimplement the DFF-2 overflow guard + `dataSize*8/channelCount`
                    // verbatim. Guard + arithmetic byte-identical to the inline form.
                    sampleCountPerChannel = uncompressedSampleCountPerChannel(dataSize, channelCount)
                    // Don't read data — just record offset
                    skipExact(stream, chunkSize)
                    position += chunkSize
                }
                DST_FRAME_CHUNK -> {
                    // Record DST observation symmetric
                    // with sawDsdDataChunk. Both flags participate in the post-walk dual-chunk
                    // consistency check (rejects files declaring both data envelopes).
                    sawDstFrameChunk = true
                    // DST-compressed DSDIFF body. Per DSDIFF Philips 1.5 §5.4 the DST
                    // chunk body opens with the mandatory FRTE Frame Information sub-chunk
                    // (chunkId "FRTE", chunkSize=6, numFrames uint32, frameRate uint16),
                    // followed by one or more DSTF frame sub-chunks (decoder territory).
                    //
                    // Only FRTE metadata is consumed here; decoding is the DST decoder's job.
                    //
                    // KDoc warning: `dataOffset`/`dataSize` recorded below point at the DST
                    // chunk *body* — these are compressed bytes, NOT raw 1-bit DSD samples.
                    // Routing safety is enforced by the `compressionType="DST "`
                    // discriminator + `chooseDsdByteSource`'s exhaustive `when`
                    // which dispatches DST bytes to the native `DstDecodingDsdByteSource`,
                    // never the raw [DsdByteSource].
                    dataOffset = position
                    dataSize = chunkSize
                    // Note: DFF-2 multiplication-overflow guard explicitly NOT applied here.
                    // DST sample count derives from numFrames × samples-per-frame (= sampleRateHz
                    // / frameRate), not from `dataSize * 8 / channelCount`. The dataSize for DST
                    // is a compressed-byte count; the byte→sample multiplier is meaningless.

                    val dstEnd = position + chunkSize
                    // FRTE MUST be the first sub-chunk of DST per §5.4. We do not "search" for
                    // it — if the first 12 header bytes are not FRTE, that is a spec violation
                    // and we reject loudly. This closes synthetic test FRTE-not-first.
                    //
                    // Tightened lower bound: FRTE header (12 bytes) +
                    // FRTE body (FRTE_BODY_SIZE = 6 bytes) = 18 bytes minimum. The earlier
                    // `>= 12L` guard let 12 <= chunkSize < 18 pass the gate, then leaked a raw
                    // IOException from readExact on the under-sized FRTE body instead of the
                    // documented DffParseException. Bound is now header+body inclusive.
                    if (chunkSize >= 12L + FRTE_BODY_SIZE) {
                        val frteHeader = readExact(stream, 12)
                        val frteId = ascii(frteHeader, 0, 4)
                        val frteSize = beInt64(frteHeader, 4)
                        position += 12
                        if (frteId != FRTE_CHUNK) {
                            throw DffParseException.structural(
                                "DSDIFF DST chunk: first sub-chunk is '$frteId' but FRTE is mandatory first per §5.4"
                            )
                        }
                        if (frteSize != FRTE_BODY_SIZE) {
                            throw DffParseException.structural(
                                "DSDIFF FRTE: chunkSize=$frteSize but spec requires exactly $FRTE_BODY_SIZE bytes (numFrames u32 + frameRate u16)"
                            )
                        }
                        val frteBody = readExact(stream, FRTE_BODY_SIZE.toInt())
                        position += FRTE_BODY_SIZE
                        val nf = beUInt32(frteBody, 0)
                        val fr = beUInt16(frteBody, 4)
                        if (nf == 0L) {
                            throw DffParseException.structural(
                                "DSDIFF FRTE: numFrames is 0 (DST-compressed stream cannot carry zero frames)"
                            )
                        }
                        if (fr == 0) {
                            throw DffParseException.structural(
                                "DSDIFF FRTE: frameRate is 0 (DST-compressed stream cannot carry zero frame-rate)"
                            )
                        }
                        numFrames = nf
                        frameRate = fr
                        // Derive uncompressed-DSD sample count for DST containers
                        // from FRTE: each frame covers exactly 1/frameRate seconds
                        // of audio at sampleRateHz samples/second, so
                        //   sampleCountPerChannel = numFrames × sampleRateHz / frameRate
                        // This is the same semantic as raw-DSD's `dataSize * 8 /
                        // channelCount`: uncompressed samples per channel (NOT
                        // compressed byte count). Downstream consumers
                        // (buildDsdPrewarmPayload's `pcmTargetFrames`, etc.) require
                        // this for correct duration-aware decisions. Field defect
                        // Leaving this at 0 caused pcmTargetFrames=0,
                        // which drove audibleRemaining negative at track start, which
                        // fired prewarm immediately, which locked the fidelity policy
                        // chip for the entire DST-decimated playback (released only
                        // when the user switched to a non-DST track that supplied a
                        // valid targetFrames).
                        if (sampleRateHz > 0 && fr > 0) {
                            sampleCountPerChannel = nf * sampleRateHz / fr.toLong()
                        }
                        // IFF pad byte for odd-sized sub-chunk (FRTE is 6 bytes so even — no pad).
                        // Skip whatever remains of the DST chunk body (DSTF frames + any other
                        // sub-chunks); the DST decoder rewinds via dataOffset.
                        val remaining = dstEnd - position
                        if (remaining > 0) {
                            skipExact(stream, remaining)
                            position = dstEnd
                        }
                    } else {
                        throw DffParseException.structural(
                            "DSDIFF DST chunk: body size=$chunkSize is too small to contain FRTE sub-chunk"
                        )
                    }
                }
                DIIN_CHUNK -> {
                    // DSDIFF-native metadata form. Per §3.7 the DIIN container holds
                    // EMID, MARK, DIAR (Artist), DITI (Title) — exactly four spec-defined local
                    // chunks. Vendor extensions are skipped by the `else ->` arm.
                    // There is no DICT_CHUNK constant or "copyright" semantic
                    // (not in DSDIFF 1.5).
                    //
                    // Per §3.7 the DIIN container does NOT carry an IFF FORM-style 4-byte
                    // form-type ID before its local chunks — `EmChunks[]` begins immediately
                    // after `ckDataSize`. The earlier implementation ate a
                    // 4-byte "form type" which consumed the first sub-chunk's ID (typically
                    // MARK, since sacd_extract emits MARK before DIAR/DITI), causing the
                    // inner walker to misalign and silently skip the entire DIIN body — the
                    // root cause of "Castles renders as filename-as-title" beyond Bug 1.
                    // Nested chunk walk is FLAT — no recursion into DIIN sub-forms.
                    val diinEnd = position + chunkSize
                    if (chunkSize >= 12L) {
                        // Walk nested chunks until the DIIN body ends.
                        while (position + 12 <= diinEnd) {
                            val nestedHeader = readExact(stream, 12)
                            val nestedId = ascii(nestedHeader, 0, 4)
                            val nestedSize = beInt64(nestedHeader, 4)
                            position += 12
                            // Bounds guard: reject chunk declaring size beyond remaining DIIN space.
                            if (nestedSize < 0 || position + nestedSize > diinEnd) {
                                // Malformed nested chunk — skip to DIIN end.
                                val remaining = diinEnd - position
                                if (remaining > 0) { skipExact(stream, remaining); position = diinEnd }
                                break
                            }
                            when (nestedId) {
                                DITI_CHUNK -> {
                                    // §3.7.4 Title Chunk — count-prefixed text.
                                    // Body layout: ulong count + text[count] + pad-if-count-odd.
                                    diinTitle = decodeCountPrefixedText(stream, nestedSize, "DITI")
                                    position += nestedSize
                                }
                                DIAR_CHUNK -> {
                                    // §3.7.3 Artist Chunk — count-prefixed text (same shape as DITI).
                                    diinArtist = decodeCountPrefixedText(stream, nestedSize, "DIAR")
                                    position += nestedSize
                                }
                                else -> {
                                    // Unknown nested chunk — skip.
                                    skipExact(stream, nestedSize)
                                    position += nestedSize
                                }
                            }
                            // IFF pad byte for odd-sized nested chunks.
                            if (nestedSize % 2 != 0L) {
                                if (position < diinEnd) { skipExact(stream, 1); position += 1 }
                            }
                        }
                        // Skip any unread bytes to align to DIIN end (e.g. truncated nested walk).
                        if (position < diinEnd) {
                            skipExact(stream, diinEnd - position)
                            position = diinEnd
                        }
                    } else {
                        skipExact(stream, chunkSize)
                        position += chunkSize
                    }
                }
                FRTE_CHUNK -> {
                    // FRTE is a SUB-chunk of DST per DSDIFF §5.4
                    // and must never appear at the top level. A stray top-level FRTE indicates
                    // either an encoder bug or a corrupted file; reject loudly per Charter B2
                    // rather than silently skipping it as an unknown chunk.
                    throw DffParseException.structural(
                        "FRTE chunk found at DSDIFF top level — FRTE may only appear as the first sub-chunk inside a DST top-level chunk (DSDIFF §5.4)"
                    )
                }
                ID3_CHUNK -> {
                    // optional embedded ID3v2 chunk written by Sonore/Tascam encoders.
                    // Record the body offset and size; do NOT read the body (defer to resolveArt
                    // via Id3v2FrameDecoder — scan-time only reads headers per Performance §4).
                    //
                    // Hard reject: body > 16 MiB (malformed/attack file guard — Performance §2).
                    if (chunkSize > 0 && chunkSize <= MAX_ID3_CHUNK_BYTES) {
                        id3ChunkOffset = position    // position is already past the 12-byte IFF header
                        id3ChunkSize = chunkSize
                    }
                    skipExact(stream, chunkSize)
                    position += chunkSize
                }
                COMT_CHUNK -> {
                    // §3.6 Comments Chunk.
                    // Body: ushort numComments, then exactly numComments Comment records.
                    // Each Comment = 14-byte fixed header (ushort year + uchar month/day/hour/
                    // minutes + ushort cmtType + ushort cmtRef + ulong count) + count text
                    // bytes + pad byte if count is odd to keep each Comment even-byte-aligned
                    // per spec. Empirically verified against 01 - EXP.dff (a rejected
                    // 11-byte misreading).
                    dffComments = parseComtBody(stream, chunkSize)
                    position += chunkSize
                }
                else -> {
                    // Skip unknown top-level chunk
                    skipExact(stream, chunkSize)
                    position += chunkSize
                }
            }
            // Pad to even boundary
            if (chunkSize % 2 != 0L) {
                skipExact(stream, 1)
                position += 1
            }
        }

        // Validate required fields
        if (sampleRateHz == 0L) throw DffParseException.structural("Missing FS (sample rate) property")
        if (channelCount == 0) throw DffParseException.structural("Missing CHNL (channel count) property")
        // Branched data-chunk error per Charter B2: name the discriminator that
        // determined which chunk was expected. "DSD " is the default when CMPR is absent
        // (DSDIFF §5.x), so we still report the DSD branch in that case.
        if (dataSize == 0L) {
            when (compressionType) {
                "DST " -> throw DffParseException.structural("Missing DST data chunk (CMPR declared DST compression)")
                else -> throw DffParseException.structural("Missing DSD data chunk (CMPR absent or declared uncompressed DSD)")
            }
        }

        // CMPR-absent reclassify.
        //
        // A DST-bearing body cannot carry
        // compressionType="DSD "; the parser reclassifies the mismatch at parse time,
        // before any stream skip, independent of stream mark-support. The discriminator
        // that drives chooseDsdByteSource is truth-bearing on every production path.
        //
        // When CMPR is absent the default compressionType (set at parse-init) is "DSD ". If the
        // walk observed a top-level DST frame chunk (sawDstFrameChunk=true) without any
        // uncompressed DSD data chunk (sawDsdDataChunk=false), the "DSD " label is a lie
        // introduced by the absent CMPR — reclassify to "DST " so that:
        //   (a) chooseDsdByteSource routes to DstDecodingDsdByteSource (not raw passthrough)
        //   (b) the post-walk consistency guards below evaluate the corrected value
        //   (c) DsdStreamInfo.compressionType and dsdContainer derive correctly via toStreamInfo()
        //
        // Insertion point: BEFORE the dual-chunk check so the corrected compressionType
        // participates in every consistency gate that follows.
        //
        // Condition decomposed:
        //   compressionType == "DSD " — still carrying the default (CMPR absent OR CMPR="DSD ")
        //   sawDstFrameChunk          — a real DST frame chunk was observed in the walk
        //   !sawDsdDataChunk          — NO genuine uncompressed DSD data chunk present
        //                              (if both are present, the dual-chunk reject below fires)
        if (compressionType == "DSD " && sawDstFrameChunk && !sawDsdDataChunk) {
            compressionType = "DST "
        }

        // Symmetric dual-chunk rejection. A DSDIFF
        // file must contain exactly one of DSD or DST data chunks, never both. The earlier
        // 1 check below only fires when `numFrames == null`; a malformed file
        // declaring BOTH a top-level DST chunk (FRTE-populated, numFrames != null) AND a
        // top-level DSD data chunk passed silently — `dataOffset`/`dataSize` would just be
        // overwritten by whichever chunk parsed last. This dual-flag rejection closes that
        // hazard regardless of FRTE state and regardless of CMPR declaration (also catches
        // the encoder-confusion case where CMPR is wrong AND both data chunks are present).
        // Note: when BOTH chunks are present sawDsdDataChunk=true, so the reclassify
        // condition above (!sawDsdDataChunk) is false — the reclassify does NOT mask this
        // dual-chunk shape; it falls through correctly to the throw below.
        if (sawDsdDataChunk && sawDstFrameChunk) {
            throw DffParseException.structural(
                "DSDIFF contains BOTH top-level DSD and DST data chunks — file is malformed (a DSDIFF file must contain exactly one of DSD or DST data chunks, not both)."
            )
        }

        // Name the CMPR=DST + DSD-body conflict directly when
        // we can prove it (a DSD data chunk was observed and no DST chunk materialized).
        // This is more truth-bearing than the generic "no FRTE" message below, which is
        // accurate but lets the caller misdiagnose the file shape. Still useful for the
        // "no DST chunk at all" sub-case (CMPR=DST + only DSD body, sawDstFrameChunk=false);
        // the dual-chunk check above handles the "both chunks present" case.
        if (compressionType == "DST " && sawDsdDataChunk && numFrames == null) {
            throw DffParseException.structural(
                "DSDIFF declares CMPR='DST ' (compressed) but contains uncompressed DSD data chunk — file is malformed (CMPR/data chunk type mismatch)."
            )
        }

        // DST safety guard. CMPR declared DST but no FRTE materialized: malformed.
        // (Cannot occur in well-formed input because DST top-level chunk is what populates
        // numFrames/frameRate, but a CMPR=DST + DSD-data file would slip past otherwise.)
        if (compressionType == "DST " && (numFrames == null || frameRate == null)) {
            throw DffParseException.structural(
                "DSDIFF CMPR declares DST compression but no FRTE Frame Information was parsed (malformed)"
            )
        }
        // DST DFFs are admitted unconditionally. The `compressionType="DST "` discriminator + `chooseDsdByteSource`
        // exhaustive `when` route DST bytes through `DstDecodingDsdByteSource`
        // crash-loud at the byte-source layer if any caller bypasses dispatch.

        val dsdRate = DsdRate.fromBitRateHz(sampleRateHz)
        // Duration derivation diverges by compression branch:
        //   - DSD (uncompressed): durationMs = sampleCountPerChannel * 1000 / sampleRateHz
        //   - DST (compressed):   durationMs = numFrames * 1000 / frameRate
        //     (each DST frame covers exactly one frameRate-tick of audio per DSDIFF §5.4)
        val durationMs = if (compressionType == "DST " && numFrames != null && frameRate != null && frameRate > 0) {
            numFrames * 1000L / frameRate
        } else {
            // Shared with [DffSelfWitness.toStreamInfo].
            uncompressedDurationMs(sampleCountPerChannel, sampleRateHz)
        }

        return DffMetadata(
            formDataSize = formDataSize,
            sampleRateHz = sampleRateHz,
            channelCount = channelCount,
            compressionType = compressionType,
            sampleCountPerChannel = sampleCountPerChannel,
            dataOffset = dataOffset,
            dataSize = dataSize,
            dsdRate = dsdRate,
            durationMs = durationMs,
            title = diinTitle,
            artist = diinArtist,
            id3v2ChunkOffset = id3ChunkOffset,
            id3v2ChunkSize = id3ChunkSize,
            numFrames = numFrames,
            frameRate = frameRate,
            comments = dffComments,
            declaredChannelIds = declaredChannelIds,
        )
    }

    /**
     * Structural self-witness of a forward-only DFF walk
     * ([locateDataChunk]).
     *
     * Unlike [DffMetadata] (the full [parse] result, sized for local random-access
     * callers), this is deliberately minimal: exactly the fields
     * [HttpDsdByteSource.openAndPosition]'s compare-and-refuse
     * needs to adjudicate the render connection's own delivered bytes against the
     * classification that already committed the session/regime (`streamInfo`) —
     * [channelCount] and [sampleRateHz] (witnessed from the file's own `PROP`/`FS`/
     * `CHNL` sub-chunks, when they precede the data chunk — see [locateDataChunk]
     * KDoc "Ordering" note) and [dataSize] (the located data chunk's own declared
     * `chunkSize`, previously discarded).
     */
    data class DffSelfWitness(
        /** Byte offset of the first payload byte of the located data chunk. */
        val dataOffset: Long,
        /** Declared size of the located data chunk's payload, in bytes. */
        val dataSize: Long,
        /**
         * Channel count witnessed from a `CHNL` sub-chunk encountered before the
         * data chunk. `0` means "not witnessed" — either no `PROP`/`CHNL` was seen
         * before the data chunk (see "Ordering" note below), which the caller
         * MUST treat as a self-witness gap, not a channel count of zero.
         */
        val channelCount: Int,
        /**
         * Sample rate (Hz) witnessed from an `FS` sub-chunk encountered before the
         * data chunk. `0L` means "not witnessed" — same caveat as [channelCount].
         */
        val sampleRateHz: Long,
        /**
         * Compression discriminator, resolved with the same truth-bearing rules
         * [parse] applies:
         * a `CMPR` sub-chunk witnessed before the
         * data chunk supplies the value (validated by the same shared
         * `decodeCmprChunk` guards [parse] uses); absent CMPR defaults to `"DSD "`;
         * and locating a top-level `DST ` frame chunk while still carrying the
         * `"DSD "` default reclassifies to `"DST "` — mirroring [parse]'s
         * CMPR-absent reclassify so the discriminator is never a lie. A witnessed
         * `CMPR = "DST "` followed by an uncompressed `DSD ` data chunk throws the
         * same malformed-file [DffParseException] [parse]'s post-walk consistency
         * pass throws.
         */
        val compressionType: String = "DSD ",
        /**
         * CHNL-declared 4CC channel-ID list witnessed before the data chunk, file
         * interleave order — same fail-soft semantics as
         * [DffMetadata.declaredChannelIds] (null = no usable declared order; the
         * consumer keeps the WAVEX assumption). Decoded from the same CHNL body
         * bytes the walk was already reading for [channelCount] — zero extra I/O.
         */
        val declaredChannelIds: List<String>? = null,
    )

    /**
     * Locate the primary audio-data chunk's payload offset — and witness its
     * structural parameters — by walking ONLY as far as necessary.
     * read-from-zero self-witness.
     *
     * Unlike [parse], which walks the ENTIRE top-level chunk sequence (skipping/
     * discarding the full data-chunk body, and any trailing DIIN/COMT/ID3 metadata
     * chunks) to extract complete metadata for local random-access callers, this
     * function verifies the same FRM8-magic + DSD-form-type guard [parse] opens
     * with, decodes any `PROP`/`FS`/`CHNL`/`CMPR` sub-chunks it passes along the
     * way (cheap — metadata-sized, not audio-sized; the exact bytes [parse] would
     * otherwise blind-skip; CMPR + the CHNL 4CC ID list are decoded so the
     * HTTP header probe's bounded DFF
     * classification — `DffSelfWitness.toStreamInfo` — is as truth-bearing as a
     * full parse), then STOPS the walk the instant a top-level
     * `DSD `/`DST ` chunk's 12-byte header is consumed — the stream is left
     * positioned at the first byte of audio payload, with NO payload bytes (and no
     * trailing-chunk bytes) read or discarded. This is the shape a forward-only,
     * non-seekable render connection ([HttpDsdByteSource]) needs: confirm "this
     * really is DSDIFF, here is where playback begins, and here is what it
     * actually is" without paying to walk the rest of the file first — cheaper
     * than the seek it replaces, zero extra HTTP requests, genuinely forward-only.
     *
     * **Ordering (fail-closed by construction, not a silent gap).** Per DSDIFF
     * Philips 1.5 the top-level chunk order is not spec-constrained, and every
     * known real-world encoder (and this file's own [validDffHeaderBytes]-shaped
     * fixtures) writes `PROP` before the top-level `DSD `/`DST ` chunk. If a file
     * defied that convention and put the data chunk first, this function would
     * return [DffSelfWitness.channelCount]/[DffSelfWitness.sampleRateHz] as `0`
     * (unwitnessed) rather than walking further to find a later `PROP` — the
     * caller ([HttpDsdByteSource.openAndPosition]) then refuses on the resulting
     * contradiction against a non-zero classified `streamInfo`, which is the
     * SAFE default under the "no trust, refuse on ambiguity" doctrine
     *  — never a silently-admitted unwitnessed
     * stream.
     *
     * **Multi-PROP (one half cured, one half
     * documented residual).** A second top-level `PROP` chunk (or a second `CMPR`
     * sub-chunk within one `PROP`) encountered BEFORE the data chunk is refused
     * with a [DffParseException]: a full [parse] resolves such duplicates
     * last-writer-wins over the WHOLE file, and a bounded walk cannot know whether
     * a further property chunk lies beyond the data chunk it stops at — refusing
     * the ambiguity outright is the fail-closed choice (this makes the bounded walk
     * deliberately STRICTER than [parse] on pre-data duplicates; a refused
     * pathological stream, never a mis-witnessed one). The residual half is
     * structural and only documentable: chunks AFTER the located data chunk's
     * header lie outside this walk's vision by design (reading past the header
     * would defeat the positioning contract), so a pathological file carrying a
     * post-data `PROP` (e.g. a late `CMPR='DST '`) classifies here on the pre-data
     * evidence while [parse] over the full file refuses it — the played byte
     * region (dataOffset/dataSize) is identical either way, and every known
     * real-world encoder writes exactly one `PROP`, before the data chunk.
     *
     * A magic/form-type mismatch (the delivered bytes are not DSDIFF at all — a
     * witnessed transcode) throws the identical [DffParseException] [parse] would
     * throw at the same guard.
     *
     * @return [DffSelfWitness] — [DffSelfWitness.dataOffset] mirrors
     *   [DffMetadata.dataOffset] semantics (points at DST compressed-frame bytes
     *   when the located chunk is `DST `, matching [parse]'s own documented
     *   dataOffset/dataSize semantics for that branch).
     * @throws DffParseException on FRM8/form-type mismatch, malformed chunk headers,
     *   or if the walk exhausts [formDataSize] without finding a top-level `DSD `/
     *   `DST ` chunk.
     */
    fun locateDataChunk(stream: InputStream): DffSelfWitness {
        // Shared FRM8 prologue — byte-identical guards to [parse].
        val formDataSize = parseFrm8Header(stream)

        var position = 16L
        val endPosition = 12L + formDataSize
        var witnessedChannelCount = 0
        var witnessedSampleRateHz = 0L
        // For the DFF header-probe
        // reroute, CMPR and the CHNL 4CC ID list are now decoded along the walk,
        // from the same PROP bytes previously blind-skipped, so a bounded probe
        // can derive a truth-bearing DsdStreamInfo (see DffSelfWitness.toStreamInfo)
        // without [parse]'s full-file walk. Zero extra I/O.
        var witnessedCompressionType = "DSD "
        var witnessedChannelIds: List<String>? = null
        // Duplicate-property tracking — see the KDoc "Multi-PROP" note.
        var sawPropChunk = false
        var sawCmprSubChunk = false
        while (position < endPosition) {
            if (position + 12 > endPosition) break
            val chunkHeader = readExact(stream, 12)
            val chunkId = ascii(chunkHeader, 0, 4)
            val chunkSize = beInt64(chunkHeader, 4)
            if (chunkSize < 0) {
                throw DffParseException.structural(
                    "DSDIFF top-level chunk '$chunkId' has negative chunkSize: $chunkSize"
                )
            }
            position += 12
            when (chunkId) {
                DSD_DATA_CHUNK, DST_FRAME_CHUNK -> {
                    // Positioned at the first payload byte — the self-witness's job
                    // is done. Do NOT read the payload or continue the walk: any
                    // trailing metadata chunks (DIIN/COMT/ID3) are irrelevant to
                    // positioning and reading them here would defeat the whole
                    // point of this function.
                    //
                    // Compression-truth consistency (mirrors [parse]'s
                    // post-walk pass on the evidence this bounded walk has seen):
                    // a witnessed CMPR='DST ' followed by an uncompressed DSD data
                    // chunk is the same malformed shape [parse] rejects; a DST
                    // frame chunk located while still carrying the 'DSD ' default
                    // is [parse]'s CMPR-absent reclassify — the label must not
                    // lie about the bytes that follow.
                    if (chunkId == DSD_DATA_CHUNK && witnessedCompressionType == "DST ") {
                        throw DffParseException.structural(
                            "DSDIFF declares CMPR='DST ' (compressed) but contains uncompressed DSD data chunk — file is malformed (CMPR/data chunk type mismatch)."
                        )
                    }
                    if (chunkId == DST_FRAME_CHUNK && witnessedCompressionType == "DSD ") {
                        witnessedCompressionType = "DST "
                    }
                    return DffSelfWitness(
                        dataOffset = position,
                        dataSize = chunkSize,
                        channelCount = witnessedChannelCount,
                        sampleRateHz = witnessedSampleRateHz,
                        compressionType = witnessedCompressionType,
                        declaredChannelIds = witnessedChannelIds,
                    )
                }
                PROP_CHUNK -> {
                    // A SECOND top-level PROP before the data chunk
                    // is refused — property authority is ambiguous under a bounded
                    // walk (parse() resolves duplicates last-writer-wins over the
                    // whole file, which this walk structurally cannot replicate).
                    // Fail-closed.
                    if (sawPropChunk) {
                        throw DffParseException.structural(
                            "DSDIFF contains a second top-level PROP chunk before the data chunk — " +
                                "bounded classification refused (ambiguous property authority)"
                        )
                    }
                    sawPropChunk = true
                    // Decode FS/CHNL sub-chunks along the way — the
                    // structural self-witness data the compare-and-refuse cure
                    // needs. Same byte cost as the pre-cure blind skipExact(chunkSize)
                    // — these bytes were always read off the wire, just discarded.
                    val propType = readExact(stream, 4)
                    position += 4
                    val propEnd = position + chunkSize - 4
                    while (position < propEnd) {
                        val subHeader = readExact(stream, 12)
                        val subId = ascii(subHeader, 0, 4)
                        val subSize = beInt64(subHeader, 4)
                        requireNonNegativeSubSize(subId, subSize)
                        position += 12
                        when (subId) {
                            FS_CHUNK -> {
                                val fsData = readPropBody(stream, subId, subSize, 4)
                                witnessedSampleRateHz = beUInt32(fsData, 0)
                                position += subSize
                            }
                            CHNL_CHUNK -> {
                                val chnlData = readPropBody(stream, subId, subSize, 2)
                                witnessedChannelCount = beUInt16(chnlData, 0)
                                // witness the declared 4CC IDs from the same
                                // bytes — identical fail-soft semantics to [parse]'s
                                // CHNL arm (short/malformed body records null, never
                                // a hard reject; see DffMetadata.declaredChannelIds).
                                val expectedIdBytes = witnessedChannelCount * 4
                                witnessedChannelIds = if (
                                    witnessedChannelCount > 0 && chnlData.size - 2 >= expectedIdBytes
                                ) {
                                    (0 until witnessedChannelCount).map { i -> ascii(chnlData, 2 + i * 4, 4) }
                                } else {
                                    null
                                }
                                position += subSize
                            }
                            CMPR_CHUNK -> {
                                // A second CMPR within the PROP scope
                                // is the same ambiguous-authority shape as a second
                                // PROP — refused (see the KDoc "Multi-PROP" note).
                                if (sawCmprSubChunk) {
                                    throw DffParseException.structural(
                                        "DSDIFF PROP chunk contains a second CMPR sub-chunk — " +
                                            "bounded classification refused (ambiguous compression authority)"
                                    )
                                }
                                sawCmprSubChunk = true
                                // decode CMPR with the SAME validation guards
                                // [parse] applies (shared decodeCmprChunk) — the
                                // bounded probe's compression discriminator must be
                                // as truth-bearing as the full parse's.
                                val cmprData = readPropBody(stream, subId, subSize, 4)
                                witnessedCompressionType = decodeCmprChunk(cmprData, subSize)
                                position += subSize
                            }
                            else -> {
                                skipExact(stream, subSize)
                                position += subSize
                            }
                        }
                        if (subSize % 2 != 0L) {
                            skipExact(stream, 1)
                            position += 1
                        }
                    }
                    if (chunkSize % 2 != 0L) {
                        skipExact(stream, 1)
                        position += 1
                    }
                }
                else -> {
                    skipExact(stream, chunkSize)
                    position += chunkSize
                    if (chunkSize % 2 != 0L) {
                        skipExact(stream, 1)
                        position += 1
                    }
                }
            }
        }
        throw DffParseException.structural(
            "DSDIFF: no top-level DSD/DST data chunk found within declared formDataSize=$formDataSize"
        )
    }

    /**
     * Uncompressed-DSD sample count per channel from a data chunk's declared byte
     * size — shared by [parse]'s DSD data-chunk arm and
     * [DffSelfWitness][DsdStreamInfo]'s `toStreamInfo` derivation.
     * The two sites previously
     * carried the guard + arithmetic verbatim. Each byte carries 8 DSD samples,
     * interleaved by channel.
     *
     * DFF-2: multiplication-overflow guard on
     * `dataSize * 8 / channelCount` (mirrors DSF Rule 5). A non-positive
     * [channelCount] yields `0L` ("unknown"), matching [parse]'s pre-extraction
     * `if (channelCount > 0)` conditional byte-identically.
     *
     * @throws DffParseException when `dataSize * 8` would overflow — identical
     *   message to the pre-extraction inline form.
     */
    internal fun uncompressedSampleCountPerChannel(dataSize: Long, channelCount: Int): Long {
        if (dataSize > Long.MAX_VALUE / 8L) {
            throw DffParseException.structural(
                "DSDIFF dataSize $dataSize exceeds Long.MAX_VALUE / 8 (multiplication-overflow guard)"
            )
        }
        return if (channelCount > 0) dataSize * 8 / channelCount else 0L
    }

    /**
     * Duration in milliseconds from an uncompressed-DSD per-channel sample count —
     * shared by [parse]'s non-DST duration branch and `DffSelfWitness.toStreamInfo`
     * `0L` when the sample rate is unwitnessed/non-positive,
     * matching both sites' pre-extraction conditionals byte-identically.
     */
    internal fun uncompressedDurationMs(sampleCountPerChannel: Long, sampleRateHz: Long): Long =
        if (sampleRateHz > 0) sampleCountPerChannel * 1000 / sampleRateHz else 0L

    /**
     * Shared FRM8-envelope prologue for [parse] and [locateDataChunk].
     * The two walkers previously carried
     * this guard sequence verbatim. Reads exactly the 16-byte FRM8 header
     * (`"FRM8"` magic + uint64 formDataSize + `"DSD "` form type).
     *
     * DFF-3: formDataSize must be strictly positive and small
     * enough that `12L + formDataSize` cannot overflow. Closes the malicious-large
     * case (where `endPosition = 12L + formDataSize` overflows to negative, the
     * walk short-circuits, and the parser returns default fields — a doctrinal lie)
     * AND the negative-formDataSize case (explicit rejection is truth-bearing under
     * Charter B2, vs. a misleading side-effect "Missing FS" message).
     *
     * @return The validated formDataSize.
     * @throws DffParseException on magic mismatch, out-of-bounds formDataSize, or
     *   unsupported form type — identical messages to the pre-extraction inline form.
     */
    private fun parseFrm8Header(stream: InputStream): Long {
        val frm8 = readExact(stream, 16)
        val magic = ascii(frm8, 0, 4)
        if (magic != FRM8_MAGIC) {
            throw DffParseException("Not a DSDIFF file: magic='$magic' (expected 'FRM8')")
        }
        val formDataSize = beInt64(frm8, 4)
        if (formDataSize <= 0 || formDataSize > Long.MAX_VALUE - 12L) {
            throw DffParseException.structural(
                "DSDIFF formDataSize $formDataSize is out of bounds (must be in [1, Long.MAX_VALUE - 12])"
            )
        }
        val formType = ascii(frm8, 12, 4)
        if (formType != DSD_FORM_TYPE) {
            throw DffParseException.structural("Unsupported form type: '$formType' (expected 'DSD ')")
        }
        return formDataSize
    }

    /**
     * Validate and decode a CMPR sub-chunk body — shared by [parse] and
     * [locateDataChunk].
     *
     * Per Charter B2, the 4-byte compressionType must be
     * printable ASCII (0x20..0x7E) — non-printable bytes indicate encoder
     * corruption and are rejected loudly rather than propagated into downstream
     * compressionType comparisons.
     *
     * Per Charter B2, the compressionName
     * Pascal-string length byte (byte 5, counting the human-readable name in
     * bytes 6..N) must not exceed the remaining payload — an oversized count
     * indicates a corrupt CMPR chunk. Skipped when `subSize < 5`. An UNDERSIZED CMPR
     * (`subSize < 4`) never reaches this function: both walks read the body through
     * [readPropBody], which refuses it as a STRUCTURAL reject:
     * the short array this loop would index past cannot occur).
     *
     * @return The 4-character compressionType (e.g. `"DSD "`, `"DST "`).
     * @throws DffParseException on either validation failure — identical messages
     *   to the pre-extraction inline form.
     */
    private fun decodeCmprChunk(cmprData: ByteArray, subSize: Long): String {
        for (i in 0 until 4) {
            val b = cmprData[i].toInt() and 0xFF
            if (b < 0x20 || b > 0x7E) {
                val hex = (0 until 4).joinToString(" ") {
                    "0x%02X".format(cmprData[it].toInt() and 0xFF)
                }
                throw DffParseException.structural(
                    "CMPR declared invalid compression type: bytes $hex — must be 4-character printable ASCII (e.g., 'DSD ' or 'DST ')"
                )
            }
        }
        if (subSize >= 5) {
            val compressionNameLength = cmprData[4].toInt() and 0xFF
            val availableNameBytes = (subSize - 5L).toInt()
            if (compressionNameLength > availableNameBytes) {
                throw DffParseException.structural(
                    "CMPR compressionName length byte ($compressionNameLength) exceeds available payload bytes ($availableNameBytes) — CMPR chunk malformed"
                )
            }
        }
        return ascii(cmprData, 0, 4)
    }

    /**
     * Decode a count-prefixed text chunk body per DSDIFF §3.7.3 (DIAR) / §3.7.4 (DITI).
     *
     * Body layout: `ulong count` (4 bytes, big-endian) + `text[count]` (ISO-8859-1) +
     * `pad` byte if `count` is odd (NOT included in count). Spec verbatim: *"This text
     * must be padded with a byte at the end, if needed, to make it an even number of
     * bytes long. This pad byte, if present, is not included in count."*
     *
     * **Two pad accountings are accepted.** DSDIFF 1.5 §2.3 places the chunk pad OUTSIDE `ckDataSize`
     * (`nestedSize == 4 + count`; the caller's generic odd-size rule then skips the pad
     * byte that follows the body), while encoders in the wild also write it INSIDE
     * (`nestedSize == 4 + count + pad`; the pad byte is consumed here). FFmpeg accepts
     * both; so does this parser. Only a body that cannot hold the count
     * (`nestedSize < 4 + count`) or declares more than count + pad
     * (`nestedSize > 4 + count + pad`) is a structural refusal. When `count` is even the
     * two accountings coincide.
     *
     * Validation: requires `nestedSize >= 4` AND `4 + count <= nestedSize <= 4 + count + pad`.
     * Throws [DffParseException] with truth-bearing message on spec violation, draining
     * the declared body first so the caller's `position += nestedSize` stays consistent.
     *
     * Empty count (count=0) decodes to empty string `""`; the caller's
     * `takeUnless { it.isBlank() }` falls through to filename stem.
     */
    private fun decodeCountPrefixedText(
        stream: InputStream,
        nestedSize: Long,
        chunkLabel: String,
    ): String {
        if (nestedSize < 4) {
            // Drain whatever was declared so position accounting matches caller's increment.
            skipExact(stream, nestedSize)
            throw DffParseException.structural(
                "$chunkLabel chunk body=$nestedSize is below the minimum 4 bytes for a count-prefixed text field per §3.7.3/§3.7.4"
            )
        }
        val countBytes = readExact(stream, 4)
        val count = beUInt32(countBytes, 0)
        val pad = (count and 1L).toInt()
        if (nestedSize < 4L + count || nestedSize > 4L + count + pad) {
            // Drain the rest so caller's position += nestedSize stays consistent if
            // a hypothetical outer handler swallowed this exception. We throw regardless.
            val remaining = nestedSize - 4L
            if (remaining > 0) skipExact(stream, remaining)
            throw DffParseException.structural(
                "$chunkLabel chunk body=$nestedSize does not match count=$count + 4 (pad=$pad inside or outside) per §3.7.3/§3.7.4"
            )
        }
        if (count == 0L) {
            // Empty count + pad=0; body is exactly the 4 zero count bytes.
            return ""
        }
        val textBytes = readExact(stream, count)
        // Pad INSIDE ckDataSize (nestedSize == 4 + count + 1): consume it here so the
        // caller's `position += nestedSize` is exact. Pad OUTSIDE (nestedSize == 4 + count,
        // odd): leave it — the caller's generic odd-size rule skips the byte that follows.
        if (pad == 1 && nestedSize == 4L + count + 1L) skipExact(stream, 1L)
        return decodeIso88591(textBytes, 0, textBytes.size)
    }

    /**
     * Parse a COMT chunk body per DSDIFF §3.6.
     *
     * **14-byte fixed Comment header** confirmed empirically against real-world DST DFFs
     * (sacd_extract output): `ushort timeStampYear + uchar month + uchar day + uchar hour +
     * uchar minutes + ushort cmtType + ushort cmtRef + ulong count` = 2+1+1+1+1+2+2+4 = 14.
     *
     * The spec PDF's two-column type/name layout has types **lagging** their field name by
     * one line (each field's type appears on the line BELOW the field name); a
     * misreading of the layout proposed an 11-byte alternative that was disproven by the
     * `01 - EXP.dff` fixture's comment[0] = `cmtType=3 (file history), count=45,
     * text="Material ripped from SACD: Axis: Bold As Love"`. 14 bytes is the operative spec.
     *
     * Returns the list of [DffComment] entries. Empty COMT (`numComments == 0`) returns
     * `emptyList()`. Throws [DffParseException] on truncation: any iteration where
     * remaining body bytes are insufficient for the 14-byte header or the declared
     * `count` text bytes.
     */
    private fun parseComtBody(stream: InputStream, chunkSize: Long): List<DffComment> {
        if (chunkSize < 2L) {
            if (chunkSize > 0) skipExact(stream, chunkSize)
            throw DffParseException.structural("COMT chunk body=$chunkSize is below the 2-byte numComments minimum per §3.6")
        }
        val header = readExact(stream, 2)
        val numComments = beUInt16(header, 0)
        var consumed = 2L
        val out = ArrayList<DffComment>(numComments)
        for (i in 0 until numComments) {
            val remaining = chunkSize - consumed
            if (remaining < 14L) {
                if (remaining > 0) skipExact(stream, remaining)
                throw DffParseException.structural(
                    "COMT chunk: comment index $i needs 14-byte header but only $remaining bytes remain in chunk body"
                )
            }
            val hdr = readExact(stream, 14)
            consumed += 14
            val year = beUInt16(hdr, 0)
            val month = hdr[2].toInt() and 0xFF
            val day = hdr[3].toInt() and 0xFF
            val hour = hdr[4].toInt() and 0xFF
            val minutes = hdr[5].toInt() and 0xFF
            val cmtType = beUInt16(hdr, 6)
            val cmtRef = beUInt16(hdr, 8)
            val count = beUInt32(hdr, 10)
            val rem2 = chunkSize - consumed
            if (rem2 < count) {
                if (rem2 > 0) skipExact(stream, rem2)
                throw DffParseException.structural(
                    "COMT chunk: comment index $i declared count=$count but only $rem2 bytes remain in chunk body"
                )
            }
            val text = if (count > 0L) {
                val tb = readExact(stream, count)
                consumed += count
                decodeIso88591(tb, 0, tb.size)
            } else {
                ""
            }
            // Per §3.6 each Comment is even-byte-aligned by encoder responsibility;
            // 14-byte header + count text means encoder pads when count is odd.
            if ((count and 1L) == 1L) {
                val padRem = chunkSize - consumed
                if (padRem >= 1L) {
                    skipExact(stream, 1L)
                    consumed += 1
                }
            }
            out.add(
                DffComment(
                    timeStampYear = year,
                    timeStampMonth = month,
                    timeStampDay = day,
                    timeStampHour = hour,
                    timeStampMinutes = minutes,
                    cmtType = cmtType,
                    cmtRef = cmtRef,
                    text = text,
                )
            )
        }
        // Skip any residual padding inside chunkSize (encoder pad-to-even at chunk level).
        val residual = chunkSize - consumed
        if (residual > 0) skipExact(stream, residual)
        return out
    }

    /** Decode bytes as ISO-8859-1 per DSDIFF §2.2 (text byte). Never throws. */
    private fun decodeIso88591(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, Charsets.ISO_8859_1)

    /**
     * Read a PROP sub-chunk body whose declared [subSize] sizes the read.
     * The `FRM8` magic has been recognised by the time any sub-chunk is read, so a
     * body smaller than its field needs (FS: a 4-byte rate; CHNL: a 2-byte channel count;
     * CMPR: a 4-byte compression type) or larger than a JVM array can hold is a malformed
     * container, not a truncated read: it is a STRUCTURAL reject. Without this guard the
     * short body returned a short array and the field decode indexed past it, throwing an
     * `IndexOutOfBounds`-family exception the header probe swallowed to a plain null.
     *
     * Where each floor comes from: FS 4 bytes is DSDIFF 1.5 §3.2.1 (the sample-rate field);
     * CHNL 2 bytes is §3.2.2 (the channel-count field); CMPR 4 bytes is FFmpeg `iff.c:302`
     * parity - the spec's CMPR structure is 5 bytes, but the Engine stays at FFmpeg's floor
     * so no file FFmpeg accepts is refused. The `Int.MAX_VALUE` ceiling is the JVM array
     * limit, not a spec bound.
     */
    private fun readPropBody(stream: InputStream, subId: String, subSize: Long, minBody: Int): ByteArray {
        if (subSize < minBody || subSize > Int.MAX_VALUE) {
            throw DffParseException.structural(
                "DSDIFF PROP sub-chunk '$subId' has size $subSize; its body must be at least $minBody bytes " +
                    "(the field the Engine reads) and no more than ${Int.MAX_VALUE} (the JVM array limit)"
            )
        }
        return readExact(stream, subSize.toInt())
    }

    /**
     * A PROP sub-chunk size is a signed 64-bit field; a negative value would size a read or a
     * skip backwards. The sibling of the top-level
     * non-negative chunkSize rule: the magic is recognised, so this is a STRUCTURAL reject.
     */
    private fun requireNonNegativeSubSize(subId: String, subSize: Long) {
        if (subSize < 0) {
            throw DffParseException.structural(
                "DSDIFF PROP sub-chunk '$subId' has negative size: $subSize"
            )
        }
    }

    private fun readExact(stream: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = stream.read(buf, read, count - read)
            if (n < 0) throw DffParseException("Unexpected EOF: read $read of $count bytes")
            read += n
        }
        return buf
    }

    /**
     * Long-count read. A count outside `0..Int.MAX_VALUE` cannot size a JVM array: it is a
     * malformed declared size, a STRUCTURAL reject - never the
     * silent `toInt()` truncation (which could turn a huge count into a small or negative one)
     * nor a `NegativeArraySizeException` the header probe would swallow to a plain null.
     */
    private fun readExact(stream: InputStream, count: Long): ByteArray {
        if (count < 0 || count > Int.MAX_VALUE) {
            throw DffParseException.structural("DSDIFF declared read size $count is outside 0..${Int.MAX_VALUE}")
        }
        return readExact(stream, count.toInt())
    }

    private fun skipExact(stream: InputStream, count: Long) {
        var remaining = count
        while (remaining > 0) {
            val skipped = stream.skip(remaining)
            if (skipped <= 0) {
                // Fallback: read and discard
                val toRead = minOf(remaining, 8192L).toInt()
                val n = stream.read(ByteArray(toRead))
                if (n < 0) throw DffParseException("Unexpected EOF during skip")
                remaining -= n
            } else {
                remaining -= skipped
            }
        }
    }

    private fun ascii(buf: ByteArray, offset: Int, length: Int) =
        String(buf, offset, length, Charsets.US_ASCII)

    /** Read big-endian unsigned 64-bit integer (as signed Long — sufficient for file sizes). */
    private fun beInt64(buf: ByteArray, offset: Int): Long =
        ByteBuffer.wrap(buf, offset, 8).order(ByteOrder.BIG_ENDIAN).getLong()

    /** Read big-endian unsigned 32-bit integer as Long. */
    private fun beUInt32(buf: ByteArray, offset: Int): Long =
        ByteBuffer.wrap(buf, offset, 4).order(ByteOrder.BIG_ENDIAN).getInt().toLong() and 0xFFFFFFFFL

    /** Read big-endian unsigned 16-bit integer. */
    private fun beUInt16(buf: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(buf, offset, 2).order(ByteOrder.BIG_ENDIAN).getShort().toInt() and 0xFFFF
}

/**
 * Thrown when a DSDIFF file cannot be parsed.
 *
 * [structural] — see [DsfParseException]: `true` = the `FRM8` magic was recognised and the
 * container then violated a rule (chunk sizes, FS/CHNL/CMPR/data-chunk shape, form type,
 * ...); `false` (default) = NOT a DSDIFF (magic mismatch) or a truncated read
 * (`Unexpected EOF`: the read ended before the container's shape could be judged), neither
 * of which is a structural refusal - both stay plain null.
 */
class DffParseException(message: String, val structural: Boolean = false) : Exception(message) {
    companion object {
        /** A parse failure after the DSDIFF magic was recognised — see [DffParseException.structural]. */
        fun structural(message: String): DffParseException = DffParseException(message, structural = true)
    }
}
