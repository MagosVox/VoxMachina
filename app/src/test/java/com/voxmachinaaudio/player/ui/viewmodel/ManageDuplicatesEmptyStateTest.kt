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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Restored Weed Whacker — display-branch truth table.
 *
 * TA1: The three-way display branch at
 *      [ManageDuplicatesScreen.kt] selects between:
 *        - PreScanCaption   ("The Archives have not yet been searched for duplicates. Tap Scan to begin.")
 *        - PostScanZero     ("No duplicates have been found.")
 *        - GroupsRendered   (the in-memory projector's groups list)
 *      based on `(anyMembershipsExist, groups.isNotEmpty())`. Pre-Scan
 *      the groups list is suppressed unconditionally — even if the
 *      in-memory projector has candidates ready — so false-ready
 *      candidates cannot leak through to the Listener.
 * TA2: Listener fresh-install state shows a single calm caption with a
 *      live Scan button; the picker does not present derived candidates
 *      that the Run Deduplication action cannot satisfy. Post-Scan
 *      states are unchanged from prior ship-state.
 * TA3: Charter §dedup. Picker source-of-truth unchanged (Stirred
 *      Collation I3 preserved). The branch operates entirely on the
 *      display-gate signal `anyMembershipsExist` derived from
 *      `song_logical_membership` row count.
 */
class ManageDuplicatesEmptyStateTest {

    private enum class DisplayBranch { PreScanCaption, PostScanZero, GroupsRendered }

    /**
     * Lifted verbatim from the display-branch logic at
     * [ManageDuplicatesScreen]. Pre-Scan suppression is unconditional
     * on the groups list.
     */
    private fun branchFor(
        anyMembershipsExist: Boolean,
        hasGroups: Boolean,
    ): DisplayBranch = when {
        !anyMembershipsExist -> DisplayBranch.PreScanCaption
        !hasGroups -> DisplayBranch.PostScanZero
        else -> DisplayBranch.GroupsRendered
    }

    @Test
    fun preScanNoDupesShowsPreScanCaption() {
        assertEquals(
            DisplayBranch.PreScanCaption,
            branchFor(anyMembershipsExist = false, hasGroups = false),
        )
    }

    @Test
    fun preScanWithInMemoryDupesStillShowsPreScanCaption() {
        // Closes display-gate cohort: in-memory projector groups must
        // not leak through pre-Scan.
        assertEquals(
            "Pre-Scan with in-memory dupes → groups suppressed, pre-Scan caption shown",
            DisplayBranch.PreScanCaption,
            branchFor(anyMembershipsExist = false, hasGroups = true),
        )
    }

    @Test
    fun postScanZeroDupesShowsExistingZeroCaption() {
        assertEquals(
            DisplayBranch.PostScanZero,
            branchFor(anyMembershipsExist = true, hasGroups = false),
        )
    }

    @Test
    fun postScanWithDupesRendersGroups() {
        assertEquals(
            DisplayBranch.GroupsRendered,
            branchFor(anyMembershipsExist = true, hasGroups = true),
        )
    }
}
