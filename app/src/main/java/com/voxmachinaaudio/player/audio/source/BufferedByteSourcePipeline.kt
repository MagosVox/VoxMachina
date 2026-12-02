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

import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.TransportBudget
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Universal factory for wrapping any synchronous [PcmByteSource] in a
 * producer thread + ring buffer.
 *
 * Parallel to [BufferedSourcePipeline] for the integer bypass pipeline.
 * Same doctrine: decode latency fully decoupled from pacing latency.
 *
 *   Decoder -> producer thread -> BufferedByteEndpoint -> session
 */
object BufferedByteSourcePipeline {

    private const val TAG = "BufferedBytePipeline"

    /**
     * A prepared byte pipeline ready for session use.
     *
     * @property source Session reads from this — backed by the ring buffer.
     * @property producerThread Start before session.
     * @property format Source format metadata.
     * @property readyLatch Counts down when ring buffer has accumulated at least
     *   [minReadyFrames] decoded frames. Session waits on this before starting.
     * @property bytesPerFrame Bytes per interleaved frame (channels * bytesPerSample).
     */
    data class Pipeline(
        val source: PcmByteSource,
        val producerThread: Thread,
        val format: SourceFormat,
        val readyLatch: CountDownLatch,
        private val stopFlag: AtomicBoolean,
        /** The upstream decoder source. Exposed for seek (SeekablePcmByteSource check). */
        val upstream: PcmByteSource,
        /** The ring buffer. Exposed for flush on seek (Law F11). */
        val buffer: PcmByteBuffer,
        val bytesPerFrame: Int,
        /** Pending seek target frame. -1 = no seek pending. */
        private val pendingSeekFrame: AtomicLong = AtomicLong(-1L),
    ) {
        /** Request graceful stop. */
        fun requestStop() { stopFlag.set(true) }

        /**
         * Request stop and wait for the producer thread to exit.
         * Bounded to [timeoutMs] to avoid blocking the engine indefinitely.
         */
        fun stopAndJoin(timeoutMs: Long = 500) {
            requestStop()
            try { producerThread.join(timeoutMs) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }

        /** Request seek to [framePosition]. Thread-safe atomic set. */
        fun requestSeek(framePosition: Long) { pendingSeekFrame.set(framePosition) }

        /** Consume pending seek if present. Called by producer thread only. */
        internal fun consumePendingSeek(): Long = pendingSeekFrame.getAndSet(-1L)
    }

    /**
     * Wrap [upstream] in a producer thread + ring buffer pipeline.
     *
     * @param upstream The synchronous byte source to wrap. Ownership transfers to the pipeline.
     * @param format Source format for buffer sizing.
     * @param bufferCapacityFrames Ring buffer capacity. Default: 10 seconds, byte-capped at 2MB.
     * @param minReadyFrames Minimum frames buffered before readyLatch counts down.
     * @param threadName Name for the producer thread.
     */
    fun wrap(
        upstream: PcmByteSource,
        format: SourceFormat,
        bufferCapacityFrames: Int = maxOf(
            TransportBudget.cappedDecodeBufferFrames(format.sampleRateHz, upstream.bytesPerFrame),
            format.sampleRateHz,  // 1-second floor (B3) — 2MB cap starves at 384kHz+
        ),
        minReadyFrames: Int = minOf(format.sampleRateHz / 2, bufferCapacityFrames / 2),
        threadName: String = "byte-source-producer",
    ): Pipeline {
        val bpf = upstream.bytesPerFrame
        val buffer = PcmByteBuffer(
            bytesPerFrame = bpf,
            capacityFrames = bufferCapacityFrames,
        )
        val source = BufferedPcmByteSource(
            format = format,
            buffer = buffer,
            sourceBytesPerSample = upstream.bytesPerSample,
        )
        val producer = BufferedPcmByteProducer(
            sourceFormat = format,
            buffer = buffer,
        )

        val readChunkFrames = format.sampleRateHz / 10  // 100ms
        val readBuf = ByteArray(readChunkFrames * bpf)
        val readyLatch = CountDownLatch(1)
        val stopFlag = AtomicBoolean(false)
        val pendingSeekFrame = AtomicLong(-1L)

        val thread = Thread({
            // Match float producer priority (-18): one notch below pacing
            // thread's URGENT_AUDIO (-19). Without this, the integer/byte
            // producer runs at default (0) and starves when backgrounded.
            android.os.Process.setThreadPriority(-18)
            try {
                var totalBufferedFrames = 0L
                while (!stopFlag.get()) {
                    val seekTarget = pendingSeekFrame.getAndSet(-1L)
                    if (seekTarget >= 0 && upstream is SeekablePcmByteSource) {
                        buffer.flush()
                        upstream.seekTo(seekTarget)
                        totalBufferedFrames = 0L
                        Log.i(TAG, "Producer seek to frame $seekTarget — buffer flushed")
                    }

                    val frames = upstream.readBytes(readBuf, readChunkFrames)

                    // H4 law + §SC6: Park on EOS. Post-EOS seek resumes production.
                    if (frames == 0 && upstream.isExhausted) {
                        producer.signalEndOfStream()
                        readyLatch.countDown()
                        while (!stopFlag.get()) {
                            val postEosSeek = pendingSeekFrame.getAndSet(-1L)
                            if (postEosSeek >= 0 && upstream is SeekablePcmByteSource) {
                                buffer.resetForSeek()
                                producer.resetForSeek()
                                upstream.seekTo(postEosSeek)
                                totalBufferedFrames = 0L
                                Log.i(TAG, "Post-EOS seek to frame $postEosSeek")
                                break
                            }
                            Thread.sleep(50)
                        }
                        continue
                    }
                    if (frames == 0) {
                        Thread.sleep(1)
                        continue
                    }

                    // Write with backpressure. Zero-allocation: offset parameter.
                    var written = 0
                    while (written < frames && !stopFlag.get() && pendingSeekFrame.get() < 0) {
                        val remaining = frames - written
                        val offsetBytes = written * bpf
                        val result = producer.writeBytes(
                            readBuf, offsetBytes, remaining,
                        )
                        when (result) {
                            is PcmIngressResult.Wrote -> written += result.frames
                            is PcmIngressResult.BufferFull -> Thread.sleep(1)
                            else -> break
                        }
                    }

                    totalBufferedFrames += written
                    if (totalBufferedFrames >= minReadyFrames) {
                        readyLatch.countDown()
                    }
                }
            } catch (e: Exception) {
                VoxLog.e(TAG, "$threadName failed: ${e.message}", e)
                try { producer.signalEndOfStream() } catch (_: Exception) {}
                try { producer.close() } catch (_: Exception) {}
            } finally {
                readyLatch.countDown()
                // Signal EOS on graceful stop so the consumer's isExhausted becomes
                // reachable after stopAndJoin; without it the pacing loop starves for
                // up to 5s before erroring instead of completing cleanly.
                try { producer.signalEndOfStream() } catch (_: Exception) {}
                upstream.close()
            }
        }, threadName)

        thread.priority = Thread.MAX_PRIORITY - 1

        return Pipeline(
            source = source,
            producerThread = thread,
            format = format,
            readyLatch = readyLatch,
            stopFlag = stopFlag,
            upstream = upstream,
            buffer = buffer,
            bytesPerFrame = bpf,
            pendingSeekFrame = pendingSeekFrame,
        )
    }
}
