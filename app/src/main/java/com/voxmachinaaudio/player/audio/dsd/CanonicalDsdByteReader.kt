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
 * Hands the decimator CANONICAL planes: MSB-first bytes, in canonical (WAVEX) channel order
 * A track's bit order (DSF is LSB-first, DFF MSB-first) and its DSDIFF
 * declared channel order are properties of the FILE, not of the stream the decimator integrates; neither is a
 * gapless-join format key. This adapter applies both per reader, so the ONE decimator that continues across a join
 * sees canonical planes whatever the neighbours' containers are. The shape is [ModulatingDsdByteReader]'s: a
 * [DsdByteReader] adapter over a [DsdByteReader].
 *
 * It REPLACES, on the join-capable engine lane, both [DsdToPcmSource]'s fixed `bitOrder` reversal (the source is then
 * built MSB-first) and the former PCM-domain channel reorder (cut as it had no production caller): the
 * decimator is independent per channel, so permuting the input planes and permuting the output channels are the same
 * thing (`permutation[fileChannel] == canonicalChannel`, the resolver contract). The equivalence is pinned by a test
 * against a test-local PCM-domain permutation.
 *
 * [reverseBits]: reverse the bits of every byte (LSB-first source). [permutation]: `permutation[fileChannel]` is the
 * canonical channel the file channel becomes; null when no order was witnessed (the overwhelming majority), and an
 * identity permutation is treated as none (no copy).
 *
 * CONTRACT KEPT. The planar stride equals the RETURNED count `n` on both sides: the canonical plane `c` of the output
 * begins at `c * n`. The returned count, and 0 (end, or the inner's starvation), pass through untouched.
 */
internal class CanonicalDsdByteReader(
    private val inner: DsdByteReader,
    private val reverseBits: Boolean,
    permutation: IntArray?,
) : DsdByteReader {

    /** `sourceOfCanonical[c]` = the file channel whose plane becomes canonical channel `c`; null when no copy is needed. */
    private val sourceOfCanonical: IntArray? = permutation?.let { perm ->
        require(perm.size == inner.channelCount) {
            "DSDIFF declared-order permutation length=${perm.size} does not match channelCount=${inner.channelCount}"
        }
        val inverse = IntArray(perm.size) { -1 }
        for (fileChannel in perm.indices) {
            val canonical = perm[fileChannel]
            require(canonical in perm.indices && inverse[canonical] == -1) {
                "DSDIFF declared-order permutation is not a permutation: ${perm.joinToString()}"
            }
            inverse[canonical] = fileChannel
        }
        if (inverse.withIndex().all { (c, f) -> c == f }) null else inverse
    }

    private var scratch = ByteArray(0)

    override val channelCount: Int get() = inner.channelCount
    override val dsdRateHz: Long get() = inner.dsdRateHz
    override val dsdRate: DsdRate? get() = inner.dsdRate
    override val isSeekable: Boolean get() = inner.isSeekable
    override val isExhausted: Boolean get() = inner.isExhausted

    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        val order = sourceOfCanonical
        if (order == null) {
            val n = inner.readBytes(output, bytesPerChannel)
            if (n > 0 && reverseBits) reverseInPlace(output, n * channelCount)
            return n
        }
        val total = bytesPerChannel * channelCount
        if (scratch.size < total) scratch = ByteArray(total)
        val n = inner.readBytes(scratch, bytesPerChannel)
        if (n <= 0) return n
        for (canonical in order.indices) {
            val from = order[canonical] * n
            val to = canonical * n
            if (reverseBits) {
                for (i in 0 until n) output[to + i] = BIT_REVERSE[scratch[from + i].toInt() and 0xFF]
            } else {
                System.arraycopy(scratch, from, output, to, n)
            }
        }
        return n
    }

    private fun reverseInPlace(buffer: ByteArray, count: Int) {
        for (i in 0 until count) buffer[i] = BIT_REVERSE[buffer[i].toInt() and 0xFF]
    }

    override fun seekTo(dsdByteOffsetPerChannel: Long): Long = inner.seekTo(dsdByteOffsetPerChannel)

    override fun close() = inner.close()

    override fun cancel() = inner.cancel()

    private companion object {
        private val BIT_REVERSE = DsdBitUtils.BIT_REVERSE
    }
}
