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
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.TransportBudget
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Universal factory for wrapping any synchronous [PcmFloatSource] in a
 * producer thread + ring buffer.
 *
 * Every software decoder that enters this engine — FLAC, WAV, MP3, any
 * future addition — shall follow this exact pattern:
 *   Decoder -> producer thread -> BufferedPcmEndpoint -> session
 *
 * The producer thread reads from the upstream source and writes into a
 * [PcmFloatBuffer]-backed endpoint. The session reads from the endpoint's
 * [PcmFloatSource]. Decode latency is fully decoupled from pacing latency.
 *
 * Single declaration of the pattern. Used by FLAC today; WAV/MP3/any
 * future addition tomorrow.
 */
object BufferedSourcePipeline {

    private const val TAG = "BufferedSourcePipeline"

    /**
     * A prepared pipeline ready for session use.
     *
     * @property source Session reads from this — backed by the ring buffer.
     * @property producerThread Start before session. Reads upstream, writes ring buffer.
     * @property format Source format metadata.
     * @property readyLatch Counts down when the ring buffer has accumulated at least
     *   [minReadyFrames] decoded frames (default: 0.5s). ViewModel awaits this (with
     *   timeout) before starting the session, ensuring the pacing loop has a substantial
     *   head start over real-time consumption. Prevents cold-start ring buffer underrun
     *   caused by storage I/O latency on first reads.
     */
    data class Pipeline(
        val source: PcmFloatSource,
        val producerThread: Thread,
        val format: SourceFormat,
        val readyLatch: CountDownLatch,
        private val stopFlag: AtomicBoolean,
        /** The upstream decoder source. Exposed for seek (SeekablePcmSource check). */
        val upstream: PcmFloatSource,
        /** The ring buffer. Exposed for flush on seek (Law F11). */
        val buffer: PcmFloatBuffer,
        /** Pending seek target frame. -1 = no seek pending. Set by pacing loop, consumed by producer. */
        private val pendingSeekFrame: AtomicLong = AtomicLong(-1L),
    ) {
        /**
         * Request graceful stop. Producer exits at next loop iteration.
         *
         * Uses [AtomicBoolean] checked at loop top, not thread interruption.
         * Native libFLAC calls are not interruptible; the flag is checked
         * after each [PcmFloatSource.readInterleaved].
         */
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

        /**
         * Request seek to [framePosition]. Thread-safe — sets an atomic that the
         * producer thread checks at the top of each loop iteration.
         *
         * The producer performs the actual seek on its own thread (safe for
         * single-threaded decoders like libFLAC). The pacing loop must NOT
         * call upstream.seekTo() directly — that would race with the producer.
         */
        fun requestSeek(framePosition: Long) { pendingSeekFrame.set(framePosition) }

        /** Consume pending seek if present. Called by producer thread only. Returns -1 if none. */
        internal fun consumePendingSeek(): Long = pendingSeekFrame.getAndSet(-1L)
    }

    /**
     * Wrap [upstream] in a producer thread + ring buffer pipeline.
     *
     * The producer thread takes ownership of [upstream] and will close it
     * on completion (natural EOS, exception, or stop request).
     *
     * @param upstream The synchronous source to wrap. Ownership transfers to the pipeline.
     * @param format Source format for buffer sizing.
     * @param bufferCapacityFrames Ring buffer capacity. Default: 10 seconds, byte-capped at 2MB.
     * @param minReadyFrames Minimum frames buffered before [Pipeline.readyLatch] counts down.
     *   Default: 0.5 seconds. Ensures the pacing loop has a substantial head start over
     *   real-time consumption. Files shorter than this threshold still unblock via EOS.
     * @param threadName Name for the producer thread.
     * @param producerPriority [android.os.Process] thread priority the producer thread
     *   runs at. Defaults to `-18` (one notch below `URGENT_AUDIO`) — the proven live-
     *   playback value; every live playback call site relies on this default and must
     *   NOT pass an explicit value, so their behavior is byte-for-byte unchanged. Callers
     *   outside the playback path (e.g. the source assay's clock-decoupled decode) pass a
     *   mild foreground-cpuset nice here (the assay passes `AssayDecodeDriver.ASSAY_THREAD_NICE`
     *   = +5; NOT the retired `THREAD_PRIORITY_BACKGROUND`
     *   model, which banished the decode to the throttled background cpuset) so the
     *   *producer* — the actual decode+buffer-fill work — is also audio-subordinate by
     *   nice-weight ordering, not just the consumer thread. Any non-`-18` value bypasses
     *   the JVM-priority boost below by construction.
     * @return A [Pipeline] ready to start. Caller must call [Pipeline.producerThread]`.start()`.
     */
    fun wrap(
        upstream: PcmFloatSource,
        format: SourceFormat,
        bufferCapacityFrames: Int = maxOf(
            TransportBudget.cappedDecodeBufferFrames(format.sampleRateHz, format.channelCount * 4),
            format.sampleRateHz,  // 1-second floor (B3) — 2MB cap starves at 384kHz+
        ),
        minReadyFrames: Int = minOf(format.sampleRateHz / 2, bufferCapacityFrames / 2),
        threadName: String = "source-producer",
        producerPriority: Int = -18,
    ): Pipeline {
        val endpoint = PcmSourceFactory.createBufferedEndpoint(
            format = format,
            capacityFrames = bufferCapacityFrames,
        )
        val readChunkFrames = format.sampleRateHz / 10  // 100ms
        val readBuf = FloatArray(readChunkFrames * format.channelCount)
        val readyLatch = CountDownLatch(1)
        val stopFlag = AtomicBoolean(false)
        val pendingSeekFrame = AtomicLong(-1L)

        val thread = Thread({
            // Elevate producer priority to producerPriority — -18 (one notch
            // below URGENT_AUDIO) by default. The pacing loop runs at
            // URGENT_AUDIO (-19); the producer must stay close behind to keep
            // the ring buffer fed. At default (0), Android aggressively
            // deprioritizes this thread when backgrounded — causing ring
            // buffer starvation and audible skips.
            // One below URGENT_AUDIO (-19): clear preemption hierarchy ensures
            // the pacing thread always wins USB deadline contention, while the
            // producer survives background scheduling nearly as well.
            // Non-default callers (e.g. the source assay) pass a mild
            // foreground-cpuset nice (the assay passes +5, ASSAY_THREAD_NICE)
            // so the producer itself is audio-subordinate by nice-weight
            // ordering, not just the consumer. (The retired BACKGROUND model
            // banished it to the throttled background cpuset — see
            // AssayDecodeDriver.ASSAY_THREAD_NICE KDoc.)
            android.os.Process.setThreadPriority(producerPriority)
            try {
                var totalBufferedFrames = 0L
                while (!stopFlag.get()) {
                    // Check for pending seek (set by pacing loop via requestSeek).
                    // Seek must happen on the producer thread — the upstream source
                    // (e.g., FlacPcmSource/libFLAC) is single-threaded.
                    val seekTarget = pendingSeekFrame.getAndSet(-1L)
                    if (seekTarget >= 0 && upstream is SeekablePcmSource) {
                        endpoint.source.buffer.flush()
                        upstream.seekTo(seekTarget)
                        totalBufferedFrames = 0L
                        Log.i(TAG, "Producer seek to frame $seekTarget — buffer flushed")
                    }

                    val frames = upstream.readInterleaved(readBuf, readChunkFrames)

                    // H4 law: frames == 0 && upstream.isExhausted is the ONLY EOS latch.
                    // §SC6: Park on EOS instead of break. Post-EOS seek resumes production.
                    if (frames == 0 && upstream.isExhausted) {
                        endpoint.producer.signalEndOfStream()
                        readyLatch.countDown()
                        while (!stopFlag.get()) {
                            val postEosSeek = pendingSeekFrame.getAndSet(-1L)
                            if (postEosSeek >= 0 && upstream is SeekablePcmSource) {
                                endpoint.source.buffer.resetForSeek()
                                (endpoint.producer as? BufferedPcmFloatProducer)?.resetForSeek()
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
                        Thread.sleep(1)  // transient starvation — retry
                        continue
                    }

                    // Write with backpressure. Zero-allocation: offset parameter
                    // avoids copyOfRange on partial-write retry.
                    var written = 0
                    while (written < frames && !stopFlag.get() && pendingSeekFrame.get() < 0) {
                        val remaining = frames - written
                        val offsetSamples = written * format.channelCount
                        val result = endpoint.producer.writeInterleaved(
                            readBuf, offsetSamples, remaining,
                        )
                        when (result) {
                            is PcmIngressResult.Wrote -> written += result.frames
                            is PcmIngressResult.BufferFull -> Thread.sleep(1)
                            else -> break  // Closed — exit
                        }
                    }
                    // Signal readiness once minimum buffer threshold is met.
                    // Ensures the pacing loop has a substantial head start over
                    // real-time consumption. CountDownLatch ignores calls beyond
                    // the first — subsequent iterations are no-ops.
                    totalBufferedFrames += written
                    if (totalBufferedFrames >= minReadyFrames) {
                        readyLatch.countDown()
                    }
                }
            } catch (e: Exception) {
                VoxLog.e(TAG, "$threadName failed: ${e.message}", e)
                // CRITICAL: signal EOS on exception so consumer's isExhausted
                // becomes true. Without this, the session pacing loop hangs
                // forever: reads empty buffer, isExhausted=false, parks, retries.
                try { endpoint.producer.signalEndOfStream() }
                catch (_: Exception) {}
                try { endpoint.producer.close() }
                catch (_: Exception) {}
            } finally {
                // CountDownLatch(1) ignores countDown() beyond the first —
                // on natural completion the latch is already at zero from the
                // try block. This is a no-op in that case. On exception or
                // immediate failure, this ensures the ViewModel's await() unblocks.
                readyLatch.countDown()
                // Signal EOS on graceful stop so the consumer's isExhausted becomes
                // reachable after stopAndJoin; without it the pacing loop starves for
                // up to 5s before erroring instead of completing cleanly.
                try { endpoint.producer.signalEndOfStream() } catch (_: Exception) {}
                upstream.close()
            }
        }, threadName)

        // Java-level Thread.priority is a JVM-scheduling hint layered on top
        // of the Android nice-value set inside the thread body above; it only
        // matters for the playback-grade -18 producer racing other JVM
        // threads at the moment of creation, before setThreadPriority(-18)
        // takes effect on the native/kernel side. A non-default (background)
        // producerPriority caller must not receive this same momentary boost
        // — gate it on the same param so the assay's producer is never
        // briefly elevated above its intended audio-subordinate priority.
        if (producerPriority == -18) {
            thread.priority = Thread.MAX_PRIORITY - 1
        }

        return Pipeline(
            source = endpoint.source,
            producerThread = thread,
            format = format,
            readyLatch = readyLatch,
            stopFlag = stopFlag,
            upstream = upstream,
            buffer = endpoint.source.buffer,
            pendingSeekFrame = pendingSeekFrame,
        )
    }
}
