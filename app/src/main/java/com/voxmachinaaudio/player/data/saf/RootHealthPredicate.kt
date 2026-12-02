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

import com.voxmachinaaudio.player.data.scan.DirKey

/**
 * Predicate: is [dirKey] claimed by at least one healthy root this sync cycle?
 *
 * A root "claims" a dirKey when the root's authority matches AND the root's docId
 * covers the dir's parentDocId. Coverage rules differ by authority type:
 *
 *  - **Hierarchical** (e.g. `com.android.externalstorage.documents`): the root claims
 *    the dirKey if `parentDocId == rootDocId` OR `parentDocId.startsWith("$rootDocId/")`.
 *  - **Non-hierarchical (opaque-ID providers)**: authority match alone is sufficient —
 *    descendant docIds bear no string-prefix relationship to the rootDocId.
 *
 * If no healthy root claims [dirKey], the dirKey's provider walk was impaired this cycle
 * and it must NOT be promoted to `staleDirKeys` — doing so would drop the rows it protects
 * while the provider simply failed.
 *
 * Load-bearing predicate kept as an internal top-level fn in data/saf/
 * for testability seam — silent mass-delete or silent over-spare bug would otherwise be
 * invisible to integration tests. The [hierarchicalAuthorities] parameter has a default
 * so test code can inject a different set.
 * Mirrors the `queryMediaStoreIdModified` `internal open` testability-seam pattern.
 *
 * @param dirKey                    The directory coordinate to classify.
 * @param healthyRoots              Roots that completed their walk without any cursor failure.
 * @param allGrantedRootKeys        Every root in the DB at the time of the sync.
 * @param hierarchicalAuthorities   SAF authorities that issue path-shaped docIds (injectable
 *                                  for tests; default = [SafConstants.HIERARCHICAL_DOCID_AUTHORITIES]).
 */
internal fun claimedByHealthyRoot(
    dirKey: DirKey,
    healthyRoots: Set<RootKey>,
    allGrantedRootKeys: List<RootKey>,
    hierarchicalAuthorities: Set<String> = SafConstants.HIERARCHICAL_DOCID_AUTHORITIES,
): Boolean {
    val rootsOnAuthority = allGrantedRootKeys.filter { it.treeAuthority == dirKey.treeAuthority }
    if (rootsOnAuthority.isEmpty()) return false // no grant covers this authority at all

    val isHierarchical = dirKey.treeAuthority in hierarchicalAuthorities
    if (!isHierarchical) {
        // Opaque-authority sibling-root trust-collapse.
        // For opaque DocumentsProviders, docIds bear no string-prefix relationship to
        // their root — at predicate time we CANNOT tell which sibling root on the
        // authority originally produced a given dirKey. Returning true
        // on authority-match-with-any-healthy-sibling would collapse sibling roots
        // into a single trust domain: a healthy sibling could silently authorize
        // stale-delete of dirKeys ingested under a failed sibling.
        //
        // Conservative semantic: claim only if EVERY root on the authority walked
        // cleanly. A single opaque-root failure defers reaping for the whole
        // authority. Symmetric with hierarchical's per-subtree protection rounded up
        // to authority granularity (the finest slice opaque providers permit).
        //
        // Proper closure: per-row treeUri persistence, which makes opaque
        // disambiguation exact and lets this
        // round-up disappear.
        return rootsOnAuthority.all { it in healthyRoots }
    }
    for (root in rootsOnAuthority) {
        val rootClaims = dirKey.parentDocId == root.rootDocId ||
            dirKey.parentDocId.startsWith("${root.rootDocId}/")
        if (rootClaims && root in healthyRoots) return true
    }
    return false
}
