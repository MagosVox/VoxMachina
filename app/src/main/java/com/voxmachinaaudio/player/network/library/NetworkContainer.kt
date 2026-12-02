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
 * A navigable node (artist, album, or folder) in a network media server's
 * browse hierarchy; lane-neutral.
 *
 * Carries exactly the surface [com.voxmachinaaudio.player.ui.screens.ContentDirectoryBrowseScreen]
 * reads from `DIDLContainer` today: [id] (Compose row key and drill-in
 * target), [title] (row label and breadcrumb text), [childCount] (advisory
 * item count, rendered when present). `DIDLContainer.parentId` is DLNA-wire
 * bookkeeping with no reader outside `network.content` and stays there.
 *
 * @property id Server-native container object ID.
 * @property title Human-readable container title.
 * @property childCount Advisory number of direct children, or null if not
 *   advertised by the server.
 * @property albumArtist Distinct album/library-credited artist for an
 *   album-shaped container, when the lane's container-list response cheaply
 *   carries one.
 *   Populated at Subsonic's
 *   album-container builder (`AlbumID3.artist`); null where a lane's
 *   container builder carries no such data (the lane does not reach out
 *   into a second HTTP fetch to populate it) — see each lane's own
 *   `toContainer`/`toAlbumContainer` mapping site for its per-container-type
 *   population.
 * @property dateAddedEpochMs Normalized "date added to library" as epoch
 *   milliseconds for this container, when the lane's container-list response
 *   cheaply carries one — companion to [albumArtist]. Populated
 *   at Subsonic's album-container builder (`AlbumID3.created`, ISO-8601 →
 *   epoch ms via [parseIso8601ToEpochMs]); null where not cheaply available.
 */
public data class NetworkContainer(
    val id: String,
    val title: String,
    val childCount: Int?,
    val albumArtist: String? = null,
    val dateAddedEpochMs: Long? = null,
)
