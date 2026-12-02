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

import com.voxmachinaaudio.player.data.db.ChartaProvenance
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * WP-I1b unit tests for [prunedChartaProvenance] (Rite of the Witnessed Pressing, Gate 1).
 *
 * Kept pure (no Compose, no Robolectric) — the guard is a plain-JVM predicate extracted
 * from [ChartaTagColumn] so the mismatched-id branch is unit-testable without the
 * (project-wide broken) Compose `createComposeRule` harness. Behavior is byte-identical
 * to the inline `provenance?.takeIf { it.id == song.id }` expression it replaced.
 */
class ChartaProvenanceGuardTest {

    @Test
    fun `mismatched id returns null`() {
        val stale = ChartaProvenance(
            id = 1,
            albumMedia = "CD",
            albumVersion = "Deluxe",
            albumCatalogNumber = "CAT-1",
            composer = "Bach",
            recordLabel = null,
            albumBarcode = null,
        )
        assertNull(prunedChartaProvenance(stale, songId = 2))
    }

    @Test
    fun `matched id returns the same instance`() {
        val current = ChartaProvenance(
            id = 2,
            albumMedia = "Vinyl",
            albumVersion = "Original Pressing",
            albumCatalogNumber = "CAT-2",
            composer = "Beethoven",
            recordLabel = null,
            albumBarcode = null,
        )
        assertSame(current, prunedChartaProvenance(current, songId = 2))
    }

    @Test
    fun `null provenance returns null`() {
        assertNull(prunedChartaProvenance(null, songId = 2))
    }

    @Test
    fun `mismatched id with different ids also returns null`() {
        val stale = ChartaProvenance(
            id = 42,
            albumMedia = null,
            albumVersion = null,
            albumCatalogNumber = null,
            composer = "Mozart",
            recordLabel = null,
            albumBarcode = null,
        )
        assertNull(prunedChartaProvenance(stale, songId = 7))
    }
}
