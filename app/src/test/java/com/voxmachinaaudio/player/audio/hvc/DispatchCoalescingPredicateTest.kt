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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Law XIV path-level proof for [DispatchCoalescingPredicate.shouldDispatchAtGeneration]
 * (Rite of the Remembered Sink — G2, I-RG-DISPATCH-COALESCED;
 *  Rite of the Settled Hand — G1, I-GESTURE-FINAL-REACHES-WIRE).
 *
 * The predicate is dual-origin (RG-resync + user-gesture), each with its own
 * independent [java.util.concurrent.atomic.AtomicLong] counter in PlaybackService.
 * The trailing-edge decision logic is identical regardless of origin; a single
 * test suite covers both.
 *
 * Covers the trailing-edge generation-bail boundary:
 *  - requestedGen == currentGen → dispatch (survivor)
 *  - currentGen > requestedGen → skip (a later request superseded this one)
 *
 * The `currentGen < requestedGen` case is impossible by construction (the live
 * counter is `incrementAndGet`-monotonic) but the predicate still must handle it
 * conservatively as "not the survivor" — exercised here.
 */
class DispatchCoalescingPredicateTest {

    @Test
    fun `equal generations — dispatches`() {
        assertTrue(DispatchCoalescingPredicate.shouldDispatchAtGeneration(5L, 5L))
    }

    @Test
    fun `current strictly greater — skips (superseded by later request)`() {
        assertFalse(DispatchCoalescingPredicate.shouldDispatchAtGeneration(5L, 6L))
    }

    @Test
    fun `current much greater — skips`() {
        assertFalse(DispatchCoalescingPredicate.shouldDispatchAtGeneration(1L, 100L))
    }

    @Test
    fun `current strictly less — does not dispatch (counter-monotonic invariant defense)`() {
        // Counter is incrementAndGet-monotonic so this case cannot arise at runtime;
        // the predicate handles it conservatively (only equal dispatches).
        assertFalse(DispatchCoalescingPredicate.shouldDispatchAtGeneration(6L, 5L))
    }

    @Test
    fun `zero generations — dispatches`() {
        assertTrue(DispatchCoalescingPredicate.shouldDispatchAtGeneration(0L, 0L))
    }
}
