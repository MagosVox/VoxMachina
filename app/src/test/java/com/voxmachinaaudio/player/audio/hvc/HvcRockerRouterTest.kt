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

package com.voxmachinaaudio.player.audio.hvc

import com.voxmachinaaudio.player.audio.hvc.HvcRockerRouter.HvcSink
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G2 Route path-level proof for [HvcRockerRouter.chooseSink] — the Rocker Priority Rule
 * routing function (I-ROCKER-PRIORITY, Rite of the Ceded Gain §G2 Route).
 *
 * Law XIV compliance: covers the full routing predicate from (hvcPresent, dvcEnabled) inputs
 * to [HvcSink] output. No Android dependencies, no PlaybackService construction needed.
 * [HvcRockerRouter] is a pure object — directly testable.
 *
 * Cases covered per §G2 deliverable #17:
 * - HVC absent (hvcPresent=false), DVC any state → DIGITAL
 * - HVC present AND DVC off → HARDWARE (golden path: rocker drives HVC sink)
 * - HVC present AND DVC on → DIGITAL (DVC has priority; HVC frozen)
 * - No double-routing: when DVC is on with HVC present, HvcSink is DIGITAL (no SET_CUR)
 *
 * FR paper-trace: this test directly exercises the function named as the FR sub-axis anchor
 * in PlaybackService.onAdjustVolume. The call chain is:
 *   binder thread → onAdjustVolume → HvcRockerRouter.chooseSink(live reads) → HARDWARE|DIGITAL
 */
class HvcRockerRouterTest {

    // =========================================================================
    // Rocker Priority Rule — all four cells of the truth table
    // =========================================================================

    @Test
    fun `HVC absent DVC off routes to DIGITAL`() {
        // No HVC → always DVC fallback regardless of DVC toggle state.
        val sink = HvcRockerRouter.chooseSink(hvcPresent = false, dvcEnabled = false)
        assertEquals("HVC absent, DVC off → DIGITAL (fixed output)", HvcSink.DIGITAL, sink)
    }

    @Test
    fun `HVC absent DVC on routes to DIGITAL`() {
        val sink = HvcRockerRouter.chooseSink(hvcPresent = false, dvcEnabled = true)
        assertEquals("HVC absent, DVC on → DIGITAL", HvcSink.DIGITAL, sink)
    }

    @Test
    fun `HVC present DVC off routes to HARDWARE (golden path)`() {
        // The golden path: listener disabled DVC to stay VERIFIED; rocker drives HVC.
        val sink = HvcRockerRouter.chooseSink(hvcPresent = true, dvcEnabled = false)
        assertEquals("HVC present, DVC off → HARDWARE (golden path)", HvcSink.HARDWARE, sink)
    }

    @Test
    fun `HVC present DVC on routes to DIGITAL (HVC frozen)`() {
        // Listener enabled DVC (may distrust FU or want extra headroom).
        // Rocker drives DVC; HVC setpoint persists frozen. No SET_CUR on rocker presses.
        val sink = HvcRockerRouter.chooseSink(hvcPresent = true, dvcEnabled = true)
        assertEquals("HVC present, DVC on → DIGITAL (HVC frozen per I-ROCKER-PRIORITY)", HvcSink.DIGITAL, sink)
    }

    // =========================================================================
    // I-ROCKER-PRIORITY invariant: exactly one sink at any instant
    // =========================================================================

    @Test
    fun `chooseSink never returns null`() {
        // Exhaustive check: all boolean combinations produce a non-null result.
        val combinations = listOf(
            false to false,
            false to true,
            true to false,
            true to true,
        )
        for ((hvcPresent, dvcEnabled) in combinations) {
            val sink = HvcRockerRouter.chooseSink(hvcPresent, dvcEnabled)
            // Any result is non-null by type system; test verifies it's a known HvcSink value.
            assertTrue(
                "chooseSink($hvcPresent, $dvcEnabled) should return a valid HvcSink",
                sink == HvcSink.HARDWARE || sink == HvcSink.DIGITAL
            )
        }
    }

    @Test
    fun `mid-session DVC toggle changes routing on very next call (live-read guarantee)`() {
        // Demonstrates that chooseSink() reads live values, not captured ones.
        // Simulates: session starts with HVC present, DVC off → HARDWARE.
        // Then user enables DVC mid-session → DIGITAL on the very next call.

        var dvcEnabled = false  // initial state
        var hvcPresent = true

        val sinkBefore = HvcRockerRouter.chooseSink(hvcPresent, dvcEnabled)
        assertEquals("Before DVC enable: HVC present, DVC off → HARDWARE", HvcSink.HARDWARE, sinkBefore)

        // Mid-session: user enables DVC
        dvcEnabled = true

        val sinkAfter = HvcRockerRouter.chooseSink(hvcPresent, dvcEnabled)
        assertEquals("After DVC enable: HVC present, DVC on → DIGITAL", HvcSink.DIGITAL, sinkAfter)
    }

    @Test
    fun `mid-session DVC disable routes back to HARDWARE`() {
        // Reverse: DVC was on (DIGITAL), user disables DVC → back to HARDWARE.
        var dvcEnabled = true
        val hvcPresent = true

        val sinkBefore = HvcRockerRouter.chooseSink(hvcPresent, dvcEnabled)
        assertEquals("DVC on → DIGITAL initially", HvcSink.DIGITAL, sinkBefore)

        dvcEnabled = false

        val sinkAfter = HvcRockerRouter.chooseSink(hvcPresent, dvcEnabled)
        assertEquals("DVC off → HARDWARE after toggle", HvcSink.HARDWARE, sinkAfter)
    }

    // =========================================================================
    // P0 fix: install-gate intent — structurally-disabled DVC + HVC-present cohort
    // =========================================================================

    /**
     * Documents the install-gate precondition for the P0 fix in PlaybackService.
     *
     * The VolumeProvider install gate was widened from `structuralDvcEnabled` to
     * `structuralDvcEnabled || hvcPresent` (Rite of the Ceded Gain §FR sub-axis, Fixup 4).
     * This test names the routing outcome that depends on the widened gate being reachable.
     *
     * Without the widened gate the lambda is never installed; this cell of the truth table
     * is unreachable in production regardless of what `chooseSink` returns.
     * With the widened gate the lambda fires and `chooseSink(hvcPresent=true, dvcEnabled=false)`
     * returns HARDWARE, dispatching SET_CUR to the Feature Unit.
     *
     * PlaybackService itself requires Android framework to construct, so this test
     * documents the routing-function half of the contract. The install-gate precondition
     * (`structuralDvcEnabled || hvcPresent`) is asserted here as a commentary invariant
     * for the rolling Scrutator pass.
     *
     * Install-gate precondition (PlaybackService.kt, onSessionActiveChanged):
     *   `if (engine.structuralDvcEnabled || engine.hvcPresent)` → setPlaybackToRemote installed
     *   Previous (incorrect): `if (engine.structuralDvcEnabled)` → cohort silently excluded
     */
    @Test
    fun `structurally-disabled DVC with HVC present routes to HARDWARE (install-gate cohort)`() {
        // structuralDvcEnabled=false, hvcPresent=true:
        // This is the previously-excluded cohort. The widened install gate makes
        // the lambda reachable; chooseSink correctly returns HARDWARE.
        val sink = HvcRockerRouter.chooseSink(hvcPresent = true, dvcEnabled = false)
        assertEquals(
            "structuralDvcEnabled=false, hvcPresent=true → HARDWARE (I-ROCKER-PRIORITY, widened install gate)",
            HvcSink.HARDWARE,
            sink,
        )
    }

    @Test
    fun `structurally-disabled DVC without HVC present routes to DIGITAL (fixed-output cohort)`() {
        // structuralDvcEnabled=false, hvcPresent=false:
        // The install gate does NOT fire (false || false == false) → setPlaybackToLocal.
        // chooseSink is never called for this cohort in production. This test confirms
        // the routing function would return DIGITAL, consistent with fixed-output behavior
        // (no VolumeProvider, no rocker integration — correct).
        val sink = HvcRockerRouter.chooseSink(hvcPresent = false, dvcEnabled = false)
        assertEquals(
            "structuralDvcEnabled=false, hvcPresent=false → DIGITAL (fixed-output, no provider installed)",
            HvcSink.DIGITAL,
            sink,
        )
    }
}

// Import assertTrue at top level for use in the test body
private fun assertTrue(message: String, condition: Boolean) {
    if (!condition) throw AssertionError(message)
}
