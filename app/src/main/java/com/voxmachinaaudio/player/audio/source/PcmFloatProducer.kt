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
 * Producer-side contract for writing decoded interleaved float32 PCM
 * into a buffer.
 *
 * The producer knows nothing about transport, pacing, sinks, stream specs,
 * or session lifecycle. It is a decoded-PCM writer only.
 */
interface PcmFloatProducer {

    /** Immutable source-side format truth. */
    val sourceFormat: SourceFormat

    /** Current lifecycle state. */
    val state: ProducerState

    /**
     * Write [frameCount] interleaved frames from [input] into the buffer,
     * starting at sample position [offsetSamples].
     *
     * [input] must contain at least [offsetSamples] + [frameCount] ×
     * [sourceFormat.channelCount] samples. Partial-frame writes are forbidden.
     *
     * @param input Source float array containing interleaved PCM samples.
     * @param offsetSamples Index of the first sample to read from [input].
     *   Default 0. Enables callers to write sub-ranges without allocating
     *   a copy of the array (eliminates hot-path allocation under backpressure).
     * @param frameCount Number of complete frames to write.
     * @return [PcmIngressResult.Wrote] with actual frames written (may be
     *   fewer than requested if buffer is partially full),
     *   [PcmIngressResult.BufferFull] if no space at all,
     *   [PcmIngressResult.Closed] if producer is closed or EOS signalled.
     */
    fun writeInterleaved(
        input: FloatArray,
        offsetSamples: Int = 0,
        frameCount: Int,
    ): PcmIngressResult

    /**
     * Signal that no more PCM will be produced. The consumer may drain
     * remaining buffered frames and then see end-of-stream.
     *
     * After this call, [writeInterleaved] will return [PcmIngressResult.Closed].
     * Idempotent.
     */
    fun signalEndOfStream()

    /**
     * Close/abort the producer. No further operations are permitted.
     * Distinct from [signalEndOfStream]: close is terminal and immediate,
     * EOS allows the consumer to drain.
     */
    fun close()
}
