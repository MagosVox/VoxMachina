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

// HereticalAudioSource adapter bridging DsdByteReader → the DSD pacing loop.
// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.heretical.dsd

import com.voxmachinaaudio.player.heretical.session.HereticalAudioSource

/**
 * [HereticalAudioSource] adapter that bridges a [DsdByteReader] into the
 * `HereticalDsdStreamingSession` pacing loop.
 *
 * ## Contract
 *
 * [read] adapts `HereticalAudioSource.read(buf, offsetInBytes, maxBytes)` to
 * `DsdByteReader` reads by computing `bytesPerChannel = maxBytes / channelCount`
 * and placing the result at `buf[offsetInBytes]`.
 *
 * DSD readers return bytes in PLANAR per-channel layout:
 * `[ch0_N_bytes][ch1_N_bytes]`. An `ENCODING_DSD` AudioTrack requires
 * BYTE-INTERLEAVED layout `[ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...]` (the standard
 * Android frame convention). This adapter transposes accordingly:
 *
 *  - If the reader is a [BufferedDsdByteReader]: calls `readBytesInterleaved`,
 *    which reads the ring buffer directly in its native interleaved storage order —
 *    no transpose needed (The Swift Current fast path). This mirrors the engine's
 *    `DsdNativePayloadAssembler` USB wire format for `dsdBytesPerSample == 1`.
 *  - Otherwise (DST decoder, WavPack-DSD decoder, or any base [DsdByteReader] that
 *    only exposes planar `readBytes`): reads planar bytes then transposes
 *    planar→interleaved (frame-major, channel-inner loop), exactly as the engine's
 *    assembler fallback does for non-buffered readers.
 *
 * ## Bit order normalization
 *
 * If the container declared [DsdBitOrder.LSB_FIRST] (DSF files), every byte is
 * bit-reversed through [DsdBitUtils.BIT_REVERSE] before being handed to the AudioTrack.
 * Bit-reversal is per-byte so it commutes with the interleave transpose — the output
 * is both interleaved AND bit-reversed in a single final pass.
 * DAP internal DACs expect MSB-first (silicon-grounded per ESS ES9038 / AKM AK4493
 * datasheets); DFF files are already MSB-first and pass through unchanged.
 *
 * ## Hermetic wall (I-HERMETIC)
 *
 * Imports: android.* (none), kotlin.*, heretical.dsd.*, heretical.session.HereticalAudioSource.
 * Zero engine.* or audio.* imports. The hermetic-wall header above is authoritative.
 */
internal class HereticalNativeDsdSource(
    private val reader: DsdByteReader,
    /**
     * Bit order declared by the source container.
     * [DsdBitOrder.LSB_FIRST] → bit-reverse each byte via [DsdBitUtils.BIT_REVERSE].
     * [DsdBitOrder.MSB_FIRST] → pass through unchanged (DFF native order).
     */
    private val bitOrder: DsdBitOrder,
) : HereticalAudioSource {

    private val channelCount: Int = reader.channelCount

    override val isExhausted: Boolean
        get() = reader.isExhausted

    // Reusable planar read buffer for the transpose path (non-BufferedDsdByteReader readers).
    // Sized lazily; single-threaded (pacing thread only).
    private var planarBuf = ByteArray(0)

    /**
     * Read up to [maxBytes] of MSB-first byte-interleaved U8 DSD bytes into [buf].
     *
     * DSD readers natively return PLANAR per-channel layout. This method transposes
     * to BYTE-INTERLEAVED `[L0, R0, L1, R1, ...]` as required by `ENCODING_DSD` AudioTrack.
     *
     * Two arms (mirrors [DsdNativePayloadAssembler.assembleChunk]):
     *  - [BufferedDsdByteReader]: calls `readBytesInterleaved` — ring buffer is already
     *    interleaved; no transpose (The Swift Current fast path).
     *  - All other readers: calls planar `readBytes` then transposes frame-major,
     *    channel-inner (identical to the engine's assembler fallback).
     *
     * Bit-reversal ([DsdBitOrder.LSB_FIRST]) is applied after interleaving — it is
     * per-byte so it commutes with the transpose.
     *
     * @return Bytes actually written (≤ maxBytes). Zero or negative → EOS/error, pacing loop stops.
     */
    override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
        if (maxBytes <= 0 || channelCount <= 0) return 0
        val bytesPerChannel = maxBytes / channelCount
        if (bytesPerChannel <= 0) return 0

        val totalBytes = bytesPerChannel * channelCount

        val bytesRead: Int
        if (reader is BufferedDsdByteReader) {
            // DEAD IN PRODUCTION: chooseDsdByteSource never returns a BufferedDsdByteReader —
            // the heretical DSD path produces DsdByteSource / DstDecodingDsdByteSource /
            // WavpackDecodingDsdByteSource directly. This arm is retained for engine-symmetry
            // with audio/dsd/DsdNativePayloadAssembler and to auto-optimize should the heretical
            // path ever adopt ring-backed DSD ingestion. The transpose `else` arm is the sole
            // live production path today.
            //
            // The Swift Current fast path: ring buffer is stored interleaved; read directly.
            // No transpose needed. Output: [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...].
            // readBytesInterleaved returns FRAMES (= bytes per channel); total = frames * channelCount.
            if (offsetInBytes == 0) {
                val frames = reader.readBytesInterleaved(buf, bytesPerChannel)
                bytesRead = frames * channelCount
            } else {
                val tmp = ByteArray(totalBytes)
                val frames = reader.readBytesInterleaved(tmp, bytesPerChannel)
                bytesRead = frames * channelCount
                if (bytesRead > 0) {
                    tmp.copyInto(buf, destinationOffset = offsetInBytes, endIndex = bytesRead)
                }
            }
        } else {
            // Fallback: reader returns planar [ch0_N_bytes][ch1_N_bytes].
            // Transpose to interleaved [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...].
            if (planarBuf.size < totalBytes) planarBuf = ByteArray(totalBytes)
            val frames = reader.readBytes(planarBuf, bytesPerChannel)
            bytesRead = frames * channelCount
            if (frames > 0) {
                // Transpose: frame-major outer, channel-inner.
                val dst = offsetInBytes
                for (f in 0 until frames) {
                    for (ch in 0 until channelCount) {
                        buf[dst + f * channelCount + ch] = planarBuf[ch * frames + f]
                    }
                }
            }
        }

        if (bytesRead <= 0) return bytesRead

        // Bit-reverse in-place when source is LSB-first (DSF).
        // Per-byte operation commutes with the interleave transpose above.
        if (bitOrder == DsdBitOrder.LSB_FIRST) {
            val lut = DsdBitUtils.BIT_REVERSE
            for (i in offsetInBytes until offsetInBytes + bytesRead) {
                buf[i] = lut[buf[i].toInt() and 0xFF]
            }
        }

        return bytesRead
    }

    override fun close() {
        reader.close()
    }
}
