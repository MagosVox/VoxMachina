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

package com.voxmachinaaudio.player.audio.diagnostics

/**
 * The canary's two gate windows, in milliseconds, as named constants so a second reader of the same
 * gates (the modulator-cost watch) reads THESE values and cannot
 * drift from them. The canary's own defaults are these constants: no behaviour changed.
 */
object DistressCanaryGates {
    /** No distress verdict until this long after the first frame arrived (session-relative). */
    const val STARTUP_WINDOW_MS = 2_000L

    /** No distress verdict until this long after a seek silence delta (session-relative). */
    const val SEEK_WINDOW_MS = 2_000L
}

/**
 * CPU-distress canary for the DSD TRANSPORT subsection.
 *
 * Compound condition (all must hold for ≥3 consecutive seconds):
 * ```
 * distress :=
 *      RESERVOIR strategy active
 *   AND ≥ 2 seconds since first frame emitted (startup window passed)
 *   AND ≥ 2 seconds since last seek committed   (seek window passed)
 *   AND (starvation_silence delta > 0 since last sample)
 *   AND (late_chunks delta > 0 since last sample)
 *   AND (empty_reads delta > 0 since last sample)
 * ```
 *
 * Sits below the engine's existing 5-second sustained-starvation
 * stop-playback guard, so the canary fires *before* the engine gives up.
 *
 * **Time domain.** All time math is **session-relative milliseconds**,
 * read directly from `pacing.elapsedMs` (the session's `currentTimeMillis
 * - sessionStartMs` clock). The canary does NOT take a wall-clock
 * `nowMs` argument. The previous version did, which mixed wall-clock
 * (epoch) with `firstFrameArrivalMs` (session-relative) and silently
 * bypassed the startup window.
 *
 * **Session restarts** are detected via `pacing.elapsedMs` going
 * backward (a fresh session restarts the elapsed clock at zero). On
 * detection, all internal state is reset.
 *
 * **Seek detection** is internal: the canary watches
 * `transport.seekSilenceFrames` for non-zero deltas, which the engine
 * emits during the seek-induced silence gap. On detection the canary
 * refreshes its seek window timestamp and resets distress baselines so
 * the post-seek refill turbulence doesn't count as a distress signal.
 *
 * The three signals come from the pacing loop and the transport surface:
 * - `pacing.lateChunkCount`             (PacingDiagnostics)
 * - `pacing.emptyReadCount`             (PacingDiagnostics)
 * - `transport.starvationSilenceFrames` (TransportDiagnostics)
 *
 * Stateful — call [update] on every diagnostic emission. Pure Kotlin,
 * no Android dependencies, JVM-testable in isolation.
 */
class DistressCanary(
    private val sustainedThresholdMs: Long = 3_000L,
    private val startupWindowMs: Long = DistressCanaryGates.STARTUP_WINDOW_MS,
    private val seekWindowMs: Long = DistressCanaryGates.SEEK_WINDOW_MS,
) {
    private var distressedSinceMs: Long? = null

    private var prevLateChunks: Long = -1L
    private var prevEmptyReads: Long = -1L
    private var prevStarvationFrames: Long = -1L

    /** Last observed `transport.seekSilenceFrames`, used for delta detection. */
    private var prevSeekSilenceFrames: Long = -1L

    /** Session-relative ms of the last detected seek. 0 = no seek observed. */
    private var lastSeekSessionMs: Long = 0L

    /** Last observed `pacing.elapsedMs`, used for session-restart detection. */
    private var lastObservedElapsedMs: Long = 0L

    /**
     * Reset all internal state. Called automatically on session restart;
     * external callers don't normally need to invoke this.
     */
    fun reset() {
        distressedSinceMs = null
        prevLateChunks = -1L
        prevEmptyReads = -1L
        prevStarvationFrames = -1L
        prevSeekSilenceFrames = -1L
        lastSeekSessionMs = 0L
        lastObservedElapsedMs = 0L
    }

    /**
     * Sample the diagnostics surface and update the compound distress
     * state. Returns true iff the condition has held for at least
     * [sustainedThresholdMs] milliseconds of session-relative time.
     *
     * All time math is session-relative; the canary does not consume
     * a wall-clock argument.
     */
    fun update(diag: PlaybackDiagnostics): Boolean {
        val pacing = diag.pacing
        val transport = diag.transport

        // must be in RESERVOIR strategy.
        if (pacing == null || !pacing.isReservoirStrategy) {
            distressedSinceMs = null
            return false
        }

        val nowSessionMs = pacing.elapsedMs

        // Session restart detection: elapsedMs ran backward (or this is
        // the first sample for a new session). Reset all state.
        if (nowSessionMs < lastObservedElapsedMs) {
            reset()
        }
        lastObservedElapsedMs = nowSessionMs

        // startup window — at least N ms of session time since
        // the first frame arrived. Both values are session-relative.
        val firstFrameMs = pacing.firstFrameArrivalMs
        if (firstFrameMs == null || nowSessionMs - firstFrameMs < startupWindowMs) {
            distressedSinceMs = null
            return false
        }

        // Internal seek detection: watch transport.seekSilenceFrames for
        // any non-zero delta. The engine increments this counter during
        // the seek-induced silence gap, so a positive delta means a seek
        // committed since the last sample.
        val seekFrames = transport?.seekSilenceFrames ?: 0L
        val seekDeltaPositive = prevSeekSilenceFrames >= 0L && seekFrames > prevSeekSilenceFrames
        prevSeekSilenceFrames = seekFrames
        if (seekDeltaPositive) {
            // Refresh the seek window and reset distress baselines so
            // the post-seek refill turbulence isn't classified as
            // distress when the window expires.
            lastSeekSessionMs = nowSessionMs
            prevLateChunks = -1L
            prevEmptyReads = -1L
            prevStarvationFrames = -1L
            distressedSinceMs = null
            return false
        }

        // seek window — at least N ms since last detected seek.
        if (lastSeekSessionMs > 0L && nowSessionMs - lastSeekSessionMs < seekWindowMs) {
            distressedSinceMs = null
            return false
        }

        // Compute deltas. The first call after reset just snapshots and
        // returns false (no delta to compare against yet).
        val lateChunks = pacing.lateChunkCount
        val emptyReads = pacing.emptyReadCount
        val starvationFrames = transport?.starvationSilenceFrames ?: 0L

        if (prevLateChunks < 0L || prevEmptyReads < 0L || prevStarvationFrames < 0L) {
            prevLateChunks = lateChunks
            prevEmptyReads = emptyReads
            prevStarvationFrames = starvationFrames
            return false
        }

        val lateDelta = lateChunks - prevLateChunks
        val emptyDelta = emptyReads - prevEmptyReads
        val starvationDelta = starvationFrames - prevStarvationFrames

        prevLateChunks = lateChunks
        prevEmptyReads = emptyReads
        prevStarvationFrames = starvationFrames

        val distressActive = starvationDelta > 0 && lateDelta > 0 && emptyDelta > 0

        if (distressActive) {
            val since = distressedSinceMs ?: nowSessionMs.also { distressedSinceMs = it }
            return (nowSessionMs - since) >= sustainedThresholdMs
        } else {
            distressedSinceMs = null
            return false
        }
    }
}
