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
 * The byte <-> source-frame timeline of a modulated stream.
 *
 * A modulated stream has TWO clocks: the source frames the decoder delivers (at the source rate)
 * and the DSD bytes per channel the unit emits (at the target bit rate / 8 per second). Their ratio
 * is exact but not an integer for the 48 kHz family (DSD64 from 48 kHz is 7.35 bytes per frame), so
 * every mapping here is a Long MULTIPLY-FIRST then divide (precedent: the rate-ratio mapping in
 * `SessionCreationDispatcher`, the inverse in `DsdToPcmSource`). The largest product is a few
 * 10^17 (a day of DSD1024 bytes times a 768 kHz rate: 5 644 800 x 86 400 x 768 000 = 3.7 x 10^17), inside [Long].
 *
 * The unit discards its leading group delay after every reset, so byte offset 0 of the output is
 * the first real sample of the frame the decoder was positioned at: the mapping carries no delay term.
 */
object ModulatedTimeline {

    /** Bytes per channel per second at [targetBitRateHz] (always exact: every DSD rate is a multiple of 8). */
    fun bytesPerSecond(targetBitRateHz: Long): Long {
        require(targetBitRateHz > 0L && targetBitRateHz % 8L == 0L) { "target bit rate $targetBitRateHz is not a positive multiple of 8" }
        return targetBitRateHz / 8L
    }

    /**
     * The audio duration, in nanoseconds, of [bytesPerChannel] DSD bytes per channel at [targetBitRateHz]:
     * one byte per channel holds 8 DSD bits, so a second of audio is `targetBitRateHz / 8` bytes per
     * channel. Multiply-first in Long: 176 400 x 8 x 10^9 = 1.4112 x 10^15, far below Long.MAX_VALUE
     * (9.22 x 10^18). 0 for a non-positive count or rate (an unknown figure is zero audio, never a guess).
     */
    fun nanosForBytes(bytesPerChannel: Long, targetBitRateHz: Long): Long =
        if (targetBitRateHz <= 0L || bytesPerChannel <= 0L) 0L else bytesPerChannel * 8L * NANOS_PER_SECOND / targetBitRateHz

    private const val NANOS_PER_SECOND = 1_000_000_000L

    /** The source frame at which the output byte [byteOffsetPerChannel] falls (floor; negative offsets clamp to 0). */
    fun sourceFrameForByteOffset(byteOffsetPerChannel: Long, sourceRateHz: Int, targetBitRateHz: Long): Long {
        require(sourceRateHz > 0) { "sourceRateHz must be positive (was $sourceRateHz)" }
        return byteOffsetPerChannel.coerceAtLeast(0L) * sourceRateHz.toLong() / bytesPerSecond(targetBitRateHz)
    }

    /**
     * The output byte offset (per channel) at which source frame [sourceFrame] begins: the first whole
     * byte at or after the frame's start (ceiling). Ceiling, not floor, so that the offset a seek
     * LANDS on maps back to the same frame ([landedByteOffset] is idempotent) while never passing the
     * offset that was asked for: the target rate is at least 8 x the source rate (the unit's floor),
     * so a frame spans at least one byte and `floor(ceil(x) / ratio) == frame`.
     */
    fun byteOffsetForSourceFrame(sourceFrame: Long, sourceRateHz: Int, targetBitRateHz: Long): Long {
        require(sourceRateHz > 0) { "sourceRateHz must be positive (was $sourceRateHz)" }
        val product = sourceFrame.coerceAtLeast(0L) * bytesPerSecond(targetBitRateHz)
        val rate = sourceRateHz.toLong()
        return (product + rate - 1L) / rate
    }

    /** The offset a seek to [byteOffsetPerChannel] LANDS on: the start of the source frame it maps to (never past the request; landing again is a no-op). */
    fun landedByteOffset(byteOffsetPerChannel: Long, sourceRateHz: Int, targetBitRateHz: Long): Long =
        byteOffsetForSourceFrame(
            sourceFrameForByteOffset(byteOffsetPerChannel, sourceRateHz, targetBitRateHz),
            sourceRateHz,
            targetBitRateHz,
        )

    /**
     * [frames] source frames expressed in frames of [toRateHz] (the packed transport rate), multiply-first.
     * Used for the session duration / target-frame count: `total source frames x packedRate / sourceRate`.
     */
    fun framesAtRate(frames: Long, toRateHz: Long, fromRateHz: Long): Long {
        require(fromRateHz > 0L) { "fromRateHz must be positive (was $fromRateHz)" }
        return frames.coerceAtLeast(0L) * toRateHz / fromRateHz
    }
}
