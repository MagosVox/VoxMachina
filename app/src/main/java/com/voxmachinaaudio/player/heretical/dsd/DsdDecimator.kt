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

// MIRROR: copied from audio/dsd/DsdDecimator.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: package is heretical.dsd.
package com.voxmachinaaudio.player.heretical.dsd

import java.io.Closeable

/**
 * The decimator seam of [DsdToPcmSource]: what the source needs of a DSD to PCM decimator, and nothing the
 * native handle's lifecycle alone could express. [DsdDecimatorBridge] is the production implementation; a plain
 * JVM test drives the source's trim / flush / seek / room state machine with a fake.
 *
 * CONTRACT (the native core's, see `dsd_decimator.h`):
 *  - [process] returns the frames produced (>= 0). A [maxOutputFrames] below [framesFor] of the call's byte count
 *    is refused with [DsdDecimatorRoomRefusedException] (nothing consumed, state untouched); any other refusal
 *    throws [DsdDecimatorCallRefusedException]. The caller sizes every room from [framesFor].
 *  - [flush] drains the tail (seed-padded) over as many calls as the buffer needs: it returns the frames written,
 *    0 when done. It owes [leadingTrimFrames], plus 1 if it completed a partial frame. It is TERMINAL until [reset].
 *  - [reset] clears the filter state, the carry and the flush state.
 */
internal interface DsdDecimator : Closeable {
    /** DSD bytes per channel that make one output frame (the total decimation ratio over 8). */
    val bytesPerFrame: Int

    /** The whole leading output frames to discard at the start and after every [reset]. */
    val leadingTrimFrames: Int

    /** The room that carries nothing over for a [process] call of [dsdBytes] total bytes (all channels). */
    fun framesFor(dsdBytes: Int): Int

    fun process(dsdData: ByteArray, dsdBytes: Int, pcmOut: FloatArray, maxOutputFrames: Int): Int

    fun flush(pcmOut: FloatArray, maxOutputFrames: Int): Int

    fun reset()

    override fun close()
}
