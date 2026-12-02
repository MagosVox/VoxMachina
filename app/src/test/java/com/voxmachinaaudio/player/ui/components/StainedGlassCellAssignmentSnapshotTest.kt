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

package com.voxmachinaaudio.player.ui.components

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Snapshot pin for [STAINED_GLASS_CELL_COLOR_INDEX] per Rite of the Cast Light §E6 /
 * Gate §7. Catches inadvertent regenerator drift: any change to seed points, Lloyd
 * iteration count, or Welsh-Powell ordering will diff this expected array.
 *
 * Generator: app/src/test/java/com/voxmachinaaudio/player/tools/StainedGlassCellGenerator.kt
 *   - kotlin.random.Random(0L), 18 stratified seeds, 1 Lloyd iteration,
 *     Bowyer-Watson Delaunay → dual Voronoi → Welsh-Powell on K=4.
 *
 * If this test fails after a deliberate regeneration, re-run the generator and
 * update both [STAINED_GLASS_CELL_COLOR_INDEX] in the runtime and [EXPECTED] here.
 */
class StainedGlassCellAssignmentSnapshotTest {

    private val EXPECTED = intArrayOf(
        2, 1, 0, 3, 2, 0, 2, 1, 0, 0, 2, 3, 1, 1, 2, 3, 0, 3,
    )

    @Test
    fun cell_color_index_matches_pinned_snapshot() {
        assertArrayEquals(
            "STAINED_GLASS_CELL_COLOR_INDEX drift — re-run StainedGlassCellGenerator and re-pin",
            EXPECTED,
            STAINED_GLASS_CELL_COLOR_INDEX,
        )
    }

    @Test
    fun cell_count_matches_assignment_length() {
        assertEquals(STAINED_GLASS_CELLS.size, STAINED_GLASS_CELL_COLOR_INDEX.size)
    }

    @Test
    fun adjacency_keys_cover_every_cell() {
        for (i in STAINED_GLASS_CELLS.indices) {
            assertNotEquals(
                "Cell $i has no adjacency entry",
                null,
                STAINED_GLASS_ADJACENCY[i],
            )
        }
    }

    @Test
    fun no_adjacent_cells_share_a_color_index() {
        STAINED_GLASS_ADJACENCY.forEach { (i, neighbors) ->
            val ci = STAINED_GLASS_CELL_COLOR_INDEX[i]
            neighbors.forEach { j ->
                assertNotEquals(
                    "Adjacent cells $i,$j share color index $ci",
                    ci,
                    STAINED_GLASS_CELL_COLOR_INDEX[j],
                )
            }
        }
    }
}
