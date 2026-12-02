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

package com.voxmachinaaudio.player.petition

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SilentPetitionGate] — Rite of the Silent Petition, G1. The pure threshold:
 * `audibleMs - baselineMs >= 3_600_000`, inclusive.
 * `memory/completed/campaign_rite_of_the_silent_petition.md` §1.3, §1.12, §6 I2.
 */
class SilentPetitionGateTest {

    /**
     * TA1 (what tested): Calls `SilentPetitionGate.hasCrossed(audibleMs, 0)` at 3_599_999 and at
     *   3_600_000; asserts false then true (inclusive boundary, baseline zero = a fresh install).
     *
     * TA2 (user-observable): A listener who has heard 59 min 59.999 s of audio under this version
     *   is not shown Play's card; at exactly one hour they become eligible — never before an hour
     *   of audible listening.
     *
     * TA3 (semantics): Preserves campaign §1.3 (one hour of cumulative audible playback) and §6 I2
     *   (threshold `sum - baseline >= 3_600_000L`, inclusive).
     */
    @Test
    fun `fresh install crosses at exactly one hour and not a millisecond before`() {
        assertFalse(SilentPetitionGate.hasCrossed(3_599_999L, 0L))
        assertTrue(SilentPetitionGate.hasCrossed(3_600_000L, 0L))
    }

    /**
     * TA1 (what tested): Calls `hasCrossed(audibleMs, baseline = 50 h)` at baseline + 3_599_999
     *   and baseline + 3_600_000; asserts false then true.
     *
     * TA2 (user-observable): A long-time listener (50 h already in the Sanctum when this version
     *   arrived) is asked after a FRESH hour under this version, not on the update-day open and
     *   not early.
     *
     * TA3 (semantics): Preserves campaign §1.12 (Q2 ruled (ii): a fresh hour from a per-version
     *   baseline) and §6 I2 (baseline subtraction).
     */
    @Test
    fun `existing install crosses one hour after its baseline, not one hour after zero`() {
        assertFalse(SilentPetitionGate.hasCrossed(FIFTY_HOURS_MS + 3_599_999L, FIFTY_HOURS_MS))
        assertTrue(SilentPetitionGate.hasCrossed(FIFTY_HOURS_MS + 3_600_000L, FIFTY_HOURS_MS))
    }

    /**
     * TA1 (what tested): Calls `hasCrossed(50 h, 50 h)` and `hasCrossed(50 h, 0)`; asserts false
     *   for the equal pair (zero fresh listening) and true for the raw lifetime sum against a zero
     *   baseline — so the baseline, not the raw lifetime sum, is what the gate compares.
     *
     * TA2 (user-observable): On the update-day open, a 50-hour listener whose baseline was just
     *   recorded sees no card.
     *
     * TA3 (semantics): Preserves campaign §1.12 ("Existing installs are not petitioned on
     *   update-day open") and §6 I2.
     */
    @Test
    fun `an equal sum and baseline is not crossed — update-day open shows nothing`() {
        assertFalse(SilentPetitionGate.hasCrossed(FIFTY_HOURS_MS, FIFTY_HOURS_MS))
        assertTrue(SilentPetitionGate.hasCrossed(FIFTY_HOURS_MS, 0L))
    }
}
