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

import com.voxmachinaaudio.player.data.LibraryViewMode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Checks the search field placeholder for each library view: the wording the local library
 * has always shown, now shared with the server browse.
 */
class ViewModeSearchPlaceholderTest {

    @Test
    fun `each view has its own placeholder wording`() {
        assertEquals("Search", searchPlaceholderFor(LibraryViewMode.TRACKS))
        assertEquals("Search for artist name", searchPlaceholderFor(LibraryViewMode.ARTISTS))
        assertEquals("Search for album artist name", searchPlaceholderFor(LibraryViewMode.ALBUM_ARTISTS))
        assertEquals("Search for album name", searchPlaceholderFor(LibraryViewMode.ALBUMS))
    }

    @Test
    fun `folders uses the plain placeholder`() {
        assertEquals("Search", searchPlaceholderFor(LibraryViewMode.FOLDERS))
    }
}
