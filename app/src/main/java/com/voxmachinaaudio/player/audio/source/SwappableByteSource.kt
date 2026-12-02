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
import java.util.concurrent.atomic.AtomicReference

/**
 * Proxy [PcmByteSource] that allows drain-aware deferred source replacement.
 *
 * Integer-domain parallel to [SwappablePcmSource]. Same §PS1–PS7 doctrine.
 * Used in [PipelineDomain.INTEGER_PASSTHROUGH] sessions for gapless
 * track transitions without transport cycle.
 *
 * Thread safety: [readBytes] on pacing thread; [prepareSwap],
 * [cancelPendingSwap] on engine thread. [AtomicReference] for [current],
 * [pendingLock] for pending state.
 */
class SwappableByteSource(initial: PcmByteSource) : PcmByteSource {

    private val current = AtomicReference(initial)

    // Generation-ownership flag (queue.T13). Armed by QueueEventBridge.executeQueueImmediateCutSwap
    // on the T14 tap (synchronous, engine thread). Disarmed by the build coroutine's
    // try/finally (all execution-begun exit paths) plus a dead-Job rollback guard
    // in the bridge (for cancelled-scope launches that never execute the body).
    // The ownership check in disarmT14 clears the flag only if the caller is still the authoritative
    // owner, so a cancelled prior-generation coroutine's finally cannot
    // clobber a successor-generation arm.
    @Volatile private var t14InFlightGeneration: Long = -1L

    fun armT14(generation: Long) {
        t14InFlightGeneration = generation
    }

    fun disarmT14(generation: Long) {
        if (t14InFlightGeneration == generation) {
            t14InFlightGeneration = -1L
        }
    }


    private val pendingLock = Any()
    private var pendingSource: PcmByteSource? = null
    private var pendingDurationFrames: Long = 0L
    private var pendingExpectedGeneration: Long = -1L
    private var pendingGenerationFn: (() -> Long)? = null
    private var pendingOnStaleGenDiscard: (() -> Unit)? = null

    /**
     * Callback invoked on the pacing thread when a deferred swap commits.
     * Receives the pending track's duration in frames.
     *
     * §PS3: cleared before invoke. §PS4: must be non-blocking.
     */
    var onSwapCommitted: ((durationFrames: Long) -> Unit)? = null

    /** True if a deferred swap is staged but not yet committed. */
    val hasPendingSwap: Boolean get() = synchronized(pendingLock) { pendingSource != null }

    override val sampleRateHz: Int get() = current.get().sampleRateHz
    override val channelCount: Int get() = current.get().channelCount
    override val bitDepth: Int get() = current.get().bitDepth
    override val bytesPerSample: Int get() = current.get().bytesPerSample
    override val isExhausted: Boolean
        get() = t14InFlightGeneration < 0L && current.get().isExhausted && !hasPendingSwap

    override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
        val framesRead = current.get().readBytes(target, requestedFrames)

        // Drain-swap commit: current exhausted + pending staged → auto-commit (§PS3)
        if (framesRead == 0 && current.get().isExhausted) {
            val committed = tryCommitPending()
            if (committed) {
                // Source swapped — retry read from new source
                return current.get().readBytes(target, requestedFrames)
            }
        }
        return framesRead
    }

    /**
     * §PS3 — Capture, Clear, Invoke.
     * Returns true if a pending swap was committed, false if nothing was staged
     * or if the preventive generation guard discarded the pending swap as stale.
     *
     * Preventive guard (§TR6(a)): if a [pendingGenerationFn] is present and the
     * current generation no longer matches [pendingExpectedGeneration], the pending
     * source is closed and discarded without performing the physical swap. The
     * [pendingOnStaleGenDiscard] callback (if any) is invoked outside the lock.
     */
    private fun tryCommitPending(): Boolean {
        var newSource: PcmByteSource? = null
        var duration = 0L
        var cb: ((Long) -> Unit)? = null
        var staleCb: (() -> Unit)? = null
        var committed: Boolean? = null

        synchronized(pendingLock) {
            val src = pendingSource ?: return false

            val expected = pendingExpectedGeneration
            val genFn = pendingGenerationFn
            if (genFn != null && expected != genFn.invoke()) {
                // Unlike [cancelPendingSwap], the stale-discard path DOES clear
                // [onSwapCommitted] because the engine will re-register it on any
                // subsequent [prepareSwap]; stale-discard is terminal for this request,
                // whereas cancel is part of a multi-step cleanup where the engine may
                // re-register without a new [prepareSwap].
                staleCb = pendingOnStaleGenDiscard
                try { src.close() } catch (e: Exception) {
                    Log.w(TAG, "src.close() threw on stale-gen discard; possible resource leak", e)
                }
                pendingSource = null
                pendingDurationFrames = 0L
                onSwapCommitted = null
                pendingExpectedGeneration = -1L
                pendingGenerationFn = null
                pendingOnStaleGenDiscard = null
                committed = false
                return@synchronized
            }

            newSource = src
            duration = pendingDurationFrames
            cb = onSwapCommitted
            onSwapCommitted = null
            pendingDurationFrames = 0L
            pendingSource = null
            pendingExpectedGeneration = -1L
            pendingGenerationFn = null
            pendingOnStaleGenDiscard = null
            committed = true
            commitInFlight = true
        }

        if (committed != true) {
            staleCb?.invoke()
            return false
        }

        // The commit-in-flight flag (set inside the lock on the fresh decision) holds until the callback returns.
        try {
            val old = current.getAndSet(newSource!!)
            old.close()
            cb?.invoke(duration)
        } finally {
            synchronized(pendingLock) { commitInFlight = false }
        }
        return true
    }

    /** True from the fresh commit decision (inside [pendingLock]) until the commit callback has returned. */
    @Volatile private var commitInFlight: Boolean = false

    /** [commitInFlight], read without the lock (the bridge's bounded wait polls it). */
    val isCommitInFlight: Boolean get() = commitInFlight

    /**
     * Run [block] inside [pendingLock], handing it whether a commit
     * is in flight. The physical-swap decision in [tryCommitPending] is the linearization point: inside this block the
     * pending slot cannot be committed, so a caller may cancel it in place ([cancelPendingSwap] re-enters the lock).
     * Lock order is the caller's lock, then [pendingLock]; the commit callback still runs OUTSIDE it (§PS3).
     * [block] must not block.
     */
    fun <T> withCommitExcluded(block: (commitInFlight: Boolean) -> T): T =
        synchronized(pendingLock) { block(commitInFlight) }

    /**
     * Atomically swap the underlying source. Closes the old source.
     * Immediate, proactive — no drain. Law T11.
     *
     * Cancels any pending drain-swap first to prevent a stale pending source
     * from auto-committing after the new source exhausts (mirrors
     * [SwappablePcmSource.swapSource]).
     *
     * Production primitive for queue.T14 immediate cuts — the only swap path
     * used for transport-continuous cuts on integer-bypass sessions.
     */
    fun swapSource(newSource: PcmByteSource) {
        cancelPendingSwap()
        val old = current.getAndSet(newSource)
        old.close()
    }

    /**
     * Stage a deferred source swap. The current source continues to drain;
     * when it exhausts, the pending source auto-commits.
     *
     * §PS1: single pending slot. If a pending source already exists,
     * it is closed and replaced.
     *
     * §PS2: targetFrames is NOT extended here — only on commit.
     *
     * §TR6(a) preventive guard: [expectedGeneration] and [generationFn] are required.
     * At commit time, if `generationFn() != expectedGeneration` the swap is discarded
     * before the physical source pointer advances — closing the split-brain window.
     * The [onStaleGenDiscard] callback (optional) fires outside the lock on discard.
     *
     * @param newSource the next track's byte source (same transport regime)
     * @param newDurationFrames the next track's total duration from decoder truth (§PS5)
     * @param expectedGeneration the generation at SwapSource dispatch time (required)
     * @param generationFn live read of current coordinator generation (required)
     * @param onSwapCommitted callback invoked on the pacing thread at successful commit
     * @param onStaleGenDiscard optional callback invoked outside the lock on preventive discard
     */
    fun prepareSwap(
        newSource: PcmByteSource,
        newDurationFrames: Long,
        expectedGeneration: Long,
        generationFn: () -> Long,
        onSwapCommitted: ((Long) -> Unit)? = null,
        onStaleGenDiscard: (() -> Unit)? = null,
    ) {
        synchronized(pendingLock) {
            // §PS1: close existing pending if present (single slot)
            pendingSource?.close()
            pendingSource = newSource
            pendingDurationFrames = newDurationFrames
            pendingExpectedGeneration = expectedGeneration
            pendingGenerationFn = generationFn
            pendingOnStaleGenDiscard = onStaleGenDiscard
            if (onSwapCommitted != null) this.onSwapCommitted = onSwapCommitted
        }
    }

    /**
     * Cancel a staged swap. Closes and clears the pending source.
     * No frame accounting to unwind (§PS2 — extend on commit only).
     *
     * [onSwapCommitted] is intentionally NOT cleared here (L3 contract):
     * the engine re-registers the callback on each [prepareSwap] call.
     * The callback is only consumed (cleared) by [tryCommitPending] on commit.
     *
     * [pendingExpectedGeneration], [pendingGenerationFn], and [pendingOnStaleGenDiscard]
     * ARE cleared here: they are bound to the specific in-flight pending request and
     * are moot once that request is cancelled.
     *
     * Safe to call when no swap is pending (no-op).
     */
    fun cancelPendingSwap() {
        synchronized(pendingLock) {
            pendingSource?.close()
            pendingSource = null
            pendingDurationFrames = 0L
            pendingExpectedGeneration = -1L
            pendingGenerationFn = null
            pendingOnStaleGenDiscard = null
        }
    }

    /** §SC6: Clear buffer EOS on current source. */
    fun clearBufferEos() {
        (current.get() as? BufferedPcmByteSource)?.buffer?.resetForSeek()
    }

    /**
     * Close this source. Cancels any pending swap, then closes current.
     *
     * Precondition (L2): must be called only after the pacing loop has stopped.
     * If the pacing thread is in [readBytes] concurrently, a race between
     * [tryCommitPending] and [close] can produce a read-after-close.
     */
    override fun close() {
        cancelPendingSwap()
        current.get().close()
    }

    private companion object {
        private const val TAG = "SwappableByteSource"
    }
}
