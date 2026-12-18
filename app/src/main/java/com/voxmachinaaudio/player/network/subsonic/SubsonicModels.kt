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

package com.voxmachinaaudio.player.network.subsonic

/**
 * Parsed result of an UNAUTHENTICATED `getOpenSubsonicExtensions.view`
 * fingerprint call — [extensionNames] is the flat set of every
 * `openSubsonicExtensions[].name` the server advertised.
 *
 * **[fieldPresent] (misattestation edge).** True only when
 * the response envelope carried the `openSubsonicExtensions` key AT ALL —
 * distinct from [extensionNames] being empty. A legacy (non-OpenSubsonic)
 * server that nonetheless answers `getOpenSubsonicExtensions.view` with a
 * bare `ok` envelope (no `openSubsonicExtensions` key whatsoever — some
 * lenient/misconfigured proxies do this) must NOT read as attested: an
 * "ok-with-absent-field" response is indistinguishable from "this endpoint
 * doesn't really exist here" and must not grant that server the elevated
 * trust an attested code-40 verdict carries
 * ([SubsonicAuthNegotiator]'s `Result.CredentialRejected` terminal path).
 * [SubsonicApiClient.getOpenSubsonicExtensions] sets this from
 * `envelope.has("openSubsonicExtensions")`, never from whether the parsed
 * array turned out non-empty.
 */
data class SubsonicOpenSubsonicExtensions(val extensionNames: Set<String>, val fieldPresent: Boolean) {

    /** Gate for [SubsonicAuthScheme.ApiKey] eligibility in the auth-scheme ladder. */
    val supportsApiKeyAuthentication: Boolean get() = "apiKeyAuthentication" in extensionNames
}

/** `getArtists`/`getArtist`/`search3` artist row (ID3 tree). */
data class SubsonicArtistRef(
    val id: String,
    val name: String,
    val coverArt: String?,
    val albumCount: Int,
    /** OpenSubsonic `roles` (e.g. "artist", "albumartist"); null when the server sends none. */
    val roles: List<String>? = null,
)

/** `getArtist` detail — the artist row plus its full unpaged album list. */
data class SubsonicArtistDetail(
    val id: String,
    val name: String,
    val coverArt: String?,
    val albumCount: Int,
    val albums: List<SubsonicAlbumRef>,
)

/**
 * `getAlbumList2`/`getArtist`/`search3` album row (ID3 tree).
 *
 * [created] — the base-spec `AlbumID3`
 * "date added to library" timestamp (ISO-8601), threaded onto
 * [com.voxmachinaaudio.player.network.library.NetworkContainer.dateAddedEpochMs]
 * at this album's container-builder mapping site. Null on any server that
 * omits it — never fabricated.
 */
data class SubsonicAlbumRef(
    val id: String,
    val name: String,
    val artist: String?,
    val artistId: String?,
    val coverArt: String?,
    val songCount: Int,
    val duration: Int,
    val year: Int?,
    val genre: String?,
    val created: String? = null,
)

/** `getAlbum` detail — the album row plus its full unpaged song list. */
data class SubsonicAlbumDetail(
    val album: SubsonicAlbumRef,
    val songs: List<SubsonicSong>,
)

/**
 * `getAlbum`/`search3` song row. [bitDepth]/[samplingRate]/[channelCount]
 * are OpenSubsonic extension fields (`songTagsInPlaylistResponse`/
 * `transcodeOffset`-adjacent additions to the base Subsonic `Child`
 * element) — null on a legacy (non-OpenSubsonic) server; the lane-source
 * consumer falls back to header witness in that case.
 *
 * [musicBrainzId] — the base
 * Subsonic `Child` element's own `musicBrainzId` attribute — null on any
 * server that never tagged/served one for this track. This is the ONLY
 * source of a network-track MBID this codebase parses for the Subsonic lane
 * (never derived from decoder output).
 *
 * [albumArtist] — the OpenSubsonic
 * `displayAlbumArtist`/`albumArtists[]` `Child` extension —
 * SERVER-DEPENDENT: present on Navidrome/gonic-class OpenSubsonic servers,
 * absent on legacy Subsonic/Airsonic (which have no album-artist axis
 * distinct from [artist] at song granularity). Null-tolerant; never derived
 * from [artist].
 */
data class SubsonicSong(
    val id: String,
    val parent: String?,
    val title: String,
    val album: String?,
    val albumId: String?,
    val artist: String?,
    val artistId: String?,
    val track: Int?,
    val discNumber: Int?,
    val year: Int?,
    val genre: String?,
    val coverArt: String?,
    val size: Long?,
    val contentType: String?,
    val suffix: String?,
    val transcodedContentType: String?,
    val transcodedSuffix: String?,
    val duration: Int?,
    val bitRate: Int?,
    val bitDepth: Int?,
    val samplingRate: Int?,
    val channelCount: Int?,
    val path: String?,
    val created: String?,
    val replayGain: SubsonicReplayGain?,
    val musicBrainzId: String? = null,
    val albumArtist: String? = null,
    /**
     * The ids of the OpenSubsonic `artists` array (every credited artist of the song); null
     * when the song carries no such array, which is distinct from an empty array.
     */
    val artistIds: List<String>? = null,
)

/** OpenSubsonic `replayGain` extension object on a [SubsonicSong]. */
data class SubsonicReplayGain(
    val trackGain: Double?,
    val albumGain: Double?,
    val trackPeak: Double?,
    val albumPeak: Double?,
    val baseGain: Double?,
    val fallbackGain: Double?,
)

/**
 * `getPlaylists.view` playlist row. Mirrors
 * [SubsonicAlbumRef]'s own shallow-index-row shape: [id]/[name]/[songCount]
 * for the [com.voxmachinaaudio.player.network.library.NetworkContainer]
 * mapping, [created] threaded onto [com.voxmachinaaudio.player.network.library.NetworkContainer.dateAddedEpochMs]
 * via the SAME `parseIso8601ToEpochMs` [SubsonicAlbumRef.created] already
 * uses — Subsonic's playlist row carries the identical ISO-8601
 * "date added" shape.
 */
data class SubsonicPlaylist(
    val id: String,
    val name: String,
    val songCount: Int,
    val created: String?,
)

/**
 * `getPlaylist.view?id=` detail — one playlist plus its full, UNPAGED entry
 * list, in server entry order ( "the playlist's own order is its
 * meaning") — mirrors [SubsonicAlbumDetail]'s own row-plus-full-child-list
 * shape exactly; [entries] are ordinary [SubsonicSong] rows, mapped through
 * the SAME [SubsonicApiClient.parseSong]/`toNetworkTrack` path
 * [SubsonicAlbumDetail.songs] already uses (one witness identity for
 * a track seen via either entry point).
 */
data class SubsonicPlaylistDetail(
    val playlist: SubsonicPlaylist,
    val entries: List<SubsonicSong>,
)

/**
 * The outcome of [SubsonicApiClient.probePagedSearchCapability]: [capable] is `true`, `false`,
 * or `null` when the first answer held fewer than two songs; [firstSongs] is that first answer's
 * songs (a single song is then the server's whole song list).
 */
data class SubsonicPagedProbe(val capable: Boolean?, val firstSongs: List<SubsonicSong>)

/**
 * The outcome of [SubsonicApiClient.probeArtistRoles]: [capable] is `true` when artist rows carry
 * OpenSubsonic `roles` and songs carry an `artists` array, `false` when artists came back without
 * roles or a song came back without that array, and `null` when no artist or no song came back.
 */
data class SubsonicRolesProbe(val capable: Boolean?)

/** One `getMusicFolders` row: a top-level music folder of the server. */
data class SubsonicMusicFolder(val id: String, val name: String)

/** One folder entry of a [SubsonicDirectoryListing]: a `getIndexes` top-level directory or a child directory. */
data class SubsonicFolderEntry(val id: String, val name: String)

/**
 * What one `getIndexes` or `getMusicDirectory` answer lists: the directories [folders] and the
 * songs [songs] (a `getIndexes` answer's loose `child` songs, or a directory's non-directory
 * children), each in the server's order.
 */
data class SubsonicDirectoryListing(
    val folders: List<SubsonicFolderEntry>,
    val songs: List<SubsonicSong>,
)

/**
 * The outcome of [SubsonicApiClient.probeRealFolders]: [capable] is `true` when the server lists
 * a top-level directory that is not an artist id, `false` when every top-level directory id
 * examined is an artist id, and `null` when the server lists no music folder or no directory.
 */
data class SubsonicFoldersProbe(val capable: Boolean?)

/** `search3` result — the dual-strategy consumer reads
 *  all three lists; [SubsonicApiClient.probePagedSearchCapability]
 *  reads the songs to decide the capability verdict. */
data class SubsonicSearch3Result(
    val artists: List<SubsonicArtistRef>,
    val albums: List<SubsonicAlbumRef>,
    val songs: List<SubsonicSong>,
)
