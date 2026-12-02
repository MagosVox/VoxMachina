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

package com.voxmachinaaudio.player.data.loudness

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-A (Juris P1): the DSD decimator cutoff is a date that stands in for a schema column. It is set at merge
 * and release; between those moments it is a placeholder, and a placeholder that drifts into the future would keep every DSD loudness row stale forever.
 * Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class LoudnessMeasurementCutoffFenceTest {

    // TA1: reads LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS and System.currentTimeMillis() and asserts the cutoff is not after the wall clock, and not before
    //      TRUE_PEAK_CUTOFF_MS (the cutoff it mirrors was set earlier). A positive control evaluates the same comparison on a cutoff one day in the future and requires it to be refused,
    //      so the check is not a constant true. It fences "never in the future of a running build": a re-measure stamps measuredAtMs with the wall clock, so a cutoff ahead of the clock
    //      would leave every DSD row measured by the new decimator still "predating" it.
    // TA2: a listener's DSD tracks are re-measured once after the cascade ships and then left alone; they are never re-scanned in a loop, with the loudness scan burning battery and the
    //      gain figures flickering, because a release carried a date later than the day it was built.
    // TA3: F-UD-M (stored DSD loudness is re-measured in place); LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS KDoc "It must never lie in the future of a running build"; G2-A Juris P1.
    @Test
    fun `the DSD decimator cutoff is never in the future of a running build and not before the true-peak cutoff`() {
        val now = System.currentTimeMillis()
        val cutoff = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS
        assertTrue("DSD_DECIMATOR_CUTOFF_MS ($cutoff) lies after the wall clock ($now)", cutoff <= now)
        assertTrue(
            "DSD_DECIMATOR_CUTOFF_MS must not precede TRUE_PEAK_CUTOFF_MS",
            cutoff >= LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS,
        )
        val tomorrow = now + 24L * 60 * 60 * 1000
        assertTrue("positive control: a cutoff in the future is refused by the same comparison", !(tomorrow <= now))
    }
}
