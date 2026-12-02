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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The pure decisions of a playlist page's opening chip (Rite of the Kept Order): how a stored chip name is read back,
 * and which chip a page opens on given the remembered one and the shape of the page. The composed page and the
 * wiring are pinned by `RootedScrollKeptOrderGrepTest`.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class PlaylistOpeningSortTest {

    /**
     * TA1: Asks `openingSortMode` for no remembered chip (null), for a page with an authored order and for one without.
     * TA2: A listener who has never tapped a chip finds every playlist page as it always was: a manual or folder
     *   playlist opens on its own order, the Bit-Perfect page on title.
     * TA3: Preserves I-KO-1 and L2 of the Rite of the Kept Order. Catches the mutation that opens a never-chosen page
     *   on any chip other than MANUAL (authored order) or TITLE (none).
     */
    @Test
    fun never_chosen_opens_every_page_as_it_always_did() {
        assertEquals(PlaylistSortMode.MANUAL, openingSortMode(remembered = null, hasEntryOrder = true))
        assertEquals(PlaylistSortMode.TITLE, openingSortMode(remembered = null, hasEntryOrder = false))
    }

    /**
     * TA1: Asks `openingSortMode` for every chip against both page shapes (a page with an authored order, a page
     *   without), and compares each answer with the chip list the page offers (`detailSortModes`).
     * TA2: A page opens on the chip the listener last chose wherever it can show that chip; where it cannot (the
     *   manual-order chip on the Bit-Perfect page) it opens on title, and the listener's choice is left as it was.
     * TA3: Preserves I-KO-2 and L3 of the Rite of the Kept Order. Catches the mutation that returns the remembered
     *   chip unconditionally (MANUAL on a page without it), that ignores it, or that falls back to MANUAL where
     *   there is no such chip.
     */
    @Test
    fun a_remembered_chip_the_page_offers_is_its_opening_chip_and_one_it_does_not_offer_falls_to_the_default() {
        for (hasEntryOrder in listOf(true, false)) {
            val offered = detailSortModes(hasEntryOrder)
            val default = if (hasEntryOrder) PlaylistSortMode.MANUAL else PlaylistSortMode.TITLE
            for (chip in PlaylistSortMode.entries) {
                val expected = if (chip in offered) chip else default
                assertEquals("remembered $chip, hasEntryOrder=$hasEntryOrder", expected, openingSortMode(chip, hasEntryOrder))
            }
        }
        assertEquals(PlaylistSortMode.TITLE, openingSortMode(PlaylistSortMode.MANUAL, hasEntryOrder = false))
        assertEquals(PlaylistSortMode.FOLDER, openingSortMode(PlaylistSortMode.FOLDER, hasEntryOrder = false))
    }

    /**
     * TA1: Reads every chip's own name back through `parsePlaylistSortMode`, then reads null, an empty string, a
     *   name no chip has, a lower-case chip name and a retired name (`RECENT`).
     * TA2: A stored value the app no longer understands is treated as if the listener had never chosen: the page
     *   opens as it always did, and nothing crashes or is rewritten.
     * TA3: Preserves I-KO-5 of the Rite of the Kept Order. Catches the mutation that throws on an unknown name
     *   (`valueOf`), that matches case-insensitively, or that maps an unknown name to a chip.
     */
    @Test
    fun an_unknown_or_missing_stored_name_reads_as_never_chosen() {
        PlaylistSortMode.entries.forEach { assertEquals(it, parsePlaylistSortMode(it.name)) }
        assertNull(parsePlaylistSortMode(null))
        assertNull(parsePlaylistSortMode(""))
        assertNull(parsePlaylistSortMode("RECENT"))
        assertNull(parsePlaylistSortMode("title"))
        assertNull(parsePlaylistSortMode("NOPE"))
    }
}
