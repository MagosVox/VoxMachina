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
 * Source of interleaved raw integer PCM bytes at source bit depth.
 *
 * Parallel to [com.voxmachinaaudio.player.audio.PcmFloatSource] for the
 * integer bypass pipeline. No float conversion has occurred. Bytes are
 * little-endian, interleaved by channel.
 *
 * Used exclusively in [PipelineDomain.INTEGER_PASSTHROUGH] sessions.
 */
interface PcmByteSource {

    val sampleRateHz: Int
    val channelCount: Int
    val bitDepth: Int
    val bytesPerSample: Int

    /** Bytes per interleaved frame: [channelCount] * [bytesPerSample]. */
    val bytesPerFrame: Int get() = channelCount * bytesPerSample

    /**
     * Whether the source is permanently exhausted — no more frames will
     * ever be produced. Same semantics as [com.voxmachinaaudio.player.audio.PcmFloatSource.isExhausted].
     */
    val isExhausted: Boolean

    /**
     * Read up to [requestedFrames] interleaved frames as raw bytes into [target].
     *
     * The caller must provide a [target] array with at least
     * [requestedFrames] * [bytesPerFrame] bytes.
     *
     * @return The number of frames actually written. Returns 0 when no frames
     *   are currently available — check [isExhausted] to distinguish permanent
     *   end-of-stream from temporary starvation.
     */
    fun readBytes(target: ByteArray, requestedFrames: Int): Int

    fun close()
}
