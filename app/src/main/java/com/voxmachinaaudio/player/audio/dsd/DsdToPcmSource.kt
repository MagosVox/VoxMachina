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

import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource

/**
 * DSD→PCM source: reads raw DSD from a container stream and produces
 * interleaved float32 PCM via the sovereign decimator.
 *
 * Container-agnostic: accepts [DsdStreamInfo] which both [DsfContainerParser]
 * and [DffContainerParser] produce via `toStreamInfo()`.
 *
 * Wraps [DsdDecimatorBridge] as a [PcmFloatSource] compatible with the
 * existing [BufferedSourcePipeline]. Under WIDE policy, DSD files enter
 * the float32 pipeline as standard PCM — the engine doesn't know the
 * source was DSD.
 *
 * Block de-interleaving: reads [readChunkBytesPerChannel] bytes per channel in sequence,
 * feeds the decimator which expects de-interleaved per-channel data. The planar stride of
 * each read is the byte count the reader RETURNED ([DsdByteReader.readBytes]).
 *
 * STREAM SHAPE. The decimator's filter has a leading delay and holds a tail:
 *  - TRIM. The first [DsdDecimator.leadingTrimFrames] output frames are discarded, across however many refills
 *    they span; the counter is re-armed at construction and in [seekTo], and SURVIVES into the flush output
 *    (a track shorter than the trim delivers exactly its own frames).
 *  - ROOM. Every [DsdDecimator.process] call is given exactly [DsdDecimator.framesFor] of its byte count; the
 *    PCM buffer is sized for the largest such call plus one frame of slack (a carry is below bytesPerFrame, which
 *    divides the 4096-byte chunk, so the slack is never used; it guards a request that does not divide).
 *  - EOF. End of stream is a ZERO-BYTE read from the reader, never a refill that produced zero frames.
 *  - FLUSH. At EOF the tail is drained INSIDE [readInterleaved] (the seed-padded, multi-call flush, as
 *    [com.voxmachinaaudio.player.audio.transform.NativeResamplingPcmSource] drains the Furnace);
 *    [isExhausted] is set only after the flush returns 0.
 *  - NEVER 0 UNLESS EXHAUSTED, EXCEPT HOLD. [readInterleaved] never returns 0 frames unless the source is exhausted
 *    (the pacing loop and the heretical sessions end on any zero read) - with TWO windows, both hosted ONLY by the
 *    engine producer: a HOLD, which exists only when the constructor was told the host permits it ([holdPermitted]),
 *    and the PENDING BOUNDARY, the window between a crossing's read reaching N_A and [takeBoundary] (every read answers 0
 *    until the producer takes it, which it does right after the write of that read; [isExhausted] is false throughout,
 *    except when the incoming bytes failed and the stream ENDS at the boundary ([endAtBoundary]): that same read then
 *    also sets [isExhausted], and the zero reads are the end of the stream). Only the engine
 *    [BufferedDsdPcmPipeline] producer permits it; the heretical twin and the loudness lane never do, so for them the
 *    rule is exactly "0 means exhausted". A HOLD is entered at the zero-byte read (end of the current track's bytes)
 *    when a continuation is possible: the source neither flushes nor exhausts, it returns 0 with [isExhausted] false
 *    and [isHolding] true, and stays there (every read answers 0) until the producer ends it by [crossHold] (a
 *    staged same-format continuation: the bytes keep coming from the reader beneath, the decimator is NOT reset,
 *    flushed or trim re-armed) or by [endHold] (flush and end of stream). A seek ends a HOLD.
 *  - THE CROSSING RECORD. [crossHold] records N_A = [deliveredFrames] + [DsdDecimator.leadingTrimFrames], on the
 *    trimmed axis: the filter's last `leadingTrimFrames` frames of the outgoing track are still owed (they need the
 *    incoming bytes as look-ahead), and N_A is the frame count of the outgoing track. Reads are truncated at N_A (a
 *    straddling refill's remainder belongs to the incoming track); the read that reaches it leaves the boundary
 *    pending for [takeBoundary], which the producer calls right after writing those frames to place the ring marker.
 *    If the incoming bytes fail before N_A is delivered the stream ENDS at N_A (the outgoing track is never
 *    truncated): the tail is flushed up to N_A and the source is exhausted there.
 *
 * PRECONDITION. The decimator source is fed only by readers that return 0 SOLELY at end of stream (file, HTTP, DST,
 * WavPack). A buffering reader may return 0 while starved with [DsdByteReader.isExhausted] false; this source reads
 * any 0 as EOF and flushes (or HOLDs), so it must never be handed one.
 *
 * The decimator is injected through an internal factory so a plain JVM test drives this state machine with a fake
 * [DsdDecimator]; production always takes the default, [DsdDecimatorBridge], built from the (DSD rate, output
 * rate, channels) triple. There is NO default output rate: every caller names the rate it decimates to.
 *
 * Charter Law C1: transforms are source-side.
 */
class DsdToPcmSource internal constructor(
    private val dsdSource: DsdByteReader,
    private val bitOrder: DsdBitOrder = DsdBitOrder.MSB_FIRST,
    private val targetOutputRateHz: Int,
    /**
     * Whether the host permits a HOLD at the end of the current track's bytes (see the class KDoc). Only the engine
     * producer does. Declared BEFORE [decimatorFactory] so the factory stays the last parameter (trailing-lambda callers).
     */
    internal val holdPermitted: Boolean = false,
    decimatorFactory: (dsdRateHz: Int, outputRateHz: Int, channels: Int) -> DsdDecimator = ::bridgeDecimator,
) : SeekablePcmSource {

    // From here to the last allocation, a throw would orphan the byte source the caller handed over: every
    // construction step that can fail closes it (and the decimator, once it exists) before rethrowing.
    private inline fun <T> closingSourceOnFailure(build: () -> T): T = try {
        build()
    } catch (t: Throwable) {
        try { dsdSource.close() } catch (_: Throwable) { /* the original failure is the one reported */ }
        throw t
    }

    // The same, once the native decimator exists: an allocation after it (an OutOfMemoryError on a buffer) must free the handle too.
    private inline fun <T> closingAllOnFailure(build: () -> T): T = try {
        build()
    } catch (t: Throwable) {
        try { decimator.close() } catch (_: Throwable) { /* the original failure is the one reported */ }
        try { dsdSource.close() } catch (_: Throwable) { /* ditto */ }
        throw t
    }

    private val dsdRate = closingSourceOnFailure {
        dsdSource.dsdRate
            ?: throw IllegalArgumentException("Unrecognized DSD rate: ${dsdSource.dsdRateHz} Hz")
    }

    /** Whether input bytes need bit-reversal to match the decimator's MSB-first LUT. */
    private val needsBitReversal = bitOrder == DsdBitOrder.LSB_FIRST

    private val decimationRatio = closingSourceOnFailure { (dsdSource.dsdRateHz / targetOutputRateHz).toInt() }

    override val sampleRateHz: Int = targetOutputRateHz
    override val channelCount: Int = dsdSource.channelCount
    override val sourceBitDepth: Int = 32  // Decimator outputs float32 PCM

    private val decimator: DsdDecimator = closingSourceOnFailure {
        decimatorFactory(dsdSource.dsdRateHz.toInt(), targetOutputRateHz, channelCount)
    }

    /** Shared bit reversal LUT — single source of truth in [DsdBitUtils]. */
    companion object {
        private val BIT_REVERSE = DsdBitUtils.BIT_REVERSE
        private const val TAG = "DsdToPcmSource"

        /**
         * Read chunk size per channel, in DSD bytes. 4096 for DSF (matches block size), 4096 for DFF (sensible
         * default). Internal so the host-side DSD_REFILL_BYTES parity test can tie the harness chunk to it.
         */
        internal const val readChunkBytesPerChannel = 4096
    }

    // De-interleaved read buffer: [ch0_bytes][ch1_bytes]...
    private val dsdBlockBuffer = closingAllOnFailure { ByteArray(readChunkBytesPerChannel * channelCount) }

    // The largest room one refill can be given: framesFor of a full chunk, plus one frame of slack (never used while
    // bytesPerFrame divides the chunk; it guards a request that does not divide). The flush drains into the same buffer.
    private val pcmBufferFrames: Int = closingAllOnFailure {
        decimator.framesFor(readChunkBytesPerChannel * channelCount) + 1
    }
    private val pcmBuffer = closingAllOnFailure { FloatArray(pcmBufferFrames * channelCount) }

    private var pcmBufferPos = 0   // frames
    private var pcmBufferLen = 0   // frames
    private var totalDsdBytesRead = 0L
    private var _isExhausted = false

    /** Leading output frames still to discard (re-armed at construction and in [seekTo]; survives into the flush). */
    private var trimRemaining = decimator.leadingTrimFrames

    /** True from the zero-byte read until the flush answers 0. */
    private var flushing = false

    /** Frames handed out by [readInterleaved] since construction or the last [seekTo] (post-trim). Producer-thread state. */
    private var delivered = 0L

    /** [delivered], readable from other threads (the host's "has this track played past the join floor" probe). */
    @Volatile private var deliveredSnapshot = 0L

    /** True from the zero-byte read of a [holdPermitted] source until [crossHold] or [endHold] (or a seek). */
    @Volatile private var holding = false

    /** N_A on the [delivered] axis once a hold was crossed and its boundary not yet taken; -1 when none. */
    private var boundaryAtFrames = -1L

    /** True when a read has delivered exactly up to [boundaryAtFrames] and [takeBoundary] has not yet taken it. */
    private var boundaryReached = false

    /** The incoming bytes failed after the crossing: the stream ends at the boundary (see the class KDoc). */
    private var endAtBoundary = false

    override val isExhausted: Boolean get() = _isExhausted

    /** Frames delivered since construction or the last seek (post-trim); the crossing's reference count. */
    val deliveredFrames: Long get() = deliveredSnapshot

    /** True while this source HOLDs: it answers 0 with [isExhausted] false, awaiting [crossHold] or [endHold]. */
    val isHolding: Boolean get() = holding

    /**
     * The delivered count past which this track can join: its leading trim plus one refill of frames. The trim must be
     * fully spent so that N_A = delivered + trim is exact (a track that ends inside its own trim cannot cross), and one
     * refill more so the track is not a stub the crossing could straddle. (This floor replaces
     * the contract's "K plus one chunk".)
     */
    val joinFloorFrames: Long get() = decimator.leadingTrimFrames.toLong() + pcmBufferFrames.toLong()

    /** A HOLD can be crossed when the leading trim has been paid: a track shorter than the trim cannot join. */
    fun holdCanCross(): Boolean = holding && trimRemaining <= 0

    /**
     * Cross the HOLD: the bytes now come from the continuation the reader beneath was switched to. No reset, no flush,
     * no trim re-arm. Records N_A = [deliveredFrames] + the decimator's leading trim (see the class KDoc).
     */
    fun crossHold() {
        check(holdCanCross()) { "crossHold without a crossable hold (holding=$holding, trimRemaining=$trimRemaining)" }
        holding = false
        boundaryAtFrames = delivered + decimator.leadingTrimFrames
        boundaryReached = boundaryAtFrames == delivered
    }

    /** End the HOLD without a continuation: the tail is flushed and the source exhausts (end of stream). */
    fun endHold() {
        check(holding) { "endHold without a hold" }
        holding = false
        flushing = true
    }

    /**
     * True exactly once after a read delivered up to the crossing's N_A: the frames just written are the outgoing
     * track's last, and the ring marker belongs right after them. Clears the record.
     */
    fun takeBoundary(): Boolean {
        if (!boundaryReached) return false
        boundaryReached = false
        boundaryAtFrames = -1L
        return true
    }

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (_isExhausted) return 0
        // HOLD: the PCM buffer is empty (a refill happens only after it drained), nothing to hand out.
        if (holding) return 0
        // The boundary is delivered and not yet taken: the producer takes it before reading on.
        if (boundaryReached) return 0

        // A crossed stream is truncated at N_A; the remainder of a straddling refill stays buffered for the next track.
        val request = if (boundaryAtFrames < 0L) requestedFrames
            else minOf(requestedFrames.toLong(), boundaryAtFrames - delivered).toInt()

        var framesWritten = 0
        while (framesWritten < request) {
            // Drain PCM buffer first
            if (pcmBufferPos < pcmBufferLen) {
                val available = pcmBufferLen - pcmBufferPos
                // pcmBufferLen and pcmBufferPos are both frame-indexed.
                // available IS frames — do NOT divide by channelCount (C1 audit fix).
                val framesToCopy = minOf(available, request - framesWritten)
                val samplesToCopy = framesToCopy * channelCount
                System.arraycopy(pcmBuffer, pcmBufferPos * channelCount,
                    target, framesWritten * channelCount, samplesToCopy)
                // Fix: pcmBufferPos tracks frames, not samples
                pcmBufferPos += framesToCopy
                framesWritten += framesToCopy
                continue
            }

            if (flushing) {
                // The tail: one flush call per pass; 0 means the decimator owes nothing more.
                if (!flushTail()) {
                    _isExhausted = true
                    break
                }
                continue
            }

            // Refill: read one set of DSD blocks and decimate. A refill may deliver no frame (the trim
            // swallows it, or the bytes did not complete a frame): that is not the end of the stream.
            when (readAndDecimate()) {
                Refill.DATA -> Unit
                Refill.EOF -> flushing = true
                Refill.HOLD -> {
                    holding = true
                    break
                }
            }
        }

        delivered += framesWritten
        deliveredSnapshot = delivered
        if (boundaryAtFrames >= 0L && delivered == boundaryAtFrames) {
            boundaryReached = true
            if (endAtBoundary) _isExhausted = true
        }
        return framesWritten
    }

    /** What one refill found: bytes decimated, the end of the track's bytes to flush, or the end of the bytes to HOLD at. */
    private enum class Refill { DATA, EOF, HOLD }

    /**
     * Read de-interleaved DSD bytes and decimate to PCM.
     * Uses [DsdByteSource] for interleave-agnostic reading (H2 audit fix).
     * EOF is a ZERO-BYTE read and nothing else; a [holdPermitted] source answers it with HOLD instead (and not while
     * the leading trim is still owed - a track that ends inside its own trim has nothing to join, it flushes - nor
     * while a crossing's boundary is still pending, when the incoming track ending means the stream ends there).
     * A read failure after a crossing and before its boundary ends the stream at the boundary (EOF, [endAtBoundary]).
     */
    private fun readAndDecimate(): Refill {
        val bytesPerChannel = try {
            dsdSource.readBytes(dsdBlockBuffer, readChunkBytesPerChannel)
        } catch (e: Exception) {
            // Only the incoming track's bytes can fail inside this window (the outgoing track's were all read).
            if (boundaryAtFrames < 0L) throw e
            // The outgoing track is never truncated: the stream ends at the boundary. The failure is the incoming
            // track's, and it is logged here - the one place that sees it - so that it never ends in silence unseen.
            VoxLog.e(TAG, "the incoming track's bytes failed after the join crossing; the stream ends at the boundary " +
                "(frame $boundaryAtFrames, delivered $delivered)", e)
            endAtBoundary = true
            return Refill.EOF
        }
        if (bytesPerChannel <= 0) return if (holdPermitted && trimRemaining <= 0 && boundaryAtFrames < 0L) Refill.HOLD else Refill.EOF
        totalDsdBytesRead += bytesPerChannel.toLong() * channelCount

        // The native decimator's FIR LUT assumes MSB-first bit order.
        // DSF sources provide LSB-first bytes — reverse bits before decimation.
        // DFF sources are already MSB-first — no reversal needed.
        // Without this, the decimator convolves coefficients against time-reversed
        // 8-sample groups, producing subtle phase/amplitude distortion.
        if (needsBitReversal) {
            val totalBytes = bytesPerChannel * channelCount
            for (i in 0 until totalBytes) {
                dsdBlockBuffer[i] = BIT_REVERSE[dsdBlockBuffer[i].toInt() and 0xFF]
            }
        }

        // Feed de-interleaved data to decimator, with exactly the room its byte count needs.
        val dsdBytes = bytesPerChannel * channelCount
        val room = decimator.framesFor(dsdBytes)
        check(room <= pcmBufferFrames) { "decimator room $room frames exceeds the PCM buffer ($pcmBufferFrames)" }
        pcmBufferLen = decimator.process(dsdBlockBuffer, dsdBytes, pcmBuffer, room)
        pcmBufferPos = 0
        discardLeadingTrim()

        return Refill.DATA
    }

    /**
     * One flush call into the PCM buffer. Returns false when the flush is done (it answered 0). The trim counter
     * still owed (a track shorter than the trim) is discarded from the flush output exactly as from process output.
     */
    private fun flushTail(): Boolean {
        val flushed = decimator.flush(pcmBuffer, pcmBufferFrames)
        if (flushed <= 0) return false
        pcmBufferLen = flushed
        pcmBufferPos = 0
        discardLeadingTrim()
        return true
    }

    /** Discards from the front of the freshly produced frames while the leading trim is still owed. */
    private fun discardLeadingTrim() {
        if (trimRemaining <= 0) return
        val drop = minOf(trimRemaining, pcmBufferLen)
        pcmBufferPos = drop
        trimRemaining -= drop
    }

    /**
     * Seek to a PCM frame position. Returns the actual aligned frame.
     *
     * Computes the DSD byte offset from the PCM frame, forwards to
     * [DsdByteSource.seekTo] (which may snap to a DSF block boundary),
     * resets the internal PCM buffer, the decimator (its filter state, carry and flush state), the leading
     * trim counter, the flushing flag and exhaustion.
     */
    override fun seekTo(framePosition: Long) {
        val dsdByteOffset = framePosition * decimationRatio / 8
        val alignedDsdBytes = dsdSource.seekTo(dsdByteOffset)
        // Derive actual PCM frame from aligned DSD byte offset
        actualSeekFrame = alignedDsdBytes * 8 / decimationRatio
        pcmBufferPos = 0
        pcmBufferLen = 0
        totalDsdBytesRead = alignedDsdBytes * channelCount
        _isExhausted = false
        flushing = false
        holding = false
        boundaryAtFrames = -1L
        boundaryReached = false
        endAtBoundary = false
        delivered = 0L
        deliveredSnapshot = 0L
        decimator.reset()
        trimRemaining = decimator.leadingTrimFrames
    }

    /**
     * After a seek, the actual aligned PCM frame position.
     * Used by the engine callback to report the aligned position.
     */
    var actualSeekFrame: Long = 0L
        private set

    /**
     * Closes the byte source only. It is what unblocks a read stuck in I/O, and the byte source's close is safe across
     * threads, so a host that has abandoned a stalled read may issue it at once.
     */
    internal fun closeByteSource() {
        dsdSource.close()
    }

    /**
     * Closes the native decimator only. NEVER while a read on this source is in flight: the decimator is closed only by
     * the thread that last used it. [close] orders this before [closeByteSource], as it always did.
     */
    internal fun closeDecimator() {
        decimator.close()
    }

    override fun close() {
        try {
            closeDecimator()
        } finally {
            closeByteSource()
        }
    }
}

/** The production decimator of [DsdToPcmSource]: the native bridge, built from the rate pair and channels. */
internal fun bridgeDecimator(dsdRateHz: Int, outputRateHz: Int, channels: Int): DsdDecimator =
    DsdDecimatorBridge(dsdRateHz, outputRateHz, channels)
