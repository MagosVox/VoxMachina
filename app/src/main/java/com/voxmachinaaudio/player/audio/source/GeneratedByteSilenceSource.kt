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
 * TEST-ONLY. Retained as a control-path fixture per
 * charter.VII. No production callers — do NOT re-introduce production use.
 *
 * The production silence mechanism is the native g_silence_pattern
 * reservoir-empty starvation fill (queue.T13).
 *
 * Emits interleaved raw integer PCM silence indefinitely. Every read fills
 * [target] with exact zeroes. The source never exhausts.
 */
class GeneratedByteSilenceSource(
    override val sampleRateHz: Int,
    override val channelCount: Int,
    override val bitDepth: Int,
) : PcmByteSource {

    override val bytesPerSample: Int = bitDepth / 8

    override val isExhausted: Boolean get() = false

    override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
        val byteCount = requestedFrames * bytesPerFrame
        target.fill(0, 0, byteCount.coerceAtMost(target.size))
        return requestedFrames
    }

    override fun close() {}
}
