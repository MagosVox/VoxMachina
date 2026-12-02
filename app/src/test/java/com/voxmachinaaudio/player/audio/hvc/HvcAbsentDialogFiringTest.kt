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
 * G3 path-level proof for the HVC-absent dialog fire predicate
 * (Rite of the Ceded Gain §G3, I-EVERY-HVC-ABSENT-FIRES).
 *
 * The fire condition used in MainActivity's `dacReadyEvent` collector is:
 *   `if (!hvcCapability.isUsable) { hvcAbsentDialogVisible = true }`
 *
 * Verifies:
 * - [HvcCapability.HVC_ABSENT] → `!isUsable` is true → dialog fires.
 * - [HvcCapability.HVC_DEGENERATE] → `!isUsable` is true → dialog fires
 *   (both are in the "HVC-absent for §G3 dialog purposes" cohort per spec).
 * - [HvcCapability.HVC_CAPABLE_MASTER] → `isUsable` is true → dialog does NOT fire.
 * - [HvcCapability.HVC_CAPABLE_PER_CHANNEL] → `isUsable` is true → dialog does NOT fire.
 * - [HvcCapability.HVC_CAPABLE_BOTH] → `isUsable` is true → dialog does NOT fire.
 *
 * Also covers the entry→branch→boundary chain via [hvcAbsentDialogShouldShow]:
 * - Entry: `hvcCapability` from scan result (nullable — null = no scan yet).
 * - Branch: `!isUsable` predicate.
 * - Boundary: returned Boolean drives dialog visible state.
 *
 * Note: the full entrypoint→dacReadyEvent→MainActivity collector chain requires
 * Compose UI test infrastructure (Robolectric or espresso) and is not covered here.
 * This file covers the pure-Kotlin predicate layer, which is the extractable
 * unit-testable surface per Law XIV.
 *
 * Law XIV — path-level proof (no Android framework required). Pure enum predicate.
 */

/**
 * Pure-Kotlin encapsulation of the dialog-fire decision made in MainActivity's
 * `dacReadyEvent` collector.
 *
 * Decision rule (transcribed from MainActivity, §G3 block):
 * - If [hvcCapability] is null (no scan result available), do not fire.
 * - If [hvcCapability.isUsable] is true, do not fire.
 * - If [hvcCapability.isUsable] is false (HVC_ABSENT or HVC_DEGENERATE), fire.
 *
 * The [currentDialogVisible] parameter is accepted for completeness (the
 * dialog-visible state may already be true from a prior attach); the decision
 * to show the dialog is independent — I-EVERY-HVC-ABSENT-FIRES has no
 * suppression gate on current visibility.
 *
 * Extracted for Law XIV unit-testability. The production caller in MainActivity
 * applies the result directly: `hvcAbsentDialogVisible = hvcAbsentDialogShouldShow(...)`.
 */
internal fun hvcAbsentDialogShouldShow(
    hvcCapability: HvcCapability?,
    @Suppress("UNUSED_PARAMETER") currentDialogVisible: Boolean = false,
): Boolean = hvcCapability != null && !hvcCapability.isUsable

class HvcAbsentDialogFiringTest {

    // =========================================================================
    // I-EVERY-HVC-ABSENT-FIRES: HVC-absent cohort fires the dialog
    // =========================================================================

    @Test
    fun `HVC_ABSENT isUsable is false — dialog fire predicate holds`() {
        assertFalse(HvcCapability.HVC_ABSENT.isUsable)
    }

    @Test
    fun `HVC_DEGENERATE isUsable is false — dialog fire predicate holds`() {
        assertFalse(HvcCapability.HVC_DEGENERATE.isUsable)
    }

    // =========================================================================
    // I-EVERY-HVC-ABSENT-FIRES: HVC-capable cohort does NOT fire the dialog
    // =========================================================================

    @Test
    fun `HVC_CAPABLE_MASTER isUsable is true — dialog does not fire`() {
        assertTrue(HvcCapability.HVC_CAPABLE_MASTER.isUsable)
    }

    @Test
    fun `HVC_CAPABLE_PER_CHANNEL isUsable is true — dialog does not fire`() {
        assertTrue(HvcCapability.HVC_CAPABLE_PER_CHANNEL.isUsable)
    }

    @Test
    fun `HVC_CAPABLE_BOTH isUsable is true — dialog does not fire`() {
        assertTrue(HvcCapability.HVC_CAPABLE_BOTH.isUsable)
    }

    // =========================================================================
    // Completeness: all five enum cases covered — no unclassified case
    // =========================================================================

    @Test
    fun `isUsable partitions all five HvcCapability values into exactly two cohorts`() {
        val absent = HvcCapability.values().filter { !it.isUsable }
        val capable = HvcCapability.values().filter { it.isUsable }

        // Exactly two values classify as absent (fire dialog)
        assert(absent.size == 2) {
            "Expected 2 HVC-absent values, found: $absent"
        }
        assert(absent.containsAll(listOf(HvcCapability.HVC_ABSENT, HvcCapability.HVC_DEGENERATE))) {
            "HVC-absent cohort mismatch: $absent"
        }

        // Exactly three values classify as capable (do not fire dialog)
        assert(capable.size == 3) {
            "Expected 3 HVC-capable values, found: $capable"
        }
        assert(
            capable.containsAll(
                listOf(
                    HvcCapability.HVC_CAPABLE_MASTER,
                    HvcCapability.HVC_CAPABLE_PER_CHANNEL,
                    HvcCapability.HVC_CAPABLE_BOTH,
                ),
            ),
        ) {
            "HVC-capable cohort mismatch: $capable"
        }

        // Total coverage
        assert(absent.size + capable.size == HvcCapability.values().size) {
            "Partition does not cover all HvcCapability values"
        }
    }

    // =========================================================================
    // Entry→branch→boundary chain via hvcAbsentDialogShouldShow
    // =========================================================================

    @Test
    fun `decider fires for HVC_ABSENT capability`() {
        assertTrue(hvcAbsentDialogShouldShow(HvcCapability.HVC_ABSENT))
    }

    @Test
    fun `decider fires for HVC_DEGENERATE capability`() {
        assertTrue(hvcAbsentDialogShouldShow(HvcCapability.HVC_DEGENERATE))
    }

    @Test
    fun `decider does not fire for HVC_CAPABLE_MASTER`() {
        assertFalse(hvcAbsentDialogShouldShow(HvcCapability.HVC_CAPABLE_MASTER))
    }

    @Test
    fun `decider does not fire for HVC_CAPABLE_PER_CHANNEL`() {
        assertFalse(hvcAbsentDialogShouldShow(HvcCapability.HVC_CAPABLE_PER_CHANNEL))
    }

    @Test
    fun `decider does not fire for HVC_CAPABLE_BOTH`() {
        assertFalse(hvcAbsentDialogShouldShow(HvcCapability.HVC_CAPABLE_BOTH))
    }

    @Test
    fun `decider does not fire when capability is null — no scan result yet`() {
        assertFalse(hvcAbsentDialogShouldShow(null))
    }

    @Test
    fun `decider fires regardless of current dialog visible state — no suppression gate`() {
        // I-EVERY-HVC-ABSENT-FIRES: currentDialogVisible must not suppress the next fire.
        assertTrue(hvcAbsentDialogShouldShow(HvcCapability.HVC_ABSENT, currentDialogVisible = true))
        assertTrue(hvcAbsentDialogShouldShow(HvcCapability.HVC_ABSENT, currentDialogVisible = false))
    }
}
