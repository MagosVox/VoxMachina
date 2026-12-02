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

package com.voxmachinaaudio.player.audio.source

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

    /**
     * Absolute frames ever written / read (monotone; a flush or a reset moves the read count up to the write count,
     * it never rewinds either). The boundary markers below are indices on the write axis.
     */
    private var framesWritten = 0L
    private var framesRead = 0L

    /**
     * Track-boundary markers: ascending absolute write indices at which the
     * stream passes from one track to the next INSIDE this one ring (a same-format gapless join continues the one
     * decimator, so the ring is never swapped). The consumer's read is truncated at the first marker; the swappable
     * above commits its staged continuation when the read reaches it and then consumes it. The shape template is the
     * native sink's marker FIFO. Cleared by [flush], [resetForSeek] and [close]: a marker names bytes that no longer
     * exist once the data is discarded.
     */
    private val boundaryMarkers = java.util.ArrayDeque<Long>()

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
        framesWritten += framesToWrite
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
            else PcmIngressResult.Read(0) // no data yet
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
        framesRead += framesToRead
        return PcmIngressResult.Read(framesToRead)
    }

    /**
     * Read up to [frameCount] frames, truncated at the first pending boundary marker, as ONE step under the monitor.
     * The truncation and the copy cannot be separated by [placeBoundaryMarker] or a further [write], so a read never
     * carries a frame past a marker (a separate "frames until the marker" query followed by [read] could: a marker
     * placed and more frames written between the two left the read position beyond the marker, [consumeBoundary]
     * never matched, and the join never committed).
     *
     * There is deliberately no lock-free fast path: [read] has always taken the monitor, so this adds no
     * acquisition to any session, and an unlocked "no marker pending, then read" shortcut would be unsound (a
     * marker placed after the check is exactly the overrun).
     *
     * Otherwise identical to [read]: non-blocking, partial reads, [PcmIngressResult.Closed] once closed. At a marker
     * (read position == first marker) it returns [PcmIngressResult.Read] with 0 frames and consumes nothing.
     */
    @Synchronized
    fun readUpToBoundary(target: FloatArray, offsetSamples: Int, frameCount: Int): PcmIngressResult {
        val first = boundaryMarkers.peekFirst()
            ?: return read(target, offsetSamples, frameCount)
        val untilMarker = first - framesRead
        if (untilMarker <= 0L) return if (closed) PcmIngressResult.Closed else PcmIngressResult.Read(0)
        val allowed = if (untilMarker < frameCount.toLong()) untilMarker.toInt() else frameCount
        return read(target, offsetSamples, allowed)
    }


    /** Number of frames currently available for reading. */
    val availableFrames: Int
        @Synchronized get() = bufferedSamples / channelCount

    /** Number of frames of free space for writing. */
    val remainingSpaceFrames: Int
        @Synchronized get() = (capacitySamples - bufferedSamples) / channelCount

    /** Absolute frames ever written (the write axis the boundary markers index). */
    val writtenFrames: Long
        @Synchronized get() = framesWritten

    /** Absolute frames ever read or discarded (the read axis; equals [writtenFrames] when nothing is buffered). */
    val readFrames: Long
        @Synchronized get() = framesRead

    /**
     * Producer: record a track boundary at the CURRENT write index (the frames written so far belong to the
     * outgoing track, the next frame to the incoming one). Returns false when the buffer is closed. A marker at an
     * index that already carries one is not recorded twice.
     */
    @Synchronized
    fun placeBoundaryMarker(): Boolean {
        if (closed) return false
        if (boundaryMarkers.peekLast() != framesWritten) boundaryMarkers.addLast(framesWritten)
        return true
    }

    /** Consumer: true when the read position is exactly the first recorded marker (all frames before it were read). */
    val isAtBoundary: Boolean
        @Synchronized get() = boundaryMarkers.peekFirst() == framesRead

    /**
     * Consumer: pass the first marker (the read position must be at it). Returns false, and consumes nothing, when
     * the read position is not at a marker.
     */
    @Synchronized
    fun consumeBoundary(): Boolean {
        if (boundaryMarkers.peekFirst() != framesRead) return false
        boundaryMarkers.pollFirst()
        return true
    }

    /** Markers recorded and not yet consumed. */
    val pendingBoundaryCount: Int
        @Synchronized get() = boundaryMarkers.size

    /** Whether end-of-stream has been signalled by the producer. */
    val isEndOfStream: Boolean get() = endOfStreamSignalled

    /** Whether the buffer has been closed. */
    val isClosed: Boolean get() = closed


    /**
     * Discard all buffered data. Buffer remains open and alive.
     *
     * Does NOT touch [endOfStreamSignalled] — flush means "discard stale data,"
     * not "stream ended." Law A3: empty-for-now ≠ exhausted. (F11)
     * Does NOT touch [closed].
     *
     * Used by seek: producer flushes before re-filling from new position.
     */
    @Synchronized
    fun flush() {
        writePos = 0
        readPos = 0
        bufferedSamples = 0
        discardAccounting()
    }

    /** §SC6: Full reset for post-EOS seek. Clears buffer AND EOS state. */
    @Synchronized
    fun resetForSeek() {
        writePos = 0
        readPos = 0
        bufferedSamples = 0
        endOfStreamSignalled = false
        discardAccounting()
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
        discardAccounting()
    }

    /** The data was discarded: the read axis catches up to the write axis and the markers (which named that data) go. */
    private fun discardAccounting() {
        framesRead = framesWritten
        boundaryMarkers.clear()
    }
}
