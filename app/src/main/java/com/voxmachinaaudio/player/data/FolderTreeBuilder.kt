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

import java.text.Collator
import java.util.Locale

/**
 * Builds a [FolderNode] tree from a flat song list.
 *
 * Pure Kotlin — no Android dependencies. Safe to call from any layer.
 *
 * Rules:
 * - Each storage volume appears as a separate root entry.
 * - Subfolders at every level are sorted alphabetically by name (using locale-aware [Collator]).
 * - Each node's [FolderNode.tracks] carries only its direct-child tracks, not recursive contents.
 * - Songs stored directly at the volume root (e.g. `/storage/emulated/0/song.mp3`) are assigned
 *   to that volume's [FolderNode.tracks].
 * - Intermediate folders that contain no direct tracks but do contain subfolders are included in
 *   the tree (they have an empty [FolderNode.tracks] and non-empty [FolderNode.subfolders]).
 * - An empty song list returns an empty list.
 * - Songs with an empty [Song.folderPath] (after trimming trailing slashes) are silently
 *   excluded from the tree. This is a data-quality guard; no crash, no fabricated path.
 */
object FolderTreeBuilder {

    /**
     * Synthetic path of the "Other Sources" root built from opaque-authority
     * (`saf:`-prefixed) [Song.folderPath] rows — exposed as a public constant
     * so callers that must recognize
     * this one synthetic node (the fingerprint scope picker:
     * render it non-excludable, never persist an exclusion
     * row for it) compare against the SAME literal this file constructs it
     * from, rather than a second hardcoded `"saf:other-sources"` copy.
     */
    const val OTHER_SOURCES_PATH = "saf:other-sources"

    /**
     * Builds the folder tree from [songs].
     *
     * @return One [FolderNode] per storage volume root. Empty list if [songs] is empty.
     */
    fun build(songs: List<Song>): List<FolderNode> {
        if (songs.isEmpty()) return emptyList()

        // Rows with opaque-authority folderPath ("saf:...") go under a synthetic "Other Sources"
        // root rather than the /storage volume detection pipeline (which depends on POSIX path shape).
        val (opaqueAuthority, regular) = songs.partition { it.folderPath.startsWith("saf:") }

        val collator = Collator.getInstance(Locale.getDefault()).apply {
            strength = Collator.SECONDARY
        }

        if (regular.isEmpty() && opaqueAuthority.isEmpty()) return emptyList()

        val regularTree = buildRegularTree(regular, collator)
        if (opaqueAuthority.isEmpty()) return regularTree
        val otherSources = FolderNode(
            path = OTHER_SOURCES_PATH,
            name = "Other Sources",
            subfolders = emptyList(),
            tracks = opaqueAuthority,
        )
        return regularTree + otherSources
    }

    private fun buildRegularTree(songs: List<Song>, collator: Collator): List<FolderNode> {
        if (songs.isEmpty()) return emptyList()
        // Step 1: Group songs by normalized folder path.
        val tracksByFolder: Map<String, List<Song>> = buildMap<String, MutableList<Song>> {
            for (song in songs) {
                val path = song.folderPath.trimEnd('/')
                if (path.isNotEmpty()) {
                    getOrPut(path) { mutableListOf() }.add(song)
                }
            }
        }

        // Step 2: Detect volume roots from the set of folders that contain songs.
        val volumeRoots: List<String> = detectVolumeRoots(tracksByFolder.keys)
            .sortedWith(compareBy(collator) { volumeLabel(it) })

        // Step 3: Collect all known folder paths — folders with songs PLUS all intermediate
        // ancestor folders between song folders and their volume root. This ensures that
        // intermediate directories (with no direct tracks) appear in the tree.
        val allPaths: Set<String> = buildSet {
            addAll(volumeRoots)
            for (songFolder in tracksByFolder.keys) {
                var current = songFolder
                while (true) {
                    add(current)
                    // Stop climbing once we've hit a volume root.
                    if (volumeRoots.any { current == it }) break
                    val parent = current.substringBeforeLast('/', "")
                    if (parent.isEmpty() || parent == current) break
                    current = parent
                }
            }
        }

        // Step 4: Build the tree recursively from each volume root.
        return volumeRoots.map { root -> buildNode(root, tracksByFolder, allPaths, collator) }
    }

    /**
     * Detects distinct storage volume roots from a collection of folder paths.
     *
     * Android storage conventions:
     *   Internal storage: `/storage/emulated/0`  — volume root is 3 segments deep
     *                                               (`storage` / `emulated` / user-id, typically `0`)
     *   External SD card: `/storage/XXXX-XXXX`   — volume root is 2 segments deep
     *                                               (`storage` / card-id)
     *
     * The distinguishing rule: if the second segment is `"emulated"`, the volume root
     * requires a third segment (the user-id). All other `/storage/X` paths are SD cards
     * whose root is the two-segment prefix `/storage/X`.
     *
     * Non-`/storage/` paths (unusual on Android) use the first segment only.
     * Songs with empty or pathological folder paths are pre-filtered before reaching this function.
     */
    private fun detectVolumeRoots(paths: Collection<String>): List<String> =
        paths.map(::volumeRootOf).distinct()

    /**
     * THE per-path volume-root rule described on [detectVolumeRoots]: the volume root that a folder path
     * lives on. [build] takes the distinct values of it over the songs' folders as the tree's roots, and the
     * rooted surfaces (`RootedDisplayPath`) call it to name a path's volume, so the two can never disagree.
     */
    internal fun volumeRootOf(path: String): String {
        val segs = path.trimStart('/').split("/").filter { it.isNotEmpty() }
        return when {
            segs.size >= 3 && segs[0] == "storage" && segs[1] == "emulated" ->
                "/storage/emulated/${segs[2]}"
            // External SD card: /storage/XXXX-XXXX (2 segments — card-id is the volume)
            segs.size >= 2 && segs[0] == "storage" -> "/storage/${segs[1]}"
            segs.size == 1 && segs[0] == "storage" -> "/storage"
            segs.isNotEmpty() -> "/${segs[0]}"
            else -> "/"
        }
    }

    /** Recursively builds a [FolderNode] for [path]. */
    private fun buildNode(
        path: String,
        tracksByFolder: Map<String, List<Song>>,
        allPaths: Set<String>,
        collator: Collator,
    ): FolderNode {
        val directTracks = tracksByFolder[path] ?: emptyList()

        val childPaths = allPaths
            .filter { it != path && isDirectChild(parent = path, candidate = it) }
            .sortedWith(compareBy(collator) { it.substringAfterLast('/') })

        val subfolders = childPaths.map { child ->
            buildNode(child, tracksByFolder, allPaths, collator)
        }

        return FolderNode(
            path = path,
            name = path.substringAfterLast('/').ifEmpty { path },
            subfolders = subfolders,
            tracks = directTracks,
        )
    }

    /**
     * Returns true iff [candidate] is an immediate child of [parent].
     *
     * An immediate child has [parent] as a strict prefix and exactly one additional path segment.
     * `/music/rock` is a direct child of `/music`; `/music/rock/pop` is not.
     */
    internal fun isDirectChild(parent: String, candidate: String): Boolean {
        if (!candidate.startsWith(parent)) return false
        val remainder = candidate.removePrefix(parent)
        if (!remainder.startsWith('/')) return false
        val segment = remainder.drop(1)
        return segment.isNotEmpty() && '/' !in segment
    }

    private fun volumeLabel(path: String): String =
        path.substringAfterLast('/').ifEmpty { path }
}
