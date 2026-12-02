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

/**
 * Frame-aligned packed PCM byte buffer, ready for transport.
 *
 * Invariant: bytes.size == frameCount * bytesPerFrame for the governing StreamSpec.
 *
 * ## Buffer-lifetime contract
 *
 * When created by [PcmPacker.pack], [bytes] is a freshly allocated array
 * owned exclusively by this instance. When created by [PcmPacker.packInto],
 * [bytes] references a **caller-provided reusable buffer**. In the reusable
 * case, the caller must ensure that [UsbByteSink.write] consumes the bytes
 * **synchronously** before the backing array is reused for the next chunk.
 * Retaining a reference to [bytes] past the next [PcmPacker.packInto] call
 * on the same backing array will observe corrupted data.
 */
data class PackedAudioBuffer(
    val bytes: ByteArray,
    val frameCount: Int,
    val clippedSamples: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PackedAudioBuffer) return false
        return frameCount == other.frameCount &&
                clippedSamples == other.clippedSamples &&
                bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + frameCount
        result = 31 * result + clippedSamples.hashCode()
        return result
    }
}
