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
 * Parses DSF (DSD Stream File) container headers.
 *
 * Extracts metadata and data chunk offset from a .dsf file. Does not decode
 * DSD audio — container access only. The DSD bitstream begins at [dataOffset]
 * and is organized as interleaved blocks of [blockSizePerChannel] bytes per channel.
 *
 * DSF specification: Sony/Philips DSD Stream File format.
 *
 * Charter Law A1: source truth explicit.
 */
object DsfContainerParser {

    /**
     * Parsed DSF container metadata.
     *
     * Most fields are extracted directly from the file header. [sampleCountPerChannel]
     * and [durationMs] may be inferred from [dataSize] when the header field is zero —
     * some encoders omit the sample count for high-rate files.
     */
    data class DsfMetadata(
        /** Total file size in bytes (from DSD chunk). */
        val totalFileSize: Long,
        /** Offset to ID3v2 metadata chunk. 0 if no metadata. */
        val metadataOffset: Long,
        /** Format version (1 = DSF v1). */
        val formatVersion: Int,
        /** Format ID: 0 = DSD raw. */
        val formatId: Int,
        /** Channel type code (1=mono, 2=stereo, 3=3ch, 4=quad, 5=4ch, 6=5ch, 7=5.1). */
        val channelType: Int,
        /** Number of audio channels. */
        val channelCount: Int,
        /** DSD sample rate in Hz (e.g., 2822400 for DSD64). */
        val sampleRateHz: Long,
        /**
         * Per Sony DSF v1.01: this field encodes **byte ordering of the DSD bitstream**,
         * not literal sample width. DSD samples are always 1 bit. Lawful values:
         * `1` = LSB-first byte packing, `8` = MSB-first byte packing.
         *
         * Field name preserved per the Sony DSF v1.01 spec terminology. Semantic is
         * byte-ordering, not sample width — use [bitOrder] for downstream propagation
         */
        val bitsPerSample: Int,
        /**
         * Total sample count per channel. Header value when non-zero; otherwise derived
         * from [dataSize] as `dataSize * 8 / channelCount` (1 bit per DSD sample).
         */
        val sampleCountPerChannel: Long,
        /** Block size per channel in bytes (typically 4096). */
        val blockSizePerChannel: Int,
        /** Reserved field (should be 0). */
        val reserved: Int,
        /** Byte offset where DSD audio data begins (after "data" chunk header). */
        val dataOffset: Long,
        /** Size of the data chunk payload in bytes (excludes 12-byte chunk header). */
        val dataSize: Long,
        /** Resolved DSD rate enum. Null if sample rate is unrecognized. */
        val dsdRate: DsdRate?,
        /** Duration in milliseconds, derived from [sampleCountPerChannel] and [sampleRateHz]. */
        val durationMs: Long,
        /**
         * Bit order within each DSD byte, derived from [bitsPerSample] per Sony DSF v1.01:
         * `bps=1` → [DsdBitOrder.LSB_FIRST], `bps=8` → [DsdBitOrder.MSB_FIRST].
         *
         * Single source of truth for DSF bit-order propagation.
         * Consumers ([toStreamInfo], inline `DsdStreamInfo` constructions in
         * `tryParseDsdHeader`) MUST read this field rather than hardcoding a literal.
         */
        val bitOrder: DsdBitOrder,
    )

    private const val DSD_CHUNK_MAGIC = "DSD "
    private const val FMT_CHUNK_MAGIC = "fmt "
    private const val DATA_CHUNK_MAGIC = "data"

    private const val DSD_CHUNK_SIZE = 28L
    private const val FMT_CHUNK_SIZE = 52L
    private const val DATA_CHUNK_HEADER_SIZE = 12L

    /**
     * Parse DSF container from an [InputStream].
     *
     * Reads only the header chunks (DSD + fmt + data header). Does not read
     * audio data. The stream is not closed — caller owns lifecycle.
     *
     * Post-condition: a returned [DsfMetadata] is
     * well-formed within bounds — `bitsPerSample ∈ {1, 8}`, `dataChunkSize ≥ 12`,
     * `dataSize ≤ totalFileSize - dataOffset` (when `totalFileSize > 0`),
     * `metadataOffset` does not overlap audio body or exceed `totalFileSize`,
     * `dataSize * 8` does not overflow.
     *
     * @throws DsfParseException on malformed or unsupported file. Specific rejections:
     *   - magic mismatch (not `"DSD "`); chunk-size mismatch on DSD/fmt headers
     *   - unsupported `formatVersion` (only `1` is spec-defined)
     *   - `bitsPerSample` not in `{1, 8}` (Sony DSF v1.01: byte-ordering field)
     *   - `channelCount` outside `[1, 6]`; `blockSizePerChannel != 4096`
     *   - **Hardening**: `dataChunkSize < 12`; `dataSize > totalFileSize - dataOffset`
     *     (when `totalFileSize > 0`); `metadataOffset` overlaps audio body or exceeds
     *     `totalFileSize` (when both non-zero); `dataSize > Long.MAX_VALUE / 8`
     *     (multiplication-overflow guard).
     */
    fun parse(stream: InputStream): DsfMetadata {
        val header = readExact(stream, DSD_CHUNK_SIZE.toInt())
        val dsd = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)

        // DSD chunk: magic (4) + chunk size (8) + total file size (8) + metadata offset (8)
        val magic = String(header, 0, 4, Charsets.US_ASCII)
        if (magic != DSD_CHUNK_MAGIC) {
            throw DsfParseException("Not a DSF file: magic='$magic' (expected 'DSD ')")
        }

        val dsdChunkSize = dsd.getLong(4)
        if (dsdChunkSize != DSD_CHUNK_SIZE) {
            throw DsfParseException.structural("Unexpected DSD chunk size: $dsdChunkSize (expected $DSD_CHUNK_SIZE)")
        }

        val totalFileSize = dsd.getLong(12)
        val metadataOffset = dsd.getLong(20)

        // fmt chunk
        val fmtHeader = readExact(stream, FMT_CHUNK_SIZE.toInt())
        val fmt = ByteBuffer.wrap(fmtHeader).order(ByteOrder.LITTLE_ENDIAN)

        val fmtMagic = String(fmtHeader, 0, 4, Charsets.US_ASCII)
        if (fmtMagic != FMT_CHUNK_MAGIC) {
            throw DsfParseException.structural("Expected 'fmt ' chunk, got '$fmtMagic'")
        }

        val fmtChunkSize = fmt.getLong(4)
        if (fmtChunkSize != FMT_CHUNK_SIZE) {
            throw DsfParseException.structural("Unexpected fmt chunk size: $fmtChunkSize (expected $FMT_CHUNK_SIZE)")
        }

        val formatVersion = fmt.getInt(12)
        val formatId = fmt.getInt(16)
        // DSF scope note.
        // `channelType` is read and carried on [DsfMetadata] but is safe to leave
        // UNRESOLVED here: Sony DSF v1.01 Annotation 1 fixes the channel order per
        // `channelType` value, and the only downmixed types this engine ever admits —
        // type 3 (FL,FR,FC) and type 7 (FL,FR,FC,LFE,BL,BR) — already equal WAVEX order.
        // Types 4/5/6 ARE non-WAVEX, but their channel counts (4, 5) have no recognized
        // [com.voxmachinaaudio.player.audio.transform.ChannelLayout] entry, so
        // `inferFromChannelCount` returns null and the file is cleanly rejected — never
        // silently mismapped. DSF is therefore out of scope for the channel-order resolver;
        // see [DsfMetadata.toStreamInfo] for the corresponding safe-default carrier field.
        val channelType = fmt.getInt(20)
        val channelCount = fmt.getInt(24)
        val sampleRateHz = fmt.getInt(28).toLong() and 0xFFFFFFFFL
        val bitsPerSample = fmt.getInt(32)
        val sampleCountPerChannel = fmt.getLong(36)
        val blockSizePerChannel = fmt.getInt(44)
        val reserved = fmt.getInt(48)

        // Validation
        if (formatVersion != 1) {
            throw DsfParseException.structural("Unsupported DSF format version: $formatVersion")
        }
        // bitsPerSample is the byte-ordering field per Sony DSF v1.01,
        // not literal sample width. Lawful values: 1 (LSB-first) or 8 (MSB-first).
        if (bitsPerSample != 1 && bitsPerSample != 8) {
            throw DsfParseException.structural(
                "DSF bitsPerSample must be 1 (LSB-first) or 8 (MSB-first) per Sony DSF v1.01, got $bitsPerSample"
            )
        }
        if (channelCount < 1 || channelCount > 6) {
            throw DsfParseException.structural("Unsupported channel count: $channelCount")
        }
        if (blockSizePerChannel != 4096) {
            throw DsfParseException.structural("Unsupported block size: $blockSizePerChannel (expected 4096)")
        }

        // data chunk header (12 bytes: magic 4 + chunk size 8)
        val dataHeader = readExact(stream, DATA_CHUNK_HEADER_SIZE.toInt())
        val data = ByteBuffer.wrap(dataHeader).order(ByteOrder.LITTLE_ENDIAN)

        val dataMagic = String(dataHeader, 0, 4, Charsets.US_ASCII)
        if (dataMagic != DATA_CHUNK_MAGIC) {
            throw DsfParseException.structural("Expected 'data' chunk, got '$dataMagic'")
        }

        val dataChunkSize = data.getLong(4)
        val dataOffset = DSD_CHUNK_SIZE + FMT_CHUNK_SIZE + DATA_CHUNK_HEADER_SIZE

        // Rule 1: dataChunkSize must include the 12-byte header.
        // Closes negative-dataSize arithmetic (dataChunkSize=0 would yield dataSize=-12).
        if (dataChunkSize < DATA_CHUNK_HEADER_SIZE) {
            throw DsfParseException.structural(
                "DSF data chunk size $dataChunkSize is below the minimum 12-byte chunk header"
            )
        }
        val dataSize = dataChunkSize - DATA_CHUNK_HEADER_SIZE

        // Rule 2: dataSize must fit within the declared total file size.
        // Carve-out: totalFileSize == 0 is tolerated (some encoders write 0 as "unknown size").
        if (totalFileSize > 0 && dataSize > totalFileSize - dataOffset) {
            throw DsfParseException.structural(
                "DSF dataSize $dataSize exceeds available bytes (totalFileSize=$totalFileSize, dataOffset=$dataOffset)"
            )
        }

        // Rule 3: ID3v2 chunk MUST follow the audio body per Sony DSF spec.
        // Rejects metadataOffset claims that overlap or precede the audio data.
        if (metadataOffset != 0L && metadataOffset < dataOffset + dataSize) {
            throw DsfParseException.structural(
                "DSF metadataOffset $metadataOffset overlaps audio body (dataOffset=$dataOffset, dataSize=$dataSize)"
            )
        }

        // Rule 4: metadataOffset must not exceed declared total file size.
        // Carve-out: totalFileSize == 0 (unknown) is tolerated, mirroring Rule 2's intent —
        // an "unknown-size" encoder may still write a valid non-zero metadataOffset.
        if (metadataOffset != 0L && totalFileSize > 0 && metadataOffset >= totalFileSize) {
            throw DsfParseException.structural(
                "DSF metadataOffset $metadataOffset exceeds totalFileSize $totalFileSize"
            )
        }

        // Rule 5: defense-in-depth multiplication-overflow guard.
        // Rule 2 alone does NOT prevent overflow because Long.MAX_VALUE - 92 > Long.MAX_VALUE / 8;
        // for dataSize ∈ [Long.MAX_VALUE/8 + 1, Long.MAX_VALUE - 92], Rule 2 passes but
        // dataSize * 8L overflows. Rule 5 is independently necessary.
        if (dataSize > Long.MAX_VALUE / 8L) {
            throw DsfParseException.structural(
                "DSF dataSize $dataSize exceeds Long.MAX_VALUE / 8 (multiplication-overflow guard)"
            )
        }

        val dsdRate = DsdRate.fromBitRateHz(sampleRateHz)
        // Some encoders write sampleCountPerChannel=0; derive from dataSize instead.
        // 1-bit DSD: dataSize * 8 / channelCount = samples per channel (matches DffContainerParser).
        val effectiveSampleCount = if (sampleCountPerChannel > 0) sampleCountPerChannel
            else dataSize * 8L / channelCount
        val durationMs = if (sampleRateHz > 0) effectiveSampleCount * 1000 / sampleRateHz else 0

        // bit-order derived from the parsed bitsPerSample field.
        // bps=1 → LSB-first byte packing; bps=8 → MSB-first byte packing per Sony DSF v1.01.
        val bitOrder = if (bitsPerSample == 1) DsdBitOrder.LSB_FIRST else DsdBitOrder.MSB_FIRST

        return DsfMetadata(
            totalFileSize = totalFileSize,
            metadataOffset = metadataOffset,
            formatVersion = formatVersion,
            formatId = formatId,
            channelType = channelType,
            channelCount = channelCount,
            sampleRateHz = sampleRateHz,
            bitsPerSample = bitsPerSample,
            sampleCountPerChannel = effectiveSampleCount,
            blockSizePerChannel = blockSizePerChannel,
            reserved = reserved,
            dataOffset = dataOffset,
            dataSize = dataSize,
            dsdRate = dsdRate,
            durationMs = durationMs,
            bitOrder = bitOrder,
        )
    }

    private fun readExact(stream: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = stream.read(buf, read, count - read)
            if (n < 0) throw DsfParseException("Unexpected EOF: read $read of $count bytes")
            read += n
        }
        return buf
    }
}

/**
 * Thrown when a DSF file cannot be parsed.
 *
 * [structural] discriminates the two meanings a parse failure can carry: `true` = the `"DSD "` magic WAS recognised and the
 * container's own shape then violated a rule (version, channel count, block size,
 * chunk sizes, metadata offset, ...) — a file the in-house parser refuses but FFmpeg's
 * magic-only probe would accept; `false` (default) = NOT a DSF at all (magic mismatch)
 * or a truncated read (`Unexpected EOF`: the read ended before the container's shape could be
 * judged) — neither is a structural refusal; both stay plain null. Built via [structural].
 */
class DsfParseException(message: String, val structural: Boolean = false) : Exception(message) {
    companion object {
        /** A parse failure after the DSF magic was recognised — see [DsfParseException.structural]. */
        fun structural(message: String): DsfParseException = DsfParseException(message, structural = true)
    }
}
