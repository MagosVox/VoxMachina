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

// MIRROR: copied from audio/dsd/DsdStreamInfo.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: dsdContainer field DROPPED — witness-only UI field, not consumed by the
//   audio pipeline. heretical.dsd package has no diagnostics.SourceEnvelope dependency.
//   DsfMetadata.toStreamInfo() and DffMetadata.toStreamInfo() extension functions also excluded
//   (parsers are not part of the heretical foundation; only the data type is).
package com.voxmachinaaudio.player.heretical.dsd

/**
 * Container-agnostic DSD stream metadata.
 *
 * Both DSF and DFF parsers produce this common type so downstream consumers
 * ([DsdToPcmSource], dispatch in the heretical session factory) are not coupled
 * to a specific container format.
 *
 * **Compressed-DSD discrimination** — [compressionType] is the canonical
 * discriminator for source-format dispatch:
 *  - `"DSD "` (default, four chars matching DFF/DSDIFF CMPR 4CC) — raw DSD samples.
 *  - `"WVDSD"` — WavPack-compressed DSD. Supported on the heretical path via
 *    [DsdStreamUtils.chooseDsdByteSource] → [com.voxmachinaaudio.player.heretical.wavpack.WavpackDecodingDsdByteSource].
 *    Stereo only (kMaxChannels = 2); multichannel WVDSD is refused before native open.
 *  - `"DST"` — DST-compressed DSDIFF. Supported on the heretical path via
 *    [DsdStreamUtils.chooseDsdByteSource] → [DstDecodingDsdByteSource].
 *    Multichannel DST (up to 5.1) is supported.
 *
 * (DST/WVDSD are decode-domain, admitted on the heretical path. DoP remains excluded — transport-domain.)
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
     * `bps=1` → LSB_FIRST, `bps=8` → MSB_FIRST per Sony DSF v1.01.
     *
     * **Default is `MSB_FIRST` (DFF native order). DSF callers MUST supply [bitOrder]
     * from the parsed DsfMetadata.bitOrder field.**
     */
    val bitOrder: DsdBitOrder = DsdBitOrder.MSB_FIRST,
    /**
     * Source-format discriminator. Heretical pipeline: raw DSD (`"DSD "`), DST-compressed
     * DSDIFF (`"DST"`), and WavPack-compressed DSD (`"WVDSD"`) are all dispatched via
     * [DsdStreamUtils.chooseDsdByteSource]. Each decompresses to raw DSD bytes consumed
     * by the heretical decimator.
     *
     * **Append-only discipline (superseded as tail by [declaredChannelOrder] below).**
     */
    val compressionType: String = "DSD ",

    /**
     * DSDIFF CHNL-declared channel order, resolved to a canonical `{layout,
     * permutation}` — or an honest refusal — by
     * [com.voxmachinaaudio.player.heretical.transform.DsdiffChannelOrderResolver].
     *
     * Mirror of [com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo.declaredChannelOrder] (charter.H1).
     * `null` means "no declared order was witnessed" (non-DFF source,
     * or the DFF's CHNL chunk carried no usable 4CC list) — the caller keeps the
     * WAVEX assumption unchanged. Carried across the service boundary by
     * `PlaybackService.mapEngineDsdToHeretical`, which maps the audio-side resolution
     * type to this heretical-side mirror type (the only file legitimately importing
     * both).
     *
     * **Wired live** — the heretical reorder wrapper
     * ([com.voxmachinaaudio.player.heretical.transform.wrapDsdiffChannelReorder])
     * consumes this field at the heretical decimator-construction site, actively
     * reordering a non-identity `Resolved` order or refusing a `Refused` one.
     *
     * **Append-only discipline:** this field is now the tail of the parameter list.
     */
    val declaredChannelOrder: com.voxmachinaaudio.player.heretical.transform.DsdiffChannelOrderResolution? = null,
)

/**
 * DSD byte interleaving mode — differs between container formats.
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
 * The native decimator requires MSB-first — LSB_FIRST sources must be
 * bit-reversed before decimation.
 */
enum class DsdBitOrder {
    /** Bit 7 is the earliest DSD sample. DFF native order. Decimator order. */
    MSB_FIRST,
    /** Bit 0 is the earliest DSD sample. DSF native order. Requires reversal for decimation. */
    LSB_FIRST,
}
