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
 * Producer-side contract for writing raw integer PCM bytes into a buffer.
 *
 * Parallel to [PcmFloatProducer] for the integer bypass pipeline.
 * The producer knows nothing about transport, pacing, sinks, or session lifecycle.
 */
interface PcmByteProducer {

    /** Immutable source-side format truth. */
    val sourceFormat: SourceFormat

    /** Current lifecycle state. */
    val state: ProducerState

    /**
     * Write [frameCount] interleaved frames from [input] into the buffer,
     * starting at byte position [offsetBytes].
     *
     * @param input Source byte array containing interleaved PCM bytes.
     * @param offsetBytes Index of the first byte to read from [input].
     * @param frameCount Number of complete frames to write.
     * @return [PcmIngressResult.Wrote], [PcmIngressResult.BufferFull], or
     *   [PcmIngressResult.Closed].
     */
    fun writeBytes(
        input: ByteArray,
        offsetBytes: Int = 0,
        frameCount: Int,
    ): PcmIngressResult

    /**
     * Signal that no more PCM will be produced. Idempotent.
     */
    fun signalEndOfStream()

    /**
     * Close/abort the producer. Terminal.
     */
    fun close()
}
