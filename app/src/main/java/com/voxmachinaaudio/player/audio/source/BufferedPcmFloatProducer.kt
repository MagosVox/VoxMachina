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
 * Concrete [PcmFloatProducer] backed by a [PcmFloatBuffer].
 *
 * The producer-side twin of [BufferedPcmFloatSource]. Validates frame
 * integrity, writes whole frames only, and propagates EOS/close to
 * the shared buffer.
 *
 * Owns no sink, no source, no transport. Only its write-side relationship
 * to the shared buffer.
 */
class BufferedPcmFloatProducer(
    override val sourceFormat: SourceFormat,
    private val buffer: PcmFloatBuffer,
) : PcmFloatProducer {

    @Volatile
    override var state: ProducerState = ProducerState.OPEN
        private set

    override fun writeInterleaved(
        input: FloatArray,
        offsetSamples: Int,
        frameCount: Int,
    ): PcmIngressResult {
        if (state != ProducerState.OPEN) return PcmIngressResult.Closed

        val requiredSamples = offsetSamples + frameCount * sourceFormat.channelCount
        require(input.size >= requiredSamples) {
            "input too small: need $requiredSamples samples " +
                "(offset=$offsetSamples + $frameCount frames × ${sourceFormat.channelCount} channels), " +
                "have ${input.size}"
        }

        return buffer.write(input, offsetSamples, frameCount)
    }

    override fun signalEndOfStream() {
        if (state == ProducerState.CLOSED) return
        state = ProducerState.END_OF_STREAM_SIGNALED
        buffer.signalEndOfStream()
    }

    /** §SC6: Reset producer state for post-EOS seek. */
    fun resetForSeek() {
        if (state == ProducerState.CLOSED) return
        state = ProducerState.OPEN
    }

    override fun close() {
        if (state == ProducerState.CLOSED) return
        state = ProducerState.CLOSED
        buffer.close()
    }
}
