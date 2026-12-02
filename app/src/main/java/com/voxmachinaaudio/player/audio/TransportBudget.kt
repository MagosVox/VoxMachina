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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.audio.source.PipelineDomain

/**
 * Unified transport resource budget — assembled once at session time.
 *
 * All downstream components consume the budget instead of independently
 * computing cost. Byte-capped, time-derived. Law T4 compliant.
 *
 * Two bytes-per-frame values:
 * - [bytesPerFrame]: transport domain (channelCount × subslotSize). Used for
 *   packet geometry, pre-roll, in-flight.
 * - [decodeBufferBytesPerFrame]: buffer domain. Float sessions store FloatArray
 *   (channelCount × 4). Integer sessions store byte buffers (channelCount × subslotSize).
 *   The byte cap uses THIS value because the decode buffer stores float samples, not
 *   transport-packed bytes.
 */
data class TransportBudget(
    // Identity
    val sampleRateHz: Int,
    val channelCount: Int,
    val subslotSize: Int,
    val bytesPerFrame: Int,
    val decodeBufferBytesPerFrame: Int,
    val pipelineDomain: PipelineDomain,

    // Packet geometry
    val packetRateHz: Int,
    val nominalPacketLengthBytes: Int,
    val maxPacketLengthBytes: Int,
    val framesPerChunk: Int,
    val chunkBytes: Int,

    // Decode buffer (byte-capped)
    val decodeBufferFrames: Int,
    val decodeBufferBytes: Int,
    val decodeBufferMs: Int,
    val isByteCapped: Boolean,

    // Pre-roll
    val preRollChunks: Int,
    val preRollFrames: Int,
    val preRollBytes: Int,
    val preRollMs: Int,

    // Transport in-flight
    val maxInflightMs: Int,
    val maxInflightBytes: Int,
) {
    /**
     * The one-line budget readout. [reservoirCapacityBytes] is the ring native holds for this stream,
     * from `NativeUsbByteSink.reservoirCapacityFor` (sized by native ReservoirCapacityFor);
     * the budget models no reservoir of its own. The milliseconds are derived here from the bytes-per-ms
     * identity native uses (ceil of rate x frame bytes / 1000, then the capacity divided by it).
     */
    fun diagnosticSummary(reservoirCapacityBytes: Int): String {
        val domain = when (pipelineDomain) {
            PipelineDomain.FLOAT32 -> "FLOAT32"
            PipelineDomain.INTEGER_PASSTHROUGH -> "INTEGER"
            PipelineDomain.DOP -> "DOP"
            PipelineDomain.DSD_NATIVE -> "DSD_NATIVE"
            PipelineDomain.DSD_MODULATED -> "DSD_MODULATED"
        }
        val cappedLabel = if (isByteCapped) "capped" else "uncapped"
        val bytesPerMs = (sampleRateHz.toLong() * bytesPerFrame + 999) / 1000
        val reservoirMs = if (bytesPerMs > 0) reservoirCapacityBytes / bytesPerMs else 0L
        val reservoirLabel = "reservoir=${reservoirCapacityBytes}B/${reservoirMs}ms"
        return "${sampleRateHz}Hz/${channelCount}ch/${subslotSize * 8}bit/$domain → " +
            "chunk=${framesPerChunk}fr/${chunkBytes}B, " +
            "preroll=${preRollMs}ms, " +
            "decodeBuf=${decodeBufferMs}ms/${decodeBufferBytes}B($cappedLabel), " +
            "inflight=${maxInflightMs}ms, $reservoirLabel"
    }

    companion object {
        /** Global byte ceiling for the decode ring buffer. */
        const val MAX_DECODE_BUFFER_BYTES = 2 * 1024 * 1024  // 2MB

        /** Time target for decode buffer, clamped by byte ceiling. */
        const val TARGET_DECODE_BUFFER_SECONDS = 10

        /** Target pre-roll depth in milliseconds, derived to chunk count at assembly. */
        const val TARGET_PRE_ROLL_MS = 100

        /** Minimum viable buffer headroom — admission rejects below this. */
        const val MIN_VIABLE_BUFFER_MS = 100

        /**
         * In-flight cap (milliseconds), one for every sync type. Equals native `kMaxInflightMs`
         * (a source pin keeps the two equal); native clamps any figure it is handed to this cap. The reservoir,
         * not the URB queue, absorbs app-side stalls.
         */
        const val MAX_INFLIGHT_MS = 100

        /**
         * Compute byte-capped decode buffer capacity in frames.
         *
         * Usable before full budget assembly — e.g. at pipeline wrap() time
         * when the full budget doesn't exist yet. Same formula as the budget.
         *
         * @param sampleRateHz Sample rate of the source.
         * @param bufferBytesPerFrame Bytes per frame in the buffer domain
         *   (float: channelCount × 4, integer: channelCount × subslotSize).
         */
        fun cappedDecodeBufferFrames(sampleRateHz: Int, bufferBytesPerFrame: Int): Int {
            val timeBasedFrames = sampleRateHz.toLong() * TARGET_DECODE_BUFFER_SECONDS
            val byteCapFrames = MAX_DECODE_BUFFER_BYTES.toLong() / bufferBytesPerFrame
            return minOf(timeBasedFrames, byteCapFrames).toInt()
        }

        /**
         * Assemble a budget from settled truth.
         *
         * Called once per session in [SessionFactory]. Returns immutable budget.
         * Uses Long arithmetic for intermediate products to prevent Int overflow
         * at extreme rates (768kHz S32_LE stereo).
         */
        fun assemble(
            sampleRateHz: Int,
            channelCount: Int,
            subslotSize: Int,
            packetRateHz: Int,
            pipelineDomain: PipelineDomain,
        ): TransportBudget {
            val bytesPerFrame = FrameMath.bytesPerFrame(channelCount, subslotSize)

            // Buffer domain: float sessions store FloatArray (4 bytes/sample),
            // integer sessions store byte buffers matching transport.
            val decodeBufferBytesPerFrame = when (pipelineDomain) {
                PipelineDomain.FLOAT32 -> channelCount * 4
                PipelineDomain.INTEGER_PASSTHROUGH -> bytesPerFrame
                // DoP: each "frame" at carrier rate consumes 2 DSD bytes per channel
                PipelineDomain.DOP -> channelCount * 2
                // DSD Native: each "frame" = 1 DSD byte per channel
                PipelineDomain.DSD_NATIVE -> channelCount
                // Modulated DSD: the wire is the same native stream (1 DSD byte per channel per "frame"),
                // so the buffer geometry and every budget derived from it are exactly DSD_NATIVE's.
                PipelineDomain.DSD_MODULATED -> channelCount
            }

            // Packet geometry
            val nominalPacketLengthBytes = UsbIsoMath.nominalPacketLengthBytes(
                sampleRateHz, packetRateHz, bytesPerFrame,
            )
            val maxPacketLengthBytes = UsbIsoMath.maxPacketLengthBytes(
                sampleRateHz, packetRateHz, bytesPerFrame,
            )
            val framesPerChunk = UsbIsoMath.alignedChunkFrames(sampleRateHz, packetRateHz)
            val chunkBytes = framesPerChunk * bytesPerFrame

            // Decode buffer: time-derived, byte-capped (Long arithmetic)
            val timeBasedFrames = sampleRateHz.toLong() * TARGET_DECODE_BUFFER_SECONDS
            val byteCapFrames = MAX_DECODE_BUFFER_BYTES.toLong() / decodeBufferBytesPerFrame
            val decodeBufferFrames = minOf(timeBasedFrames, byteCapFrames).toInt()
            val decodeBufferBytes = decodeBufferFrames.toLong() * decodeBufferBytesPerFrame
            val decodeBufferMs = (decodeBufferFrames.toLong() * 1000 / sampleRateHz).toInt()
            val isByteCapped = timeBasedFrames > byteCapFrames

            // Pre-roll: derive chunk count from target milliseconds
            val chunkMs = framesPerChunk * 1000.0 / sampleRateHz
            val preRollChunks = maxOf(1, (TARGET_PRE_ROLL_MS / chunkMs).toInt())
            val preRollFrames = preRollChunks * framesPerChunk
            val preRollBytes = preRollFrames * bytesPerFrame
            val preRollMs = (preRollFrames.toLong() * 1000 / sampleRateHz).toInt()

            // In-flight: one cap for every sync type (every sync type runs the native worker over the reservoir).
            val maxInflightMs = MAX_INFLIGHT_MS
            val maxInflightBytes = (sampleRateHz.toLong() * bytesPerFrame * maxInflightMs / 1000).toInt()

            return TransportBudget(
                sampleRateHz = sampleRateHz,
                channelCount = channelCount,
                subslotSize = subslotSize,
                bytesPerFrame = bytesPerFrame,
                decodeBufferBytesPerFrame = decodeBufferBytesPerFrame,
                pipelineDomain = pipelineDomain,
                packetRateHz = packetRateHz,
                nominalPacketLengthBytes = nominalPacketLengthBytes,
                maxPacketLengthBytes = maxPacketLengthBytes,
                framesPerChunk = framesPerChunk,
                chunkBytes = chunkBytes,
                decodeBufferFrames = decodeBufferFrames,
                decodeBufferBytes = decodeBufferBytes.toInt(),
                decodeBufferMs = decodeBufferMs,
                isByteCapped = isByteCapped,
                preRollChunks = preRollChunks,
                preRollFrames = preRollFrames,
                preRollBytes = preRollBytes,
                preRollMs = preRollMs,
                maxInflightMs = maxInflightMs,
                maxInflightBytes = maxInflightBytes,
            )
        }
    }
}
