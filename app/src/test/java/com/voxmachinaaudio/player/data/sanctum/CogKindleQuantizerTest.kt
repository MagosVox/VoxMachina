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

package com.voxmachinaaudio.player.data.sanctum

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [quantizeBpStreakToNotch].
 *
 * Verifies all threshold boundaries, saturation behaviour, and defensive handling
 * of inputs that should never occur in practice (negative streaks).
 *
 * Rite of the Kindled Cog — Phase 4.
 */
class CogKindleQuantizerTest {

    @Test fun streak_zero_maps_to_notch_zero() {
        assertEquals(0, quantizeBpStreakToNotch(0))
    }

    @Test fun streak_one_maps_to_notch_one() {
        assertEquals(1, quantizeBpStreakToNotch(1))
    }

    @Test fun streak_two_maps_to_notch_one_boundary() {
        // 2 is below the notch-2 threshold of 3.
        assertEquals(1, quantizeBpStreakToNotch(2))
    }

    @Test fun streak_three_maps_to_notch_two_boundary() {
        assertEquals(2, quantizeBpStreakToNotch(3))
    }

    @Test fun streak_five_maps_to_notch_two() {
        assertEquals(2, quantizeBpStreakToNotch(5))
    }

    @Test fun streak_six_maps_to_notch_three_boundary() {
        assertEquals(3, quantizeBpStreakToNotch(6))
    }

    @Test fun streak_ten_maps_to_notch_three() {
        assertEquals(3, quantizeBpStreakToNotch(10))
    }

    @Test fun streak_eleven_maps_to_notch_four_boundary() {
        assertEquals(4, quantizeBpStreakToNotch(11))
    }

    @Test fun streak_twenty_maps_to_notch_four() {
        assertEquals(4, quantizeBpStreakToNotch(20))
    }

    @Test fun streak_twentyone_maps_to_notch_five_boundary() {
        assertEquals(5, quantizeBpStreakToNotch(21))
    }

    @Test fun streak_forty_maps_to_notch_five() {
        assertEquals(5, quantizeBpStreakToNotch(40))
    }

    @Test fun streak_fortyone_maps_to_notch_six_boundary() {
        assertEquals(6, quantizeBpStreakToNotch(41))
    }

    @Test fun streak_seventyfive_maps_to_notch_six() {
        assertEquals(6, quantizeBpStreakToNotch(75))
    }

    @Test fun streak_seventysix_maps_to_notch_seven_boundary() {
        assertEquals(7, quantizeBpStreakToNotch(76))
    }

    @Test fun streak_onefifty_maps_to_notch_seven() {
        assertEquals(7, quantizeBpStreakToNotch(150))
    }

    @Test fun streak_onefiftyone_maps_to_notch_eight_boundary() {
        assertEquals(8, quantizeBpStreakToNotch(151))
    }

    @Test fun streak_large_saturates_at_notch_eight() {
        assertEquals(8, quantizeBpStreakToNotch(9999))
    }

    @Test fun streak_negative_maps_to_notch_zero_defensive() {
        // Negative streaks should never occur in production (Chronicler always
        // resets to 0, never below). Handled gracefully: the else branch returns 0.
        assertEquals(0, quantizeBpStreakToNotch(-1))
    }
}
