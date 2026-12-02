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

// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical.session

/**
 * Audio source interface for the heretical pipeline.
 *
 * Decouples [HereticalStreamingSession] from the concrete pipeline assembled by
 * [HereticalSessionFactory]. [HereticalStreamingSession] reads integer PCM bytes via [read].
 * The concrete implementation ([HereticalPcmSource]) owns float-domain quantization and
 * dither. DSP processing and resampling are handled upstream by [HereticalDspChainBuilder].
 *
 * ## Contract
 *
 * [read] is called from the pacing thread on every write iteration. Implementations
 * must be thread-safe with respect to the pacing loop — [read] is the sole consumer.
 * [close] is called once, from the pacing thread's `finally` block, after the last
 * [read] returns.
 *
 * [isExhausted] returns `true` when the upstream decoder has no more frames to
 * produce. The pacing loop uses this to detect natural end-of-track completion.
 */
internal interface HereticalAudioSource {

    /**
     * Whether the upstream source has been fully consumed.
     *
     * True when the decoder reports EOS and no further PCM data is available.
     * The pacing loop treats `isExhausted == true` as a natural completion signal
     * and exits the write loop before `targetFrames` is reached.
     */
    val isExhausted: Boolean

    /**
     * Read integer PCM bytes into [buf].
     *
     * Produces interleaved stereo integer PCM at the source bit depth (16/24/32-bit),
     * little-endian, into [buf] starting at [offsetInBytes] for up to [maxBytes] bytes.
     *
     * @return Number of bytes actually written into [buf]. May be less than [maxBytes]
     *   on source starvation or natural end-of-track. Zero or negative return signals
     *   the caller to stop.
     */
    fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int

    /**
     * Release all native and Kotlin-side resources.
     *
     * Called exactly once from [HereticalStreamingSession.start]'s `finally` block.
     * Implementations must be idempotent.
     */
    fun close()
}
