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

package com.voxmachinaaudio.player.audio.dsd

/**
 * Ends every channel of [inner] at [limitBytesPerChannel] bytes
 * A container may carry bytes past its DECLARED sample count: the DSF writes whole 4096-byte blocks and pads the
 * last with 0x00 (full-scale negative DC to the decimator), so a decimator fed to the end of the file would integrate
 * the pad into the last delivered frames (and a loudness measurement into its true peak). The declared count is the
 * track's length; the clamp makes the decimator see exactly that and no more. It loses no delivered frame: the target
 * is floor(S / R) and R is a multiple of 8, so floor(S / 8) bytes already cover every one of them, and the seed flush
 * supplies the filter's tail.
 *
 * It is a decimator-path adapter only. The bit-perfect DoP and native-DSD paths never see it.
 *
 * CONTRACT KEPT. The planar stride equals the RETURNED count: this reader asks [inner] for at most the bytes left, and
 * [inner] lays a short read out at its own count, so the layout is correct for every return. 0 is returned only when
 * [inner] returned 0 (its end, or its own starvation, passed through untouched) or when the clamp is reached (the end
 * of the declared stream); [isExhausted] is true at either end.
 *
 * WHERE IT IS A NO-OP (the declared count is exact): a DFF of whole channels (`dataSize * 8 / channels` bytes), a
 * DFF-DST (the FRTE count, whole frames), a WavPack-DSD of known length (`totalSamples * 8`, i.e. `totalSamples` bytes
 * per channel). A declared count of zero or less means "length unknown" (a WavPack of unknown length): [clampedAtDeclaredSamples]
 * then returns the reader unchanged, never a zero-byte reader.
 *
 * [seekTo] forwards and re-bases the byte count on the position the source reports (a DSF seek snaps to a block).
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
 * [reader] ended at its container's declared sample count ([ClampedDsdByteReader]): `floor(sampleCountPerChannel / 8)`
 * bytes per channel. A declared count of zero or less is "length unknown" and returns [reader] unchanged (named, not a
 * silent default: a zero limit would end a track of unknown length at its first byte).
 */
internal fun clampedAtDeclaredSamples(reader: DsdByteReader, sampleCountPerChannel: Long): DsdByteReader =
    if (sampleCountPerChannel <= 0L) reader else ClampedDsdByteReader(reader, sampleCountPerChannel / 8L)
