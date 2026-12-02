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

// MIRROR: extracted from audio/dsd/SwappableDsdByteSource.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: standalone file in heretical.dsd; imports heretical.dsd.DsdRate.
package com.voxmachinaaudio.player.heretical.dsd

/**
 * Common read contract for DSD byte sources.
 *
 * Both [DsdByteSource] and [SwappableDsdByteSource] implement this,
 * allowing the DSD pipeline to accept either without knowing which one.
 *
 * The heretical pipeline uses DSD readers for two purposes:
 *  - Decimation to PCM float ([DsdToPcmSource] path, always available).
 *  - Native DSD transport via `ENCODING_DSD` AudioTrack ([HereticalNativeDsdSource],
 * No DoP transport heretical-side (DoP is USB-iso engine only).
 */
interface DsdByteReader {
    val channelCount: Int
    val dsdRateHz: Long
    val dsdRate: DsdRate?
    val isExhausted: Boolean
    val isSeekable: Boolean
    /**
     * Reads up to [bytesPerChannel] DSD bytes per channel into [output], planar.
     *
     * PLANAR STRIDE CONTRACT: the layout is `[ch0 n bytes][ch1 n bytes]...` where `n` is the RETURNED count. The
     * per-channel stride EQUALS the returned count, NOT the requested [bytesPerChannel]: a short read (the final
     * read of a stream) is laid out at its own count, so channel `c` begins at `c * n`. A caller that decodes
     * channels at `c * n` is therefore correct for every return, full or short. Returns 0 at end of stream. A
     * buffering reader (one that fills from a producer) may also return 0 while starved with [isExhausted] false;
     * a caller that must tell the two apart checks [isExhausted] after a 0.
     */
    fun readBytes(output: ByteArray, bytesPerChannel: Int): Int
    fun seekTo(dsdByteOffsetPerChannel: Long): Long
    fun close()

    /**
     * Cooperative cancellation. Default no-op so existing
     * implementors inherit a no-op without source-breaking changes.
     */
    fun cancel() { /* no-op default */ }
}
