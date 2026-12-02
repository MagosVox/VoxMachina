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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.engine.gain.NormalizationLimit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Rite of the Returned Level, L5: the Charta boost disclosure words the two causes apart; the old line said "no valid peak
 * measurement" for a track that HAS a peak and is simply held at it (the corrected mislabel).
 *
 * TA1: [chartaBoostLimitLine] for every [NormalizationLimit]: NO_PEAK, PEAK_CEILING and HARDWARE_BOUND each have their own words
 *   (C3: the unit's bound is named "the hardware maximum", never the file's peak); NONE names nothing.
 * TA2: a track held at its own peak is never told it has no peak.
 * TA3: lock L5; the pre-existing mislabel at the Charta row.
 */
class ChartaBoostLimitLineTest {
    @Test
    fun `each cause has its own words and none names nothing`() {
        assertEquals("Boost withheld — no valid peak measurement", chartaBoostLimitLine(NormalizationLimit.NO_PEAK))
        assertEquals("Boost held at this track's own peak", chartaBoostLimitLine(NormalizationLimit.PEAK_CEILING))
        assertEquals("Boost held at the hardware maximum", chartaBoostLimitLine(NormalizationLimit.HARDWARE_BOUND))
        assertEquals("", chartaBoostLimitLine(NormalizationLimit.NONE))
        assertNotEquals(chartaBoostLimitLine(NormalizationLimit.NO_PEAK), chartaBoostLimitLine(NormalizationLimit.PEAK_CEILING))
    }
}
