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
import com.voxmachinaaudio.player.audio.TransportBudget
import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.source.PcmIngressResult
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.regime.ModulatorCostPolicy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Producer thread + ring buffer pipeline for DSD byte sources.
 *
 * Parallel to [BufferedByteSourcePipeline][com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline]
 * for the integer bypass pipeline. Same doctrine: I/O latency fully decoupled
 * from pacing latency.
 *
 *   DsdByteSource → SwappableDsdByteSource → Producer Thread (-18) → PcmByteBuffer → BufferedDsdByteReader → Assembler
 *
 * The ring buffer stores DSD bytes interleaved (1 byte per channel per "frame",
 * bytesPerFrame = channelCount). Producer interleaves on write, consumer
 * de-interleaves on read. Byte-level work — negligible CPU even at DSD256.
 *
 * **Decode buffer doctrine:** Float and integer pipelines use a 10-second target
 * capped at 2 MB (TransportBudget.MAX_DECODE_BUFFER_BYTES). DSD applies a 1-second
 * floor to close the protection-depth asymmetry at high DSD rates (DSD256 would
 * get only 0.74s from the 2 MB cap vs. ~5.9s for float at 44.1 kHz).
 */
object BufferedDsdByteSourcePipeline {

    private const val TAG = "BufferedDsdPipeline"

    /**
     * A prepared DSD pipeline ready for session use.
     *
     * @property source Session reads from this — backed by the ring buffer.
     * @property producerThread Start before session.
     * @property readyLatch Counts down when ring buffer has accumulated [minReadyFrames].
     */
    /**
     * The modulated reader's counters captured by the PRODUCER at the instant it releases the fill latch:
     * one immutable snapshot, so the pre-admission verdict divides
     * quantities of the same instant. Read after the latch, while the producer runs on, the live counters
     * would describe a later, larger fill than the one the elapsed time measured. [bytesProduced] is DSD
     * bytes per channel, as [ModulatingDsdByteReader.Diagnostics.bytesProduced].
     */
    data class FillSnapshot(
        val processNanos: Long,
        val decoderNanos: Long,
        val bytesProduced: Long,
        val decoderZeroReads: Long,
    )

    data class Pipeline(
        val source: DsdByteReader,
        val producerThread: Thread,
        val readyLatch: CountDownLatch,
        private val stopFlag: AtomicBoolean,
        val upstream: DsdByteReader,
        val buffer: PcmByteBuffer,
        private val pendingSeekTarget: AtomicLong,
        private val seekResultHolder: AtomicLong,
        private val seekLatch: AtomicReference<CountDownLatch?>,
        private val failureRef: AtomicReference<Throwable?> = AtomicReference(null),
        private val fillSnapshotRef: AtomicReference<FillSnapshot?> = AtomicReference(null),
        private val warmupSnapshotRef: AtomicReference<FillSnapshot?> = AtomicReference(null),
        /**
         * The fill target in DSD bytes per channel: the frames the producer must have buffered before
         * [readyLatch] releases (`minReadyFrames` at [wrap]). 0 for a hand-built pipeline.
         */
        val fillTargetFrames: Int = 0,
    ) {
        /**
         * The exception that ended the producer: the
         * typed cause of an early end, recorded BEFORE the producer closes the ring. Null while the
         * producer runs, after a graceful stop, and after a teardown-time close. For a pipeline over a
         * [ModulatingDsdByteReader] the consumer raises it as the modulator-stall error instead of
         * ending the track as a clean EOS.
         */
        val producerFailure: Throwable? get() = failureRef.get()

        /**
         * The counters the producer captured when it first released [readyLatch] (the fill, the end of
         * a short stream, or the producer's end), or null before any release and for an upstream that is
         * not a [ModulatingDsdByteReader]. First release wins: later releases do not overwrite it.
         */
        val fillSnapshot: FillSnapshot? get() = fillSnapshotRef.get()

        /**
         * The counters the producer captured when it had first produced
         * [ModulatorCostPolicy.WARMUP_EXCLUDE_NANOS] of audio: the unit's warm-up baseline, so the
         * pre-admission load can be measured over the fill EXCLUDING the warm-up. Null before that point
         * (a fill that ended sooner), and for an upstream that is not a [ModulatingDsdByteReader]. Captured
         * once, and never after the fill snapshot.
         */
        val warmupSnapshot: FillSnapshot? get() = warmupSnapshotRef.get()

        /**
         * The audio the fill target holds, in nanoseconds: [fillTargetFrames] bytes per channel at the
         * upstream's DSD rate (`bytes x 8 x 10^9 / dsdRateHz`, multiply-first in Long). 0 when unknown.
         */
        val fillAudioNanos: Long
            get() = ModulatedTimeline.nanosForBytes(fillTargetFrames.toLong(), upstream.dsdRateHz)

        /**
         * Elapsed nanoseconds from the producer's start to the release of [readyLatch], or `-1` while
         * unfilled (never started, or the latch has not been released in time, or the producer failed
         * before filling). Written ONLY by [startAndAwaitFill]; every other site that starts a pipeline
         * leaves it at `-1`, so a native or DoP pipeline reads as "not measured" rather than as a
         * fabricated figure. The modulated session family's first-fill cost
         * is consumed by the pre-admission verdict.
         */
        @Volatile
        var fillElapsedNanos: Long = -1L
            private set

        /**
         * Starts the producer thread and waits up to [timeout] for [readyLatch], measuring the time
         * between the two with [nanoClock]. Returns true when the latch released in time. The timing
         * is recorded only on a release: a timeout leaves [fillElapsedNanos] at `-1` (the caller keeps
         * its own proceed-or-fail policy, exactly as the native precedent did with the bare await).
         */
        fun startAndAwaitFill(
            timeout: Long,
            unit: TimeUnit,
            nanoClock: () -> Long = System::nanoTime,
        ): Boolean {
            val startedAt = nanoClock()
            producerThread.start()
            val released = readyLatch.await(timeout, unit)
            // A latch released by the producer's own failure is not a fill: no figure is fabricated.
            if (released && failureRef.get() == null) fillElapsedNanos = nanoClock() - startedAt
            return released
        }

        /** Request graceful stop. */
        fun requestStop() { stopFlag.set(true) }

        /**
         * Request stop and wait for the producer thread to exit.
         * Bounded to [timeoutMs] to avoid blocking the engine indefinitely.
         *
         * **Never-started fallback**:
         * if [producerThread] is still in `NEW` state (caller threw before
         * [Thread.start] was called, or between [wrap] and [Thread.start]),
         * the producer's `finally` block — which is the sole site that calls
         * `upstream.close()` — would never run. `join` on a NEW thread returns
         * immediately because `isAlive()` is false, and the upstream native
         * handle would leak. Detect that case and close [upstream] directly.
         *
         * **Cancellation hygiene for HTTP-backed sources:**
         * For a running producer, after setting [stopFlag] this calls
         * [upstream]`.close()` immediately to unblock any thread currently blocked
         * inside [upstream]`.readBytes()` on a network `read()`. For
         * [HttpDsdByteSource], `close()` invokes `NetworkInputStream.close()` →
         * `OkHttp Call.cancel()` → `read()` throws IOException within OkHttp's
         * cancellable window (<10 ms). Without this call, the producer thread
         * would remain blocked until the 30 s readTimeout fires — coordinator
         * teardown would stall for 30 s.
         *
         * For local [DsdByteSource], `close()` closes the underlying stream,
         * which is idempotent and safe to call before the producer exits
         * naturally.
         *
         * Idempotent on the DSD path: `DsdByteSource.close()`, its WavPack-DSD
         * override, and the HTTP variant are all idempotent per their contracts,
         * so a doubly-stopped pipeline (caller closes here + producer's finally
         * also runs) does not corrupt state.
         */
        fun stopAndJoin(timeoutMs: Long = 500) {
            requestStop()
            if (producerThread.state == Thread.State.NEW) {
                // Producer never started — its finally block will never execute.
                // Close upstream here so the native handle does not leak.
                try { upstream.close() } catch (_: Throwable) { /* idempotent */ }
                return
            }
            // Unblock any pending I/O in the producer thread immediately.
            // Producer's finally{} will also call upstream.close() — idempotent.
            try { upstream.close() } catch (_: Throwable) { /* idempotent */ }
            try { producerThread.join(timeoutMs) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }

        /**
         * Synchronous seek. Called from pacing thread via assembler → seekFn chain.
         *
         * Stores the seek target, creates a latch, and waits for the producer thread
         * to complete the seek on the upstream source. Returns the actual aligned
         * DSD byte offset per channel.
         */
        fun seekTo(dsdByteOffsetPerChannel: Long): Long {
            val latch = CountDownLatch(1)
            seekResultHolder.set(dsdByteOffsetPerChannel)  // default if timeout
            seekLatch.set(latch)
            pendingSeekTarget.set(dsdByteOffsetPerChannel)
            // Seek latency matches pre-pipeline behavior: DsdByteSource.seekTo() does
            // stream reopen + robustSkip, typically <100ms. The 2s timeout is a safety
            // net for stuck I/O — normal seeks complete well within this window.
            val completed = latch.await(2, TimeUnit.SECONDS)
            if (!completed) {
                android.util.Log.w("BufferedDsdPipeline",
                    "Seek latch timeout (2s) — returning requested offset as fallback")
            }
            return seekResultHolder.get()
        }
    }

    /**
     * Wrap [upstream] in a producer thread + ring buffer pipeline.
     *
     * @param upstream The DSD byte source to wrap. Ownership transfers to the pipeline.
     * @param channelCount Number of audio channels.
     * @param dsdRateHz DSD sample rate in Hz.
     * @param dsdRate Typed DSD rate enum, or null.
     * @param bufferCapacityFrames Ring buffer capacity in DSD byte-frames (1 byte/ch).
     *   Default: max(2MB-capped 10s, 1s floor). See decode buffer doctrine.
     * @param minReadyFrames Minimum frames buffered before readyLatch counts down.
     * @param threadName Name for the producer thread.
     */
    fun wrap(
        upstream: DsdByteReader,
        channelCount: Int,
        dsdRateHz: Long,
        dsdRate: DsdRate?,
        bufferCapacityFrames: Int = maxOf(
            TransportBudget.cappedDecodeBufferFrames((dsdRateHz / 8).toInt(), channelCount),
            (dsdRateHz / 8).toInt(),  // 1-second floor
        ),
        minReadyFrames: Int = minOf((dsdRateHz / 16).toInt(), bufferCapacityFrames / 2),
        threadName: String = "dsd-source-producer",
    ): Pipeline {
        val buffer = PcmByteBuffer(
            bytesPerFrame = channelCount,
            capacityFrames = bufferCapacityFrames,
        )

        val stopFlag = AtomicBoolean(false)
        val readyLatch = CountDownLatch(1)
        val pendingSeekTarget = AtomicLong(-1L)
        val seekResultHolder = AtomicLong(0L)
        val seekLatch = AtomicReference<CountDownLatch?>(null)
        val failureRef = AtomicReference<Throwable?>(null)
        // What the CONSUMER raises: the modulated family's every producer failure, a DSD-FILE reader's
        // non-Exception failures only. `failureRef` (the pipeline's diagnostics) records
        // them all.
        val surfacedFailureRef = AtomicReference<Throwable?>(null)
        val fillSnapshotRef = AtomicReference<FillSnapshot?>(null)
        val warmupSnapshotRef = AtomicReference<FillSnapshot?>(null)
        // DSD bytes per channel holding WARMUP_EXCLUDE_NANOS of audio (bytes x 8 x 1e9 / dsdRateHz = nanos).
        val warmupBytes = dsdRateHz * ModulatorCostPolicy.WARMUP_EXCLUDE_NANOS / 8_000_000_000L

        // Captures the modulated reader's counters once the warm-up span has been produced (first capture
        // wins; never after the fill snapshot, which would make it a post-fill figure).
        fun captureWarmup() {
            if (upstream is ModulatingDsdByteReader && warmupSnapshotRef.get() == null && fillSnapshotRef.get() == null) {
                val d = upstream.diagnostics()
                warmupSnapshotRef.compareAndSet(
                    null,
                    FillSnapshot(d.processNanos, d.decoderNanos, d.bytesProduced, d.decoderZeroReads),
                )
            }
        }

        // Releases the fill latch AFTER capturing the modulated reader's counters (first release wins),
        // so every reader of the latch sees the counters of the instant the fill was judged complete.
        fun releaseFill() {
            if (upstream is ModulatingDsdByteReader && fillSnapshotRef.get() == null) {
                val d = upstream.diagnostics()
                fillSnapshotRef.compareAndSet(
                    null,
                    FillSnapshot(d.processNanos, d.decoderNanos, d.bytesProduced, d.decoderZeroReads),
                )
            }
            readyLatch.countDown()
        }

        // 100ms read chunk
        val readChunkBytesPerCh = maxOf((dsdRateHz / 80).toInt(), 1024)
        val readBuf = ByteArray(readChunkBytesPerCh * channelCount)
        val writeBuf = ByteArray(readChunkBytesPerCh * channelCount)

        val thread = Thread({
            android.os.Process.setThreadPriority(-18)
            try {
                var totalBufferedFrames = 0L
                // If the consumer ring buffer is closed (e.g. a cancelled/superseded staged swap
                // closed the reader via cancelPendingSwap, or a stale-gen discard closed it via
                // SwappableDsdByteSource.tryCommitPending src.close()), the consumer is gone —
                // exit the producer so the finally block runs upstream.close() and the native
                // decoder handle is released. Without this guard the producer spins: reads
                // upstream, calls buffer.write(), gets Closed (breaks only the inner write loop),
                // loops back, re-reads upstream — decoding the entire track into a closed buffer
                // at thread priority -18 — then parks holding the native handle (orphan leak).
                var consumerClosed = false
                while (!stopFlag.get() && !consumerClosed) {
                    val seekTarget = pendingSeekTarget.getAndSet(-1L)
                    if (seekTarget >= 0) {
                        buffer.resetForSeek()
                        val actual = upstream.seekTo(seekTarget)
                        seekResultHolder.set(actual)
                        totalBufferedFrames = 0L
                        seekLatch.getAndSet(null)?.countDown()
                        Log.i(TAG, "Producer seek to byte $seekTarget → actual $actual — buffer reset")
                        continue
                    }

                    val actualBytesPerCh = upstream.readBytes(readBuf, readChunkBytesPerCh)

                    // H4 law + §SC6: Park on EOS. Post-EOS seek resumes production.
                    // DSD byte pipeline writes directly to buffer — no producer wrapper to reset.
                    if (actualBytesPerCh == 0 && upstream.isExhausted) {
                        buffer.signalEndOfStream()
                        releaseFill()
                        // Park on EOS until a post-EOS seek resumes production OR the consumer
                        // buffer is closed. The `!buffer.isClosed` guard closes the orphan window
                        // for a staged track shorter than the ring buffer: such a producer reaches
                        // this park during the staging window, and a cancelled/superseded swap that
                        // closes the buffer must release it here too (the write-path Closed exit
                        // cannot fire — there is no write in the park). Setting consumerClosed below
                        // makes the outer loop exit (→ finally → upstream.close()) without re-entering.
                        while (!stopFlag.get() && !buffer.isClosed) {
                            val postEosSeek = pendingSeekTarget.getAndSet(-1L)
                            if (postEosSeek >= 0) {
                                buffer.resetForSeek()
                                val actual = upstream.seekTo(postEosSeek)
                                seekResultHolder.set(actual)
                                totalBufferedFrames = 0L
                                seekLatch.getAndSet(null)?.countDown()
                                Log.i(TAG, "Post-EOS seek to byte $postEosSeek → actual $actual")
                                break
                            }
                            Thread.sleep(50)
                        }
                        if (buffer.isClosed) consumerClosed = true
                        continue
                    }
                    if (actualBytesPerCh == 0) {
                        Thread.sleep(1)
                        continue
                    }

                    for (i in 0 until actualBytesPerCh) {
                        for (ch in 0 until channelCount) {
                            writeBuf[i * channelCount + ch] = readBuf[ch * actualBytesPerCh + i]
                        }
                    }

                    // ---- Write with backpressure ----
                    // actualBytesPerCh == frames in ring buffer terms (bytesPerFrame = channelCount)
                    var framesWritten = 0
                    while (framesWritten < actualBytesPerCh && !stopFlag.get() && pendingSeekTarget.get() < 0) {
                        val framesToWrite = actualBytesPerCh - framesWritten
                        val offsetBytes = framesWritten * channelCount
                        val result = buffer.write(writeBuf, offsetBytes, framesToWrite)
                        when (result) {
                            is PcmIngressResult.Wrote -> framesWritten += result.frames
                            is PcmIngressResult.BufferFull -> Thread.sleep(1)
                            is PcmIngressResult.Closed -> {
                                // Consumer buffer closed — exit the outer loop so finally runs.
                                consumerClosed = true
                                break
                            }
                            else -> break
                        }
                    }

                    totalBufferedFrames += framesWritten
                    if (totalBufferedFrames >= warmupBytes) {
                        captureWarmup()
                    }
                    if (totalBufferedFrames >= minReadyFrames) {
                        releaseFill()
                    }
                }
            } catch (e: Throwable) {
                // Throwable, not Exception: an Error out of the native modulator or the decoder
                // (an UnsatisfiedLinkError, an AssertionError) must be RECORDED as the producer's failure,
                // or the finally below turns it into a clean end of stream and the track "completes".
                // A VirtualMachineError (out of memory, stack overflow) is recorded and still rethrown:
                // the process semantics of those are not this thread's to swallow.
                VoxLog.e(TAG, "$threadName failed: ${e.message}", e)
                // record the typed cause BEFORE the ring closes, so the consumer that sees
                // the close can tell a failure from an end. A teardown-time close (stop requested or
                // ring already closed) is not a failure and is not recorded.
                if (!stopFlag.get() && !buffer.isClosed) {
                    failureRef.set(e)
                    // An Error out of a DSD-FILE reader must not end as a clean, truncated end of stream (on main
                    // it escaped the thread; the widened catch must not turn it into a silent EOS). An Exception
                    // there keeps ending at the ring's end, as before - only the modulated family raises those.
                    if (upstream is ModulatingDsdByteReader || e !is Exception) surfacedFailureRef.set(e)
                }
                // CRITICAL: signal EOS on exception so consumer's isExhausted
                // becomes true. Without this, the session pacing loop hangs
                // forever: reads empty buffer, isExhausted=false, parks, retries.
                // close() ensures consumer sees failure immediately instead of
                // draining stale data before seeing EOS.
                try { buffer.signalEndOfStream() } catch (_: Exception) {}
                try { buffer.close() } catch (_: Exception) {}
                if (e is VirtualMachineError) throw e
            } finally {
                releaseFill()
                // Countdown any pending seek latch — prevents pacing thread from
                // blocking on a dead producer (Finding A: double-seek, Finding B: seek after EOS).
                seekLatch.getAndSet(null)?.countDown()
                // Signal EOS on graceful stop so the consumer's isExhausted becomes
                // reachable after stopAndJoin; without it the pacing loop starves for
                // up to 5s before erroring instead of completing cleanly.
                try { buffer.signalEndOfStream() } catch (_: Exception) {}
                upstream.close()
            }
        }, threadName)

        thread.priority = Thread.MAX_PRIORITY - 1

        val source = BufferedDsdByteReader(
            channelCount = channelCount,
            dsdRateHz = dsdRateHz,
            dsdRate = dsdRate,
            buffer = buffer,
            upstream = upstream, // Propagate upstream.isSeekable through the buffer layer
            // The consumer raises the modulated family's every producer failure and a DSD-file
            // reader's Errors; a DSD-file producer's Exception keeps its pre-existing
            // early-end behaviour byte-identical. The family is read from the upstream itself, so no wrap site
            // can forget to opt in.
            producerFailure = surfacedFailureRef,
            producerFailureMarker = if (upstream is ModulatingDsdByteReader) {
                ErrorCode.MODULATED_STALL_MARKER
            } else {
                ErrorCode.DSD_FILE_READ_FAILED_MARKER
            },
        )

        val pipeline = Pipeline(
            source = source,
            producerThread = thread,
            readyLatch = readyLatch,
            stopFlag = stopFlag,
            upstream = upstream,
            buffer = buffer,
            pendingSeekTarget = pendingSeekTarget,
            seekResultHolder = seekResultHolder,
            seekLatch = seekLatch,
            failureRef = failureRef,
            fillSnapshotRef = fillSnapshotRef,
            warmupSnapshotRef = warmupSnapshotRef,
            fillTargetFrames = minReadyFrames,
        )

        // Wire seek delegate — late-binding avoids circular reference at construction
        source.seekFn = { offset -> pipeline.seekTo(offset) }

        return pipeline
    }
}
