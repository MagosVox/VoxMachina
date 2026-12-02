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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.RateSwitchMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Concordant Postures, G1 (D12): [requestedRateFor], the ONE rule for the rate a per-track classify REQUESTS, now shared by
 * the queue bridge's cold start (`executeQueueStartTrack`) and its next-track prewarm (`classifyNextTrackRegime`), which kept two copies
 * under a "must match" comment before. Pure value-in, verdict-out; plain JVM. That both bridge sites CALL it is the source pin in
 * `AssemblyPolicySourceGrepTest`.
 */
class RequestedRateForTest {

    private val source = 96_000
    private val scan = 48_000

    /**
     * TA1 (what tested): [requestedRateFor] as a table over every [FidelityPolicy] value and every [RateSwitchMode]: WIDE answers the
     *   scan-time baseline with a null rate-switch mode and NEVER consults the mode source; every other policy answers the SOURCE rate for
     *   PROVEN, UAC1_PROVISIONAL and UAC2_PROVISIONAL (both provisional kinds stay on the source-rate arm: the Ancient Voice Coda) and the
     *   scan baseline for BASELINE_LOCKED, and echoes the mode it asked for. A source rate equal to the baseline answers that rate everywhere.
     * TA2 (user-observable): a Wide listener's tracks all play at the one output format they chose (never switched per track); a Source
     *   Matching or Bit Perfect listener's tracks play at their own rate on a DAC that can switch, and stay on the DAC's baseline on one that
     *   proved it cannot; and the next track's prewarmed format is the one the cold start would have built, so the gapless join is not
     *   refused as a "regime break".
     * TA3 (semantics): Concordant Postures G1 D12 (one `requestedRateFor` for the cold and prewarm copies; retires the "must match" comment);
     *   Chosen Measure I-3 (the Wide pair resolved from the scan baseline); Rite of the Ancient Voice Coda (`!= BASELINE_LOCKED` stays
     *   enum-agnostic).
     */
    @Test
    fun `the requested rate is the baseline under wide and the source rate elsewhere unless baseline-locked`() {
        for (policy in FidelityPolicy.entries) for (mode in RateSwitchMode.entries) {
            var asked = 0
            val got = requestedRateFor(policy, source, scan) { asked++; mode }
            if (policy == FidelityPolicy.WIDE) {
                assertEquals("$policy $mode", scan, got.rateHz)
                assertNull("$policy $mode: no rate switching under Wide", got.rateSwitchMode)
                assertEquals("$policy $mode: the mode source is never consulted", 0, asked)
            } else {
                assertEquals("$policy $mode", if (mode == RateSwitchMode.BASELINE_LOCKED) scan else source, got.rateHz)
                assertEquals("$policy $mode: the mode is echoed", mode, got.rateSwitchMode)
                assertEquals("$policy $mode: asked once", 1, asked)
            }
        }
        for (policy in FidelityPolicy.entries) for (mode in RateSwitchMode.entries) {
            assertEquals("$policy $mode: equal rates", scan, requestedRateFor(policy, scan, scan) { mode }.rateHz)
        }
    }
}
