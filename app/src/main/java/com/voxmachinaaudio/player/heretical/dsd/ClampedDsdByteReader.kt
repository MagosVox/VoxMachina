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

// MIRROR: copied from audio/dsd/ClampedDsdByteReader.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.dsd

/**
 * Ends every channel of [inner] at [limitBytesPerChannel] bytes ("Decimator path
 * now"; the heretical twin of the engine's clamp, byte-identical in behaviour). The container's padding past the
 * DECLARED sample count (the DSF's 0x00 block pad) is never fed to the decimator. See the engine file for the full
 * contract; in brief: the planar stride equals the RETURNED count, 0 is returned only when [inner] returned 0 or the
 * clamp is reached, and a declared count of zero or less ("length unknown") is [clampedAtDeclaredSamples]'s
 * pass-through, never a zero-byte reader.
 */
internal class ClampedDsdByteReader(
    private val inner: DsdByteReader,
    private val limitBytesPerChannel: Long,
) : DsdByteReader {

    init {
        require(limitBytesPerChannel >= 0L) { "clamp limit must not be negative: $limitBytesPerChannel" }
    }

    /** Bytes per channel delivered so far (the source position, re-based by [seekTo]). */
    private var deliveredPerChannel = 0L

    override val channelCount: Int get() = inner.channelCount
    override val dsdRateHz: Long get() = inner.dsdRateHz
    override val dsdRate: DsdRate? get() = inner.dsdRate
    override val isSeekable: Boolean get() = inner.isSeekable
    override val isExhausted: Boolean get() = inner.isExhausted || deliveredPerChannel >= limitBytesPerChannel

    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        val left = limitBytesPerChannel - deliveredPerChannel
        if (left <= 0L) return 0
        val ask = if (left < bytesPerChannel.toLong()) left.toInt() else bytesPerChannel
        val n = inner.readBytes(output, ask)
        if (n > 0) deliveredPerChannel += n.toLong()
        return n
    }

    override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
        val aligned = inner.seekTo(dsdByteOffsetPerChannel)
        deliveredPerChannel = aligned
        return aligned
    }

    override fun close() = inner.close()

    override fun cancel() = inner.cancel()
}

/**
 * [reader] ended at its container's declared sample count: `floor(sampleCountPerChannel / 8)` bytes per channel. A
 * declared count of zero or less is "length unknown" and returns [reader] unchanged.
 */
internal fun clampedAtDeclaredSamples(reader: DsdByteReader, sampleCountPerChannel: Long): DsdByteReader =
    if (sampleCountPerChannel <= 0L) reader else ClampedDsdByteReader(reader, sampleCountPerChannel / 8L)
