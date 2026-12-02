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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Arrival-diff proof for the Rite of the Heeded Arrival: [PlaybackService.firstArrival] is the
 * pure decision that turns two successive snapshots of the Bluetooth route names into "which
 * device, if any, has just arrived".
 *
 * Plain JUnit; no Robolectric, no Android types. The function takes the previous name set and the
 * current name list (in repository list order) and returns the first current name absent from the
 * previous set, else null.
 *
 * Tier of proof: this class proves only the pure diff. The watcher wiring (the debounced collector,
 * the baseline at arming, the route choice, the mini-flip and the Play request) is proven by the
 * Regent's ear on device, per the campaign document's Proof section.
 */
class HereticalArrivalDiffTest {

    /**
     * TA1 (what tested): Calls `firstArrival(previous = {A, B}, current = [A, B])` where the two
     *   snapshots hold the same names; asserts the result is null.
     *
     * TA2 (user-observable): A set of devices that has not changed names no new device to
     *   choose, so a refresh that adds nothing gives the Engine no reason to move the output.
     *
     * TA3 (semantics): Preserves the Rite of the Heeded Arrival baseline clause (the set at arming
     *   is the baseline; only a name absent from the previous set is an arrival) and, with it, the
     *   Banished Unset disconnect/no-spurious-pick posture for devices that were already present.
     */
    @Test
    fun baseline_unchangedSnapshot_isNotAnArrival() {
        assertNull(
            PlaybackService.firstArrival(
                previous = setOf("Sony WH-1000XM5", "Sennheiser HD 660S2"),
                current = listOf("Sony WH-1000XM5", "Sennheiser HD 660S2"),
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `firstArrival(previous = {A}, current = [A, B])`; asserts the
     *   result is "B", the one name that was not in the previous set.
     *
     * TA2 (user-observable): The listener connects a new headset while another device is already
     *   listed; the Engine identifies that new headset, and not the older one, as the arrival to
     *   take the route and play.
     *
     * TA3 (semantics): Preserves the Rite of the Heeded Arrival rule "any name not in the previous
     *   set is an arrival", the amendment of the Banished Unset connect clause under HERETICAL.
     */
    @Test
    fun newName_isTheArrival() {
        assertEquals(
            "Sennheiser HD 660S2",
            PlaybackService.firstArrival(
                previous = setOf("Sony WH-1000XM5"),
                current = listOf("Sony WH-1000XM5", "Sennheiser HD 660S2"),
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `firstArrival` with identical names in the same order, then with the
     *   same names reordered (a codec or profile re-emit that republishes the list); asserts both
     *   calls return null.
     *
     * TA2 (user-observable): A set of devices that carries the same names, even republished in a
     *   different order after a codec renegotiation, names no new device to choose; the same
     *   headset is never counted as a second arrival.
     *
     * TA3 (semantics): Preserves the Rite of the Heeded Arrival design clause that the diff is over
     *   a set of product names, so a re-emit of the same names does nothing (hand-tap parity: only
     *   a genuine connection acts).
     */
    @Test
    fun codecReEmit_sameNamesSameOrOtherOrder_isNotAnArrival() {
        val previous = setOf("Sony WH-1000XM5", "Sennheiser HD 660S2")
        assertNull(
            PlaybackService.firstArrival(
                previous = previous,
                current = listOf("Sony WH-1000XM5", "Sennheiser HD 660S2"),
            ),
        )
        assertNull(
            PlaybackService.firstArrival(
                previous = previous,
                current = listOf("Sennheiser HD 660S2", "Sony WH-1000XM5"),
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `firstArrival(previous = {A}, current = [A, C, B])` where C and B
     *   are both new; asserts the result is "C", the first new name in list order, and not "B".
     *
     * TA2 (user-observable): When two new devices appear together, exactly one is named for
     *   choosing, and it is always the first the route list shows, so the choice between two
     *   headsets is not arbitrary.
     *
     * TA3 (semantics): Preserves the Rite of the Heeded Arrival design clause "if several arrive
     *   together, the first listed acts".
     */
    @Test
    fun twoNewNames_firstInListOrderActs() {
        assertEquals(
            "Second Headset",
            PlaybackService.firstArrival(
                previous = setOf("Sony WH-1000XM5"),
                current = listOf("Sony WH-1000XM5", "Second Headset", "Third Headset"),
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `firstArrival(previous = {A, B}, current = [A])`; asserts null.
     *
     * TA2 (user-observable): A set of devices that has only lost a device names no new device
     *   to choose; a disconnect is never reported as a device arriving.
     *
     * TA3 (semantics): Preserves the Banished Unset disconnect clause, which the Rite of the Heeded
     *   Arrival leaves standing (it amends only the connect clause).
     */
    @Test
    fun removalOnly_isNotAnArrival() {
        assertNull(
            PlaybackService.firstArrival(
                previous = setOf("Sony WH-1000XM5", "Sennheiser HD 660S2"),
                current = listOf("Sony WH-1000XM5"),
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `firstArrival` with an empty current list, once against a
     *   non-empty previous set and once against an empty previous set; asserts null both times.
     *
     * TA2 (user-observable): An empty list of devices names no new device to choose, whatever
     *   was listed before.
     *
     * TA3 (semantics): Preserves the local contract that `firstArrival` returns null when there is
     *   no current name to be new (no governing-document law covers the empty case beyond the
     *   Rite of the Heeded Arrival "a name not in the previous set" definition).
     */
    @Test
    fun emptyCurrent_isNotAnArrival() {
        assertNull(PlaybackService.firstArrival(previous = setOf("Sony WH-1000XM5"), current = emptyList()))
        assertNull(PlaybackService.firstArrival(previous = emptySet(), current = emptyList()))
    }
}
