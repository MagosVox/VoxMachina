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

/**
 * Lane-neutral sort option for [LibrarySource.browseTracks] folder/list browsing. Most values
 * map onto a lane's own server sort; [FILENAME], [TRACK] and [OLDEST] are client-only orders that
 * no lane sends to its server (each lane's mapper sends its default for them).
 *
 * **Deliberately a distinct type from [com.voxmachinaaudio.player.data.SortMode]
 * (the local-library sort enum)** — that type carries LOCAL sort semantics
 * (`FOLDER`/`FILENAME`/`TRACK_NUMBER` have no server-delegated analog on any
 * surveyed lane) and is understood by the on-device sort
 * comparator, never a wire parameter. [BrowseSort] is the opposite shape: a
 * lane-neutral value that each [LibrarySource] implementation maps onto its
 * OWN native sort parameter (Subsonic `type=`, Jellyfin `SortBy`/`SortOrder`,
 * Plex `sort=`) — the UI never learns the native vocabulary, and no lane is
 * asked to understand a value it cannot honor (see [LibrarySource.sortCapabilities]).
 *
 * **[ServerDefault] is the load-bearing dormancy member.**
 * Every lane's [LibrarySource.browseTracks] mapper MUST translate
 * [ServerDefault] to EXACTLY the value that lane sent before sorting existed
 * — reproducing today's output byte-for-byte on the default path is the
 * entire dormancy contract (mirrors [requestedPageSize]'s
 * own "the default reproduces current behaviour" discipline, `DEFAULT_PAGE_SIZE`).
 *
 * The remaining members are the lane-neutral vocabulary every sortable
 * lane maps a SUBSET of (never all of them, per [LibrarySource.sortCapabilities]'s
 * own honesty contract) — see each lane's own `browseTracks`/`sortCapabilities`
 * KDoc for its mapping table.
 */
public enum class BrowseSort {
    /** Reproduces today's exact per-lane default output (dormancy — see class KDoc). */
    ServerDefault,

    /** Alphabetical by track/item title. */
    TITLE,

    /** Alphabetical by track-level performing artist. */
    ARTIST,

    /** Alphabetical by album title. */
    ALBUM,

    /** Alphabetical by the album-credited artist (groups compilations). */
    ALBUM_ARTIST,

    /** Alphabetical by the file name in the server's path. Client-side only. */
    FILENAME,

    /** Disc, then track number, then title; a track with no number last. Client-side only. */
    TRACK,

    /** Newest-added-to-library first. */
    RECENT,

    /** Oldest-added-to-library first. Client-side only. */
    OLDEST,
}
