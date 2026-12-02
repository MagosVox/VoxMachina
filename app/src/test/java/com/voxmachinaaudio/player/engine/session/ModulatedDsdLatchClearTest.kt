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

import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit G0 fixup - the in-lock structural-latch clear predicate of Guardrail 2
 * ([structuralLatchClearable]), including the creed's rate leg.
 *
 * The predicate is reified at package level because the call site (inside `executeCreateSession`'s
 * IO coroutine and `classificationInputLock`) is not constructible on a pure JVM; the race it
 * guards is provoked here by feeding it the values captured at assembly start and the values live
 * at the clear.
 */
class ModulatedDsdLatchClearTest {

    private val auto = DsdTransportOverride.DEFAULT

    private fun clearable(
        policy: FidelityPolicy,
        overrideLive: DsdTransportOverride = auto,
        overrideAtStart: DsdTransportOverride = auto,
        rateLive: DsdRate = DsdRate.DSD64,
        rateAtStart: DsdRate = DsdRate.DSD64,
    ): Boolean = structuralLatchClearable(policy, policy, overrideLive, overrideAtStart, rateLive, rateAtStart)
    // Chosen Measure G1: the first argument is `policyClassifiedUnder`; this file's rows are all "classified under the
    // live policy" (no flip), so it is passed as the same policy. The flip is proven in ChosenMeasureLatchClearTest.

    /**
     * TA1 (what tested): under MODULATED_DSD, when the live target rate differs from the rate
     *   captured at assembly start (DSD64 -> DSD128 between the capture and the in-lock clear), the
     *   predicate is false (the latch stays set) even though the transport override is unchanged;
     *   with the rate unchanged it is true.
     *
     * TA2 (user-observable): a listener who picks another DSD rate while the next track is being
     *   assembled gets that rate at the next track boundary, instead of the rebuild being silently
     *   forgotten and the old rate playing on.
     *
     * TA3 (semantics): the G0 Veritas finding F-7 (Logis P1-5 / Reductor P1-C) of the Rite of the
     *   Shaped Bit - the rate leg of the snapshot-equality predicate of the Rite of the Re-Guarded
     *   Seam G1 - and the HC1 monotonic-latch doctrine (`charter.B6`).
     */
    @Test
    fun `creed - a rate change between capture and the in-lock clear leaves the latch set`() {
        assertFalse(
            "rate changed mid-assembly under the creed must leave the latch set",
            clearable(FidelityPolicy.MODULATED_DSD, rateAtStart = DsdRate.DSD64, rateLive = DsdRate.DSD128),
        )
        assertTrue(
            "no rate change under the creed clears",
            clearable(FidelityPolicy.MODULATED_DSD, rateAtStart = DsdRate.DSD128, rateLive = DsdRate.DSD128),
        )
    }

    /**
     * TA1 (what tested): under the creed a stored Force* override that differs from the snapshot
     *   does NOT hold the latch (the transport axis is inert), and the override leg can never rescue a
     *   changed rate.
     *
     * TA2 (user-observable): a stored transport override a listener left behind never causes an
     *   endless rebuild loop while the creed plays.
     *
     * TA3 (semantics): the infinite-rebuild guard of the Rite of the Re-Guarded Seam G1 (the
     *   override collapses to Auto under a processor-chain-refusing posture).
     */
    @Test
    fun `creed - the inert transport axis neither holds nor rescues the latch`() {
        assertTrue(
            clearable(
                FidelityPolicy.MODULATED_DSD,
                overrideLive = auto,
                overrideAtStart = DsdTransportOverride.ForceDoP,
            ),
        )
        assertFalse(
            clearable(
                FidelityPolicy.MODULATED_DSD,
                overrideLive = DsdTransportOverride.ForceDoP,
                overrideAtStart = DsdTransportOverride.ForceDoP,
                rateAtStart = DsdRate.DSD64,
                rateLive = DsdRate.DSD256,
            ),
        )
    }

    /**
     * TA1 (what tested): BIT_PERFECT clears unconditionally (override and rate mismatches both
     *   ignored); WIDE and SOURCE_MATCHING clear when the live override equals the snapshot and
     *   ignore the rate; SOURCE_MATCHING does NOT clear on a mid-assembly override toggle.
     *   (Modified by Chosen Measure G1: the WIDE mid-assembly-toggle row is removed here, because under Wide the
     *   override is inert (I-2) and the call site passes the EFFECTIVE override on both sides; that composition is
     *   proven in ChosenMeasureLatchClearTest, `wide - an inert override edit never holds the latch`.)
     *
     * TA2 (user-observable): the Bit-Perfect and ordinary policies rebuild on a mid-assembly
     *   transport-override toggle exactly as before the creed existed; a rate setting that does not
     *   apply to them never cycles them.
     *
     * TA3 (semantics): invariant I9 (the sacred three byte-for-byte) and the G1 snapshot-equality
     *   predicate.
     */
    @Test
    fun `sacred three behave as before and ignore the rate`() {
        assertTrue(
            clearable(
                FidelityPolicy.BIT_PERFECT,
                overrideLive = auto,
                overrideAtStart = DsdTransportOverride.ForceDoP,
                rateAtStart = DsdRate.DSD64,
                rateLive = DsdRate.DSD512,
            ),
        )
        for (p in listOf(FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING)) {
            assertTrue("$p, no toggle, rate differs", clearable(p, rateAtStart = DsdRate.DSD64, rateLive = DsdRate.DSD256))
            if (p == FidelityPolicy.SOURCE_MATCHING) {
                assertFalse(
                    "$p, mid-assembly override toggle",
                    clearable(p, overrideLive = DsdTransportOverride.ForceDoP, overrideAtStart = auto),
                )
            }
        }
    }
}
