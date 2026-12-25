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

// MIRROR: copied from engine/dsp/ConvolverProcessor.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: NativeConvolverBridge import replaced with heretical.native.NativeConvolverBridge.
// HERETICAL DELTA: UsbIsoJniBridge reference removed — library loaded directly in NativeConvolverBridge.
package com.voxmachinaaudio.player.heretical.dsp

import android.util.Log
import com.voxmachinaaudio.player.heretical.native.NativeConvolverBridge
import java.util.concurrent.atomic.AtomicLong

/**
 * Heretical copy of engine/dsp/ConvolverProcessor.kt — DSP logic byte-faithful. See the origin
 * for architecture rationale. Heretical deltas: no bit-perfect path; no engine hot-swap /
 * transport-cycle integration.
 *
 * Partitioned-overlap convolver wrapping the native convolution engine.
 *
 * The IR is baked in at construction time. IR replacement is performed by destroying
 * and constructing a fresh one. Includes rebuffering layer to handle arbitrary frame
 * counts vs. the fixed native block size.
 *
 * Threading contract:
 * - Constructor: any thread (cold path, allocates).
 * - [process] / [resetState]: pacing thread only.
 * - [destroy]: any thread.
 * - Diagnostic accessors: any thread, read-only.
 *
 * Frame count preserved (charter.C2) — processing is strictly in-place.
 */
class ConvolverProcessor(
    private val sampleRateHz: Int,
    private val channelCount: Int,
    private val blockSize: Int,
    ir: ConvolverIr,
) {
    init {
        NativeConvolverBridge.ensureLoaded()
        require(blockSize >= MIN_BLOCK_SIZE && (blockSize and (blockSize - 1)) == 0) {
            "blockSize must be a power of 2 >= $MIN_BLOCK_SIZE: $blockSize"
        }
        require(channelCount in 1..2) { "channelCount must be 1 or 2: $channelCount" }
    }

    private val blockSamples: Int = blockSize * channelCount

    private val nativeCallLock = Any()
    private val nativeHandle = AtomicLong(
        NativeConvolverBridge.nativeCreate(
            sampleRateHz, channelCount, blockSize,
            ir.samples, ir.taps, ir.channels,
        )
    )

    init {
        check(nativeHandle.get() != 0L) {
            "convolver_create returned null — check logcat tag \"Convolver\" for the" +
                " native error (rate=$sampleRateHz ch=$channelCount block=$blockSize" +
                " irTaps=${ir.taps} irCh=${ir.channels})"
        }
    }

    val irDisplayName: String = ir.displayName
    val irTaps: Int = ir.taps
    val irChannels: Int = ir.channels
    val irSourceRateHz: Int = ir.originalRateHz

    // Where the room's direct sound lands, found where the room is built.
    private val peakFrame: Int = peakFrameOf(ir)

    /** Frames the room delays the stream by: the rebuffering block plus the kernel's peak. 0 after [destroy]. */
    val delayFrames: Int
        get() = if (nativeHandle.get() == 0L) 0 else blockSize + peakFrame

    /** The frame holding the largest sample of [ir], over all its channels. */
    private fun peakFrameOf(ir: ConvolverIr): Int {
        var best = 0
        var peak = 0f
        for (i in ir.samples.indices) {
            val level = kotlin.math.abs(ir.samples[i])
            if (level > peak) {
                peak = level
                best = i
            }
        }
        return best / ir.channels.coerceAtLeast(1)
    }


    private val inputAccum = FloatArray(blockSamples)
    private var inputAccumFill = 0

    private val outputRing = FloatArray(REBUFFER_RING_SAMPLES)
    private var outputHead = 0
    private var outputCount = 0

    init {
        for (i in 0 until blockSamples) outputRing[i] = 0f
        outputCount = blockSamples
    }

    /**
     * Process [frames] frames of audio in place.
     */
    fun process(buffer: FloatArray, frames: Int) {
        if (frames <= 0) return
        synchronized(nativeCallLock) {
            val handle = nativeHandle.get()
            if (handle == 0L) return
            val samples = frames * channelCount

            var i = 0
            while (i < samples) {
                val toCopy = minOf(samples - i, blockSamples - inputAccumFill)
                System.arraycopy(buffer, i, inputAccum, inputAccumFill, toCopy)
                inputAccumFill += toCopy
                i += toCopy

                if (inputAccumFill == blockSamples) {
                    NativeConvolverBridge.nativeProcess(handle, inputAccum, blockSize)
                    appendToOutputRing(inputAccum, blockSamples)
                    inputAccumFill = 0
                }
            }

            drainOutputRing(buffer, samples)
        }
    }

    /**
     * Clear the FDL + overlap state AND the rebuffering layer. Called on seek.
     */
    fun resetState() {
        synchronized(nativeCallLock) {
            val handle = nativeHandle.get()
            if (handle == 0L) return
            NativeConvolverBridge.nativeReset(handle)
            inputAccumFill = 0
            outputHead = 0
            outputCount = 0
            for (i in 0 until blockSamples) outputRing[i] = 0f
            outputCount = blockSamples
        }
    }

    /**
     * End-of-stream tail: the frames of room still owed after the last input frame. The rebuffering layer delays the stream by
     * one native block (the output ring is pre-filled with [blockSize] frames of zeros), and the kernel's last nonzero output
     * sits taps - 1 frames after the last input, so the tail is block + taps - 1. Feeding this many zero frames through
     * [process] plays the decay out whole. 0 after [destroy]. The IR is baked at construction, so the taps never change.
     */
    val tailFrames: Int
        get() = if (nativeHandle.get() == 0L) 0 else blockSize + irTaps - 1

    /** Idempotent destroy. */
    fun destroy() {
        synchronized(nativeCallLock) {
            val handle = nativeHandle.getAndSet(0L)
            if (handle != 0L) {
                NativeConvolverBridge.nativeDestroy(handle)
            }
        }
    }

    fun partitionCount(): Int {
        synchronized(nativeCallLock) {
            val handle = nativeHandle.get()
            if (handle == 0L) return 0
            return NativeConvolverBridge.nativeGetPartitionCount(handle)
        }
    }

    fun peakIrGainDb(): Float {
        synchronized(nativeCallLock) {
            val handle = nativeHandle.get()
            if (handle == 0L) return Float.NEGATIVE_INFINITY
            return NativeConvolverBridge.nativeGetPeakIrGainDb(handle)
        }
    }

    private fun appendToOutputRing(src: FloatArray, count: Int) {
        var srcIdx = 0
        var ringTail = (outputHead + outputCount) % outputRing.size
        var remaining = count
        while (remaining > 0) {
            val contiguous = minOf(remaining, outputRing.size - ringTail)
            System.arraycopy(src, srcIdx, outputRing, ringTail, contiguous)
            srcIdx += contiguous
            ringTail = (ringTail + contiguous) % outputRing.size
            remaining -= contiguous
        }
        outputCount += count
        if (outputCount > outputRing.size) {
            Log.e(TAG, "Output ring overflow: count=$outputCount > size=${outputRing.size}")
            outputCount = outputRing.size
        }
    }

    private fun drainOutputRing(dst: FloatArray, count: Int) {
        val available = minOf(count, outputCount)
        var dstIdx = 0
        var remaining = available
        while (remaining > 0) {
            val contiguous = minOf(remaining, outputRing.size - outputHead)
            System.arraycopy(outputRing, outputHead, dst, dstIdx, contiguous)
            dstIdx += contiguous
            outputHead = (outputHead + contiguous) % outputRing.size
            remaining -= contiguous
        }
        outputCount -= available
        if (available < count) {
            for (j in available until count) dst[dstIdx++] = 0f
            Log.w(TAG, "Output ring underflow: requested=$count available=$available, padded with zeros")
        }
    }

    companion object {
        private const val TAG = "ConvolverProcessor"
        const val MIN_BLOCK_SIZE = 16
        const val DEFAULT_BLOCK_SIZE = 1024
        private const val REBUFFER_RING_SAMPLES = 65536
    }
}
