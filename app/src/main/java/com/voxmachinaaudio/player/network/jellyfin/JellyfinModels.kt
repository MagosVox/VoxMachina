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

package com.voxmachinaaudio.player.network.jellyfin

/**
 * Parsed `/System/Info/Public` UNAUTHENTICATED fingerprint.
 * Every field is nullable/lenient: this
 * codebase never trusts these values as identity ([serverId] is
 * corroboration only, never keyed on, as for the Jellyfin
 * `Id`/`machineIdentifier` field), and Jellyfin's own JSON shape has drifted
 * across releases (fields added/removed between 10.9/10.10/10.11 — this
 * class's whole reason for existing is to survive that drift by parsing
 * leniently rather than requiring every field).
 */
data class JellyfinSystemInfoPublic(
    val serverName: String?,
    val version: String?,
    val serverId: String?,
)

/**
 * A successful token-exchange outcome shared by `AuthenticateByName` and
 * `AuthenticateWithQuickConnect` — both endpoints answer the identical
 * `{"AccessToken": ..., "User": {"Id": ..., "Name": ...}, "ServerId": ...}`
 * shape.
 *
 * @property userName Jellyfin's own `User.Name`:
 *   the ONLY display identifier available for a Quick-Connect-negotiated
 *   enrollment ([userId] is an opaque GUID, never shown; a password-shape
 *   enrollment already has the caller-entered username and does not need
 *   this field at all). Nullable/lenient per this package's own "Lenient
 *   JSON parsing" discipline — absence degrades
 *   [com.voxmachinaaudio.player.network.credential.NetworkCredential.TokenWithUsername]'s
 *   stored username to [userId] at the call site, never a thrown exception.
 */
data class JellyfinAuthResult(
    val accessToken: String,
    val userId: String,
    val serverId: String?,
    val userName: String? = null,
)

/** `/QuickConnect/Initiate` response — [code] is shown to the user, [secret]
 *  is the caller-held correlator for [JellyfinApiClient.quickConnectConnect]
 *  and the eventual `AuthenticateWithQuickConnect` exchange. */
data class JellyfinQuickConnectInitiation(
    val code: String,
    val secret: String,
)

/** ONE poll of `/QuickConnect/Connect?secret=` — [authenticated] is `false`
 *  until the user approves the code server-side; the caller
 *  ([com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.pollQuickConnectOnce])
 *  owns the bounded polling loop, this class is a single snapshot. */
data class JellyfinQuickConnectPoll(
    val authenticated: Boolean,
)

/**
 * The two Jellyfin credential shapes:
 * a durable
 * username+password (silent re-auth eligible) vs. a durable token-only
 * credential minted via Quick Connect (structurally no password to re-auth
 * with). Persisted into [com.voxmachinaaudio.player.data.db.ServerEndpointDossierEntity.negotiatedScheme]
 * by [com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator]'s
 * `onNegotiated` binding — the same column
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator]
 * reuses for its own scheme name (that entity's own KDoc "open String, not
 * a closed enum" vocabulary).
 */
enum class JellyfinCredentialShapeKind {
    PASSWORD,
    TOKEN_ONLY,
}

/**
 * One `MediaStreams[]` entry from a Jellyfin `MediaSource`.
 * Only the `Type == "Audio"` stream carries the
 * [bitDepth]/[sampleRate]/[codec] triple [JellyfinItem.primaryAudioStream]
 * surfaces; video/subtitle streams on the same source are parsed identically
 * (this class is shape-neutral) but never selected by that accessor.
 */
data class JellyfinMediaStream(
    val type: String?,
    val codec: String?,
    val bitDepth: Int?,
    val sampleRate: Int?,
)

/**
 * One `MediaSources[]` entry — the SOURCE-FILE catalog truth [JellyfinLibrarySource]
 * threads onto [com.voxmachinaaudio.player.network.library.Advertised.SourceFile]
 * (never the negotiated `stream` response, this directory-listing
 * claim only). [container] is Jellyfin's own lowercase extension-shaped string
 * (e.g. `"flac"`, `"dsf"`) — the same vocabulary [suffix]-keyed MIME derivation
 * already expects (`NetworkExtensions.SOURCE_FILE_SUFFIX_TO_MIME`), so no
 * Jellyfin-specific MIME table is needed.
 *
 * @property id Jellyfin's own `MediaSources[].Id`.
 *   [JellyfinLibrarySource.toNetworkTrack] threads
 *   this SAME id onto [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient.buildStreamUrl]'s
 *   `MediaSourceId=` parameter, so the advertised-truth source and the
 *   actually-streamed source are structurally guaranteed to be the same one
 *   on a multi-source item. `null` on a single-source item (the common
 *   case) — see [buildStreamUrl]'s own KDoc for the degrade-to-today
 *   behaviour.
 */
data class JellyfinMediaSource(
    val id: String? = null,
    val container: String?,
    val size: Long?,
    val bitrate: Int?,
    val path: String?,
    val mediaStreams: List<JellyfinMediaStream>,
) {
    /** First `Type == "Audio"` stream, or null if [mediaStreams] carries none
     *  (a video-only or malformed source — honest absence, never fabricated). */
    val primaryAudioStream: JellyfinMediaStream?
        get() = mediaStreams.firstOrNull { it.type == "Audio" }
}

/**
 * One `/Items` response row — lenient per this package's own "Lenient JSON
 * parsing" KDoc (Jellyfin's shape has drifted across 10.9/10.10/10.11).
 *
 * @property type Jellyfin's own `Type` field verbatim (`"MusicArtist"`,
 *   `"MusicAlbum"`, `"Audio"`) — [JellyfinLibrarySource]'s shape-validation
 *   guard compares this against the `IncludeItemTypes` value the request
 *   declared (jellyfin#13084: an unrecognized `IncludeItemTypes` is silently
 *   IGNORED server-side, returning the whole library unfiltered).
 * @property collectionType Jellyfin's `CollectionType` verbatim (`"music"` for a music library); present
 *   on the `/UserViews` rows only.
 * @property mediaSources Present (via `Fields=MediaSources`) only on `Audio`
 *   item queries — empty on artist/album rows, which never request that field
 *   (fetched at BROWSE time so the pre-open refusal seam is computable
 *   with zero additional HTTP I/O at open).
 * @property musicBrainzTrackId `ProviderIds.MusicBrainzTrack`, present only
 *   when the caller requested `Fields=...,ProviderIds`
 *   on an `Audio`-yielding endpoint ([JellyfinApiClient.getTracks],
 *   [JellyfinApiClient.getTracksByAlbum], [JellyfinApiClient.searchItems],
 *   [JellyfinApiClient.getPlaylistItems]). Null on
 *   artist/album rows (never requested) and on any track whose server-side
 *   metadata provider never captured a MusicBrainz recording match. Never
 *   derived from decoder output — directory-provenance only, same discipline
 *   as [com.voxmachinaaudio.player.network.subsonic.SubsonicSong.musicBrainzId].
 * @property dateCreated Jellyfin's own `DateCreated`
 *   field, present only when the caller requested `Fields=...,DateCreated`
 *   (same opt-in-field discipline as [mediaSources]/[musicBrainzTrackId]) —
 *   requested by the `Audio`-yielding endpoints above and by the album and playlist
 *   listings. ISO-8601
 *   string, normalized to epoch milliseconds at [JellyfinLibrarySource]'s
 *   own [NetworkTrack][com.voxmachinaaudio.player.network.library.NetworkTrack]
 *   mapping site via [com.voxmachinaaudio.player.network.library.parseIso8601ToEpochMs]
 *   — version-drift-tolerant per this package's own "Lenient JSON parsing"
 *   discipline (10.9/10.10/10.11 field-shape drift).
 */
data class JellyfinItem(
    val id: String,
    val name: String?,
    val type: String?,
    val albumId: String?,
    val album: String?,
    val albumArtist: String?,
    val artists: List<String>,
    val indexNumber: Int?,
    val parentIndexNumber: Int?,
    val runTimeTicks: Long?,
    val hasImageTag: Boolean,
    val childCount: Int?,
    val mediaSources: List<JellyfinMediaSource>,
    val musicBrainzTrackId: String? = null,
    val dateCreated: String? = null,
    val collectionType: String? = null,
) {
    /** First [mediaSources] entry, or null — Jellyfin usually reports exactly
     *  one source per library `Audio` item; a multi-source item (e.g. an
     *  alternate-version library configuration) is honestly narrowed to the
     *  first, mirroring [com.voxmachinaaudio.player.network.content.ContentDirectoryClient.selectResource]'s
     *  own single-resource-selection posture for DLNA. */
    val primaryMediaSource: JellyfinMediaSource?
        get() = mediaSources.firstOrNull()
}

/** A page of `/Items` — [startIndex] is the `StartIndex` the server echoed in the envelope (null when
 *  it echoed none); [totalRecordCount] is Jellyfin's own declared total
 *  (unlike Subsonic's `getAlbumList2`, which declares none), consulted by
 *  [JellyfinLibrarySource]'s paging loop as a secondary termination signal
 *  alongside the empty-page check.
 *
 * **[rawItemCount]** (charter.§I.1). Defaults to `items.size` so
 *  every pre-existing construction site (parsing the raw server response)
 *  is unchanged. [JellyfinApiClient.getPlaylistItems] is the SOLE site that
 *  overrides it: it filters non-`Audio` rows out of [items] AFTER parsing
 *  but stamps [rawItemCount] with the pre-filter row count, so a page
 *  thinned by that filter still carries the server's true raw page size.
 *  [JellyfinLibrarySource]'s total and empty-page termination checks read
 *  [rawItemCount], not `items.size` — a raw-full page that was merely
 *  thinned by the filter no longer reads as a false short page and
 *  terminates the sweep one page early.
 *
 * **The SAME [rawItemCount] also drives
 *  the server cursor.** [JellyfinLibrarySource]'s sweep advances its
 *  `startIndex` by [rawItemCount], never by `items.size`/the filtered
 *  accumulated count — the server's own cursor counts every raw row it
 *  returned (filtered or not), so re-requesting from a filtered-short
 *  cursor would re-fetch rows the server already served. The same
 *  [rawItemCount] also feeds the `reachedTotal` comparison against
 *  [totalRecordCount] (both raw, mixed-type-inclusive quantities); only the
 *  emitted `Completed.totalTracks` stays the filtered count actually
 *  delivered to the caller. */
data class JellyfinItemsPage(
    val items: List<JellyfinItem>,
    val totalRecordCount: Int?,
    val rawItemCount: Int = items.size,
    val startIndex: Int? = null,
)
