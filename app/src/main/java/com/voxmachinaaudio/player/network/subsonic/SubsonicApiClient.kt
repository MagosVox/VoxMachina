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

import com.voxmachinaaudio.player.network.VoxNetworkModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Thin HTTP client for the Subsonic/OpenSubsonic REST API.
 * Idiom mirrors [com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient]/
 * [com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzApiClient]:
 * a thin class over an injected [OkHttpClient], suspend methods, one
 * envelope-parsing choke point ([executeJson]) throwing [SubsonicApiException].
 *
 * **[hostAuthority] — literal-string-prefix discipline.**
 * Every request URL this class builds is formed by literal-string-
 * prefixing this exact constructor value — NEVER by decomposing it into
 * scheme/host/port and reassembling with an HTTP library's URL builder. An
 * SDK that renders an elided default port explicitly (`https://nas.local`
 * stored, `https://nas.local:443` + path requested) fails
 * [com.voxmachinaaudio.player.network.util.EgressPolicy]'s EXISTS
 * admission match against the enrolled row — a silent refusal of a
 * legitimately enrolled server. [hostAuthority] is expected to be
 * [com.voxmachinaaudio.player.network.util.EgressPolicy.authorityOf]'s
 * canonical output (scheme+host+explicit-port-if-present, no path/query,
 * e.g. `https://nas.local:4040`) — this class trusts its caller to have
 * already canonicalized it and performs no further normalization.
 *
 * **Credential shape.** Authenticated calls take a [SubsonicCredentialProvider]
 * directly (not the generic
 * [com.voxmachinaaudio.player.network.credential.CredentialProvider]
 * interface) — this class consults [SubsonicCredentialProvider.authQueryParams]
 * ONLY, never [SubsonicCredentialProvider.decorateUrl]; see that class's own
 * KDoc "Two auth surfaces, one param-minting core" for why this does not
 * collide with the three-sanctioned-sites `decorateUrl` pin.
 *
 * **URL builders are credential-free by construction.** [buildStreamUrl]/
 * [buildDownloadUrl]/[buildCoverArtUrl] never accept, reference, or embed a
 * credential — auth decoration happens elsewhere, at the three
 * sanctioned [SubsonicCredentialProvider.decorateUrl] call sites, never in
 * this class.
 *
 * **[apiVersion] (protocol version negotiation).** The `v=`
 * query param this class sends on every request defaults to [API_VERSION]
 * but is overridable per instance. [SubsonicAuthNegotiator] is the sole
 * caller expected to construct a non-default-version instance (via
 * [withApiVersion]) — the version ladder's second rung, retrying a rung once
 * at [FALLBACK_API_VERSION] when a server answers `error.code=20`
 * (CLIENT_MUST_UPGRADE) or `error.code=30` (SERVER_MUST_UPGRADE), per the
 * Subsonic spec rule that a client's declared minor version must be `<=`
 * the server's own minor version. Ordinary production callers never need to
 * pass this constructor param explicitly.
 *
 * **[client] defaults to [VoxNetworkModule.httpClient] — never a bare,
 * argument-less [OkHttpClient].** The guarded module
 * client carries the SSRF/redaction/laddered-trust stack; a bare default
 * would have ridden entirely outside the egress wall. Every production
 * construction site already threads the module client explicitly — this
 * default matches its siblings ([com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient],
 * [com.voxmachinaaudio.player.network.plex.PlexApiClient]) so a future
 * caller that omits the argument inherits the guarded client from birth
 * rather than a fresh unguarded one.
 *
 * **One mutable field: [declaredServerType].** The client is otherwise
 * immutable; this `@Volatile` field is set from the response envelope's
 * OpenSubsonic `type` on every response that carries one, and is read by
 * [SubsonicLibrarySource] to decide how to word a search that returned nothing.
 */
class SubsonicApiClient(
    private val hostAuthority: String,
    private val client: OkHttpClient = VoxNetworkModule.httpClient,
    internal val apiVersion: String = API_VERSION,
) {

    /**
     * The OpenSubsonic `type` (server product name) from the most recent response
     * envelope that carried one; null until a response declares it.
     */
    @Volatile
    var declaredServerType: String? = null
        private set

    companion object {
        /** The quoted empty query (the two characters `""`) that asks a server for every song. */
        internal const val EMPTY_QUERY = "\"\""

        /** Subsonic REST API protocol version this client speaks. */
        internal const val API_VERSION = "1.16.1"

        /** `c=` client-identity query parameter — mirrors the app's existing
         *  [android.media.session.MediaSession] naming convention
         *  ([com.voxmachinaaudio.player.service.MediaSessionManager]'s
         *  `MediaSession(context, "VoxMachina")`).
         *  */
        internal const val CLIENT_ID = "VoxMachina"

        /** Ceiling: [getAlbumList2]'s `size` param is clamped
         *  CLIENT-SIDE to this value regardless of what the caller requests. */
        internal const val MAX_ALBUM_LIST_SIZE = 500

        /** How many top-level index ids [probeRealFolders] compares with the artist ids. */
        internal const val FOLDERS_PROBE_ID_COUNT = 20

        /**
         * Fallback Subsonic REST API protocol version — the version-
         * negotiation ladder's SECOND rung. The Subsonic
         * spec rule is: a client's declared `v=` minor version must be
         * `<=` the server's own minor version, else the server answers
         * `error.code=20` (CLIENT_MUST_UPGRADE — client's version too new
         * for this server) or `error.code=30` (SERVER_MUST_UPGRADE — this
         * server's version too old for the client's declared floor). "1.13.0"
         * is the last spec revision before the OpenSubsonic-era additions
         * this class otherwise assumes (token+salt auth, `getAlbumList2`,
         * `search3` all predate it) — the practical floor a genuinely legacy
         * server is likely to accept. [SubsonicAuthNegotiator.negotiate]
         * retries a failing rung once at this version before giving up on it.
         */
        internal const val FALLBACK_API_VERSION = "1.13.0"

        /** Error codes naming a protocol-version mismatch, per the spec rule
         *  in [FALLBACK_API_VERSION]'s KDoc — neither is a credential verdict. */
        internal val VERSION_MISMATCH_CODES: Set<Int> =
            setOf(SubsonicErrorCode.CLIENT_MUST_UPGRADE, SubsonicErrorCode.SERVER_MUST_UPGRADE)

        /**
         * `true` if [url] targets the `download.view` endpoint this class's
         * own [buildDownloadUrl] builds.
         * Literal path-segment match against [endpoint]'s
         * own construction — this is the one predicate that lets a caller
         * outside this class (`network.subsonic.isDownloadsDisabledFailure`,
         * `SubsonicLibrarySource`'s own URL fork) recognize a download.view
         * URL without decomposing [hostAuthority] itself (preserving the
         * literal-string-prefix discipline this class's own KDoc names).
         * Deliberately checks only the `download.view?` path+query-start
         * segment, not the fuller REST path prefix that precedes it — this
         * class's own literal-prefix source pin
         * ([SubsonicApiClientLiteralPrefixSourceGrepTest]) counts every
         * literal occurrence of that fuller prefix text in this file and
         * requires each one to be `hostAuthority`-prefixed; this predicate is
         * a same-instance substring MATCH against an already-built URL, not a
         * URL-building site, so it is deliberately kept out of that census.
         */
        internal fun isDownloadUrl(url: String): Boolean = url.contains("/download.view?")

        /** Clamps a caller-requested [getAlbumList2] page size to
         *  [MAX_ALBUM_LIST_SIZE] — the SAME bound [getAlbumList2] itself
         *  applies to the outbound request, so `size` never leaves the client
         * above the ceiling. The album sweep terminates only on an EMPTY page, so no page
         * length is compared against any ask. [getAlbumList2] is this helper's one
         *  production caller. */
        internal fun clampAlbumListSize(size: Int): Int = size.coerceIn(1, MAX_ALBUM_LIST_SIZE)
    }

    /**
     * UNAUTHENTICATED `getOpenSubsonicExtensions.view` fingerprint — callable
     * pre-login, the first rung of the auth-negotiation ladder. A server that does not
     * implement this endpoint (a legacy, non-OpenSubsonic Subsonic server)
     * throws [SubsonicApiException] or an [java.io.IOException] like any
     * other failed call; the caller ([SubsonicAuthNegotiator]) treats that
     * as "non-attested", not a hard failure.
     */
    suspend fun getOpenSubsonicExtensions(): SubsonicOpenSubsonicExtensions {
        val envelope = executeJson(endpoint("getOpenSubsonicExtensions.view", commonParams()))
        // Presence is checked separately from the parsed
        // array's contents -- an ABSENT field is not the same claim as a
        // PRESENT-but-empty one (see SubsonicOpenSubsonicExtensions KDoc).
        val fieldPresent = envelope.has("openSubsonicExtensions")
        val array = envelope.optJSONArray("openSubsonicExtensions") ?: JSONArray()
        val names = (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.optString("name")?.takeIf { it.isNotEmpty() }
        }.toSet()
        return SubsonicOpenSubsonicExtensions(names, fieldPresent)
    }

    /** `ping.view` — the auth-negotiation ladder's authenticated probe. Throws
     *  [SubsonicApiException] on any non-`ok` envelope; returns normally on
     *  success. */
    suspend fun ping(credential: SubsonicCredentialProvider) {
        executeJson(decorate(endpoint("ping.view", commonParams()), credential))
    }

    /** `getArtists.view` — single-shot, UNPAGED (the Subsonic ID3-tree
     *  artist index has no offset/size params at all; every artist is
     *  returned in one call). */
    suspend fun getArtists(credential: SubsonicCredentialProvider): List<SubsonicArtistRef> {
        val envelope = executeJson(decorate(endpoint("getArtists.view", commonParams()), credential))
        val indexArray = envelope.optJSONObject("artists")?.optJSONArray("index") ?: return emptyList()
        val result = mutableListOf<SubsonicArtistRef>()
        for (i in 0 until indexArray.length()) {
            val bucket = indexArray.optJSONObject(i) ?: continue
            val artistArray = bucket.optJSONArray("artist") ?: continue
            for (j in 0 until artistArray.length()) {
                result += parseArtistRef(artistArray.getJSONObject(j))
            }
        }
        return result
    }

    /** `getMusicFolders.view` — single-shot, unpaged: the server's top-level music folders. */
    suspend fun getMusicFolders(credential: SubsonicCredentialProvider): List<SubsonicMusicFolder> {
        val envelope = executeJson(decorate(endpoint("getMusicFolders.view", commonParams()), credential))
        val array = envelope.optJSONObject("musicFolders")?.optJSONArray("musicFolder") ?: return emptyList()
        return (0 until array.length()).map { i ->
            val obj = array.getJSONObject(i)
            SubsonicMusicFolder(id = obj.idString(), name = obj.optString("name"))
        }
    }

    /**
     * `getIndexes.view` — single-shot, unpaged: the top-level directories of every music folder, or
     * of [musicFolderId] alone, from `indexes.index[].artist[]` and `indexes.shortcut[]`
     * (deduplicated by id), and the loose songs of `indexes.child[]`.
     */
    suspend fun getIndexes(
        credential: SubsonicCredentialProvider,
        musicFolderId: String? = null,
    ): SubsonicDirectoryListing {
        val params = if (musicFolderId == null) commonParams() else commonParams() + ("musicFolderId" to musicFolderId)
        val indexes = executeJson(decorate(endpoint("getIndexes.view", params), credential)).optJSONObject("indexes")
            ?: return SubsonicDirectoryListing(emptyList(), emptyList())
        val folders = mutableListOf<SubsonicFolderEntry>()
        val buckets = indexes.optJSONArray("index")
        if (buckets != null) {
            for (i in 0 until buckets.length()) {
                val entries = buckets.optJSONObject(i)?.optJSONArray("artist") ?: continue
                for (j in 0 until entries.length()) {
                    val obj = entries.getJSONObject(j)
                    folders += SubsonicFolderEntry(id = obj.idString(), name = obj.optString("name"))
                }
            }
        }
        indexes.optJSONArray("shortcut")?.let { entries ->
            for (j in 0 until entries.length()) {
                val obj = entries.getJSONObject(j)
                folders += SubsonicFolderEntry(id = obj.idString(), name = obj.optString("name"))
            }
        }
        val songs = indexes.optJSONArray("child")?.let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }
                .filterNot { it.optBoolean("isDir", false) || it.optBoolean("isVideo", false) }
                .map { parseSong(it) }
        } ?: emptyList()
        return SubsonicDirectoryListing(folders.distinctBy { it.id }, songs)
    }

    /**
     * `getMusicDirectory.view?id=` — single-shot, unpaged: `directory.child[]`, where an entry with
     * `isDir` true is a child directory, as is an entry with no `isDir`, no `suffix` and no
     * `contentType`; any other entry is a song.
     */
    suspend fun getMusicDirectory(credential: SubsonicCredentialProvider, id: String): SubsonicDirectoryListing {
        val envelope = executeJson(
            decorate(endpoint("getMusicDirectory.view", commonParams() + ("id" to id)), credential),
        )
        val children = envelope.optJSONObject("directory")?.optJSONArray("child")
            ?: return SubsonicDirectoryListing(emptyList(), emptyList())
        val folders = mutableListOf<SubsonicFolderEntry>()
        val songs = mutableListOf<SubsonicSong>()
        for (i in 0 until children.length()) {
            val obj = children.getJSONObject(i)
            if (obj.optBoolean("isVideo", false)) continue
            val isFolder = obj.optBoolean("isDir", false) ||
                (!obj.has("isDir") && !obj.has("suffix") && !obj.has("contentType"))
            if (isFolder) {
                val name = obj.optString("title").ifEmpty { obj.optString("name") }
                folders += SubsonicFolderEntry(id = obj.idString(), name = name)
            } else {
                songs += parseSong(obj)
            }
        }
        return SubsonicDirectoryListing(folders, songs)
    }

    /** `getArtist.view?id=` — one artist plus its full unpaged album list. */
    suspend fun getArtist(credential: SubsonicCredentialProvider, id: String): SubsonicArtistDetail {
        val envelope = executeJson(
            decorate(endpoint("getArtist.view", commonParams() + ("id" to id)), credential),
        )
        val obj = envelope.getJSONObject("artist")
        val albums = obj.optJSONArray("album")?.let { arr ->
            (0 until arr.length()).map { parseAlbumRef(arr.getJSONObject(it)) }
        } ?: emptyList()
        return SubsonicArtistDetail(
            id = obj.getString("id"),
            name = obj.optString("name"),
            coverArt = obj.optString("coverArt").takeIf { it.isNotEmpty() },
            albumCount = obj.optInt("albumCount", albums.size),
            albums = albums,
        )
    }

    /** `getAlbum.view?id=` — one album plus its full unpaged song list. */
    suspend fun getAlbum(credential: SubsonicCredentialProvider, id: String): SubsonicAlbumDetail {
        val envelope = executeJson(
            decorate(endpoint("getAlbum.view", commonParams() + ("id" to id)), credential),
        )
        val obj = envelope.getJSONObject("album")
        val songs = obj.optJSONArray("song")?.let { arr ->
            (0 until arr.length()).map { parseSong(arr.getJSONObject(it)) }
        } ?: emptyList()
        return SubsonicAlbumDetail(album = parseAlbumRef(obj), songs = songs)
    }

    /**
     * `getAlbumList2.view` — offset-paged album listing. [size] is clamped
     * CLIENT-SIDE to [MAX_ALBUM_LIST_SIZE] regardless of the caller's
     * request (Subsonic servers themselves silently clamp server-side to a
     * value that varies by implementation; this ceiling is enforced BEFORE
     * the request leaves the client so the client's own paging math never
     * disagrees with what it actually asked for).
     */
    suspend fun getAlbumList2(
        credential: SubsonicCredentialProvider,
        type: String,
        size: Int = MAX_ALBUM_LIST_SIZE,
        offset: Int = 0,
    ): List<SubsonicAlbumRef> {
        val clampedSize = clampAlbumListSize(size)
        val params = commonParams() + mapOf(
            "type" to type,
            "size" to clampedSize.toString(),
            "offset" to offset.coerceAtLeast(0).toString(),
        )
        val envelope = executeJson(decorate(endpoint("getAlbumList2.view", params), credential))
        val arr = envelope.optJSONObject("albumList2")?.optJSONArray("album") ?: return emptyList()
        return (0 until arr.length()).map { parseAlbumRef(arr.getJSONObject(it)) }
    }

    /**
     * `getPlaylists.view` —
     * single-shot, UNPAGED (no `offset`/`size` params on this
     * endpoint at all, mirrors [getArtists]'s own spec-unpaged posture): the
     * whole playlist index in one call.
     */
    suspend fun getPlaylists(credential: SubsonicCredentialProvider): List<SubsonicPlaylist> {
        val envelope = executeJson(decorate(endpoint("getPlaylists.view", commonParams()), credential))
        val array = envelope.optJSONObject("playlists")?.optJSONArray("playlist") ?: return emptyList()
        return (0 until array.length()).map { parsePlaylist(array.getJSONObject(it)) }
    }

    /**
     * `getPlaylist.view?id=` — one playlist plus its full, UNPAGED entry
     * list, in server entry order. Entries
     * are ordinary `Child` rows, mapped through the SAME [parseSong]
     * [getAlbum] already uses (this method carries no dossier fork of
     * its own — [SubsonicLibrarySource.browsePlaylistTracks] applies the
     * download.view URL fork to this method's [SubsonicPlaylistDetail.entries]
     * the same way [SubsonicLibrarySource.browseAlbumTracks] applies it to
     * [getAlbum]'s own `songs`).
     */
    suspend fun getPlaylist(credential: SubsonicCredentialProvider, id: String): SubsonicPlaylistDetail {
        val envelope = executeJson(
            decorate(endpoint("getPlaylist.view", commonParams() + ("id" to id)), credential),
        )
        val obj = envelope.getJSONObject("playlist")
        val entries = obj.optJSONArray("entry")?.let { arr ->
            (0 until arr.length()).map { parseSong(arr.getJSONObject(it)) }
        } ?: emptyList()
        return SubsonicPlaylistDetail(playlist = parsePlaylist(obj), entries = entries)
    }

    /** `search3.view` — the dual-strategy search endpoint (artist+album+song
     *  in one call). [probePagedSearchCapability] is the
     *  capability-probe caller for the [EMPTY_QUERY] shape; this general method
     *  is unrestricted on [query] so a lane consumer can also use it
     *  for ordinary non-empty searches. [artistOffset], [albumOffset] and
     *  [songOffset] skip that many results of their kind, so a caller can page
     *  one kind of result. */
    suspend fun search3(
        credential: SubsonicCredentialProvider,
        query: String,
        artistCount: Int = 20,
        albumCount: Int = 20,
        songCount: Int = 20,
        artistOffset: Int = 0,
        albumOffset: Int = 0,
        songOffset: Int = 0,
    ): SubsonicSearch3Result {
        val params = commonParams() + mapOf(
            "query" to query,
            "artistCount" to artistCount.toString(),
            "albumCount" to albumCount.toString(),
            "songCount" to songCount.toString(),
            "artistOffset" to artistOffset.toString(),
            "albumOffset" to albumOffset.toString(),
            "songOffset" to songOffset.toString(),
        )
        val envelope = executeJson(decorate(endpoint("search3.view", params), credential))
        val obj = envelope.optJSONObject("searchResult3") ?: JSONObject()
        val artists = obj.optJSONArray("artist")?.let { arr ->
            (0 until arr.length()).map { parseArtistRef(arr.getJSONObject(it)) }
        } ?: emptyList()
        val albums = obj.optJSONArray("album")?.let { arr ->
            (0 until arr.length()).map { parseAlbumRef(arr.getJSONObject(it)) }
        } ?: emptyList()
        val songs = obj.optJSONArray("song")?.let { arr ->
            (0 until arr.length()).map { parseSong(arr.getJSONObject(it)) }
        } ?: emptyList()
        return SubsonicSearch3Result(artists, albums, songs)
    }

    /**
     * Capability probe for paging the song list of the quoted empty query
     * ([EMPTY_QUERY]): asks `search3.view` for two songs from offset 0, then one
     * song from offset 1. [SubsonicPagedProbe.capable] is `true` when the first answer
     * holds at least two songs AND the offset-1 song is the second song of that answer;
     * `false` when it holds at least two and the offset-1 answer differs or is empty;
     * `null` (undecided) when it holds fewer than two songs. A server that reads `""`
     * literally (LMS) answers nothing, and an empty or still-scanning library does too,
     * so nothing can be concluded from it. Writes nothing; any transport fault or failed
     * call propagates, so the caller records no verdict for it.
     */
    suspend fun probePagedSearchCapability(credential: SubsonicCredentialProvider): SubsonicPagedProbe {
        val first = search3(credential, query = EMPTY_QUERY, artistCount = 0, albumCount = 0, songCount = 2)
        val second = first.songs.getOrNull(1) ?: return SubsonicPagedProbe(null, first.songs)
        val offset = search3(credential, query = EMPTY_QUERY, artistCount = 0, albumCount = 0, songCount = 1, songOffset = 1)
        return SubsonicPagedProbe(offset.songs.firstOrNull()?.id == second.id, first.songs)
    }

    /**
     * Capability probe for artist roles: one [EMPTY_QUERY] `search3.view` asking up to 20 artists
     * and up to 20 songs. [SubsonicRolesProbe.capable] is `true` when at least one artist carries a
     * non-empty `roles` list and at least one song carries an `artists` array; `false` when
     * artists came back and none carries roles, or songs came back and none carries an `artists`
     * array; `null` (undecided) when no artist or no song came back. Writes nothing; any transport
     * fault or failed call propagates, so the caller records no verdict for it.
     */
    suspend fun probeArtistRoles(credential: SubsonicCredentialProvider): SubsonicRolesProbe {
        val answer = search3(credential, query = EMPTY_QUERY, artistCount = 20, albumCount = 0, songCount = 20)
        if (answer.artists.isEmpty() || answer.songs.isEmpty()) return SubsonicRolesProbe(null)
        val marked = answer.artists.any { !it.roles.isNullOrEmpty() }
        val credited = answer.songs.any { it.artistIds != null }
        return SubsonicRolesProbe(marked && credited)
    }

    /**
     * Capability probe for real folders: [getMusicFolders], then the top-level [getIndexes]
     * entries (the first [FOLDERS_PROBE_ID_COUNT]) against the [getArtists] rows.
     * [SubsonicFoldersProbe.capable] is `false` (a tree that only repeats Artists and Albums) when
     * every sampled entry matches an artist on both id and name (trimmed, case-insensitive), and
     * `true` (the server has folders of its own) when any entry has no artist with the same id and
     * name; a `true` is returned only if a second run of the whole probe ([getIndexes] and
     * [getArtists] both fetched again) says real too. `null`
     * (undecided) when no music folder or no index entry came back. The envelope `type` decides
     * nothing. Writes nothing; any fault or failed call propagates, so the caller records no
     * verdict for it.
     */
    suspend fun probeRealFolders(credential: SubsonicCredentialProvider): SubsonicFoldersProbe {
        if (getMusicFolders(credential).isEmpty()) return SubsonicFoldersProbe(null)
        // Fewer than 20 top-level entries are compared in full; sampling can err only toward "not real".
        val sample = getIndexes(credential).folders.take(FOLDERS_PROBE_ID_COUNT)
        if (sample.isEmpty()) return SubsonicFoldersProbe(null)
        if (!anyUnmatchedEntry(sample, getArtists(credential))) return SubsonicFoldersProbe(false)
        // A change between reads must not record a false "real": the whole probe runs again and
        // both runs must say real.
        val again = getIndexes(credential).folders.take(FOLDERS_PROBE_ID_COUNT)
        return SubsonicFoldersProbe(anyUnmatchedEntry(again, getArtists(credential)))
    }

    /** Whether any of [sample] has no artist in [artists] with the same id and the same name (trimmed, case-insensitive). */
    private fun anyUnmatchedEntry(sample: List<SubsonicFolderEntry>, artists: List<SubsonicArtistRef>): Boolean {
        val names = artists.groupBy({ it.id }, { it.name.trim().lowercase() })
        return sample.any { entry -> entry.name.trim().lowercase() !in names[entry.id].orEmpty() }
    }

    /** `scrobble.view?id=&time=&submission=` — `nowPlaying` (submission=false)
     *  and threshold (submission=true) both route through this one method,
     *  mirroring [com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient]'s
     *  single-endpoint-two-callers shape. [id] is the Subsonic catalog song
     *  id (REQUIRED by the endpoint; `nativeSongId` payload field
     *  is this value's producer). */
    suspend fun scrobble(
        credential: SubsonicCredentialProvider,
        id: String,
        timeMs: Long,
        submission: Boolean,
    ) {
        val params = commonParams() + mapOf(
            "id" to id,
            "time" to timeMs.toString(),
            "submission" to submission.toString(),
        )
        executeJson(decorate(endpoint("scrobble.view", params), credential))
    }

    /**
     * Credential-free base URL for [id]'s SOURCE-FILE bytes (`format=raw` —
     * never a server-transcoded response; byte-honesty
     * discipline reads this URL's response, never `stream`'s negotiated-
     * output variant). Carries `v=`/`c=` (non-secret Subsonic protocol
     * identity, required on every REST call) but NO auth material —
     * [SubsonicCredentialProvider.decorateUrl] applies auth at one of
     * the three sanctioned sites, never here.
     *
     * **Ranking :** the documented
     * FALLBACK behind [buildDownloadUrl] — used when a server/path does not
     * expose `download.view` at all. See [buildDownloadUrl] KDoc for why
     * neither this nor `download.view` is TRUSTED by endpoint name alone —
     * the byte-witness at open is the actual guarantee.
     *
     * **Not yet auto-detected.**
     * The cohort motivating this fallback's existence — a server
     * that lacks `download.view` entirely — answers a router-level HTTP 404,
     * which [com.voxmachinaaudio.player.network.subsonic.isDownloadsDisabledFailure]
     * deliberately excludes from its typed-failure table (a 404 may be
     * transient proxy weather, not a permanent endpoint-absence verdict).
     * Today a listener on such a server still gets refused at play rather
     * than being routed to this URL automatically; only the SIBLING cohort
     * (`download.view` present but answering a downloads-disabled protocol
     * envelope) self-heals. See that function's own KDoc for the full
     * residual.
     */
    fun buildStreamUrl(id: String): String =
        endpoint("stream.view", mapOf("id" to id, "format" to "raw", "v" to apiVersion, "c" to CLIENT_ID))

    /** Credential-free base URL for [id]'s `download.view` endpoint — the
     *  PRIMARY byte-honest streaming fetch under the
     *  "download-first, format=raw fallback" discipline.
     * **Ranking:** no guarantee is made beyond this: `download.view` is the spec's own
     *  "original media data without transcoding" wording, and is the
     *  LIKELIEST untranscoded path, but it is not TRUSTED on that
     *  documentation alone. Field evidence (Navidrome's
     *  `AutoTranscodeDownload` server config) shows `download.view` itself
     *  can be transcoded when a server operator so configures it. **No
     *  endpoint is trusted by name — the byte-witness at open (reading the
     *  actual bytes that land) is the real guarantee**; ranking
     *  `download.view` ahead of `stream.view?format=raw` only reflects it
     *  being the likelier untranscoded path and the documented primary, not
     *  a promise this class can make on its own. **Not to be confused with
     *  the excised save-to-device DOWNLOADS FEATURE** ([com.voxmachinaaudio.player.audio.download] —
     *  `NetworkDownloadStream`) — that excision covers writing
     *  a file to local storage for offline playback, an entirely different
     *  concern from this class's in-memory streaming fetch. This endpoint is
     *  live, not dormant, on the Subsonic streaming lane. */
    fun buildDownloadUrl(id: String): String =
        endpoint("download.view", mapOf("id" to id, "v" to apiVersion, "c" to CLIENT_ID))

    /** Credential-free base URL for [id]'s `getCoverArt.view` endpoint;
     *  [size] is the optional Subsonic thumbnail-size hint (pixels, longest
     *  edge) — omitted entirely when null, never sent as an empty param. */
    fun buildCoverArtUrl(id: String, size: Int? = null): String {
        val params = mutableMapOf("id" to id, "v" to apiVersion, "c" to CLIENT_ID)
        if (size != null) params["size"] = size.toString()
        return endpoint("getCoverArt.view", params)
    }

    private fun commonParams(): Map<String, String> = mapOf("f" to "json", "v" to apiVersion, "c" to CLIENT_ID)

    /** Derives a sibling [SubsonicApiClient] against the SAME [hostAuthority]/
     *  [client] but a different [apiVersion] — the per-rung
     *  fallback-version retry ([SubsonicAuthNegotiator]'s sole intended
     *  caller). [hostAuthority] is intentionally not exposed as a public
     *  property; this is the one sanctioned way to build a version-shifted
     *  client without reconstructing/decomposing that value elsewhere
     *  (preserves the literal-string-prefix discipline this class's own
     *  KDoc names). */
    internal fun withApiVersion(version: String): SubsonicApiClient =
        SubsonicApiClient(hostAuthority, client, version)

    /** Literal-string-prefixes [hostAuthority] — the literal-prefix rule's
     *  sole construction site in this class; every public method builds its
     *  URL by calling this function, never by any other path. */
    private fun endpoint(path: String, params: Map<String, String>): String {
        val query = params.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        return "$hostAuthority/rest/$path?$query"
    }

    /** Appends [credential]'s [SubsonicCredentialProvider.authQueryParams]
     *  to [baseUrl] — the internal counterpart to
     *  [SubsonicCredentialProvider.decorateUrl] used by every authenticated
     *  method above (class KDoc "Credential shape"). NOT `decorateUrl`
     *  itself — never trips the three-sanctioned-sites source pin. */
    private fun decorate(baseUrl: String, credential: SubsonicCredentialProvider): String {
        val auth = credential.authQueryParams()
        if (auth.isEmpty()) return baseUrl
        val query = auth.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        return "$baseUrl&$query"
    }

    /**
     * The single envelope-parsing choke point. Parses
     * `{"subsonic-response": {...}}`; throws [SubsonicApiException] carrying
     * the server's `error.code`/`error.message` whenever `status != "ok"`.
     */
    private suspend fun executeJson(url: String): JSONObject = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            val bodyString = response.body.string()
            val root = JSONObject(bodyString)
            val envelope = root.getJSONObject("subsonic-response")
            envelope.optString("type").takeIf { it.isNotEmpty() }?.let { declaredServerType = it }
            val status = envelope.optString("status")
            if (status != "ok") {
                val error = envelope.optJSONObject("error")
                val code = error?.optInt("code", SubsonicErrorCode.GENERIC) ?: SubsonicErrorCode.GENERIC
                val message = error?.optString("message")?.takeIf { it.isNotEmpty() } ?: "Unknown error"
                throw SubsonicApiException(code, message)
            }
            envelope
        }
    }

    private fun parseArtistRef(obj: JSONObject): SubsonicArtistRef = SubsonicArtistRef(
        id = obj.getString("id"),
        name = obj.optString("name"),
        coverArt = obj.optString("coverArt").takeIf { it.isNotEmpty() },
        albumCount = obj.optInt("albumCount", 0),
        roles = obj.optJSONArray("roles")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        },
    )

    private fun parseAlbumRef(obj: JSONObject): SubsonicAlbumRef = SubsonicAlbumRef(
        id = obj.getString("id"),
        name = obj.optString("name"),
        artist = obj.optString("artist").takeIf { it.isNotEmpty() },
        artistId = obj.optString("artistId").takeIf { it.isNotEmpty() },
        coverArt = obj.optString("coverArt").takeIf { it.isNotEmpty() },
        songCount = obj.optInt("songCount", 0),
        duration = obj.optInt("duration", 0),
        year = obj.optIntOrNull("year"),
        genre = obj.optString("genre").takeIf { it.isNotEmpty() },
        created = obj.optString("created").takeIf { it.isNotEmpty() },
    )

    /** Shared `getPlaylists`/`getPlaylist` row parser — mirrors [parseAlbumRef]'s
     *  own shallow-row-then-full-detail split. */
    private fun parsePlaylist(obj: JSONObject): SubsonicPlaylist = SubsonicPlaylist(
        id = obj.getString("id"),
        name = obj.optString("name"),
        songCount = obj.optInt("songCount", 0),
        created = obj.optString("created").takeIf { it.isNotEmpty() },
    )

    private fun parseSong(obj: JSONObject): SubsonicSong {
        val replayGain = obj.optJSONObject("replayGain")?.let { rg ->
            SubsonicReplayGain(
                trackGain = rg.optDoubleOrNull("trackGain"),
                albumGain = rg.optDoubleOrNull("albumGain"),
                trackPeak = rg.optDoubleOrNull("trackPeak"),
                albumPeak = rg.optDoubleOrNull("albumPeak"),
                baseGain = rg.optDoubleOrNull("baseGain"),
                fallbackGain = rg.optDoubleOrNull("fallbackGain"),
            )
        }
        return SubsonicSong(
            id = obj.getString("id"),
            parent = obj.optString("parent").takeIf { it.isNotEmpty() },
            title = obj.optString("title"),
            album = obj.optString("album").takeIf { it.isNotEmpty() },
            albumId = obj.optString("albumId").takeIf { it.isNotEmpty() },
            artist = obj.optString("artist").takeIf { it.isNotEmpty() },
            artistId = obj.optString("artistId").takeIf { it.isNotEmpty() },
            track = obj.optIntOrNull("track"),
            discNumber = obj.optIntOrNull("discNumber"),
            year = obj.optIntOrNull("year"),
            genre = obj.optString("genre").takeIf { it.isNotEmpty() },
            coverArt = obj.optString("coverArt").takeIf { it.isNotEmpty() },
            size = obj.optLongOrNull("size"),
            contentType = obj.optString("contentType").takeIf { it.isNotEmpty() },
            suffix = obj.optString("suffix").takeIf { it.isNotEmpty() },
            transcodedContentType = obj.optString("transcodedContentType").takeIf { it.isNotEmpty() },
            transcodedSuffix = obj.optString("transcodedSuffix").takeIf { it.isNotEmpty() },
            duration = obj.optIntOrNull("duration"),
            bitRate = obj.optIntOrNull("bitRate"),
            bitDepth = obj.optIntOrNull("bitDepth"),
            samplingRate = obj.optIntOrNull("samplingRate"),
            channelCount = obj.optIntOrNull("channelCount"),
            path = obj.optString("path").takeIf { it.isNotEmpty() },
            created = obj.optString("created").takeIf { it.isNotEmpty() },
            replayGain = replayGain,
            musicBrainzId = obj.optString("musicBrainzId").takeIf { it.isNotEmpty() },
            albumArtist = parseAlbumArtistExtension(obj),
            artistIds = obj.optJSONArray("artists")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.optString("id")?.takeIf { it.isNotEmpty() }
                }
            },
        )
    }

    /**
     * The OpenSubsonic
     * album-artist `Child` extension. Prefers the scalar `displayAlbumArtist`
     * field (Navidrome/gonic shape); falls back to the first entry of the
     * `albumArtists[]` array's own `name` field when the scalar is absent but
     * the array is present (the OpenSubsonic spec's structured alternative).
     * Returns null on any server that carries neither — the SERVER-DEPENDENT
     * honesty gate; never derived from [SubsonicSong.artist].
     */
    private fun parseAlbumArtistExtension(obj: JSONObject): String? {
        obj.optString("displayAlbumArtist").takeIf { it.isNotEmpty() }?.let { return it }
        val array = obj.optJSONArray("albumArtists") ?: return null
        return (0 until array.length())
            .firstNotNullOfOrNull { i -> array.optJSONObject(i)?.optString("name")?.takeIf { it.isNotEmpty() } }
    }

    /** The `id` member as a string, whether the server sent a JSON number or a string. */
    private fun JSONObject.idString(): String = get("id").toString()

    private fun JSONObject.optIntOrNull(key: String): Int? = if (has(key)) optInt(key) else null
    private fun JSONObject.optLongOrNull(key: String): Long? = if (has(key)) optLong(key) else null
    private fun JSONObject.optDoubleOrNull(key: String): Double? = if (has(key)) optDouble(key) else null
}
