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

package com.voxmachinaaudio.player.audio.scrobble

import com.voxmachinaaudio.player.data.Song

/**
 * Carrier for scrobble submission payloads (Last.fm + ListenBrainz).
 *
 * **Consumer-bound surface:** holds ONLY
 * identity-resolution fields (artist/title/album/albumArtist/durationMs/trackNumber/mbid).
 * Forbidden fields: genre, composer, compilation, bpm, initialKey.
 *
 * Rationale: scrobble services do their own catalog enrichment server-side.
 * mbid is identity-resolution (services use it to find canonical recording);
 * the five excluded fields are catalog-enrichment (services compute from
 * their own databases). Vox does not attest the latter externally.
 *
 * Constructed at request-construction time — from the [Song] object via [fromSong]
 * for library tracks (ViewModel layer, queue-push time), or from DIDL-Lite fields
 * via [fromDidl] for network tracks (the tap-time `NetworkTrack.toPlaybackRequest`
 * mapping site) — and forwarded unchanged through
 * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest]
 * to the scrobble infrastructure. Never derived from decoder output or inferred at runtime.
 *
 * [artist] and [trackTitle] are non-null and non-blank by construction — [fromSong]
 * returns null if either field is blank after trimming. The orchestrator discards events
 * with null metadata immediately: no tracker is armed, no scrobble fires for that session.
 */
data class ScrobbleMetadata(
    val artist: String,
    val trackTitle: String,
    val album: String?,
    val albumArtist: String?,
    val durationMs: Long,
    val trackNumber: Int?,
    /**
     * MusicBrainz track ID. Null for [fromSong] (local library — always;
     * local-file MBIDs are not threaded onto scrobble payloads).
     * Populated for [fromDidl] ONLY on a native-lane
     * ([com.voxmachinaaudio.player.network.library.Advertised.SourceFile])
     * track whose directory listing served one.
     * Once non-null, it flows UNCONDITIONALLY through
     * [com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity.fromMetadata]
     * and is CONSUMED LIVE by both submission clients the moment it is
     * present: [com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient]
     * carries it as `mbid[$i]`/`mbid` on `track.scrobble`/`track.updateNowPlaying`,
     * and [com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzApiClient]
     * carries it as `recording_mbid` in the listen payload — no downstream
     * gate withholds it.
     */
    val mbid: String? = null,
    /**
     * Catalog song id from a native-lane source (Subsonic `id`)
     * — required payload for `scrobble.view`, which
     * Last.fm/ListenBrainz submission code IGNORES entirely (their payloads
     * stay byte-identical). Null for [fromSong] (local library) and for any
     * [fromDidl] call whose track did not originate from a native-lane
     * [com.voxmachinaaudio.player.network.library.Advertised.SourceFile]
     * source — neither carries a native catalog id. Populated at the single
     * network-track mapping site,
     * [com.voxmachinaaudio.player.network.library.NetworkTrack.toPlaybackRequest]'s
     * private `scrobbleMetadataForTrack()` helper, which passes
     * [NetworkTrack.id][com.voxmachinaaudio.player.network.library.NetworkTrack.id]
     * as [fromDidl]'s `nativeSongId` argument whenever `advertised` is
     * [Advertised.SourceFile][com.voxmachinaaudio.player.network.library.Advertised.SourceFile]
     * — DLNA (`Advertised.Didl`) and lane-neutral (`Advertised.None`) tracks
     * leave it null.
     */
    val nativeSongId: String? = null,
    /**
     * The native-lane server this track came from (Subsonic server UUID) —
     * the SAME provenance gate
     * as [nativeSongId] (non-null iff [nativeSongId] is non-null; both are
     * populated together at the single producer wire,
     * [com.voxmachinaaudio.player.network.library.NetworkExtensions]'s
     * `scrobbleMetadataForTrack()`). Lets a
     * [com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTarget]
     * scope its own [com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTarget.isInterested]
     * to ITS OWN server — with two enrolled Subsonic servers, an unscoped
     * target would otherwise scrobble server B's tracks against server A's
     * catalog. Null for [fromSong] (local library)
     * and for any [fromDidl] call whose track did not originate from a
     * native-lane source, mirroring [nativeSongId]'s own null cases.
     */
    val sourceServerId: String? = null,
) {
    companion object {
        /**
         * Constructs [ScrobbleMetadata] from a library [Song].
         *
         * Returns null if [Song.artist] or [Song.title] is blank after trimming —
         * sessions without mandatory fields are treated as non-scrobbleable and discarded
         * at orchestrator admission before the threshold tracker is armed. Submit-with-empty
         * and placeholder substitution are both rejected: the log is the log.
         */
        fun fromSong(song: Song): ScrobbleMetadata? {
            val artist = song.artist.trim()
            val title = song.title.trim()
            if (artist.isBlank() || title.isBlank()) return null
            return ScrobbleMetadata(
                artist = artist,
                trackTitle = title,
                album = song.album.takeIf { it.isNotBlank() },
                albumArtist = song.albumArtist?.takeIf { it.isNotBlank() },
                durationMs = song.durationMs,
                trackNumber = song.trackNumber,
                mbid = null,
                nativeSongId = null,
            )
        }

        /**
         * Constructs [ScrobbleMetadata] for a network track from its DIDL-Lite
         * metadata.
         *
         * DIDL fields are the best available truth at the only mapping site:
         * the request is built at tap time, BEFORE any decode, and the engine
         * does not surface a stream's decoded container tags back onto the
         * request (this class's own doctrine — never derived from decoder
         * output — forbids runtime re-derivation). [mbid] stays null for a
         * genuine DLNA/DIDL-Lite call (no MusicBrainz identity is parseable
         * from DIDL-Lite) — see the [mbid] PARAMETER's own KDoc below for native-lane calls.
         *
         * Same admission contract as [fromSong]: null/blank artist or title →
         * null (the orchestrator discards the session; no tracker armed; the
         * log is the log — no placeholder substitution).
         *
         * @param durationMs DIDL `res@duration` in ms, when the server supplied
         *   one. Absent (null or <= 0) duration is passed through as 0L:
         *   [ScrobbleThresholdTracker]'s own contract handles `durationMs <= 0`
         *   honestly by applying only the fixed 4-minute arm (Last.fm standard
         *   for unknown duration), so a duration-less network track still
         *   scrobbles after 4 minutes of delivered playback.
         * @param nativeSongId The catalog song id from a native-lane
         *   ([com.voxmachinaaudio.player.network.library.Advertised.SourceFile])
         *   source, or null for DLNA/lane-neutral tracks — see [nativeSongId]'s
         *   own KDoc for the producer wire. Defaults to null so every
         *   pre-existing DLNA call site (still passing only DIDL-Lite fields)
         *   is unaffected.
         * @param mbid the
         *   directory-listing-provenance MusicBrainz recording id,
         *   [com.voxmachinaaudio.player.network.library.NetworkTrack.mbid]
         *   threaded verbatim by the SAME producer wire as [nativeSongId]/
         *   [sourceServerId] (`scrobbleMetadataForTrack`, gated identically —
         *   see that function's own KDoc). Admissible under this class's
         *   "never derived from decoder output" doctrine: it is
         *   fromDidl-provenance-class, exactly the same directory-listing
         *   origin every OTHER field this function accepts already is.
         *   Defaults to null so every pre-existing DLNA call
         *   site is unaffected.
         */
        fun fromDidl(
            title: String?,
            artist: String?,
            album: String?,
            durationMs: Long?,
            nativeSongId: String? = null,
            sourceServerId: String? = null,
            mbid: String? = null,
        ): ScrobbleMetadata? {
            val trimmedArtist = artist?.trim().orEmpty()
            val trimmedTitle = title?.trim().orEmpty()
            if (trimmedArtist.isEmpty() || trimmedTitle.isEmpty()) return null
            return ScrobbleMetadata(
                artist = trimmedArtist,
                trackTitle = trimmedTitle,
                album = album?.trim()?.takeIf { it.isNotEmpty() },
                albumArtist = null,
                durationMs = durationMs?.takeIf { it > 0 } ?: 0L,
                trackNumber = null,
                mbid = mbid,
                nativeSongId = nativeSongId,
                sourceServerId = sourceServerId,
            )
        }
    }
}
