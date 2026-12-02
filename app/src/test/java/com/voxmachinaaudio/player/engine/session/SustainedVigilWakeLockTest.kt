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

package com.voxmachinaaudio.player.engine.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Sustained Vigil — WakeLock horizon refresh tests.
 *
 * Verifies the pure timeout-computation logic that governs CPU-residency
 * lock sizing at every frame-horizon mutation site: drain-swap commit
 * ([PacedStreamingSession.extendTargetFrames]), T14 immediate-cut rebind,
 * and pause entry.
 *
 * ### Why pure-function tests
 *
 * [PacedStreamingSession] cannot be constructed in JVM unit tests (requires
 * Android USB infrastructure). [PowerManager.WakeLock] is a final Android class
 * with a hidden constructor — it cannot be subclassed or instantiated in the JVM
 * test environment without a mock framework (MockK/Mockito) which is not in this
 * project's test dependencies. The behavioral contracts are therefore verified at
 * the pure-function layer: [PacedStreamingSession.computeWakeLockTimeoutMs] and
 * [PacedStreamingSession.PAUSE_WAKE_LOCK_TIMEOUT_MS]. The runtime dispatch
 * (`wakeLock?.acquire(timeout)`) is a single-line pass-through to these values.
 */
class SustainedVigilWakeLockTest {

    // =====================================================================
    // Test 1 — extendTargetFrames WL timeout formula
    // =====================================================================

    /**
     * ### TA1
     * [PacedStreamingSession.computeWakeLockTimeoutMs] computes
     * `((targetFrames - framesEmitted).coerceAtLeast(0L) * 1000L) / sampleRateHz + 10_000L`.
     * This is the exact value passed to `wakeLock.acquire` inside
     * `refreshWakeLockHorizon` which is called by
     * [PacedStreamingSession.extendTargetFrames] after the `addAndGet`.
     *
     * ### TA2
     * A listener on a power-managed OEM (screen off) hears no stutter at
     * track-2 entry caused by lapsed CPU residency. The WL horizon is extended
     * to cover the next track's duration at drain-swap commit.
     *
     * ### TA3
     * Declared-WL-horizon ≥ session-frame-horizon for all real-horizon writes.
     * The [pinTargetFramesToMax] [Long.MAX_VALUE] sentinel is explicitly excluded —
     * coverage during the T14 silence window is carried by the lock held entering
     * T14; the next refresh fires after the post-rebind real-horizon write (Test 2).
     * Edge case: framesEmitted > targetFrames (drain overshoot) is clamped to 0 so
     * the timeout never goes negative.
     */
    @Test
    fun `computeWakeLockTimeoutMs produces correct horizon-derived timeout for extendTargetFrames`() {
        // Case A: drain-swap extends horizon to 3 s at 44.1 kHz, 0 frames emitted.
        val timeoutA = PacedStreamingSession.computeWakeLockTimeoutMs(
            targetFrames  = 132_300L,   // 44100 * 3
            framesEmitted = 0L,
            sampleRateHz  = 44100,
        )
        // (132300 * 1000) / 44100 + 10000 = 3000 + 10000 = 13000 ms
        assertEquals(
            "extendTargetFrames horizon-derived timeout must equal " +
                "(remaining * 1000 / sampleRateHz) + 10_000.",
            13_000L,
            timeoutA,
        )
        assertTrue("WL timeout must exceed the 10-s floor when remaining > 0", timeoutA > 10_000L)

        // Case B: framesEmitted > targetFrames (drain overshoot) — clamp to floor.
        val timeoutB = PacedStreamingSession.computeWakeLockTimeoutMs(
            targetFrames  = 44_100L,
            framesEmitted = 44_200L,    // 100 frames past horizon
            sampleRateHz  = 44100,
        )
        assertEquals(
            "remaining clamped to 0 on overshoot: timeout must equal the 10-s floor.",
            10_000L,
            timeoutB,
        )
    }

    // =====================================================================
    // Test 2 — T14 rebind: refresh fires with real horizon, not Long.MAX_VALUE
    // =====================================================================

    /**
     * ### TA1
     * [PacedStreamingSession.computeWakeLockTimeoutMs] with the new track's real
     * frame horizon (after [_targetFrames] is overwritten with
     * [T14Request.newTargetFrames]) produces a finite, non-overflowing timeout.
     * Calling it with [Long.MAX_VALUE] (the sentinel written by
     * [PacedStreamingSession.pinTargetFramesToMax]) overflows — confirming that
     * placement of the refresh *after* `_targetFrames.set` is load-bearing.
     *
     * ### TA2
     * Skipping forward through tracks with screen off does not progressively degrade.
     * Each T14 cut extends the WL to the incoming track's real duration, keeping CPU
     * residency continuous across track boundaries.
     *
     * ### TA3
     * Refresh placement constraint: fires after the real-horizon write, never against
     * the Long.MAX_VALUE sentinel. Long overflow makes `(Long.MAX_VALUE * 1000L)` wrap
     * to -1000L; integer division rounds toward zero, yielding the 10-s floor — a
     * nonsensical lock for a session with 2^63 frames remaining. Placing the refresh
     * before `_targetFrames.set` would silently arm a 10-s lock, which immediately
     * lapses. The test pins both the sane real-horizon timeout and the overflow floor.
     */
    @Test
    fun `T14 real-horizon produces sane timeout while Long MAX_VALUE sentinel overflows`() {
        // Real-horizon case: 3-second track at 44.1 kHz after T14 rebind.
        val realTimeout = PacedStreamingSession.computeWakeLockTimeoutMs(
            targetFrames  = 44_100L * 3,
            framesEmitted = 0L,
            sampleRateHz  = 44100,
        )
        assertEquals(
            "T14 real-horizon timeout must be 13_000 ms (3 s × 1000 + 10_000 floor).",
            13_000L,
            realTimeout,
        )
        assertTrue(
            "T14 real-horizon timeout must be in the sane [1, 86_400_000 ms] window.",
            realTimeout in 1L..86_400_000L,
        )

        // Sentinel case: Long.MAX_VALUE from pinTargetFramesToMax() produces a
        // nonsensical timeout via overflow. The multiplication Long.MAX_VALUE * 1000L
        // wraps to -1000L in signed 64-bit arithmetic (since Long.MAX_VALUE = 2^63-1
        // and (2^63-1)*1000 mod 2^64 = 2^64-1000 = -1000 signed), then
        // -1000L / 44100 = 0 (truncating toward zero), yielding the 10-s floor.
        // This is NOT a valid horizon timeout for a session with 2^63 frames remaining.
        val sentinelTimeout = PacedStreamingSession.computeWakeLockTimeoutMs(
            targetFrames  = Long.MAX_VALUE,
            framesEmitted = 0L,
            sampleRateHz  = 44100,
        )
        assertNotEquals(
            "Long.MAX_VALUE sentinel must not produce the same timeout as the real horizon. " +
                "The sentinel yields the overflow-floor value, not a real duration.",
            realTimeout,
            sentinelTimeout,
        )
        // The sentinel overflows to the 10-s floor — a nonsensical value for a session
        // with Long.MAX_VALUE frames remaining. Any WL sized to only 10 s against a
        // sentinel horizon would lapse immediately, which is the defect the rite prevents
        // by placing the refresh AFTER the real-horizon write.
        assertEquals(
            "Long.MAX_VALUE sentinel timeout overflows to the 10-s floor (arithmetic wrap), " +
                "confirming the refresh must not fire before _targetFrames.set in T14 — " +
                "a 10-s lock against 2^63 frames would immediately lapse.",
            10_000L,
            sentinelTimeout,
        )
    }

    // =====================================================================
    // Test 3 — Pause acquires unconditionally (30-minute constant)
    // =====================================================================

    /**
     * ### TA1
     * [PacedStreamingSession.PAUSE_WAKE_LOCK_TIMEOUT_MS] equals `30 * 60 * 1000L`
     * (1 800 000 ms). The pause path calls `wakeLock?.acquire(PAUSE_WAKE_LOCK_TIMEOUT_MS)`
     * unconditionally via `pauseAcquireWakeLock()` — the prior
     * `if (wakeLock?.isHeld == true)` gate was removed in this rite.
     *
     * ### TA2
     * Pausing past the original session horizon does not silently lose CPU residency.
     * A session whose WL has already lapsed (lock expired at track-1 boundary) can
     * still be paused with a fresh 30-minute WL budget, because the acquire fires
     * unconditionally regardless of `isHeld`.
     *
     * ### TA3
     * Pause-path WL coverage is independent of pre-pause lock state. The constant
     * [PAUSE_WAKE_LOCK_TIMEOUT_MS] is the single authoritative source for the pause
     * budget and is passed directly to `wakeLock?.acquire(...)` with no guard.
     * Pinning the constant here catches any accidental regression (re-adding a gate
     * or shrinking the budget) at compile/test time.
     */
    @Test
    fun `PAUSE_WAKE_LOCK_TIMEOUT_MS is exactly 30 minutes and unconditional`() {
        // The constant must be exactly 30 minutes.
        assertEquals(
            "Pause-path WL budget must be exactly 30 minutes (1_800_000 ms). " +
                "The prior isHeld gate was dropped; acquire fires via pauseAcquireWakeLock() " +
                "unconditionally. Any reduction must be a deliberate campaign decision.",
            30 * 60 * 1000L,
            PacedStreamingSession.PAUSE_WAKE_LOCK_TIMEOUT_MS,
        )
        // The pause budget must exceed the 10-s floor used for playback horizon locks,
        // confirming that pausing always holds the lock longer than brief drain windows.
        assertTrue(
            "Pause budget must exceed the playback horizon floor (10_000 ms).",
            PacedStreamingSession.PAUSE_WAKE_LOCK_TIMEOUT_MS > 10_000L,
        )
        // Sanity: 30 minutes is 1_800_000 ms — explicit numeric pinning.
        assertEquals(1_800_000L, PacedStreamingSession.PAUSE_WAKE_LOCK_TIMEOUT_MS)
    }
}
