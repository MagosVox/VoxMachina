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

package com.voxmachinaaudio.player.audio.scrobble

/**
 * Tracks cumulative elapsed playback time in milliseconds and fires a callback
 * when the scrobble threshold is reached.
 *
 * Threshold: min(durationMs * 0.5, 240_000) ms — whichever is shorter (Last.fm standard).
 * If [durationMs] <= 0, only the 4-minute arm applies (threshold = 240_000 ms).
 *
 * [accumulateMs] is designed for inline hot-path use (~100 Hz from the pacing loop).
 * It is zero-allocation and zero-I/O. [onThresholdReached] is invoked synchronously
 * on the calling thread exactly once per tracker lifetime; the caller dispatches async
 * if needed.
 *
 * [onSeek] resets the accumulator but not the latch — a threshold already reached
 * is not un-reached by a seek.
 */
class ScrobbleThresholdTracker(
    durationMs: Long,
    private val onThresholdReached: () -> Unit,
) {
    /** Computed scrobble threshold in milliseconds. */
    val thresholdMs: Long = if (durationMs > 0) {
        minOf((durationMs * 0.5).toLong(), 240_000L)
    } else {
        240_000L
    }

    private var accumulatedMs: Long = 0L
    private var fired: Boolean = false

    /**
     * Accumulates [elapsedMs] of delivered playback time.
     * Fires [onThresholdReached] exactly once when the threshold is crossed.
     * Designed for inline hot-path calls — zero allocation, zero I/O.
     */
    fun accumulateMs(elapsedMs: Long) {
        if (fired) return
        accumulatedMs += elapsedMs
        if (accumulatedMs >= thresholdMs) {
            fired = true
            onThresholdReached()
        }
    }

    /**
     * Resets the accumulated time counter on a user-initiated seek.
     * Does not reset the latch — a threshold already reached remains reached.
     */
    fun onSeek() {
        accumulatedMs = 0L
    }
}
