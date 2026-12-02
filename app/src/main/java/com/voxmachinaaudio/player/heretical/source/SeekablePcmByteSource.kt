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

// MIRROR: mirrors audio/source/PcmByteSource.kt + audio/source/SeekablePcmByteSource.kt
//   per charter.H1.
// HERETICAL DELTA:
//   - package is heretical.source
//   - PcmByteSource and SeekablePcmByteSource collapsed into a single interface (no
//     intermediate base interface needed — the heretical pipeline has exactly one use site)
//   - Removed PipelineDomain reference (audio.source.PipelineDomain is audio.* forbidden)
//   - bytesPerFrame default implementation retained verbatim from the audio-side PcmByteSource
//   - Zero audio.* or engine.* imports (charter.H1 hermeticity)
package com.voxmachinaaudio.player.heretical.source

/**
 * Seekable source of interleaved raw integer PCM bytes at source bit depth —
 * heretical integer bypass pipeline.
 *
 * Mirrors [com.voxmachinaaudio.player.audio.source.PcmByteSource] +
 * [com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource] with:
 * - Package renamed to `heretical.source`
 * - The two audio-side interfaces collapsed into one (the heretical pipeline has a single
 *   consumer: [com.voxmachinaaudio.player.heretical.session.HereticalIntegerByteSource])
 * - No [com.voxmachinaaudio.player.audio.source.PipelineDomain] reference (audio.* forbidden)
 *
 * No float conversion has occurred. Bytes are little-endian, interleaved by channel.
 *
 * Used exclusively when [com.voxmachinaaudio.player.heretical.session.SinkSelector]
 * sets `passthrough=true` and the COMMIT-time confirm succeeds in
 * [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory].
 *
 * ## FD ownership
 *
 * The implementing class ([com.voxmachinaaudio.player.heretical.decode.FlacIntegerPcmSource])
 * owns the FD after [open] enters native code; [close] must release the native decoder handle.
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1 hermeticity).
 */
internal interface SeekablePcmByteSource {

    /** Source sample rate in Hz (e.g. 48000, 44100). Settled at open time. */
    val sampleRateHz: Int

    /** Number of interleaved channels. 2 = stereo. Settled at open time. */
    val channelCount: Int

    /**
     * Bit depth of each sample as packed by the native decoder (e.g. 16, 24).
     * Settled at open time.
     */
    val bitDepth: Int

    /**
     * Bytes per sample: 1 for 8-bit, 2 for 16-bit, 3 for 24-bit, 4 for 32-bit.
     * Settled at open time.
     */
    val bytesPerSample: Int

    /** Bytes per interleaved frame: [channelCount] * [bytesPerSample]. */
    val bytesPerFrame: Int get() = channelCount * bytesPerSample

    /**
     * Whether the source is permanently exhausted — no more frames will ever be produced.
     *
     * Same semantics as [com.voxmachinaaudio.player.heretical.source.PcmFloatSource.isExhausted].
     * The pacing-loop adapter ([com.voxmachinaaudio.player.heretical.session.HereticalIntegerByteSource])
     * delegates [com.voxmachinaaudio.player.heretical.session.HereticalAudioSource.isExhausted]
     * to this property.
     */
    val isExhausted: Boolean

    /**
     * Read up to [requestedFrames] interleaved frames as raw bytes into [target].
     *
     * The caller must provide a [target] array with at least
     * [requestedFrames] * [bytesPerFrame] bytes of capacity.
     *
     * @return The number of frames actually written. Returns 0 when no frames are currently
     *   available — check [isExhausted] to distinguish permanent end-of-stream from
     *   temporary starvation.
     */
    fun readBytes(target: ByteArray, requestedFrames: Int): Int

    /**
     * Seek to the given frame position. After this call, subsequent [readBytes] calls deliver
     * data from the new position.
     *
     * The caller is responsible for flushing any intermediate buffers before calling this
     * method. Mirrors the audio-side [com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource.seekTo]
     * contract exactly.
     *
     * @param framePosition Target frame position (0-based).
     */
    fun seekTo(framePosition: Long)

    /**
     * Release all native and Kotlin-side resources.
     *
     * Must be called exactly once; implementations must be idempotent. The native FD
     * handle must be released here.
     */
    fun close()
}
