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

import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.LibrarySource

/**
 * The container kinds that carry a Play All and Shuffle All row in network browse.
 *
 * Pure decisions, no Compose and no ViewModel, so the row's rules are JVM-testable.
 */
internal enum class PlayRowKind {
    /** A gathered tracks listing: the Tracks view, or one library's Tracks view. */
    TRACKS_VIEW,

    /** One album's tracks. */
    ALBUM_PAGE,

    /** One artist's page, whose row sits under its Albums and Tracks tabs. */
    ARTIST_PAGE,

    /** Every other container: no Play All row. */
    NONE,
}

/** How the Play All row shows. */
internal enum class PlayRowState {
    /** Not drawn. */
    HIDDEN,

    /** Drawn greyed, taps do nothing. */
    DISABLED,

    /** Drawn lit. */
    ENABLED,
}

/**
 * The row kind of [containerId] on [source]. An artist page and an album page are named by the lane;
 * the Tracks view is any other gathered container that is neither an artists listing nor a search.
 * A listing that lists one row per library is not gathered, so it is [PlayRowKind.NONE].
 */
internal fun playRowKind(source: LibrarySource, containerId: String): PlayRowKind {
    val gathered = source.gatheredSort(containerId) != null
    val artistsRoot = gathered && source.containersHeader(containerId) == ContainersHeader.ARTISTS
    return when {
        source.isArtistPage(containerId) -> PlayRowKind.ARTIST_PAGE
        source.isAlbumPage(containerId) -> PlayRowKind.ALBUM_PAGE
        source.isSearchContainer(containerId) || artistsRoot -> PlayRowKind.NONE
        gathered -> PlayRowKind.TRACKS_VIEW
        else -> PlayRowKind.NONE
    }
}

/**
 * Whether a Play or Shuffle may start: the listing is whole, carries no partial or failed result, is
 * not still being gathered, and has [hasTracks]. Applies to every Play and Shuffle control in network browse.
 */
internal fun canPlayTracks(
    isComplete: Boolean,
    hasPartialResults: Boolean,
    gathering: Boolean,
    hasTracks: Boolean,
): Boolean = isComplete && !hasPartialResults && !gathering && hasTracks

/**
 * How the row of [kind] shows. An artist page's row is always drawn. A Tracks view's or album page's row
 * is drawn greyed from the start of the load and lit once [canPlayTracks]; a partial result keeps it
 * greyed, and it is dropped when the listing ends in an error or completes with no tracks.
 */
internal fun playRowState(
    kind: PlayRowKind,
    isComplete: Boolean,
    hasPartialResults: Boolean,
    hasError: Boolean,
    gathering: Boolean,
    trackCount: Int,
): PlayRowState {
    if (kind == PlayRowKind.NONE) return PlayRowState.HIDDEN
    val lit = canPlayTracks(isComplete, hasPartialResults, gathering, trackCount > 0)
    return when {
        lit -> PlayRowState.ENABLED
        kind == PlayRowKind.ARTIST_PAGE -> PlayRowState.DISABLED
        hasError || (!hasPartialResults && isComplete && !gathering && trackCount == 0) -> PlayRowState.HIDDEN
        else -> PlayRowState.DISABLED
    }
}

/**
 * The Now Playing scope label for a queue started from the container at the top of [containerStack]
 * (pairs of container id and display name, root first), as the local library names it: the container's
 * name on an album page, an artist page, a folder below the root, and a playlist (a container listed
 * under the playlists index); null, no label, on a Tracks view, a view root and a search.
 */
internal fun networkQueueLabel(
    source: LibrarySource,
    containerStack: List<Pair<String, String>>,
    rowKind: PlayRowKind,
): String? {
    val (containerId, title) = containerStack.last()
    val isPlaylistPage = source.supportsPlaylists() && containerStack.size >= 2 &&
        source.isPlaylistsContainer(containerStack[containerStack.size - 2].first)
    return when {
        rowKind == PlayRowKind.ALBUM_PAGE || rowKind == PlayRowKind.ARTIST_PAGE -> title
        source.isFolderListing(containerId) && containerStack.size > 1 -> title
        isPlaylistPage -> title
        else -> null
    }
}
