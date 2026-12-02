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
 * TEST-ONLY post-Banished-Silence. Retained as a control-path fixture per
 * charter.VII. No production callers — do NOT re-introduce production use.
 *
 * The T14 Phase A silence mechanism is now the native g_silence_pattern
 * reservoir-empty starvation fill (queue.T13 amended).
 *
 * Emits DSD silence indefinitely. DSD silence is NOT all-zeros — the correct
 * DSD idle pattern is 0x69 (MSB-first) or BIT_REVERSE[0x69] (LSB-first).
 * The source never exhausts. [seekTo] is a no-op (returns requested offset).
 *
 * @param channelCount Number of audio channels.
 * @param dsdRateHz Raw DSD sample rate in Hz (e.g., 2,822,400 for DSD64).
 * @param dsdRate Resolved [DsdRate] enum. Null if unrecognized.
 * @param lsbFirst True if the active session's DSD source has LSB-first bit order
 *   (DSF container). The idle byte is bit-reversed from 0x69 to match transport
 *   expectation. False (MSB-first / DFF) uses 0x69 directly.
 */
class GeneratedDsdSilenceSource(
    override val channelCount: Int,
    override val dsdRateHz: Long,
    override val dsdRate: DsdRate?,
    private val lsbFirst: Boolean,
) : DsdByteReader {

    /**
     * The idle byte: `0x69` (MSB-first) or `BIT_REVERSE[0x69]` (LSB-first).
     *
     * 0x69 = 01101001 in MSB-first = repeating 0/1 pattern at 1/2 the DSD clock,
     * the canonical DSD idle signal. Source: [PacedStreamingSession.buildSilencePattern].
     */
    private val idleByte: Byte = if (lsbFirst)
        DsdBitUtils.BIT_REVERSE[0x69]
    else
        0x69.toByte()

    override val isSeekable: Boolean get() = false
    override val isExhausted: Boolean get() = false

    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        output.fill(idleByte, 0, (bytesPerChannel * channelCount).coerceAtMost(output.size))
        return bytesPerChannel
    }

    override fun seekTo(dsdByteOffsetPerChannel: Long): Long = dsdByteOffsetPerChannel

    override fun close() {}
}
