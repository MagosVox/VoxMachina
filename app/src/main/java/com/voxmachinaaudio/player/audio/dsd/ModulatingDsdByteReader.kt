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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.ConcurrentCloseSafe
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import com.voxmachinaaudio.player.common.DecodeEndWitness

/**
 * The modulated-DSD byte source: decodes PCM, runs it through the native delta-sigma unit and
 * hands the pacing chain packed native-DSD bytes through the [DsdByteReader] seam.
 * It is the sibling of the native-DSD file reader as far as the pipeline
 * knows: [BufferedDsdByteSourcePipeline] wraps it exactly as it wraps a file source, and
 * [SwappableDsdByteSource] drain-swaps it on the BYTE side.
 *
 * Chain (all on the DSD producer thread, no float ring):
 * `decoder ([SeekablePcmSource]) -> optional downmix feed -> [DsdModulatorApi] -> planar bytes`.
 * The unit owns the sibling-family conversion and the intrinsic -6.02 dB headroom; this reader
 * applies NO gain of any kind (a pin over this file's source forbids the headroom applier by name).
 *
 * THE READER RULES (the contract of the unit, restated as obligations of this class):
 *  1. ONE READER PER TRACK. A track is one reader, one unit; a boundary is a fresh reader, never a
 *     reset-and-continue of the old one. [seekTo] is the only caller of the unit's reset.
 *  2. FINISH TO DONE. At the decoder's end of stream the reader calls [DsdModulatorApi.finish]
 *     until it reports done and delivers every tail byte BEFORE [isExhausted] becomes true. A
 *     reader that skipped finish would drop the last few milliseconds of the track (the chain's
 *     group delay, `describe().groupDelayMs`).
 *  3. `(frames > 0, 0 bytes)` is LEGAL: the unit swallows its leading group delay (180.9 source
 *     frames for a 44.1 kHz-family source into DSD64, 177.4 for the 48 kHz family; the figure is
 *     `describe().groupDelayFrames`, never restated here) after construction and after every reset. The loop keeps
 *     feeding; it never reads that as starvation. `(0 frames consumed, 0 bytes)` for `frames > 0`
 *     and a positive budget is a defect of the unit and throws [IllegalStateException] (typed, never a spin).
 *  4. COUNTERS ARE LOOP EVENTS. The overload / clip / non-finite counters count every event the
 *     unit's loop saw, INCLUDING the discarded leading-trim region and tail flush, and survive
 *     [seekTo]'s reset. They are read from the result of the producer thread's own call and
 *     published through volatile fields; [diagnostics] never touches the native unit.
 *  5. SINGLE PRODUCER THREAD for [readBytes] and [seekTo] (the pipeline's producer thread). [close]
 *     may arrive from any thread; it never closes the UNIT under a call in flight (the closing thread
 *     marks the reader closed, the call in flight releases the unit and the decoder on its way out),
 *     and it never closes a LOCAL decoder under its own read. The one exception is a decoder marked
 *     [ConcurrentCloseSafe] (the network decoders): its `close()` cancels the transport and so UNBLOCKS
 *     a read parked on a stalled socket, and is safe against that read by design, so [close] forwards
 *     to it immediately instead of leaving the producer parked until the socket timeout. An
 *     [IllegalStateException] from the unit is swallowed ONLY when the reader is closed, and then the
 *     call returns 0.
 *  6. PER-CALL CAP, AND `closed` TESTED BETWEEN CALLS. No single native call is given more than about
 *     10 ms of source frames or 10 ms of output bytes, and [fill] tests the closed flag before every
 *     step, so a close, a seek or a teardown waits for at most ONE such call (never for the remainder of
 *     a large caller budget); a budget larger than one cap is filled by several calls only while the
 *     reader is open.
 *
 * `readBytes` output is planar with stride = the bytes returned (the [DsdByteReader] contract).
 * It may return 0 bytes with [isExhausted] false (the decoder has nothing yet); the pipeline retries.
 *
 * @param decoder the track's seekable decoder; ownership transfers to this reader.
 * @param feed what the unit is fed: [decoder] itself, or a downmix wrapper over it (stereo-or-mono).
 * @param target the DSD rate to modulate to.
 * @param modulatorFactory builds the unit; the native one in production, a scripted fake in tests.
 * @param nanoClock monotonic clock for the split timings; injectable for tests.
 */
class ModulatingDsdByteReader(
    private val decoder: SeekablePcmSource,
    private val target: DsdRate,
    private val feed: PcmFloatSource = decoder,
    modulatorFactory: DsdModulatorFactory = DsdModulatorFactory.Native,
    private val nanoClock: () -> Long = System::nanoTime,
) : DsdByteReader, DecodeEndWitness {

    private val sourceRateHz: Int = feed.sampleRateHz
    private val channels: Int = feed.channelCount
    private val targetBitRateHz: Long = target.bitRateHz

    private val capFrames: Int = maxOf(sourceRateHz / FRAME_CAP_DIVISOR, 1)
    private val capBytesPerChannel: Int = maxOf((targetBitRateHz / 8L / FRAME_CAP_DIVISOR).toInt(), 1)

    private val unit: DsdModulatorApi
    private val pending: FloatArray
    private val scratch: ByteArray

    // Producer-thread state (readBytes / seekTo run on one thread).
    private var pendingFrames = 0
    private var finishing = false
    private var done = false
    private var idleFinishCalls = 0

    @Volatile private var exhausted = false

    // Close protocol (rule 5).
    private val lock = Any()
    private var busy = false
    private var released = false

    @Volatile private var closed = false

    // Published diagnostics: written by the producer thread only, read from anywhere.
    @Volatile private var framesFed = 0L

    @Volatile private var bytesProduced = 0L

    @Volatile private var overloadEvents = 0L

    @Volatile private var clipEvents = 0L

    @Volatile private var nonFiniteEvents = 0L

    @Volatile private var processNanos = 0L

    @Volatile private var decoderNanos = 0L

    @Volatile private var decoderZeroReads = 0L

    @Volatile private var readCalls = 0L

    init {
        require(channels in 1..DsdModulatorSupport.MAX_CHANNELS) { "modulated feed must be mono or stereo (was $channels channels)" }
        require(targetBitRateHz <= Int.MAX_VALUE) { "$target is not a modulator target" }
        unit = modulatorFactory.create(sourceRateHz, targetBitRateHz.toInt(), channels)
        pending = FloatArray(capFrames * channels)
        scratch = ByteArray(capBytesPerChannel * channels)
    }

    /** A point-in-time copy of the published counters (never touches the native unit; safe from any thread). */
    data class Diagnostics(
        /** Source frames handed to the unit, including the leading-trim region and any re-fed after a seek. */
        val framesFed: Long,
        /** DSD bytes per channel delivered to the caller. */
        val bytesProduced: Long,
        /** Cumulative loop-overload events, including the trim region. */
        val overloads: Long,
        /** Cumulative loop-input steps clamped to the stable range. */
        val clips: Long,
        /** Cumulative non-finite input samples replaced by zero. */
        val nonFinite: Long,
        /** Nanoseconds spent inside the unit's process / finish calls (the modulator-busy time). */
        val processNanos: Long,
        /** Nanoseconds spent inside the decoder's reads. */
        val decoderNanos: Long,
        /** Decoder reads that returned 0 frames while the decoder was not exhausted. */
        val decoderZeroReads: Long,
        /** Calls of [readBytes] that entered the reader. */
        val readCalls: Long,
    )

    /** See [Diagnostics]. */
    fun diagnostics(): Diagnostics = Diagnostics(
        framesFed, bytesProduced, overloadEvents, clipEvents, nonFiniteEvents,
        processNanos, decoderNanos, decoderZeroReads, readCalls,
    )

    override val channelCount: Int get() = channels
    override val dsdRateHz: Long get() = targetBitRateHz
    override val dsdRate: DsdRate? get() = target
    override val isExhausted: Boolean get() = exhausted

    /** The decoder's own [DecodeEndWitness] answer; false for a decoder that is not one. */
    override val endedAtShapeChange: Boolean
        get() = (decoder as? DecodeEndWitness)?.endedAtShapeChange == true
    override val isSeekable: Boolean get() = true

    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        if (bytesPerChannel <= 0) return 0
        require(output.size.toLong() >= bytesPerChannel.toLong() * channels) {
            "output holds ${output.size} bytes, need bytesPerChannel * channels"
        }
        if (!enter()) return 0
        try {
            readCalls++
            val produced = fill(output, bytesPerChannel)
            if (produced in 1 until bytesPerChannel) repackPlanes(output, bytesPerChannel, produced)
            bytesProduced += produced
            return produced
        } catch (e: IllegalStateException) {
            if (closed) return 0
            throw e
        } finally {
            exit()
        }
    }

    /**
     * Seek to the output byte [dsdByteOffsetPerChannel]: map it to a source frame (multiply-first),
     * position the decoder there, reset the unit (which re-arms the leading trim) and drop every
     * pending frame. Returns the landed offset (the start of that source frame). Rule 1: this is
     * the only place the unit is reset.
     */
    override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
        val frame = ModulatedTimeline.sourceFrameForByteOffset(dsdByteOffsetPerChannel, sourceRateHz, targetBitRateHz)
        val landed = ModulatedTimeline.byteOffsetForSourceFrame(frame, sourceRateHz, targetBitRateHz)
        if (!enter()) return landed
        try {
            decoder.seekTo(frame)
            unit.reset()
            pendingFrames = 0
            finishing = false
            done = false
            idleFinishCalls = 0
            exhausted = false
            return landed
        } catch (e: IllegalStateException) {
            if (closed) return landed
            throw e
        } finally {
            exit()
        }
    }

    override fun close() {
        val release: Boolean
        synchronized(lock) {
            closed = true
            release = !busy && !released
            if (release) released = true
        }
        if (release) {
            releaseResources()
        } else if (decoder is ConcurrentCloseSafe) {
            // A call is in flight (it may be parked in the decoder's network read): cancel the transport
            // now. The call's own exit still releases the unit and closes the decoder again (idempotent).
            try { decoder.close() } catch (_: Throwable) { /* idempotent teardown */ }
        }
    }

    /** Fills up to [budget] bytes per channel into [output] with stride [budget]; returns the bytes per channel produced. */
    private fun fill(output: ByteArray, budget: Int): Int {
        var produced = 0
        while (produced < budget && !done && !closed) {
            if (finishing) {
                produced += finishStep(output, budget, produced)
                continue
            }
            if (pendingFrames == 0 && !refillFromDecoder()) break
            if (finishing) continue
            produced += processStep(output, budget, produced)
        }
        if (done) exhausted = true
        return produced
    }

    /**
     * Pulls up to one cap of frames from the feed. Returns false when the caller should return what it has
     * (the decoder has nothing yet); flips [finishing] when the decoder is exhausted.
     */
    private fun refillFromDecoder(): Boolean {
        val t0 = nanoClock()
        val n = feed.readInterleaved(pending, capFrames)
        decoderNanos += nanoClock() - t0
        if (n > 0) {
            pendingFrames = n
            return true
        }
        if (feed.isExhausted) {
            finishing = true
            return true
        }
        decoderZeroReads++
        return false
    }

    private fun processStep(output: ByteArray, budget: Int, produced: Int): Int {
        val room = minOf(budget - produced, capBytesPerChannel)
        val t0 = nanoClock()
        val r = unit.process(pending, pendingFrames, scratch, room)
        processNanos += nanoClock() - t0
        publishCounters(r.overloads, r.clips, r.nonFinite)
        if (r.framesConsumed == 0 && r.bytesPerChannel == 0) {
            throw IllegalStateException("DSD modulator made no progress on $pendingFrames frames with a $room byte budget")
        }
        framesFed += r.framesConsumed
        val left = pendingFrames - r.framesConsumed
        if (left > 0 && r.framesConsumed > 0) {
            System.arraycopy(pending, r.framesConsumed * channels, pending, 0, left * channels)
        }
        pendingFrames = left.coerceAtLeast(0)
        copyPlanes(r.bytesPerChannel, output, budget, produced)
        return r.bytesPerChannel
    }

    private fun finishStep(output: ByteArray, budget: Int, produced: Int): Int {
        val room = minOf(budget - produced, capBytesPerChannel)
        val t0 = nanoClock()
        val r = unit.finish(scratch, room)
        processNanos += nanoClock() - t0
        publishCounters(r.overloads, r.clips, r.nonFinite)
        copyPlanes(r.bytesPerChannel, output, budget, produced)
        if (r.done) {
            done = true
        } else if (r.bytesPerChannel == 0) {
            idleFinishCalls++
            if (idleFinishCalls > MAX_IDLE_FINISH_CALLS) {
                throw IllegalStateException("DSD modulator finish made no progress in $idleFinishCalls calls")
            }
        } else {
            idleFinishCalls = 0
        }
        return r.bytesPerChannel
    }

    /** Moves the [n] bytes per channel the unit wrote (stride [n] in [scratch]) to [output] plane stride [budget] at [at]. */
    private fun copyPlanes(n: Int, output: ByteArray, budget: Int, at: Int) {
        if (n <= 0) return
        for (c in 0 until channels) System.arraycopy(scratch, c * n, output, c * budget + at, n)
    }

    /** Packs planes of stride [budget] down to stride [produced] (the in-place move is overlap-safe). */
    private fun repackPlanes(output: ByteArray, budget: Int, produced: Int) {
        for (c in 1 until channels) System.arraycopy(output, c * budget, output, c * produced, produced)
    }

    private fun publishCounters(overloads: Long, clips: Long, nonFinite: Long) {
        overloadEvents = overloads
        clipEvents = clips
        nonFiniteEvents = nonFinite
    }

    private fun enter(): Boolean = synchronized(lock) {
        if (closed) {
            false
        } else {
            busy = true
            true
        }
    }

    private fun exit() {
        val release: Boolean
        synchronized(lock) {
            busy = false
            release = closed && !released
            if (release) released = true
        }
        if (release) releaseResources()
    }

    private fun releaseResources() {
        try { decoder.close() } catch (_: Throwable) { /* idempotent teardown */ }
        try { unit.close() } catch (_: Throwable) { /* idempotent teardown */ }
    }

    private companion object {
        /** One native call is given 1/100 s (10 ms) of source frames or output bytes at most. */
        const val FRAME_CAP_DIVISOR = 100

        /** Consecutive finish() calls that return no bytes and not-done before the unit is declared broken. */
        const val MAX_IDLE_FINISH_CALLS = 64
    }
}
