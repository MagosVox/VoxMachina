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

import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.engine.session.AssembleResult
import com.voxmachinaaudio.player.engine.session.PayloadAssembler

/**
 * DoP (DSD over PCM) payload assembler for the unified pacing loop.
 *
 * Reads raw DSD bytes via [DsdByteSource] (interleave-agnostic — handles both
 * DSF block and DFF byte layouts), packs them into DoP-formatted 24-bit PCM
 * frames via [DopPacker], and returns [PackedAudioBuffer] for USB transport.
 * No float conversion, no DSP — marker bytes are sacred.
 *
 * The pacing loop treats DoP as standard PCM at the carrier rate (176.4 kHz
 * for DSD64). The DAC detects DoP markers and extracts the DSD bitstream.
 *
 * DFF interleave support via DsdByteSource.
 * Charter Law E1: frame alignment.
 */
class DopPayloadAssembler(
    private val dsdSource: DsdByteReader,
    private val channelCount: Int,
    private val framesPerChunk: Int,
    private val reverseBits: Boolean = false,
) : PayloadAssembler {

    // DSD buffer for DopPacker input (de-interleaved or interleaved depending on path)
    private val packerInputBuffer = ByteArray(framesPerChunk * DopPacker.DSD_BYTES_PER_DOP_SAMPLE * channelCount)

    // Tier 3: pre-allocated DoP silence buffer — DSD idle pattern (0x69).
    // Per-channel layout for pack(). No per-call allocation.
    private val silenceDsd = ByteArray(framesPerChunk * DopPacker.DSD_BYTES_PER_DOP_SAMPLE * channelCount) { 0x69.toByte() }

    private var markerEven = true
    private var _isExhausted = false

    override val isExhausted: Boolean get() = _isExhausted

    // Latch-synchronous seek: producer already called buffer.resetForSeek() before
    // counting down the seek latch, so EOS is guaranteed cleared on return.
    // _isExhausted is cleared by seekTo() on the pacing thread before this runs.
    // Pacing-side reset would race with fresh post-seek data — intentional no-op.
    override fun clearExhaustion() {}

    override fun seekTo(frame: Long): Long {
        val dsdByteOffset = frame * DopPacker.DSD_BYTES_PER_DOP_SAMPLE
        val alignedDsdBytes = dsdSource.seekTo(dsdByteOffset)
        val alignedFrame = alignedDsdBytes / DopPacker.DSD_BYTES_PER_DOP_SAMPLE
        markerEven = (alignedFrame % 2 == 0L)
        _isExhausted = false
        return alignedFrame
    }

    override fun assembleChunk(chunkFrames: Int, packedBuf: ByteArray): AssembleResult {
        if (_isExhausted) return AssembleResult.Exhausted

        val dsdBytesPerChannel = chunkFrames * DopPacker.DSD_BYTES_PER_DOP_SAMPLE

        // The Swift Current: interleaved fast path eliminates de-interleave round-trip.
        val actualBytesPerCh: Int
        val useInterleaved = dsdSource is BufferedDsdByteReader
        if (useInterleaved) {
            actualBytesPerCh = (dsdSource as BufferedDsdByteReader)
                .readBytesInterleaved(packerInputBuffer, dsdBytesPerChannel)
        } else {
            actualBytesPerCh = dsdSource.readBytes(packerInputBuffer, dsdBytesPerChannel)
        }
        if (actualBytesPerCh == 0) {
            if (dsdSource.isExhausted) { _isExhausted = true; return AssembleResult.Exhausted }
            return AssembleResult.Starved
        }

        // Pack DSD into DoP — Tier 2: inline marker computation (no Pair allocation)
        val frames = if (useInterleaved) {
            DopPacker.packInterleaved(
                dsdData = packerInputBuffer,
                dsdBytesPerChannel = actualBytesPerCh,
                channelCount = channelCount,
                markerEven = markerEven,
                output = packedBuf,
                reverseBits = reverseBits,
            )
        } else {
            DopPacker.pack(
                dsdData = packerInputBuffer,
                dsdBytesPerChannel = actualBytesPerCh,
                channelCount = channelCount,
                markerEven = markerEven,
                output = packedBuf,
                reverseBits = reverseBits,
            )
        }
        markerEven = if (frames % 2 == 0) markerEven else !markerEven

        val dopBytesPerFrame = 3 * channelCount
        val expectedBytes = frames * dopBytesPerFrame
        val output = if (expectedBytes == packedBuf.size) packedBuf
            else packedBuf.copyOf(expectedBytes)

        return AssembleResult.Produced(
            PackedAudioBuffer(output, frames, 0L),
            frames,
        )
    }

    override fun assembleSilence(framesPerChunk: Int, bytesPerFrame: Int, packedBuf: ByteArray): PackedAudioBuffer {
        // silenceDsd is per-channel layout — uses pack(), not packInterleaved().
        val dsdBytesPerChannel = framesPerChunk * DopPacker.DSD_BYTES_PER_DOP_SAMPLE
        val frames = DopPacker.pack(
            silenceDsd, dsdBytesPerChannel, channelCount, markerEven, packedBuf,
        )
        markerEven = if (frames % 2 == 0) markerEven else !markerEven  // §T13
        return PackedAudioBuffer(packedBuf, framesPerChunk, 0L)
    }
}
