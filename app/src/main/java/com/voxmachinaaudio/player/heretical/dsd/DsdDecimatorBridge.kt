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

// MIRROR: copied from audio/dsd/DsdDecimatorBridge.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: package is heretical.dsd. Library loading pattern identical (companion object
//   init { System.loadLibrary(...) }) — DsdDecimatorBridge already loads directly, no UsbIsoJniBridge.
package com.voxmachinaaudio.player.heretical.dsd

import java.util.concurrent.atomic.AtomicLong

/**
 * JNI bridge to the native sovereign DSD→PCM decimator.
 *
 * Manages native handle lifecycle. Caller must [close] when done.
 * Not thread-safe — single-threaded usage from the producer thread.
 *
 * The handle is built from the (DSD rate, output rate, channels) triple, so a pairing no plan was designed for is
 * refused by the native core and surfaces here as a typed [DsdDecimatorBuildRefusedException], never as a handle of
 * 0 that fails on its first call. Every call is sized from [framesFor] by the caller; a room below it is a typed
 * [DsdDecimatorRoomRefusedException] and any other refusal a [DsdDecimatorCallRefusedException].
 *
 * Charter: sovereign signal chain, no FFmpeg.
 */
internal class DsdDecimatorBridge(
    private val dsdRateHz: Int,
    private val outputRateHz: Int,
    private val numChannels: Int,
) : DsdDecimator {

    private val nativeHandle = AtomicLong(createOrRefuse())

    // Constant for a handle's life: read once.
    override val bytesPerFrame: Int = nativeDsdBytesPerOutputFrame(nativeHandle.get())
    override val leadingTrimFrames: Int = nativeLeadingTrimFrames(nativeHandle.get())

    /**
     * The one build site. A handle of 0 is a refusal; the typed code comes from the static, allocation-free
     * `nativeRefusalForRates` readout (0 when the pairing was lawful and the native allocation failed).
     *
     * @throws DsdDecimatorBuildRefusedException the native create answered with no handle.
     */
    private fun createOrRefuse(): Long {
        val created = nativeCreateForRates(dsdRateHz, outputRateHz, numChannels)
        if (created == 0L) {
            throw DsdDecimatorBuildRefusedException(
                nativeRefusalForRates(dsdRateHz, outputRateHz, numChannels), dsdRateHz, outputRateHz, numChannels,
            )
        }
        return created
    }

    private fun liveHandle(): Long {
        val handle = nativeHandle.get()
        check(handle != 0L) { "Decimator already destroyed" }
        return handle
    }

    override fun framesFor(dsdBytes: Int): Int {
        val frames = nativeFramesFor(liveHandle(), dsdBytes)
        if (frames < 0) throw DsdDecimatorCallRefusedException("framesFor")
        return frames
    }

    /**
     * Decimate DSD bytes to interleaved float32 PCM.
     *
     * @param dsdData DSD bytes (de-interleaved: bytesPerChannel × numChannels sequential).
     * @param dsdBytes Total byte count in dsdData.
     * @param pcmOut Output float32 buffer.
     * @param maxOutputFrames Room in frames; at least [framesFor] of [dsdBytes].
     * @return Frames produced (>= 0).
     * @throws DsdDecimatorRoomRefusedException the room is below [framesFor] (native -2; nothing consumed).
     * @throws DsdDecimatorCallRefusedException any other native refusal (native -1).
     */
    override fun process(dsdData: ByteArray, dsdBytes: Int, pcmOut: FloatArray, maxOutputFrames: Int): Int {
        val handle = liveHandle()
        val result = nativeProcess(handle, dsdData, dsdBytes, pcmOut, maxOutputFrames)
        // Law A3: distinguish failed from exhausted, and the two refusals from each other.
        if (result >= 0) return result
        if (result == NATIVE_REFUSED_ROOM) {
            throw DsdDecimatorRoomRefusedException(maxOutputFrames, nativeFramesFor(handle, dsdBytes))
        }
        throw DsdDecimatorCallRefusedException("process")
    }

    /**
     * Drain the tail: one call writes up to [maxOutputFrames] frames; repeat until it returns 0. Terminal until [reset].
     *
     * @throws DsdDecimatorCallRefusedException any native refusal (native -1).
     */
    override fun flush(pcmOut: FloatArray, maxOutputFrames: Int): Int {
        val result = nativeFlush(liveHandle(), pcmOut, maxOutputFrames)
        if (result < 0) throw DsdDecimatorCallRefusedException("flush")
        return result
    }

    override fun reset() {
        nativeReset(liveHandle())
    }

    override fun close() {
        val handle = nativeHandle.getAndSet(0L)
        if (handle != 0L) {
            nativeDestroy(handle)
        }
    }

    // Every plan is generated (tools/dsd_filter_design.py): nothing is designed at runtime, and no filter-tap knob exists.
    // nativeRefusalForRates is static on the native side (no handle); it is declared here as an instance external
    // because the JNI symbol takes the receiver either way.
    private external fun nativeCreateForRates(dsdRateHz: Int, outputRateHz: Int, numChannels: Int): Long
    private external fun nativeRefusalForRates(dsdRateHz: Int, outputRateHz: Int, numChannels: Int): Int
    private external fun nativeDestroy(handle: Long)
    private external fun nativeProcess(handle: Long, dsdData: ByteArray, dsdBytes: Int,
                                       pcmOut: FloatArray, maxOutputFrames: Int): Int
    private external fun nativeFlush(handle: Long, pcmOut: FloatArray, maxOutputFrames: Int): Int
    private external fun nativeFramesFor(handle: Long, dsdBytes: Int): Int
    private external fun nativeLeadingTrimFrames(handle: Long): Int
    private external fun nativeReset(handle: Long)
    private external fun nativeDsdBytesPerOutputFrame(handle: Long): Int

    companion object {
        /** The native `kRefusedRoom`: a room below `framesFor` (nothing consumed). */
        private const val NATIVE_REFUSED_ROOM = -2

        init {
            System.loadLibrary("voxmachina_secundus_transport")
        }
    }
}
