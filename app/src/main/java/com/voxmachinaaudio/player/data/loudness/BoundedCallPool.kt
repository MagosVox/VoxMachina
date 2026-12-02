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

package com.voxmachinaaudio.player.data.loudness

import android.util.Log
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * How one bounded call ended. Exactly one of five.
 */
internal sealed interface BoundedOutcome<out T> {
    /** The task returned in time; [value] is its result (null is a legitimate result). */
    class Completed<out T>(val value: T) : BoundedOutcome<T>

    /** The task threw [error] in time. A cancellation of the pool wait itself is [Cancelled], never this. */
    class Failed(val error: Throwable) : BoundedOutcome<Nothing>

    /**
     * The ceiling passed with the task still running. The ceiling is measured from the moment the task starts (from
     * submission if its thread has not yet marked a start: a scheduling gap, never a queue, because permits equal
     * threads). The caller is released; the task is abandoned: if it ever returns, what it built is discarded and never
     * published.
     */
    object TimedOut : BoundedOutcome<Nothing>

    /**
     * The caller's cancel flag was observed, or the waiting thread was interrupted (an interrupt is a cancel; the
     * interrupt flag is restored), while the task was still running. The task is abandoned as for [TimedOut]: its
     * thread and permit stay held until it returns. A task that had already finished is never reported as Cancelled:
     * its value (or error) is delivered, whatever the flag.
     */
    object Cancelled : BoundedOutcome<Nothing>

    /**
     * No permit was free, so the task was never started: a hand-off, never a queue. No verdict about the file; the
     * caller must charge nothing and move on.
     */
    object Rejected : BoundedOutcome<Nothing>
}

/** The abandonment flag a bounded task may consult to stop early. Set once, when the caller gives up on the task. */
internal class AbandonToken {
    private val flag = AtomicBoolean(false)

    /** True once the caller was released at the ceiling or by a cancel, without this task's result. */
    val isAbandoned: Boolean get() = flag.get()

    internal fun abandon() {
        flag.set(true)
    }
}

/**
 * Thrown by [BoundedPcmFloatSource] and caught by the accumulate loop: a bounded read ended without a frame count.
 * Stackless; these are control flow, not faults.
 */
internal sealed class BoundedCallException(message: String) : RuntimeException(message, null, false, false) {
    /** The read passed its ceiling: the loop ends STALLED. */
    class Stalled : BoundedCallException("bounded read passed its ceiling")

    /** The pool had no free permit: the loop ends with no verdict on the track. */
    class Rejected : BoundedCallException("bounded read rejected: pool refused")

    /** The caller was cancelled or interrupted while waiting. */
    class Cancelled : BoundedCallException("bounded read cancelled")
}

/**
 * The bounded-call helper of the measurement path: it runs one blocking
 * open, read or close on a dedicated pool so that the CALLER's wait ends at a ceiling (or at once on cancel) even if
 * the pool thread never returns. It lives at the measurement callers ([LoudnessMeasurementDecoder], the assay
 * driver) and never inside the playback source resolver, so playback's open path is untouched.
 *
 * **Opens and reads ([call]).**
 *  - Admission is a permit count equal to the pool's thread count: a call that finds no free permit is
 *    [BoundedOutcome.Rejected] at once (a hand-off, never a queue). Nothing ever queues behind stranded threads, so an
 *    admitted task always has a free thread. A permit is held for one call, not for a whole decode.
 *  - The caller waits with [Future.get] in [waitSliceMs] slices, checking its cancel flag between slices; the ceiling
 *    is measured on the injected clock from the moment the task starts (from submission until its thread has marked a
 *    start, which is a scheduling gap and never a queue, because permits equal threads). An [InterruptedException] is a
 *    cancel and the interrupt flag is restored.
 *  - Each call is a state machine (running, delivered, abandoned) decided by one compare-and-set. If the caller
 *    abandons a task and the task later returns, the late result goes to the call's `discardLate` on the pool
 *    thread, and is never published. A result that wins the race with the ceiling or a cancel is delivered, never
 *    dropped (the wait for it is uninterruptible, and a pending interrupt is restored afterwards).
 *  - An abandoned task holds its thread and its permit until it returns, and if it never returns, for the process life:
 *    that is the bounded loss: at most [poolSize] threads, after which new calls are Rejected until a
 *    stranded one returns.
 *
 * **Closes ([closeAsync], [closeStranded]).**
 *  - A normal close goes to a SEPARATE executor with a capped queue and is never awaited by the caller. At most
 *    [closeThreads] plus [closeQueueCap] closes are pending at once, and that sum is the leak bound. A close that does
 *    not fit is dropped, logged and counted ([droppedCloseCount]), never silently.
 *  - The byte-source close of an ABANDONED read never runs on that lane: for a native-handle source (WavPack-DSD, DST)
 *    it blocks in the handle registry's destroy until the stuck native read returns, which could hold a lane thread
 *    forever. It runs on a one-shot daemon thread, and at most [poolSize] such threads are alive at once (one per
 *    stranded read can exist, so the cap is the pool's thread count); past the cap the close is logged and leaked
 *    ([leakedStrandCloseCount]).
 *  - **What a close can and cannot unblock.** A byte-source close unblocks a read stuck in a JVM stream. It does NOT
 *    unblock a read stuck inside a native handle: that read, its pool thread, its permit and its decimator stay held
 *    until the native read returns, if it ever does. That is the stated residue of an abandoned native read, bounded by
 *    [poolSize] threads and by the charge ledger setting the file aside after three charged attempts. On the enrichment
 *    fingerprint path the bound is the terminal FAILED fingerprint row written on a stall (one attempt per file).
 *  - The PCM arm's producer thread (a [BufferedSourcePipeline] thread, not a pool thread) stuck in a native read is not
 *    interrupted by anything here: [BufferedSourcePipeline.Pipeline.stopAndJoin] gives up after 500 ms and leaves the
 *    thread; the consumer is released by its zero-frame ceiling. One thread and one native handle leak per such stall,
 *    bounded by the same three charged attempts per file.
 *
 * Not a general executor: the pools are daemon threads and idle threads time out, so a quiet process holds none.
 *
 * **Pool size.** One shared instance serves every measurement caller: up to six Backfill workers (the go-wide ceiling,
 * ScanGovernor.BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING), two queue workers (ScanGovernor's QUEUE_SCAN ceiling), one
 * enrichment decode (the fingerprint pass and the enrichment scanner share one exclusive slot) and one assay (the single
 * permit of AssayDecodeGate): ten calls in flight at most. Sixteen leaves six threads for stranded calls, two hostile
 * files at three charged attempts each. The pause beyond that is accepted.
 *
 * @param poolSize Threads (and permits) for opens and reads.
 * @param closeThreads Threads of the close executor.
 * @param closeQueueCap Capacity of the close executor's queue.
 * @param nanoTime Monotonic clock for the ceiling; injectable so a test runs in milliseconds.
 * @param waitSliceMs Length of one wait slice, which bounds the latency of a cancel.
 */
internal class BoundedCallPool(
    val poolSize: Int = DEFAULT_POOL_SIZE,
    val closeThreads: Int = DEFAULT_CLOSE_THREADS,
    val closeQueueCap: Int = DEFAULT_CLOSE_QUEUE_CAP,
    private val nanoTime: () -> Long = System::nanoTime,
    private val waitSliceMs: Long = DEFAULT_WAIT_SLICE_MS,
) {
    companion object {
        private const val TAG = "BoundedCallPool"

        /** Threads (and permits) of the shared pool; the arithmetic is in the class KDoc. */
        const val DEFAULT_POOL_SIZE = 16

        /** Close threads. A close that never returns strands one; two keep ordinary closes moving beside one stranded. */
        const val DEFAULT_CLOSE_THREADS = 2

        /** The close queue's capacity, and with [DEFAULT_CLOSE_THREADS] the leak bound: ten pending closes at most. */
        const val DEFAULT_CLOSE_QUEUE_CAP = 8

        /** Wait slice: a cancel is seen within this many milliseconds; short enough to be prompt, long enough to be cheap. */
        const val DEFAULT_WAIT_SLICE_MS = 25L

        private const val RUNNING = 0
        private const val DELIVERED = 1
        private const val ABANDONED = 2

        /** The process-wide pool every measurement caller shares. */
        val shared: BoundedCallPool by lazy { BoundedCallPool() }

        private fun daemonFactory(prefix: String): ThreadFactory {
            val n = AtomicInteger(0)
            return ThreadFactory { r -> Thread(r, "$prefix-${n.incrementAndGet()}").apply { isDaemon = true } }
        }
    }

    private val admission = Semaphore(poolSize)

    private val callExecutor = ThreadPoolExecutor(
        poolSize, poolSize, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(), daemonFactory("measure-bounded"),
    ).apply { allowCoreThreadTimeOut(true) }

    private val closeExecutor = ThreadPoolExecutor(
        closeThreads, closeThreads, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(closeQueueCap),
        daemonFactory("measure-bounded-close"), ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }

    private val strandCloseThreads = AtomicInteger(0)
    private val droppedCloses = AtomicInteger(0)
    private val leakedStrandCloses = AtomicInteger(0)

    /** Permits free right now (a test and diagnostic view of the pool's occupancy). */
    val freePermits: Int get() = admission.availablePermits()

    /** Normal-lane closes dropped because the close queue was full (logged each time). */
    val droppedCloseCount: Int get() = droppedCloses.get()

    /** Stranded-read closes leaked because [poolSize] one-shot close threads were already alive (logged each time). */
    val leakedStrandCloseCount: Int get() = leakedStrandCloses.get()

    /** One-shot stranded-read close threads alive right now (a test and diagnostic view). */
    val liveStrandCloseThreads: Int get() = strandCloseThreads.get()

    /**
     * Run [task] on the pool and wait for it, bounded.
     *
     * @param ceilingNs Longest the task may run, from the moment it starts.
     * @param cancelled The caller's cancel flag, read between wait slices.
     * @param discardLate Called on the pool thread with the result of a task that returned after being abandoned,
     *   so that whatever it built is closed and never published. Not called for a delivered result.
     * @param threadPriority When non-null, the [android.os.Process] priority the pool thread takes for the task and
     *   restores afterwards (a pool thread is reused, so it must not keep it).
     */
    fun <T> call(
        ceilingNs: Long,
        cancelled: () -> Boolean,
        discardLate: (T) -> Unit = {},
        threadPriority: Int? = null,
        task: (AbandonToken) -> T,
    ): BoundedOutcome<T> {
        if (!admission.tryAcquire()) return BoundedOutcome.Rejected
        val state = AtomicInteger(RUNNING)
        val token = AbandonToken()
        val started = AtomicBoolean(false)
        val startedNs = AtomicLong(0L)
        val submittedNs = nanoTime()
        val body = Callable<T?> {
            startedNs.set(nanoTime())
            started.set(true)
            val priorPriority = applyPriority(threadPriority)
            try {
                val value = try {
                    task(token)
                } catch (t: Throwable) {
                    if (!state.compareAndSet(RUNNING, DELIVERED)) {
                        Log.w(TAG, "abandoned bounded task ended in ${t.javaClass.simpleName}: ${t.message}")
                        return@Callable null
                    }
                    throw t
                }
                if (state.compareAndSet(RUNNING, DELIVERED)) {
                    value
                } else {
                    try {
                        discardLate(value)
                    } catch (t: Throwable) {
                        Log.w(TAG, "discarding a late bounded result failed: ${t.message}")
                    }
                    null
                }
            } finally {
                restorePriority(priorPriority)
                admission.release()
            }
        }
        val future: Future<T?> = callExecutor.submit(body)

        fun abandonOrDeliver(abandoned: BoundedOutcome<Nothing>): BoundedOutcome<T> {
            if (state.compareAndSet(RUNNING, ABANDONED)) {
                // Not future.cancel: a task cancelled before it started would never run its finally and would leak
                // its permit. An abandoned task still runs (a task may read the token and return early) and releases.
                token.abandon()
                return abandoned
            }
            // The task finished first: its result stands and is handed to the caller (who checks its own flags). The
            // wait is uninterruptible (the task is already past its last step, so it is brief): an interrupt is
            // remembered and restored, never allowed to drop a delivered value.
            var interrupted = false
            try {
                while (true) {
                    try {
                        @Suppress("UNCHECKED_CAST")
                        return BoundedOutcome.Completed(future.get() as T)
                    } catch (e: ExecutionException) {
                        return BoundedOutcome.Failed(e.cause ?: e)
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }

        while (true) {
            if (cancelled()) return abandonOrDeliver(BoundedOutcome.Cancelled)
            try {
                @Suppress("UNCHECKED_CAST")
                return BoundedOutcome.Completed(future.get(waitSliceMs, TimeUnit.MILLISECONDS) as T)
            } catch (_: TimeoutException) {
                // fall through to the ceiling check
            } catch (e: ExecutionException) {
                return BoundedOutcome.Failed(e.cause ?: e)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return abandonOrDeliver(BoundedOutcome.Cancelled)
            }
            val base = if (started.get()) startedNs.get() else submittedNs
            if (nanoTime() - base >= ceilingNs) return abandonOrDeliver(BoundedOutcome.TimedOut)
        }
    }

    /** Sets [priority] on the calling pool thread and returns the priority it held, or null if nothing was changed. */
    private fun applyPriority(priority: Int?): Int? {
        if (priority == null) return null
        return try {
            val prior = android.os.Process.getThreadPriority(android.os.Process.myTid())
            android.os.Process.setThreadPriority(priority)
            prior
        } catch (_: Throwable) {
            null
        }
    }

    private fun restorePriority(prior: Int?) {
        if (prior == null) return
        try {
            android.os.Process.setThreadPriority(prior)
        } catch (_: Throwable) {
        }
    }

    /**
     * Queue [close] on the close executor and return at once; the caller never waits for it. Returns true when the close
     * was queued. If the close queue is full the close is dropped, logged and counted ([droppedCloseCount]) and false is
     * returned (the leak bound, class KDoc). Never throws.
     */
    fun closeAsync(label: String, close: () -> Unit): Boolean {
        try {
            closeExecutor.execute {
                try {
                    close()
                } catch (t: Throwable) {
                    Log.w(TAG, "close of $label failed: ${t.message}")
                }
            }
            return true
        } catch (_: RejectedExecutionException) {
            val dropped = droppedCloses.incrementAndGet()
            Log.e(TAG, "close of $label dropped: the close queue is full (leak bound reached; $dropped dropped so far)")
            return false
        }
    }

    /**
     * Run the byte-source [close] of an ABANDONED read on a one-shot daemon thread, off the close lane (class KDoc: a
     * native-handle close can block until the stuck read returns). At most [poolSize] such threads are alive at once;
     * past that the close is logged and leaked ([leakedStrandCloseCount]), which is the stated bound. Never throws.
     */
    fun closeStranded(label: String, close: () -> Unit) {
        if (strandCloseThreads.incrementAndGet() > poolSize) {
            strandCloseThreads.decrementAndGet()
            val leaked = leakedStrandCloses.incrementAndGet()
            Log.e(TAG, "close of $label leaked: $poolSize stranded-read close threads are already alive ($leaked leaked so far)")
            return
        }
        try {
            Thread(
                {
                    try {
                        close()
                    } catch (t: Throwable) {
                        Log.w(TAG, "stranded close of $label failed: ${t.message}")
                    } finally {
                        strandCloseThreads.decrementAndGet()
                    }
                },
                "measure-bounded-strand-close",
            ).apply { isDaemon = true }.start()
        } catch (t: Throwable) {
            strandCloseThreads.decrementAndGet()
            val leaked = leakedStrandCloses.incrementAndGet()
            Log.e(TAG, "close of $label leaked: its thread could not start (${t.javaClass.simpleName}; $leaked leaked so far)")
        }
    }
}

/**
 * Closes what a pipeline built but never started: the producer thread that would close the upstream in its `finally`
 * never ran, so the upstream (its descriptor or native handle) and the buffer endpoint are closed here. Used for a
 * pipeline that a late return built after its caller left, and for one the caller cancelled before starting.
 */
internal fun discardUnstartedPipeline(p: BufferedSourcePipeline.Pipeline) {
    try {
        p.upstream.close()
    } catch (_: Exception) {
    }
    try {
        p.source.close()
    } catch (_: Exception) {
    }
}

/**
 * A [PcmFloatSource] whose every read is one bounded hand-off to [pool]: the decode loop's DSD chunk read
 * (about every 80 ms of audio) cannot hold the scan for longer than [ceilingNs]. The read runs on a pool thread
 * (at [readPriority] when set); the caller only waits. Each attempt reads into its own buffer, because a read that is
 * abandoned and returns late writes into it; the buffer is reused only while attempts complete.
 *
 * A read that does not return in time throws [BoundedCallException.Stalled]; a refused read throws
 * [BoundedCallException.Rejected]; a cancel or interrupt throws [BoundedCallException.Cancelled]; a read that threw
 * rethrows its error. Only the loop's own thread calls [readInterleaved] and [close] (reads are sequential, as the
 * wrapped source requires).
 *
 * **The close is split, and the rule is: the native decimator is closed only by the thread that last used it, never
 * while a read on it is in flight.** [close] is idempotent; [closeUnblock] and [closeLast] each run at most once.
 *  - [closeUnblock] (the byte source's close, safe across threads) is issued the moment a read is abandoned (ceiling or
 *    cancel), on a one-shot daemon thread ([BoundedCallPool.closeStranded]) and NEVER on the shared close lane, because
 *    for a native-handle byte source (WavPack-DSD, DST) it blocks until the stuck native read returns. With no read in
 *    flight at [close] it is queued on the normal close lane ([BoundedCallPool.closeAsync]) instead. Either way the
 *    caller never waits for it. It unblocks a read stuck in a JVM stream; it does NOT unblock one stuck inside a native
 *    handle.
 *  - [closeLast] (the native decimator's close; native, no I/O) runs INLINE on the caller at [close] when no read is in
 *    flight. When a read is still in flight at [close] (an abandoned one), it is deferred and run by that read's own pool
 *    thread when the read returns. A read that never returns leaves its decimator, its thread and its permit held: that
 *    leak is bounded by the pool's thread count, and is the stated residue.
 *
 * @param closeUnblock Closes the byte source only.
 * @param closeLast Closes the native decimator only.
 */
internal class BoundedPcmFloatSource(
    private val inner: PcmFloatSource,
    private val pool: BoundedCallPool,
    private val ceilingNs: Long,
    private val cancelled: () -> Boolean,
    private val readPriority: Int?,
    private val label: String,
    private val closeUnblock: () -> Unit,
    private val closeLast: () -> Unit,
) : PcmFloatSource {
    override val sampleRateHz: Int get() = inner.sampleRateHz
    override val channelCount: Int get() = inner.channelCount
    override val sourceBitDepth: Int get() = inner.sourceBitDepth
    override val isExhausted: Boolean get() = inner.isExhausted

    private var attemptBuf: FloatArray = FloatArray(0)

    /** Reads submitted and not yet finished on a pool thread (an abandoned read counts until it returns). */
    private val inFlight = AtomicInteger(0)
    private val closeRequested = AtomicBoolean(false)
    private val decimatorClosed = AtomicBoolean(false)
    private val unblockIssued = AtomicBoolean(false)

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        val samples = requestedFrames * channelCount
        if (attemptBuf.size < samples) attemptBuf = FloatArray(samples)
        val buf = attemptBuf
        inFlight.incrementAndGet()
        return when (
            val outcome = pool.call(
                ceilingNs = ceilingNs,
                cancelled = cancelled,
                threadPriority = readPriority,
            ) { token ->
                try {
                    if (token.isAbandoned) 0 else inner.readInterleaved(buf, requestedFrames)
                } finally {
                    inFlight.decrementAndGet()
                    // The last user closes the decimator: if a close was requested while this read was in flight,
                    // this (the stranded read's own) thread does it now.
                    closeDecimatorIfDue()
                }
            }
        ) {
            is BoundedOutcome.Completed -> {
                val frames = outcome.value
                if (frames > 0) System.arraycopy(buf, 0, target, 0, frames * channelCount)
                frames
            }
            is BoundedOutcome.Failed -> throw outcome.error
            BoundedOutcome.TimedOut -> {
                attemptBuf = FloatArray(0) // the abandoned read still owns the old buffer
                unblockStranded()
                throw BoundedCallException.Stalled()
            }
            BoundedOutcome.Cancelled -> {
                attemptBuf = FloatArray(0)
                unblockStranded()
                throw BoundedCallException.Cancelled()
            }
            BoundedOutcome.Rejected -> {
                inFlight.decrementAndGet() // the task never ran
                throw BoundedCallException.Rejected()
            }
        }
    }

    /** Close the byte source of an abandoned read, once, off the close lane (class KDoc). */
    private fun unblockStranded() {
        if (unblockIssued.compareAndSet(false, true)) {
            pool.closeStranded("$label byte source") { closeUnblock() }
        }
    }

    private fun closeDecimatorIfDue() {
        if (closeRequested.get() && inFlight.get() == 0 && decimatorClosed.compareAndSet(false, true)) {
            try {
                closeLast()
            } catch (_: Throwable) {
            }
        }
    }

    override fun close() {
        if (!closeRequested.compareAndSet(false, true)) return
        if (inFlight.get() == 0) {
            // No read in flight: the native decimator is freed here, inline (no I/O); only the byte-source close goes
            // to the close lane, and only if an abandoned read has not already issued it.
            closeDecimatorIfDue()
            if (unblockIssued.compareAndSet(false, true)) {
                pool.closeAsync("$label byte source") { closeUnblock() }
            }
        } else {
            // A read is still in flight, so it was abandoned: unblock it off the lane (a no-op if already issued); its
            // own thread closes the decimator when it returns.
            unblockStranded()
            closeDecimatorIfDue()
        }
    }
}
