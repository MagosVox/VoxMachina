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

package com.voxmachinaaudio.player.data.rooted

import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.FolderTreeBuilder

/**
 * What the folder picker shows when the library is not yet knowable, knowable but empty, or only opaque.
 */
enum class PickerPosture {
    /** `!librarySongsReady`, or an empty tree while a scan or rebuild runs: no verdict, no action, no "empty" text. */
    PENDING,

    /** Ready and settled, with an empty tree: the reason is stated. */
    NO_LIBRARY,

    /** The tree holds only sources that cannot be traced to a folder: the reason is stated; no action. */
    ONLY_OPAQUE,

    /** At least one folder may be chosen. */
    READY,
}

/** Why the From Folder button is, or is not, available. */
enum class FromFolderGate {
    AVAILABLE,

    /** Transient (the library or the scroll store has not spoken): dimmed, NO line (it would flash at cold start). */
    WAITING,

    /** Persistent: the library is settled and its tree holds no folder. A reason line stands. */
    EMPTY_TREE,

    /** Persistent: the scroll store cannot be read. A reason line stands. */
    UNREADABLE,
}

/** Pure decisions and one shared helper behind the folder picker and the create dialog. */
object RootedPickerModel {

    /** True when the library's list may be read as settled truth: trusted, and no scan or rebuild in flight. */
    fun settled(librarySongsReady: Boolean, scanCompleted: Boolean, isScanning: Boolean): Boolean =
        librarySongsReady && scanCompleted && !isScanning

    /**
     * The one shared recursive track count of every node of [tree], keyed by [FolderNode.path]: a node's own
     * tracks plus every descendant's, computed in ONE recursion per tree. The picker's row subtitles, its
     * pinned action's count and the create dialog's "subfolders on" count all read this map, so a row and the
     * action it leads to cannot disagree. A phantom root (`volume:relPath`, trackless and childless) maps to 0.
     */
    fun recursiveCounts(tree: List<FolderNode>): Map<String, Int> {
        val out = HashMap<String, Int>()
        fun walk(node: FolderNode): Int {
            val total = node.tracks.size + node.subfolders.sumOf(::walk)
            out[node.path] = total
            return total
        }
        tree.forEach(::walk)
        return out
    }

    /**
     * The nodes of [nodes] the picker lists: those whose recursive count in [counts] is above zero (this drops
     * the phantom roots) and that are not the synthetic Other Sources node (shown separately, disabled).
     */
    fun listable(nodes: List<FolderNode>, counts: Map<String, Int>): List<FolderNode> =
        nodes.filter { (counts[it.path] ?: 0) > 0 && it.path != FolderTreeBuilder.OTHER_SOURCES_PATH }

    /** The synthetic Other Sources node among [nodes], if any. */
    fun opaqueNode(nodes: List<FolderNode>): FolderNode? = nodes.firstOrNull { it.path == FolderTreeBuilder.OTHER_SOURCES_PATH }

    /**
     * THE one decision table for what the library lets the rooted surfaces say: the picker reads it over its
     * [tree], and [fromFolderGate] maps it (the button's availability is this table's verdict, one step narrower).
     */
    fun posture(librarySongsReady: Boolean, settled: Boolean, tree: List<FolderNode>, counts: Map<String, Int>): PickerPosture =
        posture(librarySongsReady, settled, treeEmpty = tree.isEmpty(), noneListable = listable(tree, counts).isEmpty())

    /** The table itself, over the two facts it reads of a tree: that it is empty, and that no node of it may be listed. */
    private fun posture(librarySongsReady: Boolean, settled: Boolean, treeEmpty: Boolean, noneListable: Boolean): PickerPosture = when {
        !librarySongsReady -> PickerPosture.PENDING
        treeEmpty -> if (settled) PickerPosture.NO_LIBRARY else PickerPosture.PENDING
        noneListable -> PickerPosture.ONLY_OPAQUE
        else -> PickerPosture.READY
    }

    /** The node at [path] anywhere in [tree], or null. */
    fun findNode(tree: List<FolderNode>, path: String): FolderNode? {
        for (node in tree) {
            if (node.path == path) return node
            findNode(node.subfolders, path)?.let { return it }
        }
        return null
    }

    /** True when every path of [navStack] names a child of the node before it (a restored stack that still resolves). */
    fun stackResolves(tree: List<FolderNode>, navStack: List<String>): Boolean {
        var nodes = tree
        for (path in navStack) {
            val found = nodes.firstOrNull { it.path == path } ?: return false
            nodes = found.subfolders
        }
        return true
    }

    /** `Include subfolders` count for [node]: recursive when [includeSubfolders], else the direct tracks. */
    fun liveCount(node: FolderNode?, counts: Map<String, Int>, includeSubfolders: Boolean): Int =
        if (node == null) 0 else if (includeSubfolders) counts[node.path] ?: 0 else node.tracks.size

    /** The default name for a scroll over [base], free among [taken] names: [base], else "[base] (2)", "(3)", ... */
    fun freeName(base: String, taken: Set<String>): String {
        val clean = base.trim()
        if (clean !in taken) return clean
        var n = 2
        while ("$clean ($n)" in taken) n++
        return "$clean ($n)"
    }

    /**
     * The folder tree as the rooted surfaces may read it: NULL until it has SPOKEN. The tree's own seed is an empty
     * list, indistinguishable from the tree of an empty library, so it counts as spoken only when the library
     * collector has delivered its first list ([libraryLoaded]) AND the tree is not empty while the library holds
     * songs ([songCount] above zero: the tree is then a pass behind the songs, not the tree of an empty library).
     */
    fun spokenTree(tree: List<FolderNode>, libraryLoaded: Boolean, songCount: Int): List<FolderNode>? =
        if (!libraryLoaded || (tree.isEmpty() && songCount > 0)) null else tree

    /**
     * The availability of From Folder and, when it is not available, whether a reason line stands.
     * [treeEmpty] is null until the folder tree has SPOKEN (the ViewModel's `rootedFolderTree` is null): its
     * empty seed is indistinguishable from an empty library, so an unspoken tree is WAITING (dim, no line),
     * never EMPTY_TREE.
     */
    fun fromFolderGate(
        librarySongsReady: Boolean,
        settled: Boolean,
        treeEmpty: Boolean?,
        rootedLoaded: Boolean,
        rootedUnreadable: Boolean,
    ): FromFolderGate = when {
        rootedUnreadable -> FromFolderGate.UNREADABLE
        !rootedLoaded || treeEmpty == null -> FromFolderGate.WAITING
        // [posture]'s verdict, mapped. A tree of only opaque sources still leaves From Folder AVAILABLE: the
        // picker it opens states the reason (ONLY_OPAQUE) beside its disabled Other Sources row. So the gate
        // asks the table with a tree that holds something listable, and a non-empty tree is AVAILABLE either way.
        else -> when (posture(librarySongsReady, settled, treeEmpty = treeEmpty, noneListable = false)) {
            PickerPosture.PENDING -> FromFolderGate.WAITING
            PickerPosture.NO_LIBRARY -> FromFolderGate.EMPTY_TREE
            PickerPosture.ONLY_OPAQUE, PickerPosture.READY -> FromFolderGate.AVAILABLE
        }
    }

    /** Which NoTracks text a scroll with no members reads. */
    enum class NoTracksVariant { ABSENT, DIRECT }

    /**
     * [NoTracksVariant.DIRECT] only when it is witnessed: subfolders OFF and the folder IS a node of the
     * tree (a node exists only if its subtree holds tracks, so the pointer to the toggle is true). Otherwise [NoTracksVariant.ABSENT].
     * A [tree] that has not spoken (null) witnesses nothing: [NoTracksVariant.ABSENT].
     */
    fun noTracksVariant(rule: RootedScroll, tree: List<FolderNode>?): NoTracksVariant =
        if (tree != null && !rule.includeSubfolders && findNode(tree, rule.folder) != null) NoTracksVariant.DIRECT else NoTracksVariant.ABSENT
}
