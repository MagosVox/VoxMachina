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

import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.source.PcmIngressResult
import com.voxmachinaaudio.player.engine.ErrorCode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * A [DsdByteReader] backed by a [PcmByteBuffer] ring buffer.
 *
 * Data is stored interleaved in the ring buffer (1 DSD byte per channel per "frame",
 * bytesPerFrame = channelCount). Reads de-interleave back to per-channel-sequential
 * layout expected by DoP and DSD Native assemblers.
 *
 * Decouples I/O-bound DSD byte reading from the pacing thread's USB deadline.
 * Parallel to [BufferedPcmByteSource][com.voxmachinaaudio.player.audio.source.BufferedPcmByteSource]
 * for the integer bypass pipeline.
 *
 * @param channelCount Number of audio channels (typically 2).
 * @param dsdRateHz DSD sample rate in Hz (e.g., 2_822_400 for DSD64).
 * @param dsdRate Typed DSD rate enum, or null if non-standard.
 * @param buffer The backing ring buffer. Shared with the producer thread.
 * @param upstream The upstream [DsdByteReader] this buffer wraps, or null in test
 *   constructions where no upstream is available. When non-null, [isSeekable] delegates
 *   to `upstream.isSeekable` so that a non-seekable upstream (e.g. [HttpDsdByteSource])
 *   is not misrepresented as seekable through this buffering layer.
 *   When null (test default), [isSeekable] returns `true` for backward compatibility.
 * @param producerFailure The producer failure this reader RAISES, or null when it raises none (the default).
 *   When non-null and the producer recorded a failure into it, the next read RAISES it once - as the
 *   stalled-stream error ([ErrorCode.MODULATED_STALL_MARKER]) for the modulated family (every producer
 *   failure), or as the DSD-file read error ([ErrorCode.DSD_FILE_READ_FAILED_MARKER])
 *   for a DSD-FILE reader, which is handed ONLY the producer's non-`Exception` failures (an `Error`) - and [isExhausted] stays false until it has been raised, so the assembler's
 *   exhaustion check cannot swallow it as a clean end of track. A DSD-file producer's `Exception` is NOT
 *   handed over: it still ends the track at the ring's end, as it did before the modulated family existed.
 * @param producerFailureMarker The cause-neutral marker the raised error carries (the humanizer keys on it);
 *   [ErrorCode.MODULATED_STALL_MARKER] unless the pipeline names the DSD-file one.
 */
class BufferedDsdByteReader(
    override val channelCount: Int,
    override val dsdRateHz: Long,
    override val dsdRate: DsdRate?,
    private val buffer: PcmByteBuffer,
    private val upstream: DsdByteReader? = null,
    private val producerFailure: AtomicReference<Throwable?>? = null,
    private val producerFailureMarker: String = ErrorCode.MODULATED_STALL_MARKER,
) : DsdByteReader {

    private val failureRaised = AtomicBoolean(false)

    private fun hasUnraisedFailure(): Boolean = producerFailure?.get() != null && !failureRaised.get()

    /**
     * Raises the recorded producer failure, once, as the family's typed error ([producerFailureMarker]). The
     * text carries only the cause-neutral marker (it reaches the listener through the humanizer); the
     * underlying cause rides the exception's `cause`, for the log, never the message.
     */
    private fun raiseProducerFailure(): Nothing {
        val cause = checkNotNull(producerFailure?.get())
        failureRaised.set(true)
        throw IllegalStateException(
            "$producerFailureMarker: the stream could not continue",
            cause,
        )
    }

    /** Seek delegate — set by the pipeline after construction. Not for external use. */
    @Volatile
    internal var seekFn: ((Long) -> Long)? = null

    // Reusable interleaved read buffer — sized lazily on first readBytes() call.
    // Cannot pre-allocate: chunk size (bytesPerChannel) is set by the assembler,
    // not known at construction. Single-threaded (pacing thread only).
    private var interleavedBuf = ByteArray(0)

    /**
     * Ring state FIRST, recorded failure SECOND. The producer records a failure BEFORE it signals the
     * ring's end ([BufferedDsdByteSourcePipeline]'s catch), so a ring read as drained here has its
     * failure already visible to the check that follows. The reverse order has an interleave in which
     * the failure check runs before the producer records it and the ring check runs after the producer
     * closes the ring: the track would be reported cleanly exhausted and the failure swallowed.
     */
    override val isExhausted: Boolean
        get() {
            val ringDrained = (buffer.isEndOfStream || buffer.isClosed) && buffer.availableFrames == 0
            return ringDrained && !hasUnraisedFailure()
        }

    /** §SC6: Clear buffer EOS for Phase 2 seek re-entry. */
    fun clearBufferEos() { buffer.resetForSeek() }

    /**
     * Delegates to [upstream]'s seekability so a non-seekable upstream
     * (e.g. [HttpDsdByteSource]) is not misrepresented as seekable through this buffer.
     * When [upstream] is null (test construction without an upstream), returns `true`
     * to preserve the historical default for local-file DSD sources.
     */
    override val isSeekable: Boolean get() = upstream?.isSeekable ?: true

    /**
     * Read DSD bytes from the ring buffer and de-interleave to per-channel layout.
     *
     * Ring buffer stores interleaved frames: [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...].
     * Output layout: [ch0 bytes][ch1 bytes]...[chN bytes], each segment [bytesPerChannel] bytes.
     *
     * @return Actual bytes per channel read. 0 on exhaustion or closed.
     */
    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        if (hasUnraisedFailure()) raiseProducerFailure()
        val needed = bytesPerChannel * channelCount
        if (interleavedBuf.size < needed) interleavedBuf = ByteArray(needed)

        val frames = when (val result = buffer.read(interleavedBuf, 0, bytesPerChannel)) {
            is PcmIngressResult.Read -> result.frames
            is PcmIngressResult.EndOfStream -> return 0
            is PcmIngressResult.Closed -> return 0
            else -> return 0
        }
        if (frames == 0) return 0

        // De-interleave: [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...] → [ch0_N_bytes][ch1_N_bytes]
        for (i in 0 until frames) {
            for (ch in 0 until channelCount) {
                output[ch * frames + i] = interleavedBuf[i * channelCount + ch]
            }
        }
        return frames
    }

    /**
     * Read DSD bytes from the ring buffer WITHOUT de-interleaving (The Swift Current).
     *
     * Output layout: [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...] — the exact layout
     * stored in the ring buffer. Eliminates the O(N×C) de-interleave transpose.
     *
     * Used by assemblers that can accept interleaved input (DoP packer, Native
     * with dsdBytesPerSample=1). Assemblers check `source is BufferedDsdByteReader`
     * and call this instead of [readBytes] for the fast path.
     *
     * @return Actual bytes per channel read. 0 on exhaustion or closed.
     */
    fun readBytesInterleaved(output: ByteArray, bytesPerChannel: Int): Int {
        if (hasUnraisedFailure()) raiseProducerFailure()
        val frames = when (val result = buffer.read(output, 0, bytesPerChannel)) {
            is PcmIngressResult.Read -> result.frames
            is PcmIngressResult.EndOfStream -> return 0
            is PcmIngressResult.Closed -> return 0
            else -> return 0
        }
        return frames
    }

    /**
     * Seek to a DSD byte offset. Delegates to the pipeline's synchronous seek,
     * which flushes the ring buffer and seeks the upstream source on the producer thread.
     */
    override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
        return seekFn?.invoke(dsdByteOffsetPerChannel)
            ?: throw IllegalStateException("Seek function not set — pipeline not wired")
    }

    override fun close() {
        buffer.close()
    }
}
