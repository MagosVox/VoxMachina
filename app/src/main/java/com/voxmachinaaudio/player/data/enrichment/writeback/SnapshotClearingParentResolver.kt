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


package com.voxmachinaaudio.player.data.enrichment.writeback

import android.net.Uri

/**
 * Wraps [resolve] so [clearSnapshot] runs before every resolve. Each dispatch then
 * resolves against the current folder grants, so a folder granted after the screen
 * opened is seen.
 */
fun snapshotClearingParentResolver(
    clearSnapshot: () -> Unit,
    resolve: suspend (Long) -> Uri?,
): suspend (Long) -> Uri? = { songId ->
    clearSnapshot()
    resolve(songId)
}
