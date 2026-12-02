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

// MIRROR: copied from audio/source/PcmFloatBuffer.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.source

/**
 * Bounded, frame-aware ring buffer for interleaved float32 PCM.
 *
 * Single-producer, single-consumer. All reads and writes are expressed
 * in frames, not arbitrary float counts. The buffer never permits
 * partial-frame corruption.
 *
 * Concurrency model: one thread writes (producer), one thread reads
 * (consumer). Synchronization uses the object monitor for simplicity.
 *
 * @param channelCount Number of interleaved channels.
 * @param capacityFrames Maximum number of frames the buffer can hold.
 */
class PcmFloatBuffer(
    val channelCount: Int,
    val capacityFrames: Int,
) {
    init {
        require(channelCount > 0) { "channelCount must be > 0" }
        require(capacityFrames > 0) { "capacityFrames must be > 0" }
    }

    private val capacitySamples = capacityFrames * channelCount
    private val ring = FloatArray(capacitySamples)

    /** Write position in samples (modular). */
    private var writePos = 0

    /** Read position in samples (modular). */
    private var readPos = 0

    /** Number of samples currently buffered. */
    private var bufferedSamples = 0

    @Volatile
    private var endOfStreamSignalled = false

    @Volatile
    private var closed = false

    /**
     * Write up to [frameCount] interleaved frames from [data] (starting at
     * sample offset [offsetSamples]) into the buffer.
     *
     * @return [PcmIngressResult.Wrote] with actual frames written,
     *   [PcmIngressResult.BufferFull] if no space at all,
     *   [PcmIngressResult.Closed] if buffer is closed.
     */
    @Synchronized
    fun write(data: FloatArray, offsetSamples: Int, frameCount: Int): PcmIngressResult {
        if (closed) return PcmIngressResult.Closed

        val requestedSamples = frameCount * channelCount
        require(offsetSamples + requestedSamples <= data.size) {
            "data too small: need ${offsetSamples + requestedSamples}, have ${data.size}"
        }

        val spaceFrames = (capacitySamples - bufferedSamples) / channelCount
        if (spaceFrames == 0) return PcmIngressResult.BufferFull

        val framesToWrite = minOf(frameCount, spaceFrames)
        val samplesToWrite = framesToWrite * channelCount

        var src = offsetSamples
        var remaining = samplesToWrite
        while (remaining > 0) {
            val chunk = minOf(remaining, capacitySamples - writePos)
            System.arraycopy(data, src, ring, writePos, chunk)
            writePos = (writePos + chunk) % capacitySamples
            src += chunk
            remaining -= chunk
        }

        bufferedSamples += samplesToWrite
        return PcmIngressResult.Wrote(framesToWrite)
    }

    /**
     * Signal that no more data will be produced.
     * The consumer will drain remaining frames then see end-of-stream.
     */
    @Synchronized
    fun signalEndOfStream() {
        endOfStreamSignalled = true
    }

    /**
     * Read up to [frameCount] interleaved frames into [target] (starting
     * at sample offset [offsetSamples]).
     *
     * @return [PcmIngressResult.Read] with actual frames read,
     *   [PcmIngressResult.EndOfStream] if drained and EOS signalled,
     *   [PcmIngressResult.Closed] if buffer is closed.
     */
    @Synchronized
    fun read(target: FloatArray, offsetSamples: Int, frameCount: Int): PcmIngressResult {
        if (closed) return PcmIngressResult.Closed

        val availableFrames = bufferedSamples / channelCount

        if (availableFrames == 0) {
            return if (endOfStreamSignalled) PcmIngressResult.EndOfStream
            else PcmIngressResult.Read(0)
        }

        val framesToRead = minOf(frameCount, availableFrames)
        val samplesToRead = framesToRead * channelCount

        var dst = offsetSamples
        var remaining = samplesToRead
        while (remaining > 0) {
            val chunk = minOf(remaining, capacitySamples - readPos)
            System.arraycopy(ring, readPos, target, dst, chunk)
            readPos = (readPos + chunk) % capacitySamples
            dst += chunk
            remaining -= chunk
        }

        bufferedSamples -= samplesToRead
        return PcmIngressResult.Read(framesToRead)
    }

    /** Number of frames currently available for reading. */
    val availableFrames: Int
        @Synchronized get() = bufferedSamples / channelCount

    /** Number of frames of free space for writing. */
    val remainingSpaceFrames: Int
        @Synchronized get() = (capacitySamples - bufferedSamples) / channelCount

    /** Whether end-of-stream has been signalled by the producer. */
    val isEndOfStream: Boolean get() = endOfStreamSignalled

    /** Whether the buffer has been closed. */
    val isClosed: Boolean get() = closed

    /**
     * Discard all buffered data. Buffer remains open and alive.
     *
     * Does NOT touch [endOfStreamSignalled] — flush means "discard stale data,"
     * not "stream ended." Law A3: empty-for-now ≠ exhausted.
     * Does NOT touch [closed].
     *
     * Used by seek: producer flushes before re-filling from new position.
     */
    @Synchronized
    fun flush() {
        writePos = 0
        readPos = 0
        bufferedSamples = 0
    }

    /** §SC6: Full reset for post-EOS seek. Clears buffer AND EOS state. */
    @Synchronized
    fun resetForSeek() {
        writePos = 0
        readPos = 0
        bufferedSamples = 0
        endOfStreamSignalled = false
    }

    /**
     * Close the buffer. Both producer and consumer will see [PcmIngressResult.Closed]
     * on subsequent operations.
     */
    @Synchronized
    fun close() {
        closed = true
        bufferedSamples = 0
        writePos = 0
        readPos = 0
    }
}
