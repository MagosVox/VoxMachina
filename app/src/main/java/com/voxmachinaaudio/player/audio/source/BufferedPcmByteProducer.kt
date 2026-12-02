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
 * Concrete [PcmByteProducer] backed by a [PcmByteBuffer].
 *
 * Parallel to [BufferedPcmFloatProducer] for the integer bypass pipeline.
 * Validates frame integrity, writes whole frames only, and propagates
 * EOS/close to the shared buffer.
 */
class BufferedPcmByteProducer(
    override val sourceFormat: SourceFormat,
    private val buffer: PcmByteBuffer,
) : PcmByteProducer {

    @Volatile
    override var state: ProducerState = ProducerState.OPEN
        private set

    override fun writeBytes(
        input: ByteArray,
        offsetBytes: Int,
        frameCount: Int,
    ): PcmIngressResult {
        if (state != ProducerState.OPEN) return PcmIngressResult.Closed

        val requiredBytes = offsetBytes + frameCount * buffer.bytesPerFrame
        require(input.size >= requiredBytes) {
            "input too small: need $requiredBytes bytes " +
                "(offset=$offsetBytes + $frameCount frames x ${buffer.bytesPerFrame} bytesPerFrame), " +
                "have ${input.size}"
        }

        return buffer.write(input, offsetBytes, frameCount)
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
