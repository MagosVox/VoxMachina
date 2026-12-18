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

package com.voxmachinaaudio.player.network.library

import kotlinx.coroutines.flow.FlowCollector

/**
 * Decorates the [BrowsePageResult] emissions passing through it, prepending
 * [folder] to the FIRST [BrowsePageResult.Page] it sees (never a later one:
 * one folder, not a per-page repeat) and folding +1 onto
 * [BrowsePageResult.Completed.totalContainers] once that has happened. The
 * wrapped producer never builds or counts the folder; it is collected through
 * this instance as its [FlowCollector] receiver instead of the ambient one.
 * A lane wraps only when it offers the folder (see [LibrarySource.supportsPlaylists]).
 *
 * **[BrowsePageResult.PartialWithError] is ALSO decorated.**
 * [com.voxmachinaaudio.player.ui.viewmodel.ContentDirectoryBrowseViewModel]'s
 * own `PartialWithError` arm REPLACES the accumulated container list with
 * that result's own `containers` field rather than appending to it. Undecorated,
 * a mid-sweep fault occurring AFTER a successfully-decorated first page would
 * erase the already-shown folder the moment the partial-error state lands.
 * [BrowsePageResult.Error] is left untouched, even when it follows the folder: a total
 * failure (an auth rejection included) takes the screen's error state, as on any
 * other root, so the folder is not carried into it.
 */
internal class FirstPageFolderDecorator(
    private val downstream: FlowCollector<BrowsePageResult>,
    private val folder: NetworkContainer,
) : FlowCollector<BrowsePageResult> {
    private var folderEmitted = false

    override suspend fun emit(value: BrowsePageResult) {
        val decorated = when (value) {
            is BrowsePageResult.Page -> if (!folderEmitted) {
                folderEmitted = true
                value.copy(containers = listOf(folder) + value.containers)
            } else {
                value
            }
            is BrowsePageResult.Completed -> if (folderEmitted) {
                value.copy(totalContainers = value.totalContainers + 1)
            } else {
                value
            }
            is BrowsePageResult.PartialWithError -> if (folderEmitted) {
                value.copy(containers = listOf(folder) + value.containers)
            } else {
                value
            }
            is BrowsePageResult.Error -> value
        }
        downstream.emit(decorated)
    }
}
