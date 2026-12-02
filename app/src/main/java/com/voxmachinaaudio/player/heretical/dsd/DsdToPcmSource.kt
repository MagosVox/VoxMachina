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

// MIRROR: copied from audio/dsd/DsdToPcmSource.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: imports heretical.dsd types and heretical.source.SeekablePcmSource.
package com.voxmachinaaudio.player.heretical.dsd

import com.voxmachinaaudio.player.heretical.source.SeekablePcmSource

/**
 * DSD→PCM source: reads raw DSD from a container stream and produces
 * interleaved float32 PCM via the sovereign decimator.
 *
 * Container-agnostic: accepts [DsdStreamInfo] which both DSF and DFF parsers
 * produce via their respective `toStreamInfo()` extensions.
 *
 * Wraps [DsdDecimatorBridge] as a [SeekablePcmSource] compatible with the
 * heretical buffered pipeline. Under WIDE policy, DSD files enter the float32
 * pipeline as standard PCM — the session doesn't know the source was DSD.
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
 *    [com.voxmachinaaudio.player.heretical.transform.NativeResamplingPcmSource] drains the Furnace);
 *    [isExhausted] is set only after the flush returns 0, and [readInterleaved] never returns 0 frames unless the
 *    source is exhausted (the pacing loop and the heretical sessions end on any zero read).
 *
 * PRECONDITION. The decimator source is fed only by readers that return 0 SOLELY at end of stream (file, HTTP, DST,
 * WavPack). A buffering reader may return 0 while starved with [DsdByteReader.isExhausted] false; this source reads
 * any 0 as EOF and flushes, so it must never be handed one.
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

    override val isExhausted: Boolean get() = _isExhausted

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (_isExhausted) return 0

        var framesWritten = 0
        while (framesWritten < requestedFrames) {
            // Drain PCM buffer first
            if (pcmBufferPos < pcmBufferLen) {
                val available = pcmBufferLen - pcmBufferPos
                // pcmBufferLen and pcmBufferPos are both frame-indexed.
                // available IS frames — do NOT divide by channelCount.
                val framesToCopy = minOf(available, requestedFrames - framesWritten)
                val samplesToCopy = framesToCopy * channelCount
                System.arraycopy(pcmBuffer, pcmBufferPos * channelCount,
                    target, framesWritten * channelCount, samplesToCopy)
                // pcmBufferPos tracks frames, not samples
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
            if (!readAndDecimate()) flushing = true
        }

        return framesWritten
    }

    /**
     * Read de-interleaved DSD bytes and decimate to PCM.
     * Uses [DsdByteSource] for interleave-agnostic reading (H2 audit fix).
     * Returns false on EOF, which is a ZERO-BYTE read and nothing else.
     */
    private fun readAndDecimate(): Boolean {
        val bytesPerChannel = dsdSource.readBytes(dsdBlockBuffer, readChunkBytesPerChannel)
        if (bytesPerChannel <= 0) return false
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

        return true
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
        decimator.reset()
        trimRemaining = decimator.leadingTrimFrames
    }

    /**
     * After a seek, the actual aligned PCM frame position.
     * Used by the engine callback to report the aligned position.
     */
    var actualSeekFrame: Long = 0L
        private set

    override fun close() {
        try {
            decimator.close()
        } finally {
            dsdSource.close()
        }
    }
}

/** The production decimator of [DsdToPcmSource]: the native bridge, built from the rate pair and channels. */
private fun bridgeDecimator(dsdRateHz: Int, outputRateHz: Int, channels: Int): DsdDecimator =
    DsdDecimatorBridge(dsdRateHz, outputRateHz, channels)
