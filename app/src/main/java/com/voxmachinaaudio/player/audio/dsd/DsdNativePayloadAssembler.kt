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

import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.engine.session.AssembleResult
import com.voxmachinaaudio.player.engine.session.PayloadAssembler

/**
 * DSD Native payload assembler for the unified pacing loop.
 *
 * Reads raw DSD bytes from [DsdByteSource] and copies them directly into
 * the URB buffer. No packing, no framing, no float conversion — raw 1-bit
 * PDM bitstream delivered to the DAC's DSD-capable alternate setting.
 *
 * Pacing: DSD Native rides the same 8000 packets/sec USB isochronous clock
 * as PCM. The "frame" concept maps to DSD byte groups:
 *   DSD64 stereo: ceiling(705600/8000) = 89 bytes/packet
 *   DSD rates are 44.1kHz family — don't divide evenly into 8000.
 *   Each "frame" in pacing terms = channelCount DSD bytes
 *
 * The unified pacing loop's drift/sleep/snapshot logic applies unchanged.
 * Only the payload assembly differs — raw byte copy instead of float→pack.
 *
 * Charter Law I.3: no transform, session consumes raw DSD.
 */
class DsdNativePayloadAssembler(
    private val dsdSource: DsdByteReader,
    private val channelCount: Int,
    private val bytesPerFrame: Int,
    private val dsdBytesPerSample: Int = 1,
    private val reverseBits: Boolean = false,
    /** Ledger: ring buffer for source-to-transport checkpoint correlation. */
    val ledger: IntegrityLedger = IntegrityLedger(16),
    /**
     * Carry the sub-subslot remainder of every read across calls (
     * the modulated family only). A ring read returns `min(available, requested)` bytes per channel,
     * which is routinely NOT a multiple of [dsdBytesPerSample] for a modulator (the end-of-track tail is
     * `(N + flush) x ratio / 8 - trim`, and a short write follows a decoder zero-read); without the
     * carry the 1..[dsdBytesPerSample]-1 bytes per channel past the last whole subslot of each such read
     * are DROPPED, a silent discontinuity in the stream. With it, the remainder leads the next read, so
     * no byte is lost; at the end of the stream a final partial subslot is completed with the DSD idle
     * byte (the same pattern [assembleSilence] writes), at most [dsdBytesPerSample] - 1 bytes per
     * channel, so the last real byte still reaches the wire. DSD FILE readers keep `false`: their
     * behaviour is byte-identical to before.
     */
    private val carryUnalignedTail: Boolean = false,
) : PayloadAssembler {

    /** Shared bit reversal LUT — single source of truth in [DsdBitUtils]. */
    private companion object {
        val BIT_REVERSE = DsdBitUtils.BIT_REVERSE
    }

    // Read buffer sized for one chunk of de-interleaved DSD bytes
    private var readBuffer = ByteArray(0)

    // The carried remainder (carryUnalignedTail only): [carryLen] bytes per channel, channel-planar
    // (channel c's bytes at c * carryStride), always fewer than dsdBytesPerSample. Two buffers swap so a
    // read can consume the old carry while building the new one.
    private val carryStride = (dsdBytesPerSample - 1).coerceAtLeast(1)
    private var carryBuf = ByteArray(channelCount * carryStride)
    private var nextCarryBuf = ByteArray(channelCount * carryStride)
    private var carryLen = 0

    /** Sealed Witness: running CRC32 of container output bytes (pre-reversal). */
    val sourceCrc = java.util.zip.CRC32()
    var sourceBytesHashed = 0L

    /** Sealed Witness: reconciled CRC32 of transport-ready bytes (post-assembly).
     *  Allocated when ANY transform separates source layout from transport layout:
     *  bit reversal (DSF), channel transpose (dsdBytesPerSample > 1), or both.
     *  Null only for DFF with dsdBytesPerSample==1 (source layout == transport layout).
     *  Computed from packedBuf after the assembly loop — hashes the exact bytes
     *  that enter the reservoir and are verified by the native transport checkpoint. */
    val reconciledCrc: java.util.zip.CRC32? =
        if (reverseBits || dsdBytesPerSample > 1) java.util.zip.CRC32() else null

    /** Always false — reconciled CRC now covers all DSD formats that require transforms.
     *  Retained as a structural guard; no known format triggers UNVERIFIABLE. */
    val isUnverifiableDsf: Boolean = reverseBits && reconciledCrc == null

    /**
     * The stream is exhausted when the source is drained AND no carried remainder is left to flush
     * ([carryUnalignedTail]; [carryLen] is always 0 for a file reader). The session's exit check reads
     * this before it calls [assembleChunk] again: with a 1..[dsdBytesPerSample]-1 byte carry still held
     * after the last ring read, a bare check of the source's own exhaustion would end the loop before [flushCarry] ran
     * and drop the padded tail. Held, the carry keeps the loop alive for exactly one more
     * [assembleChunk], which emits it.
     */
    override val isExhausted: Boolean get() = dsdSource.isExhausted && carryLen == 0

    // Latch-synchronous seek: producer already called buffer.resetForSeek() before
    // counting down the seek latch, so EOS is guaranteed cleared on return.
    // Pacing-side reset would race with fresh post-seek data — intentional no-op.
    override fun clearExhaustion() {}

    /** Sealed Witness Phase II: reset source + reconciled CRCs on seek.
     *  Called by pacing thread after a single native FlushReservoir CRC reset
     *  (seek path). Ledger generation bumps by +1 in lockstep with native.
     *  Post-seek evidence covers the new playback segment only.
     *  For T14 double-flush paths, use [resetIntegrityCrcsToGeneration]. */
    fun resetIntegrityCrcs() {
        sourceCrc.reset()
        sourceBytesHashed = 0L
        reconciledCrc?.reset()
        ledger.clear()
    }

    /** Sealed Witness Phase II: reset CRCs + ledger, slaving ledger generation
     *  to the authoritative native checkpoint generation [target]. Use after
     *  any native FlushReservoir sequence whose increment count is not
     *  guaranteed to be exactly one (e.g., T14 double-flush). */
    fun resetIntegrityCrcsToGeneration(target: Int) {
        sourceCrc.reset()
        sourceBytesHashed = 0L
        reconciledCrc?.reset()
        ledger.resetToGeneration(target)
    }

    /**
     * Seek to a native DSD frame position. Returns the actual aligned frame.
     *
     * Each frame packs [dsdBytesPerSample] DSD bytes per channel.
     * The actual position may snap to a DSF block boundary.
     */
    override fun seekTo(frame: Long): Long {
        // A seek discards the bytes held back from the pre-seek position (carryUnalignedTail).
        carryLen = 0
        val dsdByteOffset = frame * dsdBytesPerSample
        val alignedDsdBytes = dsdSource.seekTo(dsdByteOffset)
        return alignedDsdBytes / dsdBytesPerSample
    }

    override fun assembleChunk(chunkFrames: Int, packedBuf: ByteArray): AssembleResult {
        if (carryUnalignedTail) return assembleChunkCarrying(chunkFrames, packedBuf)
        if (dsdSource.isExhausted) return AssembleResult.Exhausted

        val bytesPerChannel = chunkFrames * dsdBytesPerSample
        val totalBytes = bytesPerChannel * channelCount
        if (readBuffer.size < totalBytes) readBuffer = ByteArray(totalBytes)

        // The Swift Current: interleaved fast path for dsdBytesPerSample == 1.
        // Interleaved ring buffer layout IS the USB wire format. System.arraycopy
        // (MSB-first) or single-pass bit-reversal (LSB-first). No transpose.
        // Wider subslots (dsdBytesPerSample > 1): per-channel fallback.
        val useInterleaved = dsdSource is BufferedDsdByteReader && dsdBytesPerSample == 1

        val actualBytesPerCh: Int
        if (useInterleaved) {
            actualBytesPerCh = (dsdSource as BufferedDsdByteReader)
                .readBytesInterleaved(readBuffer, bytesPerChannel)
        } else {
            actualBytesPerCh = dsdSource.readBytes(readBuffer, bytesPerChannel)
        }
        if (actualBytesPerCh == 0) {
            return if (dsdSource.isExhausted) AssembleResult.Exhausted
            else AssembleResult.Starved
        }

        // Sealed Witness: hash source bytes (pre-reversal).
        val sourceBytes = actualBytesPerCh * channelCount
        sourceCrc.update(readBuffer, 0, sourceBytes)
        sourceBytesHashed += sourceBytes

        val framesProduced = actualBytesPerCh / dsdBytesPerSample

        if (useInterleaved) {
            val wireBytes = framesProduced * channelCount
            if (reverseBits) {
                // LSB-first (DSF): single-pass bit-reversal, no transpose.
                for (i in 0 until wireBytes) {
                    packedBuf[i] = BIT_REVERSE[readBuffer[i].toInt() and 0xFF]
                }
            } else {
                // MSB-first (DFF): straight copy — maximum optimization.
                System.arraycopy(readBuffer, 0, packedBuf, 0, wireBytes)
            }
        } else {
            // Per-channel fallback for dsdBytesPerSample > 1 or non-buffered readers.
            var outPos = 0
            for (f in 0 until framesProduced) {
                for (ch in 0 until channelCount) {
                    for (b in 0 until dsdBytesPerSample) {
                        var byte = readBuffer[ch * actualBytesPerCh + f * dsdBytesPerSample + b]
                        if (reverseBits) byte = BIT_REVERSE[byte.toInt() and 0xFF]
                        packedBuf[outPos++] = byte
                    }
                }
            }
        }

        // Sealed Witness: reconciled CRC from transport-ready bytes (post-assembly).
        // packedBuf now contains the exact bytes that enter the reservoir —
        // transposed (if dsdBytesPerSample > 1) and bit-reversed (if DSF).
        // Hashing packedBuf gives the CRC the native transport checkpoint will
        // produce at the same byte position. Bijective transforms only.
        val expectedBytes = framesProduced * bytesPerFrame
        if (reconciledCrc != null) {
            reconciledCrc.update(packedBuf, 0, expectedBytes)
        }

        // Ledger: append after both source and reconciled CRC updates.
        // Per-chunk delta is identical: sourceCrc advances by sourceBytes,
        // reconciledCrc advances by expectedBytes, and sourceBytes == expectedBytes
        // (algebraic identity: both equal actualBytesPerCh * channelCount).
        // Cumulative sourceBytesHashed is the ledger key for checkpoint correlation.
        ledger.append(sourceBytesHashed, sourceCrc.value, reconciledCrc?.value)

        val output = if (expectedBytes == packedBuf.size) packedBuf
            else packedBuf.copyOf(expectedBytes)

        return AssembleResult.Produced(
            PackedAudioBuffer(output, framesProduced, 0L),
            framesProduced,
        )
    }

    /**
     * The carrying variant of [assembleChunk] ([carryUnalignedTail]): the per-channel path, with the
     * previous read's remainder placed first on every channel. A read that does not complete one whole
     * subslot of the combined run produces nothing (and extends the carry); the stream's end flushes a
     * final partial subslot padded with the DSD idle byte.
     */
    private fun assembleChunkCarrying(chunkFrames: Int, packedBuf: ByteArray): AssembleResult {
        if (dsdSource.isExhausted) return flushCarry(packedBuf)

        val bytesPerChannel = chunkFrames * dsdBytesPerSample
        val totalBytes = bytesPerChannel * channelCount
        if (readBuffer.size < totalBytes) readBuffer = ByteArray(totalBytes)

        // Ask for what completes the chunk after the carry, so one call never exceeds packedBuf.
        val actualBytesPerCh = dsdSource.readBytes(readBuffer, bytesPerChannel - carryLen)
        if (actualBytesPerCh == 0) {
            return if (dsdSource.isExhausted) flushCarry(packedBuf) else AssembleResult.Starved
        }

        val sourceBytes = actualBytesPerCh * channelCount
        sourceCrc.update(readBuffer, 0, sourceBytes)
        sourceBytesHashed += sourceBytes

        val combinedPerCh = carryLen + actualBytesPerCh
        val framesProduced = combinedPerCh / dsdBytesPerSample
        val newCarryLen = combinedPerCh - framesProduced * dsdBytesPerSample

        // The combined per-channel run is [carry][read]; byte i of channel ch:
        fun combined(ch: Int, i: Int): Byte =
            if (i < carryLen) carryBuf[ch * carryStride + i] else readBuffer[ch * actualBytesPerCh + (i - carryLen)]

        var outPos = 0
        for (f in 0 until framesProduced) {
            for (ch in 0 until channelCount) {
                for (b in 0 until dsdBytesPerSample) {
                    var byte = combined(ch, f * dsdBytesPerSample + b)
                    if (reverseBits) byte = BIT_REVERSE[byte.toInt() and 0xFF]
                    packedBuf[outPos++] = byte
                }
            }
        }
        for (ch in 0 until channelCount) {
            for (k in 0 until newCarryLen) {
                nextCarryBuf[ch * carryStride + k] = combined(ch, framesProduced * dsdBytesPerSample + k)
            }
        }
        val swap = carryBuf
        carryBuf = nextCarryBuf
        nextCarryBuf = swap
        carryLen = newCarryLen

        if (framesProduced == 0) {
            // Fewer bytes than one subslot so far: nothing to emit yet; the bytes are held, not lost.
            return if (dsdSource.isExhausted) flushCarry(packedBuf) else AssembleResult.Starved
        }
        return produced(framesProduced, packedBuf)
    }

    /**
     * End of stream with a carried remainder: one final frame, the carried bytes completed with the DSD
     * idle byte (MSB-first 0x69, bit-reversed for LSB-first). With nothing carried the stream is simply
     * exhausted.
     */
    private fun flushCarry(packedBuf: ByteArray): AssembleResult {
        if (carryLen == 0) return AssembleResult.Exhausted
        val idle: Byte = if (reverseBits) BIT_REVERSE[0x69] else 0x69
        var outPos = 0
        for (ch in 0 until channelCount) {
            for (b in 0 until dsdBytesPerSample) {
                var byte = if (b < carryLen) carryBuf[ch * carryStride + b] else idle
                if (reverseBits && b < carryLen) byte = BIT_REVERSE[byte.toInt() and 0xFF]
                packedBuf[outPos++] = byte
            }
        }
        carryLen = 0
        return produced(1, packedBuf)
    }

    /** Wraps [framesProduced] assembled frames already in [packedBuf] as a produced chunk, with the ledger entry. */
    private fun produced(framesProduced: Int, packedBuf: ByteArray): AssembleResult {
        val expectedBytes = framesProduced * bytesPerFrame
        if (reconciledCrc != null) {
            reconciledCrc.update(packedBuf, 0, expectedBytes)
        }
        ledger.append(sourceBytesHashed, sourceCrc.value, reconciledCrc?.value)
        val output = if (expectedBytes == packedBuf.size) packedBuf
            else packedBuf.copyOf(expectedBytes)
        return AssembleResult.Produced(
            PackedAudioBuffer(output, framesProduced, 0L),
            framesProduced,
        )
    }

    override fun assembleSilence(framesPerChunk: Int, bytesPerFrame: Int, packedBuf: ByteArray): PackedAudioBuffer {
        // DSD silence/idle: 0x69 in MSB-first, 0x96 in LSB-first (bit-reversed).
        // Must match audio data format to avoid spectral discontinuity at transition.
        val silenceByte: Byte = if (reverseBits) BIT_REVERSE[0x69] else 0x69
        val totalBytes = framesPerChunk * bytesPerFrame
        for (i in 0 until totalBytes) {
            packedBuf[i] = silenceByte
        }
        return PackedAudioBuffer(packedBuf, framesPerChunk, 0L)
    }
}
