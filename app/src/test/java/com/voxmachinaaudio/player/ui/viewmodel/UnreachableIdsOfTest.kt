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

import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [unreachableIdsOf], the library helper beside `isRowAvailable` in `PlaybackViewModel.kt` that names the rows the
 * unreachable-root hide filter removed (Rite of the Rooted Scroll, G2, I9; moved here from `RootedExportTest` in G3
 * fixup A, Reductor P2-b).
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class UnreachableIdsOfTest {

    private fun song(id: Long) = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = "/Music", dateAdded = 0L, fileName = "$id.flac",
    )

    /**
     * TA1: Calls `unreachableIdsOf` with equal lists, with a filtered list missing two ids, and with an empty
     *   filtered list; asserts the empty set, the two missing ids, and every id.
     * TA2: A song the hide filter removed from the browse feed is known to be on a drive that is not present, so
     *   a folder playlist's member on it is counted unavailable, while a library with nothing hidden marks nothing.
     * TA3: Preserves LR6 (the unfiltered list is immune to the hide filter) and Rooted Scroll I9 (vanished is
     *   counted from what the library knows). Catches the mutation that answers the ids the filter KEPT instead of the
     *   ids it removed (`filterNot` turned to `filter`: the equal lists answer all four ids, not the empty set), and
     *   the mutation that subtracts the other way (the filtered ids minus the full list: the two-missing case answers
     *   the empty set, not 2 and 4). It does not catch dropping the `filtered.size == all.size` early return: that
     *   return only skips building the set, and the answer is the same empty set either way.
     */
    @Test
    fun unreachableIdsOf_is_the_ids_the_filter_removed() {
        val all = listOf(song(1), song(2), song(3), song(4))
        assertEquals(emptySet<Long>(), unreachableIdsOf(all, all))
        assertEquals(setOf(2L, 4L), unreachableIdsOf(all, listOf(song(1), song(3))))
        assertEquals(setOf(1L, 2L, 3L, 4L), unreachableIdsOf(all, emptyList()))
    }
}
