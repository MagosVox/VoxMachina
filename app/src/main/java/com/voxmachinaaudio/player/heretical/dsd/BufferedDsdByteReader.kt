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

// MIRROR: copied from audio/dsd/BufferedDsdByteReader.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: imports heretical.dsd types and heretical.source.{PcmByteBuffer, PcmIngressResult}.
package com.voxmachinaaudio.player.heretical.dsd

import com.voxmachinaaudio.player.heretical.source.PcmByteBuffer
import com.voxmachinaaudio.player.heretical.source.PcmIngressResult

/**
 * A [DsdByteReader] backed by a [PcmByteBuffer] ring buffer.
 *
 * Data is stored interleaved in the ring buffer (1 DSD byte per channel per "frame",
 * bytesPerFrame = channelCount). Reads de-interleave back to per-channel-sequential
 * layout expected by the DSD→PCM decimator.
 *
 * Decouples I/O-bound DSD byte reading from the pacing thread's AudioTrack deadline.
 *
 * @param channelCount Number of audio channels (typically 2).
 * @param dsdRateHz DSD sample rate in Hz (e.g., 2_822_400 for DSD64).
 * @param dsdRate Typed DSD rate enum, or null if non-standard.
 * @param buffer The backing ring buffer. Shared with the producer thread.
 */
class BufferedDsdByteReader(
    override val channelCount: Int,
    override val dsdRateHz: Long,
    override val dsdRate: DsdRate?,
    private val buffer: PcmByteBuffer,
) : DsdByteReader {

    /** Seek delegate — set by the pipeline after construction. Not for external use. */
    @Volatile
    internal var seekFn: ((Long) -> Long)? = null

    // Reusable interleaved read buffer — sized lazily on first readBytes() call.
    private var interleavedBuf = ByteArray(0)

    override val isExhausted: Boolean
        get() = (buffer.isEndOfStream || buffer.isClosed) && buffer.availableFrames == 0

    /** Clear buffer EOS for seek re-entry. */
    fun clearBufferEos() { buffer.resetForSeek() }

    override val isSeekable: Boolean = true

    /**
     * Read DSD bytes from the ring buffer and de-interleave to per-channel layout.
     *
     * Ring buffer stores interleaved frames: [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...].
     * Output layout: [ch0 bytes][ch1 bytes]...[chN bytes], each segment [bytesPerChannel] bytes.
     *
     * @return Actual bytes per channel read. 0 on exhaustion or closed.
     */
    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        val needed = bytesPerChannel * channelCount
        if (interleavedBuf.size < needed) interleavedBuf = ByteArray(needed)

        val frames = when (val result = buffer.read(interleavedBuf, 0, bytesPerChannel)) {
            is PcmIngressResult.Read -> result.frames
            is PcmIngressResult.EndOfStream -> return 0
            is PcmIngressResult.Closed -> return 0
            else -> return 0
        }
        if (frames == 0) return 0

        // De-interleave: [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...] → [ch0_N_bytes][ch1_N_bytes]
        for (i in 0 until frames) {
            for (ch in 0 until channelCount) {
                output[ch * frames + i] = interleavedBuf[i * channelCount + ch]
            }
        }
        return frames
    }

    /**
     * Read DSD bytes from the ring buffer WITHOUT de-interleaving (The Swift Current).
     *
     * Output layout: [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...] — the exact layout
     * stored in the ring buffer. Eliminates the O(N×C) de-interleave transpose.
     *
     * Used by [HereticalNativeDsdSource] for `ENCODING_DSD` AudioTrack output: the
     * AudioTrack frame convention is byte-interleaved L/R/L/R, which is exactly the
     * ring buffer's native storage order. This mirrors the engine's
     * `audio/dsd/BufferedDsdByteReader.readBytesInterleaved` fast path used by
     * `DsdNativePayloadAssembler` for the USB wire format.
     *
     * Callers check `reader is BufferedDsdByteReader` and call this instead of
     * [readBytes] for the fast path.
     *
     * @return Actual bytes per channel read. 0 on exhaustion or closed.
     */
    fun readBytesInterleaved(output: ByteArray, bytesPerChannel: Int): Int {
        val frames = when (val result = buffer.read(output, 0, bytesPerChannel)) {
            is PcmIngressResult.Read -> result.frames
            is PcmIngressResult.EndOfStream -> return 0
            is PcmIngressResult.Closed -> return 0
            else -> return 0
        }
        return frames
    }

    /**
     * Seek to a DSD byte offset. Delegates to the pipeline's synchronous seek,
     * which flushes the ring buffer and seeks the upstream source on the producer thread.
     */
    override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
        return seekFn?.invoke(dsdByteOffsetPerChannel)
            ?: throw IllegalStateException("Seek function not set — pipeline not wired")
    }

    override fun close() {
        buffer.close()
    }
}
