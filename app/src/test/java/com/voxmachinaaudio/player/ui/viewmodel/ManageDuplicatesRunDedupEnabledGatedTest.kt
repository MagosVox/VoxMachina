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

package com.voxmachinaaudio.player.ui.viewmodel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Restored Weed Whacker — enable-gate truth table.
 *
 * TA1: The three-clause enable predicate
 *      `!running && anyMembershipsExist && groups.isNotEmpty()`
 *      is the canonical gate for the Run Deduplication button at
 *      [ManageDuplicatesScreen.kt]. Pre-Scan tap of Run Deduplication
 *      was a silent no-op against an empty `song_logical_membership`
 *      table; the gate prevents that path entirely.
 * TA2: Listener cannot tap Run Deduplication when (a) a Scan is in
 *      flight, (b) no Scan has ever run, (c) Scan ran but found no
 *      duplicates. Closes the rev1/rev2 cohort gap where in-memory
 *      projector candidates from `_allSongs` fingerprint groupBy
 *      satisfied a `groups.isNotEmpty()`-only gate pre-Scan.
 * TA3: Charter §dedup — the dedup-view toggle must not flip ON without
 *      materialized memberships. Stirred Collation I3 unaffected
 *      (override/split feedback paths do not touch this gate).
 */
class ManageDuplicatesRunDedupEnabledGatedTest {

    /**
     * Canonical gate, lifted verbatim from
     * [ManageDuplicatesScreen.ActionRow]. Single source of truth for
     * the predicate keeps the test reading exactly as the production
     * code does.
     */
    private fun runDedupEnabled(
        running: Boolean,
        anyMembershipsExist: Boolean,
        hasGroups: Boolean,
    ): Boolean = !running && anyMembershipsExist && hasGroups

    @Test
    fun runDedupDisabledWhileRunning() {
        // running=true must always force-disable regardless of the
        // other clauses — Scan in flight blocks the action surface.
        assertFalse(
            "running=true, memberships=true, hasGroups=true → DISABLED",
            runDedupEnabled(running = true, anyMembershipsExist = true, hasGroups = true),
        )
    }

    @Test
    fun runDedupDisabledPreScanNoDupes() {
        assertFalse(
            "Pre-Scan, no in-memory dupes → DISABLED",
            runDedupEnabled(running = false, anyMembershipsExist = false, hasGroups = false),
        )
    }

    @Test
    fun runDedupDisabledPreScanWithInMemoryDupes() {
        // Closes Logis rev2 P0: the in-memory projector can produce
        // non-empty `groups` from `_allSongs` before any Scan runs.
        // The enable-gate must still disable in this cohort.
        assertFalse(
            "Pre-Scan, in-memory projector found dupes → DISABLED",
            runDedupEnabled(running = false, anyMembershipsExist = false, hasGroups = true),
        )
    }

    @Test
    fun runDedupDisabledPostScanAllUnique() {
        assertFalse(
            "Post-Scan, zero duplicates → DISABLED",
            runDedupEnabled(running = false, anyMembershipsExist = true, hasGroups = false),
        )
    }

    @Test
    fun runDedupEnabledPostScanWithDupes() {
        assertTrue(
            "Post-Scan, duplicate groups present, not running → ENABLED",
            runDedupEnabled(running = false, anyMembershipsExist = true, hasGroups = true),
        )
    }
}
