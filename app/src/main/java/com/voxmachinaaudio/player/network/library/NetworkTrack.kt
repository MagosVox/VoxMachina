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
 * A single playable track discovered from a network media server — lane-neutral.
 *
 *  The model carries no DLNA wire types, so a native-lane server (Subsonic/Jellyfin/Plex)
 *  implementing [LibrarySource] never fabricates DIDL values it does not have,
 *  such as a synthetic `protocolInfo` and a transcode verdict, exactly the fields
 * [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.compare]
 * audits against decoder truth. The top-level fields here carry ONLY what
 * consumers outside `network.content` actually read (grepped: [ui.screens],
 * [engine.workflow], and this file's own [toPlaybackRequest] mapping site).
 * Anything DIDL-specific that no lane-neutral consumer reads (raw
 * `protocolInfo`, the `allResourcesTranscoded` descriptive flag) lives inside
 * [Advertised.Didl] instead.
 *
 * This is a separate domain type from `OneFilePlaybackRequest` — mapping to the
 * playback contract occurs at the ViewModel tap boundary.
 *
 * @property serverId Canonical server identity — [DiscoveredDevice.uuid] with the
 *   leading `"uuid:"` prefix already stripped. Stable across rediscovery cycles.
 *   Used as the deduplication key.
 * @property id Server-native content object ID (e.g. the DIDL-Lite `<item>`
 *   `@id` for DLNA). Used for Compose row keying (`"$serverId:$id"`); not
 *   assumed stable across servers of different lanes, only within one server's
 *   catalog.
 * @property uri Absolute HTTP(S) URI for the resource stream — the resource
 *   [ContentDirectoryClient.selectResource] selected per §XI.C.2 for DLNA;
 *   a future lane supplies its own stream URL here.
 * @property title Track title.
 * @property artist Track artist, or null.
 * @property album Track album, or null.
 * @property albumArtUri URI of cover art, or null.
 * @property durationMs Pre-decoder duration hint from the source catalog
 *   (DIDL `@duration` for DLNA), or null. Hint-only — see
 *   [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.durationMs]
 *   for the authoritative-vs-hint contract (charter.§I.1: decoder truth supersedes).
 * @property advertised Provenance-typed advertised-format evidence — see
 *   [Advertised] for why this is a sealed hierarchy rather than a raw string.
 * @property mbid MusicBrainz recording id, when the directory listing served
 *   one.
 *   Threaded
 *   verbatim from [com.voxmachinaaudio.player.network.subsonic.SubsonicSong.musicBrainzId]/
 *   [com.voxmachinaaudio.player.network.jellyfin.JellyfinItem.musicBrainzTrackId]
 *   at each lane's sole `toNetworkTrack` mapping site — directory-class
 *   provenance, like [com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata.fromDidl]'s
 *   own admissibility discipline (never derived from decoder output).
 *   Null for DLNA (no MusicBrainz identity in DIDL-Lite) and for any track
 *   whose server never served one. Consumed by
 *   [com.voxmachinaaudio.player.network.library.scrobbleMetadataForTrack]
 *   to populate [com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata.mbid]
 *   and by each lane's own browse-time witness stamp
 *   ([com.voxmachinaaudio.player.network.library.stampNetworkTracks]).
 * @property albumArtist Distinct album/library-credited artist, when the
 *   lane's wire response genuinely carries one at this granularity.
 *   SERVER-DEPENDENT per lane: populated for Jellyfin (`JellyfinItem.albumArtist`, already
 *   parsed) and Plex (`grandparentTitle`, truthful re-split —
 *   [artist] becomes the true track performer, this becomes the album
 *   artist); SERVER-DEPENDENT for Subsonic (OpenSubsonic
 *   `displayAlbumArtist`/`albumArtists[]` extension — absent on legacy
 *   Subsonic/Airsonic); always null for DLNA (WITHHOLD, no honest
 *   wire field without a `DidlLiteHandler` `@role` parse the parser does not
 *   build). Never fabricated from [artist] — a lane/track that does not
 *   genuinely carry this distinction leaves it null.
 * @property dateAddedEpochMs Normalized "date added to library" as epoch
 *   milliseconds, when the lane's wire response genuinely carries one.
 *   Populated for Subsonic (`SubsonicSong.created`,
 *   ISO-8601 → epoch ms via [parseIso8601ToEpochMs]), Plex (`addedAt`, epoch
 *   SECONDS × 1000), and Jellyfin (`DateCreated`, ISO-8601, requested via an
 *   added `Fields=` param); always null for DLNA (WITHHOLD, no CDS-
 *   standardized "date added" field; `dc:date` is release/recording date, a
 *   different and semantically wrong claim). A parse failure on any lane
 *   yields null, never a fabricated value.
 * @property trackNumber The track's number on its disc, when the lane's wire response
 *   carries one. Populated for Subsonic (`SubsonicSong.track`), Jellyfin (`IndexNumber`) and Plex (`index`); null for every other lane.
 * @property discNumber The track's disc number, same provenance as [trackNumber] (Subsonic
 *   `discNumber`, Jellyfin `ParentIndexNumber`, Plex `parentIndex`). Absent, zero and negative values order as disc 1 (see
 *   [com.voxmachinaaudio.player.data.normalizedDiscNumber]).
 * @property fileName The leaf of the server's own path for the track, when the lane's wire
 *   response carries a path. Populated for Subsonic (`SubsonicSong.path`), Jellyfin (`MediaSources[0].Path`) and Plex (`Media[0].Part[0].file`); null for every other
 *   lane and when the server sends no path.
 */
public data class NetworkTrack(
    val serverId: String,
    val id: String,
    val uri: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val albumArtUri: String?,
    val durationMs: Long?,
    val advertised: Advertised,
    val mbid: String? = null,
    val albumArtist: String? = null,
    val dateAddedEpochMs: Long? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val fileName: String? = null,
)
