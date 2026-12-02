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

// MIRROR: copied from audio/source/SwappablePcmSource.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: imports heretical.source.{PcmFloatSource, BufferedPcmFloatSource}.
package com.voxmachinaaudio.player.heretical.source

import android.util.Log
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
 * Invariant: swap target must have identical sampleRateHz,
 * channelCount, and sourceBitDepth — same render regime.
 */
class SwappablePcmSource(initial: PcmFloatSource) : PcmFloatSource {

    private val current = AtomicReference(initial)

    // Generation-ownership flag for T14 immediate-cut path.
    @Volatile private var t14InFlightGeneration: Long = -1L

    fun armT14(generation: Long) {
        t14InFlightGeneration = generation
    }

    fun disarmT14(generation: Long) {
        if (t14InFlightGeneration == generation) {
            t14InFlightGeneration = -1L
        }
    }

    // ---- Pending swap state (§PS1 — single slot) ----

    private val pendingLock = Any()
    private var pendingSource: PcmFloatSource? = null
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
    override val sourceBitDepth: Int get() = current.get().sourceBitDepth
    override val isExhausted: Boolean
        get() = t14InFlightGeneration < 0L && current.get().isExhausted && !hasPendingSwap

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        val framesRead = current.get().readInterleaved(target, requestedFrames)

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
     */
    private fun tryCommitPending(): Boolean {
        var newSource: PcmFloatSource? = null
        var duration = 0L
        var cb: ((Long) -> Unit)? = null
        var staleCb: (() -> Unit)? = null
        var committed: Boolean? = null

        synchronized(pendingLock) {
            val src = pendingSource ?: return false

            val expected = pendingExpectedGeneration
            val genFn = pendingGenerationFn
            if (genFn != null && expected != genFn.invoke()) {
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
        }

        if (committed != true) {
            staleCb?.invoke()
            return false
        }

        val old = current.getAndSet(newSource!!)
        old.close()
        cb?.invoke(duration)
        return true
    }

    /**
     * Stage a deferred source swap. The current source continues to drain;
     * when it exhausts, the pending source auto-commits.
     *
     * §PS1: single pending slot. If a pending source already exists,
     * it is closed and replaced.
     *
     * §TR6(a) preventive guard: [expectedGeneration] and [generationFn] are required.
     * At commit time, if `generationFn() != expectedGeneration` the swap is discarded.
     */
    fun prepareSwap(
        newSource: PcmFloatSource,
        newDurationFrames: Long,
        expectedGeneration: Long,
        generationFn: () -> Long,
        onSwapCommitted: ((Long) -> Unit)? = null,
        onStaleGenDiscard: (() -> Unit)? = null,
    ) {
        synchronized(pendingLock) {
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

    /**
     * Atomically swap the underlying source. Closes the old source.
     * Immediate, proactive — no drain. Law T11.
     *
     * Cancels any pending drain-swap first to prevent stale pending from
     * auto-committing after this source exhausts.
     */
    fun swapSource(newSource: PcmFloatSource) {
        cancelPendingSwap()
        val old = current.getAndSet(newSource)
        old.close()
    }

    /** §SC6: Clear buffer EOS on current source. */
    fun clearBufferEos() {
        (current.get() as? BufferedPcmFloatSource)?.buffer?.resetForSeek()
    }

    /**
     * Close this source. Cancels any pending swap, then closes current.
     *
     * Precondition (L2): must be called only after the pacing loop has stopped.
     */
    override fun close() {
        cancelPendingSwap()
        current.get().close()
    }

    private companion object {
        private const val TAG = "HereticalSwappablePcmSource"
    }
}
