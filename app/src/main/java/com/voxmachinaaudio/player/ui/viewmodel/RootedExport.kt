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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.rooted.RootedDisplayState
import com.voxmachinaaudio.player.data.rooted.RootedScrollViews
import com.voxmachinaaudio.player.data.rooted.RootedScrolls

/**
 * The export input of the Playlists tab, as pure functions.
 * The host and the ViewModel build the SAME list through [exportable], so what the listener can select and
 * what an export writes cannot differ.
 */
object RootedExport {

    /**
     * The playlists an export may write: [manual], in order, then one transient `Playlist(rule.id, rule.name,
     * members as Resolved)` for each scroll in Members, in the rules' order. A Pending or NoTracks scroll is
     * absent (its card says why it cannot be selected). While the scroll store is [unreadable] no scroll is
     * offered (the export proceeds over the manual playlists alone), and while the scrolls are
     * Loading there is none to offer.
     */
    fun exportable(manual: List<Playlist>, scrolls: RootedScrolls, unreadable: Boolean): List<Playlist> {
        if (unreadable || scrolls !is RootedScrolls.Ready) return manual
        val transient = scrolls.views
            .filter { RootedScrollViews.displayState(it) == RootedDisplayState.MEMBERS }
            .map { view ->
                Playlist(
                    id = view.rule.id,
                    name = view.rule.name,
                    entries = view.members.map { PlaylistEntry.Resolved(it.id) },
                )
            }
        return manual + transient
    }

    /**
     * The EXPORT load gate: `manualPlaylistsLoaded && (rootedScrollsLoaded ||
     * rootedScrollsUnreadable) && librarySongsReady`. It is the ViewModel's export gate, and it is a gate on
     * what is READ, not on what is DERIVED: it says the manual playlists, the scroll RULES and the library
     * list have each spoken. It does NOT say the derived views are current (the views follow the rules and
     * the library by one more pass); the export reads `rootedScrolls.value` at the moment it runs, which is
     * the same view the listener selected from. The host's PRUNE asks more, through [pruneGateOpen].
     * An unreadable scroll store never holds the manual playlists' export hostage.
     */
    fun gateOpen(
        manualLoaded: Boolean,
        rootedLoaded: Boolean,
        rootedUnreadable: Boolean,
        librarySongsReady: Boolean,
    ): Boolean = manualLoaded && (rootedLoaded || rootedUnreadable) && librarySongsReady

    /**
     * The PRUNE gate: [gateOpen] AND the scroll views are current. A restored selection holding scroll ids
     * is pruned against [exportable]; pruned against views a pass behind (or one derived over a rescan's
     * rebuild window, or before the scan settled) it would lose a scroll that is about to be a member
     * source. So the prune additionally waits until the scroll store is unreadable (no scroll is offered, so
     * the scroll ids are rightly dropped) or [rootedScrolls] is Ready and was derived over a trusted,
     * settled library ([RootedScrolls.Ready.overSettledLibrary]). The export gate is unchanged.
     */
    fun pruneGateOpen(
        manualLoaded: Boolean,
        rootedLoaded: Boolean,
        rootedUnreadable: Boolean,
        librarySongsReady: Boolean,
        rootedScrolls: RootedScrolls,
    ): Boolean {
        if (!gateOpen(manualLoaded, rootedLoaded, rootedUnreadable, librarySongsReady)) return false
        if (rootedUnreadable) return true
        return rootedScrolls is RootedScrolls.Ready && rootedScrolls.overSettledLibrary
    }
}
