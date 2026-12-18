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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.ui.viewmodel.NetworkContainerCrumb

/** The view a server browse opened under, with the root container its listing starts from. */
internal data class ResolvedNetworkView(val view: LibraryViewMode, val rootContainerId: String)

/** The order in which [resolveNetworkEntryView] falls back when the persisted view is not live. */
private val ENTRY_FALLBACK_ORDER = listOf(
    LibraryViewMode.ALBUMS,
    LibraryViewMode.ALBUM_ARTISTS,
    LibraryViewMode.ARTISTS,
    LibraryViewMode.TRACKS,
    LibraryViewMode.FOLDERS,
)

/**
 * Picks the view a server browse opens under, once, from the [offers] at entry.
 * The [persisted] view wins when its offer is [ViewOffer.Live]; otherwise the first live
 * offer in the fallback order (Albums, Album Artists, Artists, Tracks, Folders). Returns
 * `null` when [offers] is empty or none is live, meaning the lane offers no views and the
 * caller keeps its own root. Pure: the persisted choice is never rewritten by a fallback.
 */
internal fun resolveNetworkEntryView(
    persisted: LibraryViewMode,
    offers: Map<LibraryViewMode, ViewOffer>,
): ResolvedNetworkView? {
    val persistedOffer = offers[persisted]
    if (persistedOffer is ViewOffer.Live) return ResolvedNetworkView(persisted, persistedOffer.rootContainerId)
    for (view in ENTRY_FALLBACK_ORDER) {
        val offer = offers[view]
        if (offer is ViewOffer.Live) return ResolvedNetworkView(view, offer.rootContainerId)
    }
    return null
}

/**
 * The held children a browse restores under the view it resolved. Children are held under
 * the root of the view the browse was [held] in; when that view no longer resolves (it is
 * no longer live) the browse opens under another root, so the held children are dropped
 * rather than seeded beneath the wrong one. A browse that holds no view keeps its children.
 */
internal fun restoredChildren(
    held: LibraryViewMode?,
    resolved: ResolvedNetworkView?,
    children: List<NetworkContainerCrumb>,
): List<NetworkContainerCrumb> =
    if (held != null && resolved?.view != held) emptyList() else children
