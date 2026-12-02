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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.isHeretical
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Penitent Gate 2 — path-level proof artifact (Compact Law XIV).
 *
 * ## Design choice: predicate test, not service integration test
 *
 * The spec offers two variants:
 * 1. A service integration test asserting that `applyFidelityPolicy(PENITENT, persist=false)`
 *    from `outputOwner == Usb` invokes `flipUsbToHeretical()`.
 * 2. A `FidelityPolicyHereticalPredicateTest` asserting the `isHeretical()` predicate
 *    returns the correct values for all five enum members.
 *
 * The integration test requires Robolectric and the `PlaybackService` harness. At Gate 2
 * there is no established Robolectric test for `PlaybackService` that constructs the full
 * service with `OutputOwner` state machine wired — the service integration test suite
 * referenced in campaign §VI does not yet exist and building it from scratch would exceed
 * Gate 2 scope. The predicate IS the load-bearing surface: every heretical policy branch
 * in `applyFidelityPolicy` calls `policy.isHeretical()` — if the predicate is wrong, the fork is
 * wrong. Testing the predicate is the tightest, most direct proof that Gate 2's fork
 * consolidation is correct.
 *
 * **Self-audit declaration (Compact Part IX contract):** predicate variant, not service
 * integration variant. Rationale recorded here and in the self-audit table.
 *
 * ## What is asserted
 *
 * Campaign §III.F names the fork semantics: "WIDE → PENITENT (or any sacred-three → PENITENT):
 * the existing `OutputOwner` flip machinery (`Usb → ReleasingUsb → None → Heretical`) handles
 * this because `isHeretical()` returns true for PENITENT." This test witnesses that claim
 * directly — five assertions, one per [FidelityPolicy] value.
 *
 * Companion test: [FidelityPolicyEnumExhaustivenessTest] witnesses the engine-side defensive
 * guards for `PENITENT`.
 */
class PlaybackServicePenitentForkTest {

    @Test
    fun `isHeretical returns true for HERETICAL`() {
        assertTrue(
            "HERETICAL must route to the heretical pipeline — isHeretical() must be true",
            FidelityPolicy.HERETICAL.isHeretical(),
        )
    }

    @Test
    fun `isHeretical returns true for PENITENT`() {
        assertTrue(
            "PENITENT must route to the heretical pipeline — isHeretical() must be true " +
                "(campaign §III.F: the OutputOwner flip handles PENITENT because isHeretical() " +
                "returns true for it)",
            FidelityPolicy.PENITENT.isHeretical(),
        )
    }

    @Test
    fun `isHeretical returns false for WIDE`() {
        assertFalse(
            "WIDE must route to the USB engine — isHeretical() must be false",
            FidelityPolicy.WIDE.isHeretical(),
        )
    }

    @Test
    fun `isHeretical returns false for SOURCE_MATCHING`() {
        assertFalse(
            "SOURCE_MATCHING must route to the USB engine — isHeretical() must be false",
            FidelityPolicy.SOURCE_MATCHING.isHeretical(),
        )
    }

    @Test
    fun `isHeretical returns false for BIT_PERFECT`() {
        assertFalse(
            "BIT_PERFECT must route to the USB engine — isHeretical() must be false",
            FidelityPolicy.BIT_PERFECT.isHeretical(),
        )
    }

    /**
     * TA1 (what tested): [FidelityPolicy.MODULATED_DSD].isHeretical() is false.
     *
     * TA2 (user-observable): selecting the creed keeps playback on the USB DAC engine - it must
     *   never fork to the Android audio stack (speaker / Bluetooth / shared USB).
     *
     * TA3 (semantics): preserves campaign invariant I9 and `charter.I.2` - the fork predicate
     *   `isHeretical()` governs the wayward pair only; the fourth USB-engine value is USB.
     */
    @Test
    fun `isHeretical returns false for MODULATED_DSD`() {
        assertFalse(
            "MODULATED_DSD must route to the USB engine - isHeretical() must be false",
            FidelityPolicy.MODULATED_DSD.isHeretical(),
        )
    }

    /**
     * Exhaustiveness guard: if a seventh [FidelityPolicy] value is added without updating
     * [isHeretical], this test fails because the enum size changes.
     *
     * TA1 (what tested): the total enum count is exactly 6 (WIDE, SOURCE_MATCHING, BIT_PERFECT,
     *   MODULATED_DSD, HERETICAL, PENITENT).
     *
     * TA2 (user-observable): a new value that passes through the `isHeretical()` predicate
     *   without being classified would silently route a listener's playback to the wrong
     *   pipeline - this guard surfaces the regression before field deployment.
     *
     * TA3 (semantics): preserves the Wayward Rite fork discipline (`charter.I.2`) and the
     *   Rite of the Shaped Bit's closed enumeration (F-F).
     */
    @Test
    fun `FidelityPolicy has exactly 6 values -- exhaustiveness sentinel`() {
        val actual = FidelityPolicy.entries.size
        val expected = 6
        org.junit.Assert.assertEquals(
            "FidelityPolicy must have exactly $expected values. " +
                "Found $actual: ${FidelityPolicy.entries.toList()}. " +
                "If a new value was added, update isHeretical() in FidelityPolicy.kt and update " +
                "this sentinel count to match.",
            expected,
            actual,
        )
    }
}
