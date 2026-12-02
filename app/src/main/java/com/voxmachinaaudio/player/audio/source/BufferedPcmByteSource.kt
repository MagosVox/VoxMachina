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

package com.voxmachinaaudio.player.audio.source

/**
 * A [PcmByteSource] backed by a [PcmByteBuffer].
 *
 * Parallel to [BufferedPcmFloatSource] for the integer bypass pipeline.
 * Decouples bursty decoder production from paced transport consumption.
 *
 * @param format Source-side format truth.
 * @param buffer The backing buffer. Ownership is shared.
 * @param sourceBytesPerSample Bytes per sample at source bit depth.
 */
class BufferedPcmByteSource(
    val format: SourceFormat,
    val buffer: PcmByteBuffer,
    private val sourceBytesPerSample: Int,
) : PcmByteSource {

    override val sampleRateHz: Int get() = format.sampleRateHz
    override val channelCount: Int get() = format.channelCount
    override val bitDepth: Int get() = format.sourceBitDepth
    override val bytesPerSample: Int get() = sourceBytesPerSample

    override val isExhausted: Boolean
        get() = (buffer.isEndOfStream || buffer.isClosed) && buffer.availableFrames == 0

    @Volatile
    private var isClosed = false

    override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
        if (isClosed) return 0

        return when (val result = buffer.read(target, 0, requestedFrames)) {
            is PcmIngressResult.Read -> result.frames
            is PcmIngressResult.EndOfStream -> 0
            is PcmIngressResult.Closed -> 0
            else -> 0
        }
    }

    /** Whether the underlying buffer has been drained and EOS signalled. */
    val isEndOfStream: Boolean
        get() = buffer.isEndOfStream && buffer.availableFrames == 0

    override fun close() {
        isClosed = true
        buffer.close()
    }
}
