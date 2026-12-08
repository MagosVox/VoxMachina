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


package com.voxmachinaaudio.player.data.saf

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri

/** What [takeTreeGrant] persisted for a picked tree. */
enum class TreeGrantResult {
    /** Read and write were both persisted. */
    READ_WRITE,

    /** The pair was refused; read alone was persisted. */
    READ_ONLY,

    /** Nothing was persisted. */
    FAILED,
}

/**
 * Persists the grant for a freshly picked tree [uri]: read and write together, so
 * tag write-back keeps working after the process restarts.
 *
 * `takePersistableUriPermission` is all-or-nothing, so a refused pair leaves no
 * partial state. On a [SecurityException] the take is retried with read alone; if
 * that throws as well, nothing is held and [TreeGrantResult.FAILED] is returned.
 */
fun takeTreeGrant(resolver: ContentResolver, uri: Uri): TreeGrantResult {
    try {
        resolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        return TreeGrantResult.READ_WRITE
    } catch (_: SecurityException) {
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            return TreeGrantResult.READ_ONLY
        } catch (_: SecurityException) {
            return TreeGrantResult.FAILED
        }
    }
}
