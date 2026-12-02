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

package com.voxmachinaaudio.player.ui.screens.library

/**
 * Sub-tab selector for the Library screen.
 *
 * [Local] — default tab, containing all existing Library content:
 * LibraryViewMode selector, artist/album/folder/track browsing, empty-state logic.
 *
 * [Streaming] — server discovery + browse entry point. Renders [StreamingLibraryContent].
 * Never hidden-on-empty: the empty state is a first-class UX element.
 *
 * Persisted via [rememberSaveable] in [LibraryScreen] — survives configuration changes.
 */
public enum class LibrarySubTab {
    Local,
    Streaming,
}
