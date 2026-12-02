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

/**
 * Container-agnostic DSD stream metadata.
 *
 * [DsfContainerParser], [DffContainerParser], and [WavpackHeaderProbe] all produce
 * this common type so downstream consumers (e.g., [DsdToPcmSource], the dispatch
 * `when` in `SessionCreationDispatcher.acquireDsdByteSource`) are not coupled
 * to a specific container format. Each parser also stamps [dsdContainer] with the
 * canonical [com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope] for
 * its format.
 *
 * **Compressed-DSD discrimination** — [compressionType] is the canonical
 * discriminator across the forge for source-format dispatch:
 *  - `"DSD "` (default, four chars matching DFF/DSDIFF CMPR 4CC) — raw DSD samples,
 *    consumed by the legacy [DsdByteSource]. Default preserves DSF/DFF call sites
 *    byte-equivalent.
 *  - `"WVDSD"` — DSD samples losslessly compressed in a WavPack envelope, consumed
 *    by `WavpackDecodingDsdByteSource`.
 *  - Future codecs (e.g. DST) extend the same dispatch `when` branch.
 *
 * Container-agnostic source promise.
 */
data class DsdStreamInfo(
    /** DSD sample rate in Hz (e.g., 2,822,400 for DSD64). */
    val sampleRateHz: Long,
    /** Number of audio channels. */
    val channelCount: Int,
    /** Total DSD sample count per channel. */
    val sampleCountPerChannel: Long,
    /** Resolved DSD rate enum. Null if unrecognized. */
    val dsdRate: DsdRate?,
    /** Duration in milliseconds. */
    val durationMs: Long,
    /** Block size per channel in bytes. For DSF: typically 4096. For DFF: not applicable. */
    val blockSizePerChannel: Int,
    /** Byte offset where DSD audio data begins in the stream. */
    val dataOffset: Long,
    /** Size of the DSD data payload in bytes. */
    val dataSize: Long,
    /** How DSD bytes are arranged in the data chunk. Determines de-interleaving strategy. */
    val interleaveMode: DsdInterleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
    /**
     * Bit order within each DSD byte. DFF = MSB_FIRST (native order). DSF varies:
     * `bps=1` → LSB_FIRST (LSB-first byte packing), `bps=8` → MSB_FIRST (MSB-first byte
     * packing) per Sony DSF v1.01.
     *
     * **Default is `MSB_FIRST` (DFF native order). DSF callers MUST supply [bitOrder] from
     * the parsed [DsfContainerParser.DsfMetadata.bitOrder] field — do not omit this field
     * when constructing from a DSF parse result; the default is wrong for bps=1 DSF (the
     * majority of DSF files in the wild). Prefer [DsfContainerParser.DsfMetadata.toStreamInfo]
     * as the conversion seam.**
     */
    val bitOrder: DsdBitOrder = DsdBitOrder.MSB_FIRST,
    /**
     * Source-format discriminator.
     *
     * Default `"DSD "` (four chars, matches DFF/DSDIFF CMPR 4CC convention) preserves all
     * pre-Folded-Cadence call sites byte-equivalent — DSF/DFF parsers propagate the default
     * via named-arg construction in [toStreamInfo]. WavPack-DSD probe emits `"WVDSD"`.
     *
     * Consumers MUST strip trailing spaces via `compressionType.trimEnd()` before
     * comparing — `"DSD "` and `"DSD"` are semantically identical (the trailing space
     * is a CMPR-format artifact). Dispatch lives in
     * [DsdStreamUtils.chooseDsdByteSource] (single source of dispatch truth across
     * cold-start, prewarm, and decimation paths). The envelope includes the
     * `"WVDSD"` arm and the `"DST"` arm
     * (mirroring the WVDSD `(detached FD, dataOffset)` JNI signature). Unrecognised
     * values fall through the exhaustive `else` arm with a truth-bearing
     * crash-loud error.
     *
     * **Append-only discipline:** this field MUST remain the
     * tail of the parameter list. Insertion before any existing parameter would break
     * positional construction at unforeseen call sites. New compressed-DSD codecs add
     * a new dispatch `when` arm, not a new field position.
     *
     * **UTF-8 validation discipline:** any future native code
     * path populating this field from decoded byte streams MUST validate UTF-8 before
     * crossing the JNI boundary via `NewStringUTF`. The current forge-internal literal
     * values (`"DSD "`, `"WVDSD"`) are ASCII-safe by construction.
     */
    val compressionType: String = "DSD ",

    /**
     * Container identity stamped by the parser.
     *
     * Each DSD parser is the canonical authority for its own container identity:
     *  - [DsfContainerParser] → [SourceEnvelope.DSF]
     *  - [DffContainerParser] → [SourceEnvelope.DFF] (or [SourceEnvelope.DFF_DST]
     *    when [compressionType].trimEnd() == `"DST"`)
     *  - [com.voxmachinaaudio.player.audio.wavpack.WavpackHeaderProbe] →
     *    [SourceEnvelope.WAVPACK]
     *  - The WSD parser →
     *    [SourceEnvelope.WSD] (reserved slot, populated once a WSD parser exists)
     *
     * Carried through to [SourceMetadata.envelope] via
     * [DsdStreamUtils.deriveDsdEnvelope] at the four `forDsd` call sites
     * (Dispatcher × 1 + QueueEventBridge × 3).
     *
     * **Witness-only field** — no consumer in the audio pipeline reads this. Only the
     * UI diagnostic surfaces (Pipeline Peek + Advanced Diagnostics) consume it.
     * I12 AUDIO PIPELINE UNTOUCHED.
     *
     * **Append-only discipline (superseded as tail by [declaredChannelOrder] below):**
     * appended at the tail, matching the
     * earlier pattern. New compressed-DSD codecs add a new `SourceEnvelope`
     * enum value, not a new field position.
     */
    val dsdContainer: com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope? = null,

    /**
     * DSDIFF CHNL-declared channel order, resolved to a canonical `{layout,
     * permutation}` — or an honest refusal — by
     * [com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolver].
     *
     * `null` means "no declared order was witnessed": either the source container is
     * not DFF (DSF/WavPack — see [DsfContainerParser.DsfMetadata.toStreamInfo] and
     * [com.voxmachinaaudio.player.audio.wavpack.WavpackHeaderProbe.parse], both of
     * which supply `null` here explicitly), or the DFF file's CHNL chunk carried no
     * usable 4CC ID list ([DffContainerParser.DffMetadata.declaredChannelIds] was
     * null). In every null case the caller keeps the
     * [com.voxmachinaaudio.player.audio.transform.ChannelLayout.inferFromChannelCount]
     * WAVEX assumption unchanged.
     *
     * **Wired live.** [com.voxmachinaaudio.player.audio.transform
     * .canonicalDsdReader] consumes this field at the engine decimator-construction
     * sites (the byte domain, where the
     * permutation is applied to the DSD planes before the ONE decimator) — a `Resolved`
     * non-identity order actively permutes file order into canonical order before the
     * downmix; a `Refused` order throws rather than reaching the downmix at all. Carried across the C1 service boundary to the
     * heretical mirror via `PlaybackService.mapEngineDsdToHeretical`.
     *
     * **Append-only discipline:** this field is now the tail of the parameter list.
     * New declared-order sources add a new resolver-parallel path, not a new field
     * position.
     */
    val declaredChannelOrder: com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolution? = null,
)

/**
 * DSD byte interleaving mode — differs between container formats.
 *
 * Consumers ([DsdByteSource], [DopPayloadAssembler], [DsdToPcmSource])
 * must use the correct de-interleaving strategy based on this mode.
 */
enum class DsdInterleaveMode {
    /**
     * DSF format: channel data stored in blocks of [DsdStreamInfo.blockSizePerChannel] bytes.
     * Layout: [ch0_block][ch1_block]...[chN_block] repeating.
     * Each block is contiguous bytes for one channel.
     */
    BLOCK_PER_CHANNEL,

    /**
     * DFF (DSDIFF) format: channel data interleaved at the byte level.
     * Layout: [ch0_b0][ch1_b0][ch0_b1][ch1_b1]...
     * Each byte belongs to one channel, alternating per byte.
     */
    BYTE_INTERLEAVED,
}

/**
 * DSD bit order within each byte.
 *
 * DSF stores DSD samples LSB-first (bit 0 = earliest sample in time).
 * DFF (DSDIFF) stores DSD samples MSB-first (bit 7 = earliest sample).
 * DoP and DSD Native transport require MSB-first — LSB_FIRST sources
 * must be bit-reversed before packing.
 */
enum class DsdBitOrder {
    /** Bit 7 is the earliest DSD sample. DFF native order. DoP/Native transport order. */
    MSB_FIRST,
    /** Bit 0 is the earliest DSD sample. DSF native order. Requires reversal for transport. */
    LSB_FIRST,
}

/**
 * Extract container-agnostic stream info from DSF metadata.
 *
 * [bitOrder] is propagated from the parsed [DsfMetadata.bitOrder]
 * field — bps=1 DSF emits LSB_FIRST, bps=8 DSF emits MSB_FIRST. Replaces the prior
 * hardcoded `DsdBitOrder.LSB_FIRST` literal that silently corrupted bps=8 playback.
 */
fun DsfContainerParser.DsfMetadata.toStreamInfo() = DsdStreamInfo(
    sampleRateHz = sampleRateHz,
    channelCount = channelCount,
    sampleCountPerChannel = sampleCountPerChannel,
    dsdRate = dsdRate,
    durationMs = durationMs,
    blockSizePerChannel = blockSizePerChannel,
    dataOffset = dataOffset,
    dataSize = dataSize,
    bitOrder = bitOrder,
    // symmetric propagation
    // (compile-time forcer / parallel-seam closure). DSF has no DST variant
    // in any extant spec; the value is the constant `"DSD "`, matching the
    // [DsdStreamInfo.compressionType] default. Named-arg supply keeps the
    // intent explicit at the call site rather than relying on the default.
    compressionType = "DSD ",
    // DSF parser owns DSF identity.
    dsdContainer = com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope.DSF,
    // DSF is OUT OF SCOPE (spec-VERIFIED
    // safe): the only downmixed channelType values (3, 7) already equal
    // WAVEX order, and non-WAVEX types (4/5/6) have no recognized ChannelLayout entry
    // at their counts (4, 5), so they cleanly reject rather than mismap. Safe-default
    // null — named-arg supply keeps the exclusion explicit rather than relying on the
    // default. See DsfContainerParser's channelType-read-site comment for the full
    // spec citation.
    declaredChannelOrder = null,
)

/**
 * Extract container-agnostic stream info from DFF metadata.
 *
 * **Note on `dataOffset` / `dataSize` semantics:** these point at the raw DSD
 * sound data chunk when `compressionType == "DSD "` and at the DST top-level
 * chunk body when `compressionType == "DST "` (see [DffContainerParser.parse]
 * for the branched assignment). The downstream byte-source layer dispatches
 * on [DsdStreamInfo.compressionType] via [DsdStreamUtils.chooseDsdByteSource]
 * to decide whether to read raw bytes ([DsdByteSource]) or to feed a native
 * decoder ([DstDecodingDsdByteSource]).
 *
 * **Silent-drop fix.** The previous
 * shape of this extension omitted `compressionType =` from the constructor call,
 * silently defaulting the field to `"DSD "` regardless of the parsed CMPR value.
 * This adds the propagation (`compressionType = compressionType`) so DST DFFs
 * surface their discriminator end-to-end. The corruption seam originally
 * exposed (raw-byte dispatch over compressed bytes) is closed by the combination
 * of this propagation + the exhaustive dispatch `when` in `chooseDsdByteSource`.
 */
fun DffContainerParser.DffMetadata.toStreamInfo() = DsdStreamInfo(
    sampleRateHz = sampleRateHz,
    channelCount = channelCount,
    sampleCountPerChannel = sampleCountPerChannel,
    dsdRate = dsdRate,
    durationMs = durationMs,
    // DFF: byte-interleaved, no block structure. blockSizePerChannel not meaningful.
    blockSizePerChannel = 0,
    dataOffset = dataOffset,
    dataSize = dataSize,
    interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
    bitOrder = DsdBitOrder.MSB_FIRST,
    compressionType = compressionType,
    // DFF parser discriminates raw vs DST-compressed
    // via the same compressionType it just parsed; the envelope-typing axis is now
    // genuinely separate from interleaveMode.
    dsdContainer = if (compressionType.trimEnd() == "DST") {
        com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope.DFF_DST
    } else {
        com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope.DFF
    },
    // THE LIVE DFF SEAM.
    // Resolves the CHNL-witnessed 4CC list to a canonical {layout,
    // permutation} — or an honest refusal — via the mirror-duplicated resolver.
    // Wired live: canonicalDsdReader consumes this at the engine
    // decimator-construction sites (the heretical twin has its own reorder wrapper),
    // actively reordering or refusing. A null
    // declaredChannelIds (no CHNL IDs witnessed, or fail-soft on a malformed body)
    // propagates as null here — the caller keeps the WAVEX assumption.
    declaredChannelOrder = com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolver
        .resolve(declaredChannelIds),
)

/**
 * Extract container-agnostic stream info from a forward-minimal
 * [DffContainerParser.locateDataChunk] walk
 * (the DFF header-probe reroute).
 *
 * The HTTP DSD header probe captures at most 512 bytes; [DffContainerParser.parse]'s
 * data-chunk arm skips the ENTIRE audio payload and therefore hits EOF inside that
 * capture for every real `.dff` file — DFF-over-HTTP never classified as DSD (the
 * earlier truncation defect this reroute cures). [DffContainerParser.locateDataChunk]
 * stops AT the data chunk header, so its witness fits comfortably in the capture
 * (FRM8 + PROP(FS/CHNL/CMPR) + data header — well under 200 bytes for real-world
 * encoders) and this conversion derives the classification [DsdStreamInfo] from it.
 *
 * **Field derivations, mirroring [parse][DffContainerParser.parse] exactly where
 * the walk supplies the evidence:**
 * - `sampleCountPerChannel` — uncompressed DSD only: `dataSize * 8 / channelCount`
 *   (each byte = 8 DSD samples), with [parse]'s DFF-2 multiplication-overflow guard.
 *   For DST-compressed input the count derives from FRTE frame data this bounded
 *   walk deliberately does not read (FRTE lies INSIDE the data chunk's payload; a
 *   positioning walk must not consume payload) — `0L`, honestly unknown. The HTTP
 *   payload arm refuses non-raw compression before any decode anyway (see
 *   `QueueEventBridge.buildDsdStreamPayload`'s HTTP-arm guard).
 * - Missing FS/CHNL before the data chunk throws the SAME [DffParseException]s
 *   [parse]'s post-walk validation throws — an ordering-defying file (data chunk
 *   before PROP) refuses classification rather than fabricating structure (refuse on ambiguity, never guess).
 * - `compressionType`/`dsdContainer`/`declaredChannelOrder` — identical rules to
 *   [DffContainerParser.DffMetadata.toStreamInfo] (the witness's own
 *   [DffContainerParser.DffSelfWitness.compressionType] carries [parse]-equivalent
 *   CMPR truth, including the reclassify — see its KDoc).
 * - `durationMs` — derived from the sample count; `0L` for DST (count unknown here).
 */
fun DffContainerParser.DffSelfWitness.toStreamInfo(): DsdStreamInfo {
    if (sampleRateHz == 0L) throw DffParseException.structural("Missing FS (sample rate) property")
    if (channelCount == 0) throw DffParseException.structural("Missing CHNL (channel count) property")
    val isDst = compressionType.trimEnd() == "DST"
    val sampleCountPerChannel = if (!isDst) {
        // Shared derived-quantity helper — the SAME guard + arithmetic [parse]'s
        // DSD data-chunk arm applies (this site
        // previously reimplemented the DFF-2 overflow guard + math verbatim).
        DffContainerParser.uncompressedSampleCountPerChannel(dataSize, channelCount)
    } else {
        0L
    }
    return DsdStreamInfo(
        sampleRateHz = sampleRateHz,
        channelCount = channelCount,
        sampleCountPerChannel = sampleCountPerChannel,
        dsdRate = DsdRate.fromBitRateHz(sampleRateHz),
        // Shared helper — for DST the count is 0, so the duration is 0,
        // byte-identical to the pre-extraction conditional.
        durationMs = DffContainerParser.uncompressedDurationMs(sampleCountPerChannel, sampleRateHz),
        // DFF: byte-interleaved, no block structure — same as DffMetadata.toStreamInfo.
        blockSizePerChannel = 0,
        dataOffset = dataOffset,
        dataSize = dataSize,
        interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
        bitOrder = DsdBitOrder.MSB_FIRST,
        compressionType = compressionType,
        dsdContainer = if (isDst) {
            com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope.DFF_DST
        } else {
            com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope.DFF
        },
        declaredChannelOrder = com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolver
            .resolve(declaredChannelIds),
    )
}
