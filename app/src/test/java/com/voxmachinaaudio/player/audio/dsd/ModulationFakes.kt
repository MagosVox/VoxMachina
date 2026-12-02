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

import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge.FinishResult
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge.ProcessResult
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource

/**
 * Scripted fakes of the modulating unit and its decoder (Rite of the Shaped Bit, Gate 2-A), shared by
 * the reader, factory, and door tests so no test grows a private copy. The unit models its contract:
 * planar output with stride = the bytes returned, `(consumed > 0, 0 bytes)` while its leading delay
 * is swallowed (re-armed by `reset`), finish-until-done, cumulative counters, and per-call hooks.
 */

/** Deterministic planar content: the byte channel [c] carries at global per-channel index [k]. */
internal fun modulationTag(c: Int, k: Int): Byte = ((k * 7 + c * 61) and 0xFF).toByte()

/** A seekable decoder serving a constant 0.25 signal; counts seeks, closes and zero reads. */
internal class ScriptedPcmSource(
    override val sampleRateHz: Int = 44_100,
    override val channelCount: Int = 2,
    val totalFrames: Long,
) : SeekablePcmSource {
    override val sourceBitDepth: Int = 16
    var position = 0L
    val seeks = mutableListOf<Long>()
    var closes = 0
    var zeroReadsToServe = 0

    /** When set, every read blocks until it is released (a source whose first fill is slow, e.g. a network open). */
    @Volatile var gate: java.util.concurrent.CountDownLatch? = null
    val requestedFrames = mutableListOf<Int>()
    override val isExhausted: Boolean get() = position >= totalFrames

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        gate?.let { if (!it.await(30, java.util.concurrent.TimeUnit.SECONDS)) return 0 }
        this.requestedFrames += requestedFrames
        if (zeroReadsToServe > 0) {
            zeroReadsToServe--
            return 0
        }
        val n = minOf(requestedFrames.toLong(), totalFrames - position).toInt().coerceAtLeast(0)
        for (i in 0 until n * channelCount) target[i] = 0.25f
        position += n
        return n
    }

    override fun seekTo(framePosition: Long) {
        seeks += framePosition
        position = framePosition
    }

    override fun close() {
        closes++
    }
}

/** The scripted modulating unit (planar tagged bytes; leading-delay model; hooks to script faults). */
internal class ScriptedModulatorUnit(
    private val channels: Int,
    private val bytesPerFrame: Int = 8,
    leadingDelayFrames: Int = 0,
    tailBytes: Int = 0,
) : DsdModulatorApi {
    private val delayArmed = leadingDelayFrames
    private var delayLeft = leadingDelayFrames
    var tailLeft = tailBytes
    var emitted = 0
    var resets = 0
    var closes = 0
    val processCalls = mutableListOf<Pair<Int, Int>>()
    val processResults = mutableListOf<ProcessResult>()
    val finishBudgets = mutableListOf<Int>()
    var overloads = 0L
    var clips = 0L
    var nonFinite = 0L
    var processHook: ((Int) -> ProcessResult?)? = null
    var finishHook: ((Int) -> FinishResult?)? = null

    override fun process(pcm: FloatArray, frames: Int, out: ByteArray, outBytesPerChannel: Int): ProcessResult {
        val index = processCalls.size
        processCalls += frames to outBytesPerChannel
        processHook?.invoke(index)?.let { processResults += it; return it }
        val consumed = minOf(frames, delayLeft + (outBytesPerChannel + bytesPerFrame - 1) / bytesPerFrame)
        val swallowed = minOf(consumed, delayLeft)
        delayLeft -= swallowed
        val bytes = minOf(outBytesPerChannel, (consumed - swallowed) * bytesPerFrame)
        write(out, bytes)
        val result = ProcessResult(consumed, bytes, overloads, clips, nonFinite)
        processResults += result
        return result
    }

    override fun finish(out: ByteArray, outBytesPerChannel: Int): FinishResult {
        val index = finishBudgets.size
        finishBudgets += outBytesPerChannel
        finishHook?.invoke(index)?.let { return it }
        val bytes = minOf(outBytesPerChannel, tailLeft)
        write(out, bytes)
        tailLeft -= bytes
        return FinishResult(bytes, tailLeft == 0, overloads, clips, nonFinite)
    }

    private fun write(out: ByteArray, bytes: Int) {
        for (c in 0 until channels) for (i in 0 until bytes) out[c * bytes + i] = modulationTag(c, emitted + i)
        emitted += bytes
    }

    override fun reset() {
        resets++
        delayLeft = delayArmed
    }

    override fun close() {
        closes++
    }
}
