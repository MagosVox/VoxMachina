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

package com.voxmachinaaudio.player.data

/**
 * Tri-state folder-exclusion fold + the write-model that keeps the persisted
 * fingerprint-scope exclusion set expressed as the minimal set of maximal
 * excluded subtree roots.
 *
 * Pure Kotlin, no Android/Room deps — mirrors [FolderTreeBuilder]'s own
 * purity so both [stateFor]/[computeStates] and [toggleFolderExclusion] are
 * unit-testable at the JVM level, no Robolectric/instrumentation required.
 *
 * ## The exclusion primitive (read this before touching either function)
 *
 * A folder is excluded, per [ExcludedFingerprintFolderDao]/
 * [FingerprintCandidateDao.fingerprintCandidates]'s `NOT EXISTS` clause and
 * [com.voxmachinaaudio.player.data.LibrarySyncManager.isWithinGrantedScope]'s
 * mirrored Kotlin form (one prefix-matcher), iff `"$canonicalLocation/"
 * .startsWith("$folderPath/")` for SOME row in the exclusion set. This is a
 * SUBTREE match on the folder's **entire** contents — a song sitting directly
 * in the excluded folder ([FolderNode.tracks]) is covered by the exact same
 * row as a song three [FolderNode.subfolders] levels down. There is no way to
 * express "exclude this folder's own direct tracks but not its subfolders,"
 * or vice versa, with a single row — the matcher has no path-depth notion.
 *
 * ## The write model — pushed-down exclusion
 *
 * A flat exclusion set cannot express "exclude this whole folder EXCEPT one
 * child two levels down" as a single insert — a prefix row on the ancestor
 * covers the entire subtree, full stop. [toggleFolderExclusion] resolves
 * this the simplest coherent way: re-including a node nested under an
 * excluded ancestor **replaces the ancestor's blanket exclusion row with
 * explicit exclusion rows on every OTHER child along the path down to the
 * target** — exclusion is pushed down to the deepest folders that remain
 * genuinely excluded. [minimizeExclusionSet] then collapses the result so no
 * two returned rows are ever in an ancestor/descendant relationship (an
 * ancestor row would make any descendant row redundant) — the RETURNED set
 * is always minimal.
 *
 * [toggleFolderExclusion]'s include branch does not, however, assume its
 * OWN *input* ([currentExclusions]) is already minimal — it lifts and
 * pushes down from every covering ancestor found in [currentExclusions],
 * not just the nearest one. A minimal set can have at most one covering
 * ancestor for any given path, but the caller ([FingerprintScopeRoute] in
 * `MainActivity.kt`) diffs against a live Compose snapshot that can go
 * briefly stale under rapid double-taps, and a persisted set reflecting two
 * such taps landing out of order can transiently carry a stacked,
 * non-minimal pair of covering ancestor rows on the same path. Handling
 * that input defensively (outermost-first) is what keeps a legitimate
 * re-include from silently no-op'ing on only one of the two rows.
 *
 * **Known residual limitation (flagged, not silently modeled) — an
 * intermediate ancestor's OWN direct [FolderNode.tracks].** If a folder
 * strictly between the excluded ancestor and the re-included target carries
 * direct tracks of its own (files sitting in that folder, not in any
 * subfolder), those tracks have no row that can cover them once the
 * ancestor's blanket row is lifted — a row can only be scoped to a whole
 * subfolder, never to "this folder's own files only." Re-including a deeply
 * nested target therefore also sweeps any such intermediate folder's own
 * direct tracks back into scope as a side effect. This is a structural gap
 * in the single-prefix-row primitive itself, not something that can
 * paper over without a second, incompatible exclusion primitive.
 * In practice
 * this only bites hierarchies where an intermediate "container" folder BOTH
 * has its own loose tracks AND has subfolders — uncommon, but real.
 */
object FolderScopeFold {

    /** Tri-state per-[FolderNode] check reflecting the folder's fingerprint scope. */
    enum class CheckState { CHECKED, INDETERMINATE, UNCHECKED }

    /**
     * Tri-state check for [node] given the current [exclusions] set.
     *
     * The opaque "Other Sources" synthetic node
     * ([FolderTreeBuilder.OTHER_SOURCES_PATH]) is always [CheckState.CHECKED]
     * — it is never excludable (its fabricated
     * path does not match any real `canonicalLocation` prefix, so an
     * exclusion row on it would be a silent no-op), so it can
     * only ever read as "always fingerprinted."
     *
     * A node is [CheckState.UNCHECKED] iff itself or an ancestor (walked via
     * [ancestorExcluded], supplied by the caller / by recursion below) is in
     * [exclusions] — the whole subtree is then excluded and no descendant
     * can independently read otherwise (that is exactly what the push-down
     * write model in [toggleFolderExclusion] exists to prevent from ever
     * being needed: if a descendant had been re-included, the ancestor's
     * blanket row would already have been lifted before this fold runs).
     *
     * Otherwise, the node's own direct [FolderNode.tracks] (if any) count as
     * one implicit CHECKED unit, folded against every subfolder's own
     * [CheckState] (recursive): all-CHECKED units → CHECKED, all-UNCHECKED
     * → UNCHECKED, anything mixed → INDETERMINATE. An empty folder (no
     * tracks, no subfolders) is trivially CHECKED — nothing in it can be
     * excluded, so there is nothing to report as anything else.
     */
    fun stateFor(
        node: FolderNode,
        exclusions: Set<String>,
        ancestorExcluded: Boolean = false,
    ): CheckState {
        if (node.path == FolderTreeBuilder.OTHER_SOURCES_PATH) return CheckState.CHECKED
        if (ancestorExcluded || node.path in exclusions) return CheckState.UNCHECKED

        val childStates = node.subfolders.map { stateFor(it, exclusions, ancestorExcluded = false) }
        val units = if (node.tracks.isNotEmpty()) childStates + CheckState.CHECKED else childStates

        return when {
            units.isEmpty() -> CheckState.CHECKED
            units.all { it == CheckState.CHECKED } -> CheckState.CHECKED
            units.all { it == CheckState.UNCHECKED } -> CheckState.UNCHECKED
            else -> CheckState.INDETERMINATE
        }
    }

    /** [stateFor] for every node reachable from [tree], keyed by [FolderNode.path]. */
    fun computeStates(tree: List<FolderNode>, exclusions: Set<String>): Map<String, CheckState> =
        buildMap { tree.forEach { collectStates(it, exclusions, ancestorExcluded = false, this) } }

    private fun collectStates(
        node: FolderNode,
        exclusions: Set<String>,
        ancestorExcluded: Boolean,
        out: MutableMap<String, CheckState>,
    ) {
        val state = stateFor(node, exclusions, ancestorExcluded)
        out[node.path] = state
        val childAncestorExcluded = ancestorExcluded || node.path in exclusions
        node.subfolders.forEach { collectStates(it, exclusions, childAncestorExcluded, out) }
    }

    /**
     * Total folder count and in-scope (CHECKED or INDETERMINATE — i.e. NOT
     * fully excluded) folder count across [tree], for the picker/entry
     * summary line ("Fingerprinting N of M folders"). The opaque "Other
     * Sources" node counts toward both — always in scope.
     */
    fun scopeSummary(tree: List<FolderNode>, exclusions: Set<String>): ScopeSummary {
        val states = computeStates(tree, exclusions)
        val total = states.size
        val inScope = states.values.count { it != CheckState.UNCHECKED }
        return ScopeSummary(inScopeFolders = inScope, totalFolders = total)
    }

    data class ScopeSummary(val inScopeFolders: Int, val totalFolders: Int) {
        val isNarrowed: Boolean get() = inScopeFolders < totalFolders
    }

    /**
     * Returns the new exclusion set after setting [targetPath]'s checked
     * state to [checked] (`true` = fully in scope, `false` = fully
     * excluded), given the folder hierarchy [tree] and the [currentExclusions]
     * set. Never mutates [currentExclusions] — a pure function from (tree,
     * old set, one requested change) to a new set; the caller diffs
     * old-vs-new to decide which [ExcludedFingerprintFolderDao] calls to
     * issue (see [FingerprintScopeViewModel]).
     *
     * The opaque "Other Sources" node ([FolderTreeBuilder.OTHER_SOURCES_PATH])
     * is a no-op for both directions — no exclusion row may ever be persisted for it.
     * Callers should not route a tap on that row
     * here at all (the picker renders it disabled), but this function stays
     * defensively inert for it regardless.
     */
    fun toggleFolderExclusion(
        tree: List<FolderNode>,
        currentExclusions: Set<String>,
        targetPath: String,
        checked: Boolean,
    ): Set<String> {
        if (targetPath == FolderTreeBuilder.OTHER_SOURCES_PATH) return currentExclusions

        if (!checked) {
            // Exclude: drop any now-redundant descendant/duplicate rows, add targetPath.
            val stripped = currentExclusions.filterNot {
                it == targetPath || it.startsWith("$targetPath/")
            }.toSet()
            return minimizeExclusionSet(stripped + targetPath)
        }

        // Include: strip any row equal to or nested under targetPath (clears a
        // directly-excluded target, or an INDETERMINATE target's own excluded
        // descendants — neither needs push-down, there is no ancestor to lift).
        var working = currentExclusions.filterNot {
            it == targetPath || it.startsWith("$targetPath/")
        }.toSet()

        // Find EVERY strict ancestor whose row currently covers targetPath —
        // not just the nearest one. [minimizeExclusionSet] guarantees no two
        // rows are ever in an ancestor/descendant relationship, so under a
        // lawful single-write history there is at most one; but a stale
        // Compose snapshot racing [FingerprintScopeRoute.applyExclusions]
        // (two rapid taps diffing against different reads of the exclusion
        // set) can persist a NON-minimal [currentExclusions] with two or more
        // covering ancestors stacked on the same path. Lifting only the
        // nearest one (the former `firstOrNull` here) left the outer
        // ancestor's row in place, silently re-excluding targetPath again —
        // this fold must be robust to a non-minimal input, not just produce
        // a minimal output. Every covering ancestor is lifted and pushed
        // down, OUTERMOST-FIRST — pushDown from an inner ancestor is a strict
        // subset of pushDown from an outer one along the same path, so
        // processing outer-to-inner and accumulating means an inner
        // ancestor's push-down (if it's also covered by this loop) only ever
        // adds siblings, never contradicts an outer pass.
        val coveringAncestors = currentExclusions.filter { candidate ->
            candidate != targetPath && targetPath.startsWith("$candidate/")
        }.sortedBy { it.length } // outermost (shortest path) first
        for (coveringAncestor in coveringAncestors) {
            val ancestorNode = findNode(tree, coveringAncestor)
            if (ancestorNode != null) {
                working = working - coveringAncestor
                val pushed = mutableSetOf<String>()
                pushDown(ancestorNode, targetPath, pushed)
                working = working + pushed
            }
        }

        return minimizeExclusionSet(working)
    }

    /**
     * Walks from [current] toward [targetPath]; every sibling subfolder NOT
     * on the path to [targetPath] is added to [acc] (it stays excluded — the
     * lifted ancestor's coverage is replaced by these). Recursion stops the
     * moment [current] itself equals [targetPath] (nothing further down is
     * excluded — that whole subtree is exactly what is being re-included).
     */
    private fun pushDown(current: FolderNode, targetPath: String, acc: MutableSet<String>) {
        if (current.path == targetPath) return
        for (child in current.subfolders) {
            if (child.path == targetPath || targetPath.startsWith("${child.path}/")) {
                pushDown(child, targetPath, acc)
            } else {
                acc.add(child.path)
            }
        }
    }

    private fun findNode(nodes: List<FolderNode>, path: String): FolderNode? {
        for (node in nodes) {
            if (node.path == path) return node
            findNode(node.subfolders, path)?.let { return it }
        }
        return null
    }

    /**
     * Drops any row that has an ancestor also present in [paths] (the
     * ancestor's row already covers it — a descendant row would be
     * redundant). Guarantees the class KDoc's "no two rows in an
     * ancestor/descendant relationship" invariant regardless of how the
     * caller arrived at [paths].
     */
    private fun minimizeExclusionSet(paths: Set<String>): Set<String> =
        paths.filterNot { p -> paths.any { other -> other != p && p.startsWith("$other/") } }.toSet()
}
