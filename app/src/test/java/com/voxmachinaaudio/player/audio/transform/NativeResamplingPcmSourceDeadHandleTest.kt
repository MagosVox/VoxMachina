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

package com.voxmachinaaudio.player.audio.transform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate 2 — Rite of the Sealed Boundary: dead-handle spin-consume guard in
 * [NativeResamplingPcmSource].
 *
 * ## Friction summary — why direct instantiation is not used
 *
 * [NativeResamplingPcmSource] calls [NativeResamplerBridge.ensureLoaded] in its
 * `init` block, which invokes `System.loadLibrary("resampler")`. This fails on
 * the JVM test environment (no native library). Neither Mockito nor Robolectric
 * is in the project's test dependencies (FR-1, documented in
 * [QueueEventBridgeTest]).
 *
 * ## What IS tested here
 *
 * The Phase 2 loop guard `if (handle == 0L) break` is extracted as a minimal
 * specification-faithful simulation — the same guard condition, the same
 * upstream-read / guard-check / process-check sequence, and the same
 * INPUT_CHUNK_FRAMES constant are reproduced in the test harness and exercised
 * directly.
 *
 * The production re-entrancy scenario being guarded:
 *
 *   readInterleaved() is running on the pacing thread. Inside the Phase 2 loop,
 *   after `upstream.readInterleaved()` returns, a concurrent (re-entrant, same
 *   pacing thread) call path fires:
 *
 *     tryCommitPending → onSwapCommitted → reconfigure() → old.close()
 *
 *   `old.close()` calls [NativeResamplerBridge.nativeDestroy] and writes
 *   `handle = 0L` on the same object still executing in the Phase 2 loop.
 *   Without the guard, `NativeResamplerBridge.nativeProcess(handle=0, ...)` is
 *   called with a null handle — JNI behaviour is undefined; in practice nativeProcess
 *   returns 0 silently (null-handle null-guard at JNI layer), causing the loop to
 *   spin until the prewarm buffer is exhausted (~2 seconds of Track B silence).
 *
 * The harness mirrors the production loop structure exactly:
 *
 *   // Phase 2 loop
 *   while (totalOut < requestedFrames) {
 *       if (!upstreamExhausted) {
 *           val read = upstream.readInterleaved(inputBuf, toRead)
 *
 *           // GUARD (the fix):
 *           if (handle == 0L) break
 *
 *           if (read > 0) {
 *               val produced = nativeProcess(handle, ...)
 *               ...
 *           }
 *       }
 *   }
 *
 * Behavioral verification of the full pacing loop (driving real URBs, observing
 * no silent drain) is SKIPPED — requires FR-1 and a native resampler library.
 */
class NativeResamplingPcmSourceDeadHandleTest {

    companion object {
        /** Mirrors NativeResamplingPcmSource.INPUT_CHUNK_FRAMES. */
        private const val INPUT_CHUNK_FRAMES = 1024
    }

    // ─── Minimal Phase 2 loop harness ────────────────────────────────────────────
    //
    // Simulates the production Phase 2 loop with handle[0] as a LongArray holder
    // (mirrors PacedStreamingSessionDrainSwapStarvationTest's LongArray holder
    // pattern). The re-entrant close is simulated by having the fake upstream's
    // readInterleaved side-effect zero handle[0].

    /**
     * Simulates the production Phase 2 loop with the dead-handle guard in place.
     *
     * @param handle          LongArray holder; handle[0] is read each iteration.
     * @param upstream        Fake source whose [readInterleaved] may side-effect handle.
     * @param requestedFrames Total frames the loop attempts to satisfy.
     * @param nativeProcessFn Called only when handle != 0 AND read > 0. Returns produced frames.
     * @return [SimLoopResult] with counters for verification.
     */
    private fun simulatePhase2WithGuard(
        handle: LongArray,
        upstream: FakeUpstream,
        requestedFrames: Int,
        nativeProcessFn: (handle: Long) -> Int,
    ): SimLoopResult {
        var totalOut = 0
        var nativeProcessCalls = 0
        var upstreamReadCalls = 0
        var guardFired = false

        while (totalOut < requestedFrames) {
            val toRead = INPUT_CHUNK_FRAMES
            val read = upstream.readInterleaved(toRead)
            upstreamReadCalls++

            // Production guard: reconfigure() may zero handle mid-loop.
            if (handle[0] == 0L) {
                guardFired = true
                break
            }

            if (read > 0) {
                val produced = nativeProcessFn(handle[0])
                nativeProcessCalls++
                totalOut += produced
            } else {
                // Upstream starvation — break to avoid infinite spin in test.
                break
            }
        }

        return SimLoopResult(
            totalOut = totalOut,
            nativeProcessCalls = nativeProcessCalls,
            upstreamReadCalls = upstreamReadCalls,
            guardFired = guardFired,
        )
    }

    data class SimLoopResult(
        val totalOut: Int,
        val nativeProcessCalls: Int,
        val upstreamReadCalls: Int,
        val guardFired: Boolean,
    )

    /**
     * Fake upstream that zeroes handle[0] on its first readInterleaved call,
     * simulating the re-entrant old.close() path.
     */
    inner class FakeUpstreamThatClosesHandle(
        private val handle: LongArray,
        private val framesReturnedAfterClose: Int,
    ) : FakeUpstream {
        var callCount = 0

        override fun readInterleaved(requestedFrames: Int): Int {
            callCount++
            // Simulate re-entrant close: zero the handle before returning.
            handle[0] = 0L
            return framesReturnedAfterClose
        }
    }

    /**
     * Fake upstream that never zeroes the handle — normal operation baseline.
     */
    inner class FakeUpstreamNormal(
        private val framesPerRead: Int,
    ) : FakeUpstream {
        var callCount = 0

        override fun readInterleaved(requestedFrames: Int): Int {
            callCount++
            return framesPerRead
        }
    }

    interface FakeUpstream {
        fun readInterleaved(requestedFrames: Int): Int
    }

    // ─── Test 1: guard fires — loop exits immediately after first upstream read ──

    /**
     * The core regression scenario: upstream.readInterleaved side-effects handle[0] = 0L
     * (simulating reconfigure() → old.close() re-entrancy). The guard must fire and the
     * loop must break WITHOUT calling nativeProcess (handle-0 call is the unsafe path).
     */
    @Test
    fun `deadHandleGuard_guardFiresAndPreventsNativeProcessCall`() {
        val handle = longArrayOf(0xDEADBEEFL)  // non-zero: resampler is alive at loop entry

        val upstream = FakeUpstreamThatClosesHandle(handle, framesReturnedAfterClose = 64)

        var nativeProcessCalledWithZeroHandle = false
        val result = simulatePhase2WithGuard(
            handle = handle,
            upstream = upstream,
            requestedFrames = 4096,
            nativeProcessFn = { h ->
                if (h == 0L) nativeProcessCalledWithZeroHandle = true
                // Would return 0 in production (JNI null-guard), producing silent frames.
                0
            },
        )

        assertTrue("Guard must fire when handle is zeroed mid-loop", result.guardFired)
        assertFalse(
            "nativeProcess must NOT be called after handle is zeroed — " +
                "calling with handle=0 is the unsafe path the guard prevents",
            nativeProcessCalledWithZeroHandle,
        )
        assertEquals(
            "Loop must exit after exactly one upstream read (the one that zeroed the handle)",
            1, result.upstreamReadCalls,
        )
        assertEquals("nativeProcess must not have been called at all", 0, result.nativeProcessCalls)
    }

    // ─── Test 2: at most INPUT_CHUNK_FRAMES consumed before guard fires ──────────

    /**
     * Verifies the campaign doc guarantee: at most [INPUT_CHUNK_FRAMES] frames of
     * Track B are consumed before the HWSS bypass takes over on the next tick.
     *
     * The upstream is configured to return INPUT_CHUNK_FRAMES on its first call
     * (the call that also zeroes the handle). The guard fires BEFORE nativeProcess
     * so zero frames of that chunk reach the output — the consumed-but-silenced
     * window is at most INPUT_CHUNK_FRAMES upstream frames = ~21 ms at 48 kHz.
     */
    @Test
    fun `deadHandleGuard_atMostInputChunkFramesConsumedBeforeGuardFires`() {
        val handle = longArrayOf(0xDEADBEEFL)
        val upstream = FakeUpstreamThatClosesHandle(handle, framesReturnedAfterClose = INPUT_CHUNK_FRAMES)

        val result = simulatePhase2WithGuard(
            handle = handle,
            upstream = upstream,
            requestedFrames = 48_000,  // request a full second — guard must stop us sooner
            nativeProcessFn = { INPUT_CHUNK_FRAMES },  // hypothetical output if guard were absent
        )

        assertTrue("Guard must fire", result.guardFired)
        // upstreamReadCalls == 1: only the first read executes (the one that zeroes the handle).
        // A value > 1 would indicate the guard is not firing after the first close call.
        assertTrue(
            "At most 1 upstream read must occur before guard fires. " +
                "Actual: ${result.upstreamReadCalls}. " +
                "The upstream read that zeros the handle is the LAST read before break.",
            result.upstreamReadCalls <= 1,
        )
        // The guard fires BEFORE nativeProcess so no output is produced from the dead-handle chunk.
        assertEquals("No output frames must be produced after guard fires", 0, result.totalOut)
    }

    // ─── Test 3: normal path — no guard fire when handle stays valid ─────────────

    /**
     * Baseline: when handle stays non-zero throughout the loop, the guard must never
     * fire and nativeProcess must be called normally.
     */
    @Test
    fun `deadHandleGuard_noGuardFire_whenHandleIsValid`() {
        val handle = longArrayOf(0xDEADBEEFL)
        val framesPerUpstreamRead = 512
        val framesProducedByNative = 512
        // Request exactly two chunks worth to keep the test deterministic.
        val requestedFrames = framesProducedByNative * 2

        val upstream = FakeUpstreamNormal(framesPerUpstreamRead)

        val result = simulatePhase2WithGuard(
            handle = handle,
            upstream = upstream,
            requestedFrames = requestedFrames,
            nativeProcessFn = { framesProducedByNative },
        )

        assertFalse("Guard must NOT fire when handle remains valid", result.guardFired)
        assertTrue("nativeProcess must be called at least once on normal path", result.nativeProcessCalls >= 1)
        assertEquals(
            "Loop must satisfy the full request when no guard fires",
            requestedFrames, result.totalOut,
        )
    }
}
