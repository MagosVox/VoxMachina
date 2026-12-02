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

import com.voxmachinaaudio.player.audio.PcmFloatSource

/**
 * A [PcmFloatSource] backed by a [PcmFloatBuffer].
 *
 * Decouples bursty decoder production from paced transport consumption.
 * The consumer side (session pacing loop) calls [readInterleaved]; the
 * producer side (future decoder) writes to the underlying [buffer].
 *
 * The source reports end-of-stream by returning 0 from [readInterleaved]
 * when the buffer is drained and EOS has been signalled.
 *
 * @param format Source-side truth describing the audio format.
 * @param buffer The backing buffer. Ownership is shared: the producer
 *   writes to it, this source reads from it. [close] closes the buffer.
 */
class BufferedPcmFloatSource(
    val format: SourceFormat,
    val buffer: PcmFloatBuffer,
) : PcmFloatSource {

    override val sampleRateHz: Int get() = format.sampleRateHz
    override val channelCount: Int get() = format.channelCount
    override val sourceBitDepth: Int get() = format.sourceBitDepth

    override val isExhausted: Boolean
        get() = (buffer.isEndOfStream || buffer.isClosed) && buffer.availableFrames == 0

    @Volatile
    private var isClosed = false

    /**
     * Read up to [requestedFrames] from the buffer.
     *
     * Returns the number of frames actually read:
     * - > 0: frames were available and copied into [target]
     * - 0: either no data currently available, end-of-stream reached,
     *       or source is closed. The session can distinguish EOS from
     *       temporary starvation by checking [isEndOfStream].
     *
     * A read is TRUNCATED at a track-boundary marker ([PcmFloatBuffer.placeBoundaryMarker]):
     * it never carries a frame past the first marker, and at the marker it returns 0 with frames
     * waiting behind it - the swappable above passes the marker ([PcmFloatBuffer.consumeBoundary]) when it commits
     * its staged continuation. A source with no marker is never truncated.
     */
    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (isClosed) return 0

        if (requestedFrames <= 0) return 0

        return when (val result = buffer.readUpToBoundary(target, 0, requestedFrames)) {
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
