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

// MIRROR: copied from audio/source/PcmByteBuffer.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.source

/**
 * Bounded, frame-aware ring buffer for raw integer PCM bytes.
 *
 * Parallel to [PcmFloatBuffer] for the integer bypass pipeline.
 * Single-producer, single-consumer. All reads and writes are expressed
 * in frames, not arbitrary byte counts. The buffer never permits
 * partial-frame corruption.
 *
 * Concurrency model: one thread writes (producer), one thread reads
 * (consumer). Synchronization uses the object monitor for simplicity.
 *
 * @param bytesPerFrame Bytes per interleaved frame (channelCount * bytesPerSample).
 * @param capacityFrames Maximum number of frames the buffer can hold.
 */
class PcmByteBuffer(
    val bytesPerFrame: Int,
    val capacityFrames: Int,
) {
    init {
        require(bytesPerFrame > 0) { "bytesPerFrame must be > 0" }
        require(capacityFrames > 0) { "capacityFrames must be > 0" }
    }

    private val capacityBytes = capacityFrames * bytesPerFrame
    private val ring = ByteArray(capacityBytes)

    /** Write position in bytes (modular). */
    private var writePos = 0

    /** Read position in bytes (modular). */
    private var readPos = 0

    /** Number of bytes currently buffered. */
    private var bufferedBytes = 0

    @Volatile
    private var endOfStreamSignalled = false

    @Volatile
    private var closed = false

    /**
     * Write up to [frameCount] frames from [data] (starting at byte offset
     * [offsetBytes]) into the buffer.
     *
     * @return [PcmIngressResult.Wrote] with actual frames written,
     *   [PcmIngressResult.BufferFull] if no space at all,
     *   [PcmIngressResult.Closed] if buffer is closed.
     */
    @Synchronized
    fun write(data: ByteArray, offsetBytes: Int, frameCount: Int): PcmIngressResult {
        if (closed) return PcmIngressResult.Closed

        val requestedBytes = frameCount * bytesPerFrame
        require(offsetBytes + requestedBytes <= data.size) {
            "data too small: need ${offsetBytes + requestedBytes}, have ${data.size}"
        }

        val spaceFrames = (capacityBytes - bufferedBytes) / bytesPerFrame
        if (spaceFrames == 0) return PcmIngressResult.BufferFull

        val framesToWrite = minOf(frameCount, spaceFrames)
        val bytesToWrite = framesToWrite * bytesPerFrame

        var src = offsetBytes
        var remaining = bytesToWrite
        while (remaining > 0) {
            val chunk = minOf(remaining, capacityBytes - writePos)
            System.arraycopy(data, src, ring, writePos, chunk)
            writePos = (writePos + chunk) % capacityBytes
            src += chunk
            remaining -= chunk
        }

        bufferedBytes += bytesToWrite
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
     * Read up to [frameCount] frames into [target] (starting at byte offset
     * [offsetBytes]).
     *
     * @return [PcmIngressResult.Read] with actual frames read,
     *   [PcmIngressResult.EndOfStream] if drained and EOS signalled,
     *   [PcmIngressResult.Closed] if buffer is closed.
     */
    @Synchronized
    fun read(target: ByteArray, offsetBytes: Int, frameCount: Int): PcmIngressResult {
        if (closed) return PcmIngressResult.Closed

        val availableFrames = bufferedBytes / bytesPerFrame

        if (availableFrames == 0) {
            return if (endOfStreamSignalled) PcmIngressResult.EndOfStream
            else PcmIngressResult.Read(0)
        }

        val framesToRead = minOf(frameCount, availableFrames)
        val bytesToRead = framesToRead * bytesPerFrame

        var dst = offsetBytes
        var remaining = bytesToRead
        while (remaining > 0) {
            val chunk = minOf(remaining, capacityBytes - readPos)
            System.arraycopy(ring, readPos, target, dst, chunk)
            readPos = (readPos + chunk) % capacityBytes
            dst += chunk
            remaining -= chunk
        }

        bufferedBytes -= bytesToRead
        return PcmIngressResult.Read(framesToRead)
    }

    /** Number of frames currently available for reading. */
    val availableFrames: Int
        @Synchronized get() = bufferedBytes / bytesPerFrame

    /** Number of frames of free space for writing. */
    val remainingSpaceFrames: Int
        @Synchronized get() = (capacityBytes - bufferedBytes) / bytesPerFrame

    /** Whether end-of-stream has been signalled by the producer. */
    val isEndOfStream: Boolean get() = endOfStreamSignalled

    /** Whether the buffer has been closed. */
    val isClosed: Boolean get() = closed

    /**
     * Discard all buffered data. Buffer remains open and alive.
     *
     * Does NOT touch [endOfStreamSignalled] — flush means "discard stale data,"
     * not "stream ended." Law A3: empty-for-now != exhausted.
     */
    @Synchronized
    fun flush() {
        writePos = 0
        readPos = 0
        bufferedBytes = 0
    }

    /**
     * Reset for coordinated seek: flush data AND clear EOS signal.
     *
     * Unlike [flush] (preserves EOS per Law A3), this resets stream state entirely.
     * Only lawful during coordinated seek: producer paused, consumer blocked on
     * seek latch, both sides agree the stream is restarting.
     */
    @Synchronized
    fun resetForSeek() {
        writePos = 0
        readPos = 0
        bufferedBytes = 0
        endOfStreamSignalled = false
    }

    /**
     * Close the buffer. Both producer and consumer will see [PcmIngressResult.Closed]
     * on subsequent operations.
     */
    @Synchronized
    fun close() {
        closed = true
        bufferedBytes = 0
        writePos = 0
        readPos = 0
    }
}
