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
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.dsd.DsdContinuationTicket
import com.voxmachinaaudio.player.audio.transform.unwrapConformWrappers
import java.util.concurrent.atomic.AtomicReference

/**
 * Proxy [PcmFloatSource] that allows source replacement mid-stream,
 * either immediately or via drain-aware deferred swap.
 *
 * The session's pacing loop reads through this proxy. Two swap modes:
 *
 * 1. **Immediate** ([swapSource]): Closes old source, installs new.
 *    Proactive, no drain. Law T11. Load-bearing T14 immediate-cut path.
 *
 * 2. **Deferred drain-swap** ([prepareSwap]): Stages pending source.
 *    Current source drains to exhaustion; on exhaustion + pending,
 *    auto-commits: close old, install new, fire [onSwapCommitted].
 *    Law §TR6, §PS1–PS3.
 *
 * Thread safety: [readInterleaved] on pacing thread; [prepareSwap],
 * [cancelPendingSwap], [swapSource] on engine thread.
 * [AtomicReference] ensures lock-free handoff for [current].
 * Pending state is guarded by @Synchronized on mutation methods.
 *
 * 3. **Staged continuation** ([stageContinuation]): a same-format gapless DSD join
 *    does NOT swap the ring. The outgoing track decimator producer keeps its ONE decimator and its ring, crosses to the
 *    incoming bytes beneath it, and records a track-boundary marker in the ring ([PcmFloatBuffer.placeBoundaryMarker]).
 *    This proxy holds the [DsdContinuationTicket] in a slot beside [pendingSource] (one pending request at a time) and
 *    keeps the request's duration, generation guard and callbacks in the SAME pending fields a deferred swap uses: the
 *    ticket asks them, lock-free, through [isStagedGenerationCurrent] at the producer's crossing. When its read reaches
 *    the marker it COMMITS the ticket: it consumes the marker (it does not getAndSet and does not close the ring) and
 *    runs the SAME callback chain a deferred swap runs, inside the read, so the session resampler reconfigure (a
 *    same-rate reconfigure retains its kernel) and the boundary placement see exactly the shape of an ordinary commit.
 *    [isCommitInFlight] is true from the producer CROSSING until that callback returns, [withCommitExcluded] covers it,
 *    and [cancelContinuation] is refused after the crossing. A ticket that can never commit (the ring is exhausted
 *    without a crossing) is DEAD: it resolves to a cold start through the request's discard callback (the `onDead` of
 *    [stageContinuation], held in [pendingOnStaleGenDiscard]) and this proxy then reads as exhausted.
 *
 * Invariant: swap target must have the identical channelCount (enforced here: [admitsSwapTarget],
 * [prepareSwap]); the sample rate may differ (the session resampler reconfigures at the commit).
 * Same transport regime: caller enforces via [TransitionFeasibility.SAME_RENDER_REGIME]
 * [com.voxmachinaaudio.player.engine.queue.TransitionFeasibility]. Under Wide every source is
 * conformed to the Wide wire (stereo, or mono on a DAC with no stereo alternate) before it reaches this proxy (`TransformationFactory.conformSwapSource`).
 */
class SwappablePcmSource(initial: PcmFloatSource) : PcmFloatSource {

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
    private var pendingSource: PcmFloatSource? = null
    private var pendingDurationFrames: Long = 0L
    // Volatile: a staged continuation's producer reads the guard pair lock-free at its crossing ([isStagedGenerationCurrent]).
    @Volatile private var pendingExpectedGeneration: Long = -1L
    @Volatile private var pendingGenerationFn: (() -> Long)? = null
    private var pendingOnStaleGenDiscard: (() -> Unit)? = null

    /**
     * Callback invoked on the pacing thread when a deferred swap commits.
     * Receives the pending track's duration in frames.
     *
     * §PS3: cleared before invoke. §PS4: must be non-blocking.
     */
    var onSwapCommitted: ((durationFrames: Long) -> Unit)? = null

    /** True if a deferred swap (a staged source or a staged continuation) is staged but not yet committed. */
    val hasPendingSwap: Boolean get() = synchronized(pendingLock) { pendingSource != null || ticket != null }

    // Staged continuation (a same-format gapless DSD join), written under [pendingLock], read lock-free.
    // The slot beside [pendingSource]: at most one of the two is ever set. Everything else about the request (duration,
    // generation guard, commit and discard callbacks) is held in the pending fields above.
    @Volatile private var ticket: DsdContinuationTicket? = null

    override val sampleRateHz: Int get() = current.get().sampleRateHz
    override val channelCount: Int get() = current.get().channelCount
    override val sourceBitDepth: Int get() = current.get().sourceBitDepth
    override val isExhausted: Boolean
        get() = t14InFlightGeneration < 0L && current.get().isExhausted && !hasPendingSwap

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        val framesRead = current.get().readInterleaved(target, requestedFrames)

        // Staged continuation: the read reached the ring boundary marker -> commit it and read on from the SAME
        // ring; or the ring is exhausted with a ticket that never crossed -> the ticket is dead (a cold start).
        if (framesRead == 0 && settleContinuation()) {
            return current.get().readInterleaved(target, requestedFrames)
        }

        // Drain-swap commit: current exhausted + pending staged → auto-commit (§PS3)
        if (framesRead == 0 && current.get().isExhausted) {
            val committed = tryCommitPending()
            if (committed) {
                // Source swapped — retry read from new source
                return current.get().readInterleaved(target, requestedFrames)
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
        // Locals populated inside the lock, used outside.
        var newSource: PcmFloatSource? = null
        var duration = 0L
        var cb: ((Long) -> Unit)? = null
        var staleCb: (() -> Unit)? = null
        // Tri-state: null = nothing staged, false = stale, true = fresh.
        var committed: Boolean? = null

        synchronized(pendingLock) {
            val src = pendingSource ?: return false

            // §TR6(a) preventive guard — check generation before physical swap.
            val expected = pendingExpectedGeneration
            val genFn = pendingGenerationFn
            if (genFn != null && expected != genFn.invoke()) {
                // Stale: discard without swapping. Capture staleCb, then clear.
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

            // Fresh: capture all shared values to locals, then clear.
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
            // Stale path: invoke discard callback outside the lock.
            staleCb?.invoke()
            return false
        }

        // Fresh path: close old current, install new source, invoke commit callback. The commit-in-flight flag
        // (set inside the lock on the fresh decision) holds until the callback returns; it is cleared in a finally.
        try {
            val old = current.getAndSet(newSource!!)
            old.close()
            cb?.invoke(duration)
        } finally {
            synchronized(pendingLock) { commitInFlight = false }
        }
        return true
    }

    /**
     * The consumer's zero read, settled against the staged continuation. Returns true when the ticket COMMITTED
     * (the marker was consumed and the callback chain has run: the caller reads on from the ring).
     *
     *  - The read position is AT a ring marker: with a crossed ticket, commit it (marker consumed, no ring swap, the
     *    SAME callback chain as a deferred swap, inside this read); with no crossed ticket the marker is stray - it is
     *    consumed, loudly, so the ring cannot stall at it, and the read goes on.
     *  - Else, with the ring exhausted and a ticket still staged: the ticket will never commit (the producer ended
     *    without crossing, or died) - it is abandoned (reader closed), cleared, and its discard callback runs outside
     *    the lock; this proxy then reads as exhausted and the track cold-starts.
     */
    private fun settleContinuation(): Boolean {
        val cur = current.get()
        val ring = (cur.unwrapConformWrappers() as? BufferedPcmFloatSource)?.buffer
        if (ring != null && ring.isAtBoundary) return commitContinuation(ring)
        if (ticket != null && cur.isExhausted) resolveDeadContinuation()
        return false
    }

    private fun commitContinuation(ring: PcmFloatBuffer): Boolean {
        var committing = false
        var duration = 0L
        var cb: ((Long) -> Unit)? = null
        synchronized(pendingLock) {
            val t = ticket
            if (t != null && t.isCrossed) {
                committing = true
                duration = pendingDurationFrames
                cb = onSwapCommitted
                onSwapCommitted = null
                // In flight BEFORE the ticket goes: [isCommitInFlight] reads the ticket first and the flag second, so a
                // reader never sees the ticket gone with the flag not yet set.
                commitInFlight = true
                ticket = null
                clearPendingLocked()
            }
            ring.consumeBoundary()
        }
        if (!committing) {
            Log.e(TAG, "Ring boundary marker with no crossed continuation staged - marker consumed, stream continues")
            return true
        }
        try {
            cb?.invoke(duration)
        } finally {
            synchronized(pendingLock) { commitInFlight = false }
        }
        return true
    }

    private fun resolveDeadContinuation() {
        var dead: (() -> Unit)? = null
        synchronized(pendingLock) {
            val t = ticket ?: return
            t.abandon()
            ticket = null
            onSwapCommitted = null
            dead = pendingOnStaleGenDiscard
            clearPendingLocked()
        }
        dead?.invoke()
    }

    /**
     * Stage a same-format gapless continuation. The request is held in the SAME pending fields a deferred swap
     * uses: [durationFrames] (the next track duration from decoder truth, §PS5), [expectedGeneration] with
     * [generationFn] (the §TR6(a) guard, which the ticket producer consults at its crossing through
     * [isStagedGenerationCurrent]), [onSwapCommitted] (runs on the pacing thread, inside the read, when the read reaches
     * the ring marker the producer places after the crossing - the same chain a deferred swap runs) and [onDead]
     * (the discard callback, held where a stale-generation discard has its own; it runs on the pacing thread, outside
     * every lock here, when the ticket can never commit). Single slot: a staged source or an uncrossed ticket already
     * here is cancelled (its reader closed). False - REFUSED - when a ticket here has already crossed.
     *
     * The caller stages here FIRST and on the producer host second: the ticket guard reads fields set by this call, so
     * a ticket the producer can see always has them.
     */
    fun stageContinuation(
        newTicket: DsdContinuationTicket,
        durationFrames: Long,
        expectedGeneration: Long,
        generationFn: () -> Long,
        onSwapCommitted: (Long) -> Unit,
        onDead: (() -> Unit)? = null,
    ): Boolean {
        return synchronized(pendingLock) {
            if (!cancelContinuationLocked()) return@synchronized false
            pendingSource?.close()
            pendingSource = null
            pendingDurationFrames = durationFrames
            pendingExpectedGeneration = expectedGeneration
            pendingGenerationFn = generationFn
            pendingOnStaleGenDiscard = onDead
            this.onSwapCommitted = onSwapCommitted
            ticket = newTicket
            true
        }
    }

    /**
     * The producer crossing guard for a staged continuation (the ticket crossGuard): the §TR6(a) generation the
     * request was staged under is still the live one. Lock-free (two volatile reads and the generation function, which
     * reads an atomic), so it is safe under the ticket monitor. False - fail closed - when nothing is staged.
     */
    fun isStagedGenerationCurrent(): Boolean {
        val fn = pendingGenerationFn ?: return false
        return fn() == pendingExpectedGeneration
    }

    /**
     * Cancel a staged continuation. Returns false - REFUSED, the ticket kept - once the producer has crossed: the bytes
     * already run through the one decimator, and the caller restarts the outgoing track cold. True when nothing was
     * staged or the uncrossed ticket was cancelled (its reader closed, unless [closeReader] is false: the caller withdraws a
     * ticket the producer never saw and still owns the reader).
     */
    fun cancelContinuation(closeReader: Boolean = true): Boolean =
        synchronized(pendingLock) { cancelContinuationLocked(closeReader) }

    /**
     * Cancel the staged ticket, if any, and with it the request in the pending fields (the commit callback too: it was bound to that request).
     * False - REFUSED, nothing cleared - when the ticket has crossed.
     */
    private fun cancelContinuationLocked(closeReader: Boolean = true): Boolean {
        val t = ticket ?: return true
        if (!t.cancel(closeReader)) return false
        ticket = null
        onSwapCommitted = null
        clearPendingLocked()
        return true
    }

    /** The ticket is moot (the live source was replaced or this proxy closed): abandon it, crossed or not. */
    private fun dropContinuation() {
        synchronized(pendingLock) {
            val t = ticket ?: return
            t.abandon()
            ticket = null
            onSwapCommitted = null
            clearPendingLocked()
        }
    }

    /** Close and clear the pending request slot and fields, under [pendingLock]. [onSwapCommitted] is the caller to decide. */
    private fun clearPendingLocked() {
        pendingSource?.close()
        pendingSource = null
        pendingDurationFrames = 0L
        pendingExpectedGeneration = -1L
        pendingGenerationFn = null
        pendingOnStaleGenDiscard = null
    }

    /** True from the fresh commit decision (inside [pendingLock]) until the commit callback has returned. */
    @Volatile private var commitInFlight: Boolean = false

    /**
     * A commit is in flight - read without the lock (the bridge bounded wait polls
     * it). For a staged continuation this is true from the producer CROSSING of a staged continuation (not only from the consumer
     * commit decision) until the commit callback has returned. The READ ORDER is load-bearing: the ticket first, the
     * flag second, against the writer flag-then-ticket order in [commitContinuation].
     */
    val isCommitInFlight: Boolean
        get() {
            val t = ticket
            return t?.isCrossed == true || commitInFlight
        }

    /** The staged continuation has CROSSED and not yet committed (the window of "Restart A cold"). */
    val isJoinCrossed: Boolean get() = ticket?.isCrossed == true

    /**
     * Run [block] inside [pendingLock], handing it whether a commit
     * is in flight (the fresh decision has been taken and the callback has not yet returned). The physical-swap
     * decision in [tryCommitPending] is the linearization point: inside this block the pending slot cannot be
     * committed, so a caller may cancel it in place ([cancelPendingSwap] re-enters the lock) and be sure the
     * swap never lands afterwards. Lock order is the caller lock, then [pendingLock], then (a staged continuation
     * only) the ticket monitor; this class takes no other lock while holding [pendingLock] (the generation
     * guard reads an atomic) except one: the reentrant [cancelPendingSwap] inside this block closes a ticket's reader,
     * which takes the network stream's monitor briefly; that monitor is a leaf (no path from it back to [pendingLock]), so
     * it cannot deadlock. And the commit callback still runs OUTSIDE it (§PS3). [block] must not block.
     */
    fun <T> withCommitExcluded(block: (commitInFlight: Boolean) -> T): T =
        synchronized(pendingLock) {
            val t = ticket
            if (t == null) {
                block(commitInFlight)
            } else {
                // The producer crosses under the ticket monitor: inside this block it cannot cross, so a cancel in the
                // block either wins (the ticket never crosses) or was already refused (the ticket is crossed).
                synchronized(t.monitor) { block(commitInFlight || t.isCrossed) }
            }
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
     * @param newSource the next track's source (same transport regime)
     * @param durationFrames the next track's total duration from decoder truth (§PS5)
     * @param expectedGeneration the generation at SwapSource dispatch time (required)
     * @param generationFn live read of current coordinator generation (required)
     * @param onSwapCommitted callback invoked on the pacing thread at successful commit
     * @param onStaleGenDiscard optional callback invoked outside the lock on preventive discard
     */
    fun prepareSwap(
        newSource: PcmFloatSource,
        newDurationFrames: Long,
        expectedGeneration: Long,
        generationFn: () -> Long,
        onSwapCommitted: ((Long) -> Unit)? = null,
        onStaleGenDiscard: (() -> Unit)? = null,
    ): Boolean {
        // Belt-and-braces (every policy): a target of another channel count is refused, untouched and NOT closed -
        // the caller owns it and takes the not-swappable path. Callers check [admitsSwapTarget] first, before any
        // side effect; this is the floor under them.
        if (!admitsSwapTarget(newSource)) return false
        synchronized(pendingLock) {
            // A crossed continuation owns the live stream; a source cannot be staged over it. An uncrossed one is cancelled.
            if (!cancelContinuationLocked()) return false
            // §PS1: close existing pending if present (single slot)
            pendingSource?.close()
            pendingSource = newSource
            pendingDurationFrames = newDurationFrames
            pendingExpectedGeneration = expectedGeneration
            pendingGenerationFn = generationFn
            pendingOnStaleGenDiscard = onStaleGenDiscard
            if (onSwapCommitted != null) this.onSwapCommitted = onSwapCommitted
        }
        return true
    }

    /**
     * True when [candidate] may replace the live source: the same channel count. The live read is what the
     * session's chain (the packer, the processors, the channel-bound stages) was built for, so a swap target of
     * another shape would be read as the wrong number of channels. The sample RATE is deliberately not compared:
     * the session's [HotSwappableResamplerSource] reconfigures to each target's rate at the commit.
     */
    fun admitsSwapTarget(candidate: PcmFloatSource): Boolean = candidate.channelCount == channelCount

    /**
     * Cancel a staged swap. Closes and clears the pending source.
     * No frame accounting to unwind (§PS2 — extend on commit only).
     *
     * [onSwapCommitted] is intentionally NOT cleared here on the plain pending-source branch:
     * the engine re-registers the callback on each [prepareSwap] call.
     * The callback is only consumed (cleared) by [tryCommitPending] on commit.
     * The TICKET branch (a staged same-format continuation) is the exception: [cancelContinuationLocked] clears
     * [onSwapCommitted] together with the request fields, because that callback was bound to the cancelled request. A
     * crossed ticket is REFUSED instead: nothing is cleared, and its commit keeps the duration and the callback.
     *
     * [pendingExpectedGeneration], [pendingGenerationFn], and [pendingOnStaleGenDiscard]
     * ARE cleared here: they are bound to the specific in-flight pending request and
     * are moot once that request is cancelled.
     *
     * Safe to call when no swap is pending (no-op).
     */
    fun cancelPendingSwap() {
        synchronized(pendingLock) {
            // A staged continuation is cancelled with its request fields (its commit callback too); a crossed one is
            // REFUSED and kept WITH those fields - its commit still needs the duration and the callback - see
            // [cancelContinuation].
            if (ticket != null) {
                cancelContinuationLocked()
            } else {
                clearPendingLocked()
            }
        }
    }

    /**
     * Atomically swap the underlying source. Closes the old source.
     * Immediate, proactive — no drain. Law T11.
     *
     * Cancels any pending drain-swap first (M1 audit fix) to prevent
     * stale pending from auto-committing after this source exhausts.
     *
     * Production primitive for queue.T14 transport-continuous immediate cuts
     * ([com.voxmachinaaudio.player.engine.queue.QueueCommand.ImmediateCutSwap]).
     * Under queue.T13 (amended), called only on Phase B commit to
     * install the new track's source, or on cold-start paths. The synchronous tap-time
     * silence install was removed; silence during Phase A is emitted by the native
     * worker's reservoir-empty `g_silence_pattern` fill while the pacing loop parks
     * under `t14InFlightGeneration`-gated `isExhausted`. Also used by the gapless
     * drain-swap infrastructure via [prepareSwap] + auto-commit.
     *
     * Retained as the load-bearing T14 immediate-cut path — the earlier
     * "backward compat" note is obsolete; this is the current production entry
     * for transport-continuous cuts on Float sessions.
     */
    fun swapSource(newSource: PcmFloatSource): Boolean {
        // The same floor [prepareSwap] has: a target of another channel count is refused, untouched and NOT closed (the
        // caller owns it), the live source stays, and nothing is cancelled. The T14 cut checks [admitsSwapTarget] before
        // its reservoir flush and acks Wedged (cold start); this is the floor beneath it.
        if (!admitsSwapTarget(newSource)) return false
        cancelPendingSwap()
        // The live source is replaced: a continuation that had crossed belongs to the ring being retired.
        dropContinuation()
        val old = current.getAndSet(newSource)
        old.close()
        return true
    }

    /** §SC6: Clear buffer EOS on current source. Prevents Phase 1 exit race after Phase 2 seek. */
    fun clearBufferEos() {
        // A Wide source is conformed to the Wide wire (stereo, or mono on a DAC with no stereo alternate) around its
        // buffered source, through any nesting of conform wrappers: unwrap them all to reach the buffer.
        (current.get().unwrapConformWrappers() as? BufferedPcmFloatSource)?.buffer?.resetForSeek()
    }

    /**
     * Close this source. Cancels any pending swap, then closes current.
     *
     * Precondition (L2): must be called only after the pacing loop has stopped.
     * If the pacing thread is in [readInterleaved] concurrently, a race
     * between [tryCommitPending] and [close] can produce a read-after-close.
     */
    override fun close() {
        cancelPendingSwap()
        dropContinuation()
        current.get().close()
    }

    private companion object {
        private const val TAG = "SwappablePcmSource"
    }
}
