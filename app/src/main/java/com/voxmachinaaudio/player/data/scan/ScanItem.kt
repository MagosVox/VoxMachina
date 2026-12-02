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

package com.voxmachinaaudio.player.data.scan

import android.net.Uri
import com.voxmachinaaudio.player.data.saf.RootKey

/**
 * One discovered audio document from a SAF tree-URI walk.
 *
 * Carries the document URI plus the
 * (treeAuthority, parentDocId) coordinate pair needed to synthesize
 * a canonical location and to recurse for sidecar art.
 */
data class ScanItem(
    val documentUri: Uri,
    val displayName: String,
    val size: Long,
    val mimeType: String?,
    val lastModified: Long,
    val parentDocId: String,
    val treeAuthority: String,
)

/**
 * Composite directory key for the SAF-era scan-directory mtime cache.
 * A directory is
 * uniquely identified by its (authority, docId) coordinate within the
 * granted tree — there is no stable filesystem path on opaque authorities.
 */
data class DirKey(
    val treeAuthority: String,
    val parentDocId: String,
)

/**
 * Aggregate result of a SAF discovery walk.
 *
 * [itemsByRoot] — every audio document the walker decided to surface, grouped
 *   by the [RootKey] that emitted it. Primary single-source-of-truth field.
 *   Empty for any root whose walk failed (per-root failure isolation).
 * [visitedDirs] — every directory the walker entered, mapped to its
 *   COLUMN_LAST_MODIFIED. Consumed by the dir-mtime cache pass to skip
 *   subtrees whose mtime has not advanced since the last sync.
 * [healthyRoots] — the subset of granted roots whose walk reached completion
 *   without any queryChildren failure. A root is included only if every
 *   queryChildren call under it had cursorConsumed=true (or the
 *   null-without-throw empty-enumeration path). Used by the stale-delete pass
 *   to exclude cachedDirKeys that belong only to failed-walk roots.
 * [items] — derived view (`itemsByRoot.values.flatten()`). Identity-preserving
 *   over the per-root primary; no duplicate storage. Consumers that don't care
 *   about root grouping (filesystemHealth, etc.) read this view.
 */
internal data class SafScanResult(
    val itemsByRoot: Map<RootKey, List<ScanItem>>,
    val visitedDirs: Map<DirKey, Long>,
    val healthyRoots: Set<RootKey>,
    /**
     * Directories whose SAF query returned a non-throwing null cursor (provider returned
     * "empty" without throwing). These dirs are recorded as visited
     * (cursorConsumed=true, so they remain in [visitedDirs] / enumeratedDirKeys) but their
     * actual content could not be confirmed. LibrarySyncManager SUBTRACTS this set from
     * stale-delete candidates before the [claimedByHealthyRoot] filter so previously-populous
     * dirs that receive a transient null cursor are not treated as confirmed-empty and their
     * rows are not deleted.
     *
     * Independent of [healthyRoots] — a root can be healthy (completed walk) and still have
     * individual dirs that returned a null cursor (a legitimately-empty dir
     * carries no rows, so subtracting it costs nothing; only previously-populous dirs matter).
     */
    val nullCursorDirs: Set<DirKey> = emptySet(),
    /**
     * Directories actually re-walked this cycle (queryChildren invoked, cursorConsumed=true),
     * INCLUDING the tree root. A directory cache-hit-skipped via the dir-mtime carry-forward
     * never enters this set — it `continue`s before the accumulation site. Used by
     * LibrarySyncManager as the eligible-dir gate for per-file stale-delete: a dir
     * absent from [walkedDirs] had zero [ScanItem]s emitted this cycle for a reason unrelated
     * to actual file absence (it was never enumerated), so it MUST NOT be per-file-pruned.
     * Not a literal subset of [visitedDirs]/enumeratedDirKeys — see LibrarySyncManager's
     * eligible-set construction for the containment note.
     */
    val walkedDirs: Set<DirKey> = emptySet(),
) {
    val items: List<ScanItem> get() = itemsByRoot.values.flatten()
}
