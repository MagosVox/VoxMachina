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

package com.voxmachinaaudio.player.network.plex

/**
 * Wire-adjacent model types for the Plex lane.
 * Grouped in one file (unlike Subsonic/Jellyfin's per-shape files) since each
 * type here is small.
 */

/** `POST /api/v2/pins?strong=true` response — the pin this install polls
 *  against until the user approves it in a browser. */
data class PlexPin(val id: Long, val code: String)

/** `GET /api/v2/pins/{id}` poll response. [authToken] is `null` while the
 *  pin is still awaiting user approval — the documented, expected steady
 *  state of an in-progress poll, never an error shape (mirrors
 *  [com.voxmachinaaudio.player.network.jellyfin.JellyfinQuickConnectPoll]'s
 *  own "absence reads as not-yet" lenience). */
data class PlexPinPoll(val authToken: String?)

/** `GET /api/v2/user` response — [PlexCredentialProvider]'s own renewal
 *  probe's parsed shape (see that class's KDoc "Refresh mechanism, honestly
 *  scoped"). Both fields nullable/lenient — this call's own consumer only
 *  needs success-vs-401, not these fields. */
data class PlexAccountUser(val username: String?, val email: String?)

/**
 * One candidate address for a [PlexResource].
 * A connection with `relay=true`
 * is DROPPED at the parser ([PlexAccountApiClient.getResources]) and never
 * reaches this type at all — every [PlexConnection] this codebase ever holds
 * is, by construction, a non-relay candidate.
 */
data class PlexConnection(
    val uri: String,
    val address: String,
    val port: Int,
    val local: Boolean,
    val https: Boolean,
)

/** One `/resources` entry — a Plex Media Server this account can see.
 *  [connections] has already had every `relay=true` candidate excluded
 *  — may be empty if this server's only advertised paths were relay. */
data class PlexResource(
    val clientIdentifier: String,
    val name: String,
    val owned: Boolean,
    val connections: List<PlexConnection>,
)

/** `/library/sections` entry. [type] `"artist"` is the music-library
 *  section type this lane's [PlexLibrarySource] root listing filters to —
 *  mirrors real Plex vocabulary (`movie`/`show`/`artist`/`photo`). */
data class PlexSection(val key: String, val title: String, val type: String?)

/**
 * A `Directory`-shaped `MediaContainer` child — an artist or album row
 * (Plex `type=8`/`type=9`), the container-yielding shape in this lane's ID3-
 * style traversal (mirrors [com.voxmachinaaudio.player.network.subsonic.SubsonicArtistRef]/
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicAlbumRef]'s own
 * split, collapsed to one shape here since Plex's own wire response does
 * not distinguish the two at this grain — both are `ratingKey`+`title`
 * rows with a child count).
 *
 * @property albumArtist For an ALBUM
 *   row, this is the row's own `parentTitle` (the parent ARTIST's title;
 *   distinct from [PlexTrack]'s track-level `grandparentTitle` — one
 *   hierarchy level up). Null for a top-level artist row (no parent of its
 *   own) or any row whose response omits it — never fabricated.
 * @property addedAt The row's own
 *   `addedAt`, epoch SECONDS (Plex's native unit; converted to epoch
 *   milliseconds only at [PlexLibrarySource]'s [NetworkContainer][com.voxmachinaaudio.player.network.library.NetworkContainer]
 *   mapping site, `× 1000`, mirroring [PlexTrack.addedAt]'s own convention).
 *   Null on any response that omits it or carries a non-numeric value (see
 *   [PlexApiClient.parsePlexAddedAt]'s own honest-null discipline).
 */
data class PlexDirectoryRef(
    val ratingKey: String,
    val title: String,
    val childCount: Int?,
    val albumArtist: String? = null,
    val addedAt: Long? = null,
)

/**
 * `/playlists?playlistType=audio` playlist-index row.
 * A DELIBERATE sibling to [PlexDirectoryRef], not a
 * reuse of it: real Plex serves a playlist's song count under its own
 * `leafCount` field, a DIFFERENT JSON field name from [PlexDirectoryRef.childCount]'s
 * own `childCount` -- conflating the two under one Kotlin property name would
 * either fabricate a field neither row genuinely carries or silently coerce
 * two distinct real-world wire names into one, which the
 * byte-fidelity discipline treats as the same class of error as fabricating a
 * value outright. See [PlexApiClient.getPlaylists]'s own KDoc for the parse
 * site.
 *
 * @property leafCount Plex's own playlist song count (`leafCount`, NOT
 *   `childCount` -- see class KDoc). Threaded onto
 *   [com.voxmachinaaudio.player.network.library.NetworkContainer.childCount]
 *   at [PlexLibrarySource]'s own mapping site.
 * @property addedAt Epoch SECONDS (Plex's native unit) -- mirrors
 *   [PlexDirectoryRef.addedAt]'s own null-when-absent discipline
 *   ([PlexApiClient.parsePlexAddedAt]), converted to epoch milliseconds only
 *   at [PlexLibrarySource]'s own mapping site.
 */
data class PlexPlaylistRef(
    val ratingKey: String,
    val title: String,
    val leafCount: Int?,
    val addedAt: Long? = null,
)

/**
 * A `Track`-shaped `MediaContainer` child (Plex `type=10`) — the leaf shape
 * this lane's [PlexLibrarySource] maps to [com.voxmachinaaudio.player.network.library.NetworkTrack].
 *
 * @property mbidGuid Non-null only when `Guid[]` (requested via
 *   `includeGuids=1`, for witness stamping)
 *   carried an entry shaped `mbid://<recording-id>` — the ONLY [PlexTrack]
 *   field this lane's mapper treats as MBID-anchoring evidence (the three-
 *   witness ladder). A scalar `Guid`
 *   ([PlexTrack.locatorGuid], `plex://...`/`local://...`) is NEVER
 *   MBID-anchoring evidence — see that property's own KDoc.
 * @property locatorGuid The item's own scalar `guid` field (`plex://...` or
 *   `local://...` shape) — locator-only provenance (SERVER_METADATA/
 *   LOCATOR_ONLY tier), never a substitute for [mbidGuid].
 * @property albumArtist The
 *   row's own `grandparentTitle`, the album-credited artist. Distinct from
 *   [artist] (the true track PERFORMER, `originalTitle ?: grandparentTitle`
 *   — see [PlexApiClient.parseTrack]'s own KDoc for the re-split).
 * @property addedAt Plex's own `addedAt`
 *   field, epoch SECONDS (Plex's native unit; converted to epoch
 *   milliseconds only at [PlexLibrarySource]'s [NetworkTrack][com.voxmachinaaudio.player.network.library.NetworkTrack]
 *   mapping site, `× 1000`). Null on any response that omits it.
 * @property index The track's number on its disc (`index`); null when the row carries none.
 * @property parentIndex The track's disc number (`parentIndex`); null when the row carries none.
 * @property playlistItemId A playlist row's own membership id (`playlistItemID`), set only on rows of
 *   `/playlists/{id}/items`. It keys the row within its playlist and is never a track identity: the
 *   track's id is [ratingKey].
 */
data class PlexTrack(
    val ratingKey: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val parentRatingKey: String?,
    val index: Int?,
    val durationMs: Long?,
    val hasThumb: Boolean,
    val media: PlexMedia?,
    val mbidGuid: String?,
    val locatorGuid: String?,
    val albumArtist: String? = null,
    val addedAt: Long? = null,
    val parentIndex: Int? = null,
    val playlistItemId: String? = null,
)

/**
 * A track's `Media[0]` element — Plex nests format truth one level below the
 * `Track` row itself (`Media[].Part[]`), unlike Subsonic's flat `Child` or
 * Jellyfin's `MediaSources[]`. [PlexLibrarySource] reads only the FIRST
 * `Media`/`Part` pair — mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinItem.primaryMediaSource]'s
 * own "first/primary source" selection discipline; Plex's own client
 * convention is that `Media[0]` is the server's chosen default rendition.
 */
data class PlexMedia(
    val bitDepth: Int?,
    val samplingRate: Int?,
    val part: PlexPart?,
)

/**
 * A `Media.Part` element — Plex's own SOURCE-FILE truth carrier (provenance
 * discipline, mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinMediaSource.container]).
 * [container] is the source file's own container/extension (e.g. `"flac"`,
 * `"dsf"`) — catalog truth, never a transcoded-output claim. [file] is the file's path on the
 * server (`Part.file`), read only for its leaf (the track's file name); the stream locator is [key].
 */
data class PlexPart(val id: String?, val key: String?, val container: String?, val file: String? = null)
