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
 * The listener-facing name of a volume and of a folder path.
 * THE single producer for the detail's rule line, the create dialog's path line, the picker's root rows, its
 * breadcrumb segments and its choose action, so a path never reads two ways.
 *
 * A path's volume root is found by `FolderTreeBuilder.volumeRootOf`, the one rule the tree builder itself
 * uses, and its label follows the idiom of `LibraryRootsScreen` (which takes its vocabulary from here):
 * `/storage/emulated/<id>` is "Internal storage"; `/storage/XXXX-XXXX` is "Removable storage", with the
 * serial added ("Removable storage (A1B2-C3D4)") only when TWO or more such volumes exist, so two cards are never
 * two identical rows; any other `/storage/<x>` is "External · <x>"; any other root keeps its raw leaf name.
 * `FolderNode.name` and `FolderTreeBuilder` are not touched: the Library browser and the folder picker keep
 * the raw names.
 */
object RootedDisplayPath {

    const val INTERNAL_LABEL = "Internal storage"
    const val REMOVABLE_LABEL = "Removable storage"

    /** The prefix of a `/storage/<x>` mount that is neither emulated storage nor a card: "External · <x>". */
    const val EXTERNAL_PREFIX = "External · "

    /**
     * Segments are joined with a no-break space before the chevron, so a wrapped path never begins a line with
     * the chevron: the break falls after it.
     */
    const val SEPARATOR = " › "

    /** The serial a removable card's volume is named by (`XXXX-XXXX`). */
    val removableSerial = Regex("[A-F0-9]{4}-[A-F0-9]{4}", RegexOption.IGNORE_CASE)

    private fun isRemovableRoot(root: String): Boolean {
        val segs = root.trimStart('/').split("/").filter { it.isNotEmpty() }
        return segs.size == 2 && segs[0] == "storage" && removableSerial.matches(segs[1])
    }

    /** How many distinct removable volumes the volume roots [roots] hold. */
    fun removableCountOfRoots(roots: Collection<String>): Int = roots.distinct().count(::isRemovableRoot)

    /**
     * THE one removable-volume count: the volumes the listener has are the built [tree]'s roots PLUS the volume
     * of every folder playlist's folder in [rules] (ALL of them, never one), so a card whose SD card has been
     * ejected still counts as a volume, and the picker, the create dialog, the list cards and the detail page
     * all label a volume the same way. A volume label is therefore never read two ways.
     */
    fun removableCountOf(tree: List<FolderNode>, rules: List<RootedScroll>): Int =
        removableCountOfRoots(tree.map { it.path } + rules.map { FolderTreeBuilder.volumeRootOf(it.folder) })

    /** The label of the volume whose root is [rootPath], given [removableCount] removable volumes in all. */
    fun volumeLabel(rootPath: String, removableCount: Int): String {
        val leaf = rootPath.substringAfterLast('/').ifEmpty { rootPath }
        val segs = rootPath.trimStart('/').split("/").filter { it.isNotEmpty() }
        return when {
            segs.size == 3 && segs[0] == "storage" && segs[1] == "emulated" -> INTERNAL_LABEL
            isRemovableRoot(rootPath) ->
                if (removableCount >= 2) "$REMOVABLE_LABEL ($leaf)" else REMOVABLE_LABEL
            segs.size == 2 && segs[0] == "storage" -> "$EXTERNAL_PREFIX$leaf"
            else -> leaf
        }
    }

    /**
     * The display segments of [path]: the volume's label, then each segment beneath the volume root. A volume
     * root itself is the label alone. Segment `i` of a picker nav stack maps to `segments(stack[i])`'s last
     * entry, so segment index still equals nav-stack index.
     */
    fun segments(path: String, removableCount: Int): List<String> {
        val trimmed = path.trimEnd('/').ifEmpty { path }
        val root = FolderTreeBuilder.volumeRootOf(trimmed)
        val rest = trimmed.removePrefix(root).split('/').filter { it.isNotEmpty() }
        return listOf(volumeLabel(root, removableCount)) + rest
    }

    /** [segments] joined with [SEPARATOR]. */
    fun display(path: String, removableCount: Int): String = segments(path, removableCount).joinToString(SEPARATOR)

    /**
     * The name shown for the folder at [path] itself: the volume label for a volume root, else the leaf. The
     * picker's rows, its choose action, and a scroll's default name take it.
     */
    fun leafName(path: String, removableCount: Int): String = segments(path, removableCount).last()
}
