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

package com.voxmachinaaudio.player.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The exact inverse of [PcmPacker]'s seven arms: packed wire bytes back to
 * interleaved float32, with the packer's own scales (32767, 8388607, 2147483647), so that packing the result
 * with `DitherMode.NONE` returns the same bytes. It is not WavParser's reader (which scales by 32768).
 *
 * The skip fade withdraws the outgoing track's unplayed bytes from the transport ring, already packed; this is
 * how they re-enter the float domain to be mixed with the incoming track. A sample is the integer divided by
 * the packer's scale in float (S32_LE in double, as the packer multiplies in double). The padding bytes of the
 * MSB-justified 16-bit layouts are ignored on reading, as the packer writes them as zero.
 *
 * No allocation: the caller owns both buffers. Bytes are read by absolute index, so the source's position and
 * limit are untouched (a direct buffer filled by the native withdrawal is read in place).
 */
object PcmUnpacker {

    /** Unpack [frames] frames from [src] (little-endian byte reads from [byteOffset]) into [out] from index 0. */
    fun unpackInto(src: ByteBuffer, byteOffset: Int, frames: Int, streamSpec: StreamSpec, out: FloatArray) {
        val samples = frames * streamSpec.channelCount
        require(out.size >= samples) { "Output buffer too small: ${out.size} < required $samples samples." }
        var at = byteOffset
        when (streamSpec.payloadFormat) {
            PayloadFormat.S16_LE -> for (i in 0 until samples) {
                out[i] = s16(src, at) / 32_767.0f
                at += 2
            }
            PayloadFormat.S24_3LE -> for (i in 0 until samples) {
                out[i] = s24(src, at) / 8_388_607.0f
                at += 3
            }
            PayloadFormat.S32_LE -> for (i in 0 until samples) {
                out[i] = (s32(src, at).toDouble() / 2_147_483_647.0).toFloat()
                at += 4
            }
            // 24-bit MSB-justified in 32: byte 0 is the zero pad, the sample sits in bytes 1-3.
            PayloadFormat.S24_IN_32 -> for (i in 0 until samples) {
                out[i] = s24(src, at + 1) / 8_388_607.0f
                at += 4
            }
            // 24-bit LSB-justified in 32: the sample sits in bytes 0-2, byte 3 is its sign extension.
            PayloadFormat.S24_IN_32_LSB -> for (i in 0 until samples) {
                out[i] = s24(src, at) / 8_388_607.0f
                at += 4
            }
            // 16-bit in a 3-byte container: [pad, lo, hi].
            PayloadFormat.S16_IN_S24_3LE -> for (i in 0 until samples) {
                out[i] = s16(src, at + 1) / 32_767.0f
                at += 3
            }
            // 16-bit in a 4-byte subslot: [pad, pad, lo, hi].
            PayloadFormat.S16_IN_4BYTE_SUBSLOT -> for (i in 0 until samples) {
                out[i] = s16(src, at + 2) / 32_767.0f
                at += 4
            }
            PayloadFormat.DOP_24, PayloadFormat.DSD_RAW ->
                throw IllegalArgumentException("Unsupported format in unpackInto: ${streamSpec.payloadFormat}")
        }
    }

    /** As above, from an array. */
    fun unpackInto(src: ByteArray, byteOffset: Int, frames: Int, streamSpec: StreamSpec, out: FloatArray) =
        unpackInto(ByteBuffer.wrap(src).order(ByteOrder.LITTLE_ENDIAN), byteOffset, frames, streamSpec, out)

    // Byte-wise little-endian reads: independent of the buffer's byte order, sign-extended.
    private fun s16(b: ByteBuffer, at: Int): Int =
        ((b.get(at + 1).toInt() shl 24) or ((b.get(at).toInt() and 0xFF) shl 16)) shr 16

    private fun s24(b: ByteBuffer, at: Int): Int =
        ((b.get(at + 2).toInt() shl 24) or ((b.get(at + 1).toInt() and 0xFF) shl 16) or
            ((b.get(at).toInt() and 0xFF) shl 8)) shr 8

    private fun s32(b: ByteBuffer, at: Int): Int =
        (b.get(at + 3).toInt() shl 24) or ((b.get(at + 2).toInt() and 0xFF) shl 16) or
            ((b.get(at + 1).toInt() and 0xFF) shl 8) or (b.get(at).toInt() and 0xFF)
}
