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
 * The pure navigation logic of a drill-down over a [FolderNode] tree, shared by the
 * fingerprint-scope picker (`FingerprintScopeScreen`) and the folder picker so neither keeps
 * its own clone. Each screen owns its own nav stack (`rememberSaveable`); only the
 * resolution and the labels are shared.
 */

/**
 * The node [navStack] points at inside [tree], where [navStack] is the chain of [FolderNode.path]s from a
 * root downward; null at the root (an empty stack).
 *
 * **A stale stack resolves to null, the root,** not to its deepest surviving ancestor: the first path that
 * names no child of the node before it ends the walk at null. That is the behaviour both pickers
 * have always had, kept exactly. (The Library browser's own `currentFolderNode` differs, and is not touched.)
 */
internal fun resolveFolderNode(tree: List<FolderNode>, navStack: List<String>): FolderNode? {
    var nodes = tree
    var found: FolderNode? = null
    for (path in navStack) {
        found = nodes.firstOrNull { it.path == path }
        nodes = found?.subfolders ?: emptyList()
    }
    return found
}

/**
 * The breadcrumb labels for [navStack], root label excluded: each path's last segment, or the whole path
 * when it has none (a bare root such as `/`).
 */
internal fun folderBreadcrumbSegments(navStack: List<String>): List<String> =
    navStack.map { it.substringAfterLast('/').ifEmpty { it } }
