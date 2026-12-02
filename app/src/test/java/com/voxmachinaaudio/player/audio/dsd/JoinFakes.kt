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

import java.io.IOException

/**
 * Rite of the Unfolded Descent, G2-B: the plain-JVM fakes of the join tests (no native library, no peer code, L7).
 *
 *  - [ExtendableDsdReader]: a planar reader over ONE global byte function `byteAt(channel, index)`, whose end can be EXTENDED. Before the extension it behaves as track A's reader (0 at A's end, the
 *    outgoing track's bytes all read); [extendTo] is the crossing seen from the decimator's side (the reader beneath now serves track B's bytes, whose global indices continue A's), so the concatenation A+B
 *    is the stream a single non-joined reader over the whole length would serve. This is what makes "decimating A then B through the join equals decimating the byte concatenation" checkable byte for byte.
 *  - [JoinDecimator]: a deterministic decimator FAKE that obeys the native contract (`dsd_decimator.h`) and whose output DEPENDS ON THE BYTES AND ON ITS OWN HISTORY: each output frame of channel `c` is
 *    `acc_c * 0.5 + (the sum of the frame's bytes)`, so a reset, a re-armed trim, a skipped or repeated byte or a swapped plane all change every later sample. Its flush pads the stream with the 0x55 seed
 *    exactly as the native core does (completing a carried partial frame, then `leadingTrimFrames` frames) and is terminal until reset.
 */
internal class ExtendableDsdReader(
    override val channelCount: Int,
    endBytes: Int,
    private val script: List<Int> = emptyList(),
    override val dsdRate: DsdRate? = DsdRate.DSD128,
    /** A read when the position is at or past this index throws (track B's bytes failing after the crossing: only once the reader was extended, unless [failWithoutExtension]). */
    private val failFromIndex: Int = Int.MAX_VALUE,
    private val failWithoutExtension: Boolean = false,
    /** The global stream index of this reader's byte 0 (track B's reader begins where track A's bytes ended, so A+B is one stream). */
    private val indexBase: Int = 0,
) : DsdByteReader {
    private val originalEnd = endBytes
    private val caps = ArrayDeque(script)
    var end: Int = endBytes
        private set
    var pos: Int = 0
        private set
    var calls = 0
        private set
    var closeCount = 0
        private set
    val seeks = ArrayList<Long>()
    override val dsdRateHz: Long get() = (dsdRate ?: DsdRate.DSD128).bitRateHz
    override val isSeekable: Boolean = true
    override val isExhausted: Boolean get() = pos >= end

    /** The crossing as the decimator's reader sees it: the stream now continues to [newEnd] bytes per channel. */
    fun extendTo(newEnd: Int) { require(newEnd >= end); end = newEnd }

    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        calls++
        if (pos >= failFromIndex && (failWithoutExtension || end > originalEnd)) throw IOException("scripted failure of the incoming track's bytes")
        val cap = if (caps.isNotEmpty()) caps.removeFirst() else Int.MAX_VALUE
        val n = minOf(bytesPerChannel, cap, end - pos)
        if (n <= 0) return 0
        for (c in 0 until channelCount) for (i in 0 until n) output[c * n + i] = byteAt(c, indexBase + pos + i)
        pos += n
        return n
    }

    override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
        seeks.add(dsdByteOffsetPerChannel)
        val aligned = dsdByteOffsetPerChannel - dsdByteOffsetPerChannel % 8
        pos = aligned.toInt().coerceIn(0, end)
        return aligned
    }

    override fun close() { closeCount++ }

    companion object {
        fun byteAt(channel: Int, index: Int): Byte = ((index * 37 + channel * 101 + 11) xor (index shr 3)).toByte()
    }
}

internal class JoinDecimator(
    private val channels: Int,
    override val bytesPerFrame: Int,
    override val leadingTrimFrames: Int,
    private val flushCap: Int = Int.MAX_VALUE,
) : DsdDecimator {
    private val pending = List(channels) { ArrayList<Int>() }
    private val acc = FloatArray(channels)
    /** A scripted NON-read producer failure: a process call made when this many bytes per channel were already fed throws (the decimator, not the byte reader, fails). */
    @Volatile var failProcessAtBytes: Long = Long.MAX_VALUE
    /** When set, every process and flush call waits on this latch first: the test holds the producer inside its first call after a verdict, to observe the host in that window. */
    @Volatile var processGate: java.util.concurrent.CountDownLatch? = null
    var flushing = false
        private set
    var resets = 0
        private set
    var closeCount = 0
        private set
    var processCalls = 0
        private set
    var flushBegins = 0
        private set
    var flushCalls = 0
        private set
    var lastFlushResult = -1
        private set
    var bytesFed = 0L
        private set

    override fun framesFor(dsdBytes: Int): Int = (pending[0].size + dsdBytes / channels) / bytesPerFrame

    override fun process(dsdData: ByteArray, dsdBytes: Int, pcmOut: FloatArray, maxOutputFrames: Int): Int {
        processGate?.await()
        if (flushing) throw DsdDecimatorCallRefusedException("process")
        if (dsdBytes % channels != 0) throw DsdDecimatorCallRefusedException("process")
        if (bytesFed >= failProcessAtBytes) throw IllegalStateException("scripted non-read failure of the decimator")
        val need = framesFor(dsdBytes)
        if (maxOutputFrames < need) throw DsdDecimatorRoomRefusedException(maxOutputFrames, need)
        processCalls++
        val per = dsdBytes / channels
        bytesFed += per.toLong()
        for (c in 0 until channels) for (i in 0 until per) pending[c].add(dsdData[c * per + i].toInt() and 0xFF)
        return emit(pcmOut, need)
    }

    override fun flush(pcmOut: FloatArray, maxOutputFrames: Int): Int {
        processGate?.await()
        if (maxOutputFrames <= 0) throw DsdDecimatorCallRefusedException("flush")
        flushCalls++
        if (!flushing) {
            flushing = true
            flushBegins++
            val carried = pending[0].size
            val pad = (if (carried > 0) bytesPerFrame - carried else 0) + leadingTrimFrames * bytesPerFrame
            for (c in 0 until channels) repeat(pad) { pending[c].add(0x55) }
        }
        val n = emit(pcmOut, minOf(pending[0].size / bytesPerFrame, maxOutputFrames, flushCap))
        lastFlushResult = n
        return n
    }

    private fun emit(pcmOut: FloatArray, frames: Int): Int {
        for (f in 0 until frames) for (c in 0 until channels) {
            var sum = 0
            for (b in 0 until bytesPerFrame) sum += pending[c][f * bytesPerFrame + b]
            acc[c] = acc[c] * 0.5f + sum
            pcmOut[f * channels + c] = acc[c]
        }
        for (c in 0 until channels) pending[c].subList(0, frames * bytesPerFrame).clear()
        return frames
    }

    override fun reset() {
        pending.forEach { it.clear() }
        acc.fill(0f)
        flushing = false
        lastFlushResult = -1
        resets++
    }

    override fun close() { closeCount++ }
}
