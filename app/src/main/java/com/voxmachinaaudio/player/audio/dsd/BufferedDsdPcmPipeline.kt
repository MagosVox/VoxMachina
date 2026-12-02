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

import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.TransportBudget
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.PcmIngressResult
import com.voxmachinaaudio.player.audio.source.PcmSourceFactory
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import com.voxmachinaaudio.player.audio.source.SourceFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * Producer thread + ring buffer pipeline for the DSD→PCM decimator path.
 *
 * Mirrors [BufferedSourcePipeline][com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline]
 * exactly: async fire-and-forget seek via [Pipeline.requestSeek], producer-side
 * flush, and the same backpressure/seek-break pattern. The only difference is
 * [DsdToPcmSource]-specific B7 starvation watchdog (5s zero-produce = terminal).
 *
 * DSD→PCM seeks snap to DSF block boundaries (4096-byte blocks). The alignment
 * delta is bounded: ≤11.6ms at DSD64, ≤5.8ms at DSD128, ≤2.9ms at DSD256,
 * ≤1.45ms at DSD512. The drift tracker absorbs this — same trade the float
 * pipeline makes for all async seeks.
 *
 * Uses [PcmSourceFactory.createBufferedEndpoint] for the consumer side — reuses
 * existing [BufferedPcmFloatSource][com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource].
 */
object BufferedDsdPcmPipeline {

    private const val TAG = "BufferedDsdPcmPipeline"
    /** B7 law: unbounded silence from a stalled decoder is undiagnosed failure. */
    private const val STARVATION_TIMEOUT_MS = 5_000L

    /**
     * L_min: a join-capable producer in a HOLD
     * crosses to its staged continuation only when the ring's level has fallen to this much audio or less. It is at
     * least two producer chunks (a chunk is 100 ms; checked in [wrap]), so the crossing always has the chunk-sized
     * production latency to spare, and it bounds the window between the crossing and the consumer's commit: that
     * window is at most this level plus the tail the crossing still owes, short enough that a seek or an edit inside
     * it is answered by restarting the outgoing track cold.
     */
    const val JOIN_L_MIN_MS = 250L

    /** How a HOLD ended: crossed to the staged continuation, ended in a flush, or interrupted by a seek or a stop. */
    private enum class HoldOutcome { CROSSED, ENDED, INTERRUPTED }

    /** The HOLD's poll interval: 10 ms is far below a producer chunk (100 ms) and cheap enough to park through a drain. */
    private const val HOLD_POLL_NANOS = 10_000_000L

    /**
     * The producer HOLD (see [DsdToPcmSource]): the outgoing track's bytes ended and a continuation may be staged. A
     * staged ticket arrives already primed (the join prewarm pre-read its first chunk on its own thread), so this loop
     * reads nothing of the incoming track. At or below [lMinFrames] it crosses if it can ([DsdJoinHost.tryCross]: live,
     * generation current, trim paid). It ENDS - the host closes to staging and the source flushes its tail and
     * exhausts (flush and end of stream) - when the host says so ([DsdJoinHost.holdMustEnd]): on a no-successor verdict
     * (the bridge's, a seek veto, or the one a non-queue session's host is built with). Otherwise it waits here,
     * however long the drain, for one of those or for a seek or a stop, which interrupt it untouched.
     */
    private fun runHold(
        join: DsdJoinHost,
        ring: PcmFloatBuffer,
        lMinFrames: Int,
        stopFlag: AtomicBoolean,
        pendingSeekFrame: AtomicLong,
    ): HoldOutcome {
        while (!stopFlag.get() && pendingSeekFrame.get() < 0) {
            if (ring.availableFrames <= lMinFrames && join.tryCross()) return HoldOutcome.CROSSED
            if (join.holdMustEnd()) {
                join.noteHoldEnding()
                join.closeToStaging()
                join.source.endHold()
                return HoldOutcome.ENDED
            }
            LockSupport.parkNanos(HOLD_POLL_NANOS)
        }
        return HoldOutcome.INTERRUPTED
    }

    /**
     * A prepared DSD→PCM pipeline ready for session use.
     *
     * @property source Session reads from this — backed by the ring buffer.
     * @property producerThread Start before session.
     * @property readyLatch Counts down when ring buffer has accumulated [minReadyFrames].
     */
    data class Pipeline(
        val source: PcmFloatSource,
        val producerThread: Thread,
        val readyLatch: CountDownLatch,
        private val stopFlag: AtomicBoolean,
        /** The upstream decoder source. Exposed for seek (SeekablePcmSource check). */
        val upstream: PcmFloatSource,
        /** The ring buffer. Exposed for flush on seek (Law F11). */
        val buffer: PcmFloatBuffer,
        /** Pending seek target frame. -1 = no seek pending. Set by pacing loop, consumed by producer. */
        private val pendingSeekFrame: AtomicLong = AtomicLong(-1L),
        /**
         * The join host of an ENGINE pipeline that may continue into a same-format next track; null for a
         * pipeline that cannot (every pipeline outside the engine two DSD-to-PCM construction sites).
         */
        val join: DsdJoinHost? = null,
    ) {
        /**
         * Request graceful stop. Producer exits at next loop iteration.
         *
         * Uses [AtomicBoolean] checked at loop top, not thread interruption.
         * DsdToPcmSource decimation calls are not interruptible; the flag is
         * checked after each read cycle. A stopped pipeline also closes its join host to staging at once (a ticket
         * staged on a stopping pipeline could only die), so [DsdJoinHost.stage] fails closed from this call on.
         */
        fun requestStop() {
            stopFlag.set(true)
            join?.closeToStaging()
        }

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
         * single-threaded [DsdToPcmSource]). The pacing loop must NOT call
         * upstream.seekTo() directly — that would race with the producer.
         *
         * DSF block alignment delta is bounded and absorbed by drift tracker:
         * ≤11.6ms (DSD64), ≤5.8ms (DSD128), ≤2.9ms (DSD256), ≤1.45ms (DSD512).
         *
         * A join-capable pipeline posts the request through its host ([DsdJoinHost.postSeek]), so the seek veto a
         * seek raised ([DsdJoinHost.vetoForSeek]) is covered by exactly the seek the producer will apply.
         */
        fun requestSeek(framePosition: Long) {
            val host = join
            if (host == null) pendingSeekFrame.set(framePosition) else host.postSeek { pendingSeekFrame.set(framePosition) }
        }
    }

    /**
     * Wrap [upstream] in a producer thread + ring buffer pipeline.
     *
     * @param upstream The float source to wrap. Ownership transfers to the pipeline.
     * @param format Source format for buffer sizing.
     * @param bufferCapacityFrames Ring buffer capacity. Default: 10s, byte-capped at 2MB.
     * @param minReadyFrames Minimum frames buffered before readyLatch counts down.
     * @param threadName Name for the producer thread.
     * @param join The join host of an ENGINE pipeline that may continue into a same-format next track; it must be
     *   paired with a hold-permitted [DsdToPcmSource] upstream, and the pairing is checked here. Null for every other
     *   pipeline.
     */
    fun wrap(
        upstream: PcmFloatSource,
        format: SourceFormat,
        bufferCapacityFrames: Int = maxOf(
            TransportBudget.cappedDecodeBufferFrames(format.sampleRateHz, format.channelCount * 4),
            format.sampleRateHz,  // 1-second floor (B3) — 2MB cap starves at 384kHz+
        ),
        minReadyFrames: Int = minOf(format.sampleRateHz / 2, bufferCapacityFrames / 2),
        threadName: String = "dsd-pcm-producer",
        join: DsdJoinHost? = null,
    ): Pipeline {
        // The HOLD pairing (an unpaired half is a construction error, not a runtime surprise): a join host is the
        // engine producer's, driving a source that was told it may HOLD, and a source that may HOLD has a host to end
        // that HOLD - else it would answer zero forever with isExhausted false.
        val upstreamHolds = (upstream as? DsdToPcmSource)?.holdPermitted == true
        require(upstreamHolds == (join != null)) {
            "a hold-permitted DsdToPcmSource and a DsdJoinHost go together (holdPermitted=$upstreamHolds, join=${join != null})"
        }
        require(join == null || join.source === upstream) { "the join host must drive this pipeline's own DsdToPcmSource" }

        val endpoint = PcmSourceFactory.createBufferedEndpoint(
            format = format,
            capacityFrames = bufferCapacityFrames,
        )

        val readChunkFrames = format.sampleRateHz / 10  // 100ms
        val readBuf = FloatArray(readChunkFrames * format.channelCount)
        // L_min in frames; only a join-capable producer has a HOLD to gate. At least two producer chunks, and below the ring.
        val lMinFrames = if (join != null) {
            val frames = (format.sampleRateHz.toLong() * JOIN_L_MIN_MS / 1000L).toInt()
            check(frames >= 2 * readChunkFrames) { "L_min ($frames frames) is below two producer chunks (${2 * readChunkFrames})" }
            check(frames < bufferCapacityFrames) { "L_min ($frames frames) does not fit the ring ($bufferCapacityFrames frames)" }
            frames
        } else 0
        val stopFlag = AtomicBoolean(false)
        val readyLatch = CountDownLatch(1)
        val pendingSeekFrame = AtomicLong(-1L)

        // True from a crossing until the next seek restarts production, and the ring marker the crossing placed
        // (boundaryPlaced). The commit window is [crossing, the consumer passing that marker]: a failure inside it is the
        // INCOMING track's, and the ring still holds the outgoing track's tail and its marker (see the catch below).
        // Past the commit the incoming track is simply the live one and fails like any track.
        var crossedSinceStart = false
        var boundaryPlaced = false
        val ring = endpoint.source.buffer
        fun placeBoundary() {
            if (ring.placeBoundaryMarker()) boundaryPlaced = true
        }

        val thread = Thread({
            // Elevate producer priority to -18 (one notch below URGENT_AUDIO).
            // The pacing loop runs at URGENT_AUDIO (-19); the producer must
            // stay close behind to keep the ring buffer fed.
            android.os.Process.setThreadPriority(-18)
            try {
                var totalBufferedFrames = 0L
                var zeroReadStartNs = 0L
                while (!stopFlag.get()) {
                    // Check for pending seek (set by pacing loop via requestSeek).
                    // Seek must happen on the producer thread — DsdToPcmSource is
                    // single-threaded. Same pattern as BufferedSourcePipeline.
                    val seekTarget = pendingSeekFrame.getAndSet(-1L)
                    if (seekTarget >= 0 && upstream is SeekablePcmSource) {
                        endpoint.source.buffer.flush()
                        (upstream as SeekablePcmSource).seekTo(seekTarget)
                        join?.reopen()
                        crossedSinceStart = false
                        boundaryPlaced = false
                        totalBufferedFrames = 0L
                        Log.i(TAG, "Producer seek to frame $seekTarget — buffer flushed")
                    }

                    val frames = upstream.readInterleaved(readBuf, readChunkFrames)

                    // HOLD (join-capable producer only): the track bytes ended and a continuation may be staged. Not an
                    // EOS and not starvation: the source answers 0 with isExhausted false until the producer decides.
                    if (frames == 0 && join != null && join.source.isHolding) {
                        zeroReadStartNs = 0L
                        readyLatch.countDown()  // a track shorter than minReadyFrames is ready at its end, as at an EOS
                        when (runHold(join, endpoint.source.buffer, lMinFrames, stopFlag, pendingSeekFrame)) {
                            HoldOutcome.CROSSED -> {
                                crossedSinceStart = true
                                // A new commit window opens: the previous crossing's marker (if A itself was a joined
                                // track) belongs to a window that is over; only THIS crossing's marker counts.
                                boundaryPlaced = false
                                // trim == 0 puts the boundary AT the crossing; otherwise it is taken after the read that reaches N_A.
                                if (join.source.takeBoundary()) placeBoundary()
                            }
                            HoldOutcome.ENDED, HoldOutcome.INTERRUPTED -> Unit
                        }
                        continue
                    }

                    // H4 law + §SC6: Park on EOS. Post-EOS seek resumes production.
                    if (frames == 0 && upstream.isExhausted) {
                        endpoint.producer.signalEndOfStream()
                        join?.noteOutputWritten()
                        readyLatch.countDown()
                        while (!stopFlag.get()) {
                            val postEosSeek = pendingSeekFrame.getAndSet(-1L)
                            if (postEosSeek >= 0 && upstream is SeekablePcmSource) {
                                endpoint.source.buffer.resetForSeek()
                                (endpoint.producer as? com.voxmachinaaudio.player.audio.source.BufferedPcmFloatProducer)?.resetForSeek()
                                (upstream as SeekablePcmSource).seekTo(postEosSeek)
                                join?.reopen()
                                crossedSinceStart = false
                                boundaryPlaced = false
                                totalBufferedFrames = 0L
                                zeroReadStartNs = 0L  // Reset B7 starvation timer
                                Log.i(TAG, "Post-EOS seek to frame $postEosSeek")
                                break
                            }
                            Thread.sleep(50)
                        }
                        continue
                    }
                    if (frames == 0) {
                        // B7 law: 5 seconds of wall-clock zero-produce = terminal.
                        // Catches genuinely broken decoders without false-positives
                        // on scheduling delays.
                        if (zeroReadStartNs == 0L) zeroReadStartNs = System.nanoTime()
                        val elapsedMs = (System.nanoTime() - zeroReadStartNs) / 1_000_000
                        if (elapsedMs > STARVATION_TIMEOUT_MS) {
                            throw IllegalStateException(
                                "B7: producer starvation — $elapsedMs ms with zero frames from upstream"
                            )
                        }
                        Thread.sleep(1)
                        continue
                    }
                    zeroReadStartNs = 0L  // Reset on successful read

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
                            else -> break
                        }
                    }

                    // The read that reached a crossing N_A: the frames just written are the outgoing track last, and the
                    // ring marker goes right after them (only when all of them were written; a seek or a stop discards the lot).
                    if (join != null && written == frames && join.source.takeBoundary()) {
                        placeBoundary()
                    }

                    if (written > 0) join?.noteOutputWritten()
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
                // close() ensures consumer sees failure immediately instead of
                // draining stale data before seeing EOS.
                try { endpoint.producer.signalEndOfStream() } catch (_: Exception) {}
                // AFTER A CROSSING ("a B read error never truncates A"): the ring is NOT closed or cleared. Closing
                // would zero the buffered samples and the markers - the outgoing track's tail and its marker with them.
                // EOS alone lets the consumer drain to and through the marker (the commit fires) and then through the
                // incoming track's frames already written (whole frames of legitimate audio), then read exhausted.
                // Teardown stays the pipeline's close. A failure outside the commit window (before any crossing, or after the
                // consumer passed the marker) keeps the close above.
                val inCommitWindow = crossedSinceStart && (!boundaryPlaced || ring.pendingBoundaryCount > 0)
                if (!inCommitWindow) {
                    try { endpoint.producer.close() } catch (_: Exception) {}
                }
            } finally {
                // A terminal producer stages no more: a ticket still uncrossed is abandoned (its reader closed) and the
                // consumer resolves it to a cold start; a crossed one is left to commit at its ring marker.
                join?.closeToStaging()
                join?.noteOutputWritten()
                readyLatch.countDown()
                // Signal EOS on graceful stop so the consumer's isExhausted becomes
                // reachable after stopAndJoin; without it the pacing loop starves for
                // up to 5s before erroring instead of completing cleanly.
                try { endpoint.producer.signalEndOfStream() } catch (_: Exception) {}
                upstream.close()
            }
        }, threadName)

        thread.priority = Thread.MAX_PRIORITY - 1

        return Pipeline(
            source = endpoint.source,
            producerThread = thread,
            readyLatch = readyLatch,
            stopFlag = stopFlag,
            upstream = upstream,
            buffer = endpoint.source.buffer,
            pendingSeekFrame = pendingSeekFrame,
            join = join,
        )
    }
}
