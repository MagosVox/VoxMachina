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
 * The seam between [ModulatingDsdByteReader] and the native PCM -> DSD modulator
 *
 * Extracted as an interface so the reader can be driven on the host JVM by a SCRIPTED fake
 * without `System.loadLibrary` (precedent: [DstBridgeApi] +
 * `DstDecodingDsdByteSource`'s `@VisibleForTesting` constructor; here the seam is a
 * factory, [DsdModulatorFactory], because one unit is built per track). The production
 * implementation is [DsdModulatorBridge]; its result types ([DsdModulatorBridge.ProcessResult],
 * [DsdModulatorBridge.FinishResult], [DsdModulatorBridge.Description],
 * [DsdModulatorBridge.Status]) are nested classes, so they load without the native library
 * (loading a nested class does not run the outer class's static initialiser, which is where
 * the library is loaded).
 *
 * The contract is the bridge's, restated for implementers:
 * - Planar output (`[ch0 N bytes][ch1 N bytes]`, N = the bytes the call returned).
 * - `process(frames > 0, outBytesPerChannel == 0)` and `finish(budget <= 0)` throw
 *   [IllegalArgumentException]; a conforming unit never returns `(0 frames consumed, 0 bytes)`
 *   for `frames > 0` and a positive budget.
 * - `(framesConsumed > 0, bytes == 0)` is LEGAL: after every [reset] the unit discards its
 *   leading group delay (measured: 180.86 source frames, 4.101 ms, in the 44.1 kHz family and 177.36
 *   frames, 3.695 ms, in the 48 kHz family, at the DSD64 ratio; pinned by the native host suite) before
 *   the first byte can leave.
 * - Counters travel in the result (cumulative, survive [reset]); there is no stand-alone read.
 * - Single producer thread for [process] / [finish]; [reset] and [close] may arrive from another
 *   thread and an implementation may throw [IllegalStateException] from [process] / [finish] /
 *   [reset] once closed.
 */
interface DsdModulatorApi : AutoCloseable {

    /** Modulate source frames into DSD bytes. See [DsdModulatorBridge.process]. */
    fun process(
        pcm: FloatArray,
        frames: Int,
        out: ByteArray,
        outBytesPerChannel: Int,
    ): DsdModulatorBridge.ProcessResult

    /** End of track: flush the chain's tail, repeatedly, until done. See [DsdModulatorBridge.finish]. */
    fun finish(out: ByteArray, outBytesPerChannel: Int): DsdModulatorBridge.FinishResult

    /** Restore the settled zero state and re-arm the leading-delay trim. See [DsdModulatorBridge.reset]. */
    fun reset()

    /** Release the native unit. Idempotent. */
    override fun close()
}

/**
 * Builds one [DsdModulatorApi] for a (source rate, target bit rate, channel count) triple.
 * The reader takes this so a JVM fake can stand in for the library.
 */
fun interface DsdModulatorFactory {
    /**
     * @throws DsdModulatorBridge.DsdModulatorRefusedException when the unit refuses the combination
     *   (a conforming caller checked [DsdModulatorSupport.supports] first).
     */
    fun create(sourceRateHz: Int, targetRateHz: Int, channels: Int): DsdModulatorApi

    companion object {
        /** The production factory: one [DsdModulatorBridge] per call (loads the native library on first use). */
        val Native: DsdModulatorFactory = DsdModulatorFactory { source, target, channels ->
            DsdModulatorBridge(source, target, channels)
        }
    }
}
