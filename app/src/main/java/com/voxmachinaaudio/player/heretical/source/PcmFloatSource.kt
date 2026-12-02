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

// MIRROR: copied from audio/PcmFloatSource.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.source

/**
 * Source of interleaved float32 PCM frames.
 *
 * This interface answers one question only:
 * how do we obtain interleaved float32 PCM frames from something upstream?
 *
 * Samples are interleaved by channel (e.g. L, R, L, R, ... for stereo).
 * Values are nominally in [-1.0, 1.0].
 */
interface PcmFloatSource {
    val sampleRateHz: Int
    val channelCount: Int
    val sourceBitDepth: Int

    /**
     * Whether the source is permanently exhausted — no more frames will
     * ever be produced. When true and [readInterleaved] returns 0, the
     * consumer should stop. When false and [readInterleaved] returns 0,
     * the consumer should wait and retry (temporary starvation).
     *
     * Generated sources (tone/silence) return false (infinite).
     * Buffered sources return true when the buffer is drained AND
     * end-of-stream has been signalled by the producer.
     * Transform sources delegate to their upstream source.
     */
    val isExhausted: Boolean

    /**
     * Read up to [requestedFrames] interleaved frames into [target].
     *
     * The caller must provide a [target] array with at least
     * [requestedFrames] × [channelCount] elements.
     *
     * @return The number of frames actually written, which may be less than
     *   [requestedFrames] if the source is exhausted or temporarily starved.
     *   Returns 0 when no frames are currently available — check [isExhausted]
     *   to distinguish permanent end-of-stream from temporary starvation.
     */
    fun readInterleaved(target: FloatArray, requestedFrames: Int): Int

    fun close()
}
