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

/**
 * Canonical SAF-domain constants. Single source of truth for
 * predicates shared by the walker (`SafFilesystemScanner`) and the revoke
 * cascade (`LibrarySyncManager`). Separate private
 * duplicates would drift and silently desync cache-skip authority and
 * cascade-delete authority.
 *
 * Hosts constants shared across ≥2 files in `data/saf/`; per-class TAGs/timeouts remain inside their owning class.
 */
internal object SafConstants {
    /**
     * SAF authorities that issue hierarchical, path-shaped document IDs
     * (e.g. `primary:Music/Albums`). For these, dir-mtime cache-skip is safe
     * and revoke cascade prefix predicates resolve correctly. Third-party /
     * cloud / MTP providers issuing opaque IDs (UUIDs, integers, hashes) are
     * excluded — the walker always recurses on those authorities, and the
     * revoke cascade drops only the root row (descendants reaped by the
     * stale-delete pass on next sync).
     */
    val HIERARCHICAL_DOCID_AUTHORITIES: Set<String> = setOf(
        "com.android.externalstorage.documents",
    )

    /**
     * Degenerate SQL BETWEEN upper/lower bound. U+FFFF is the
     * highest BMP code point; no SAF docId character sorts above it, so
     * `parentDocId BETWEEN '￿' AND '￿'` matches nothing in practice
     * (would require a docId of exactly U+FFFF, which no DocumentsProvider issues).
     * Used by the non-hierarchical revoke arm to drop only the root row via the
     * OR-arm (`parentDocId = rootDocId`) while leaving the BETWEEN arm inert.
     */
    const val EMPTY_RANGE_SENTINEL = "￿"
}
