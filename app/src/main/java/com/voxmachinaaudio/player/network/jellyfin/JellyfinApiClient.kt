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

import android.util.Log
import com.voxmachinaaudio.player.network.VoxNetworkModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Thin HTTP client for the Jellyfin REST API.
 * Idiom
 * mirrors [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]:
 * a thin class over an injected [OkHttpClient], one JSON-parsing choke
 * point per response shape, typed exceptions
 * ([JellyfinApiException]) rather than per-endpoint error handling.
 *
 * **[hostAuthority] — literal-string-prefix discipline**, identical
 * obligation and rationale to [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]'s
 * own KDoc: every URL this class builds literal-string-prefixes
 * [hostAuthority] exactly as given, never decomposing/reassembling it via
 * an HTTP library's URL builder (`https://nas.local` vs
 * `https://nas.local:443` is the elided-default-port trap
 * [com.voxmachinaaudio.player.network.util.EgressPolicy.authorityOf]'s
 * canonical output already avoids on the caller's side).
 *
 * **[client] defaults to [VoxNetworkModule.httpClient] — never a
 * bare, argument-less [OkHttpClient] construction.** [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]
 * shares this same guarded default, so both lane clients are guarded from birth.
 * [JellyfinEgressWallSourceGrepTest][com.voxmachinaaudio.player.network.jellyfin.JellyfinEgressWallSourceGrepTest]
 * pins that no production construction site overrides it with a bare
 * client.
 *
 * **Every network-issuing method is a plain `suspend fun` dispatching via
 * `withContext(Dispatchers.IO)`** — the ONE exception is [authenticateByName],
 * whose `internal fun authenticateByNameBlocking` core is a genuinely
 * separate, second call surface; see that pair's own KDoc for why. Every
 * other method has exactly one, `suspend`-only call surface: no caller outside this file needs a
 * blocking twin, so none is carried.
 *
 * **Lenient JSON parsing.** Every parse method reads fields with `opt*`
 * accessors and tolerates absence — Jellyfin's JSON shape has drifted
 * across releases (documented field additions/removals between 10.9/10.10/
 * 10.11); only a field with no safe fallback (e.g. `AccessToken` missing
 * from an otherwise-200 auth response) raises [JellyfinApiException.MalformedEnvelope].
 */
class JellyfinApiClient(
    private val hostAuthority: String,
    private val client: OkHttpClient = VoxNetworkModule.httpClient,
) {

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** Client-side page-size ceiling for `/Items` queries — same
         *  clamp-before-the-request-leaves-the-client discipline as
         *  [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient.MAX_ALBUM_LIST_SIZE]/
         *  [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient.clampAlbumListSize].
         *  On THIS lane a `requestedPageSize` above this value must never read
         *  to a caller as a false "short page, sweep complete" signal
         * (a sweep ends on its declared total or an empty page, never a short page; see
         *  [JellyfinLibrarySource]'s "Paging termination" KDoc). */
        const val MAX_ITEMS_PAGE_SIZE: Int = 500

        /** The factor of `Limit` a 12.x server cuts a search's result set to. */
        const val SEARCH_SLICE_FACTOR: Int = 3

        /**
         * The `SortBy` a folder sweep pins so its pages do not move between requests. Jellyfin's
         * `ItemSortBy` has no unique key (no id or path key), and without a `SortBy` the server
         * orders by `SortName` alone (`BaseItemRepository.ApplyOrder`, 10.11 and 12.x: a query with no
         * ordering returns `OrderBy(SortName)`); a leading `SortName` also appends `Name`, and
         * `DateCreated` follows as the closest per-file key, so only rows equal on all three can tie.
         */
        const val FOLDER_SORT_BY: String = "SortName,DateCreated"

        /** The `Fields=` literal every `Audio`-yielding query sends. */
        private const val TRACK_FIELDS: String = "MediaSources,ProviderIds,DateCreated"

        /** See [MAX_ITEMS_PAGE_SIZE]. Exposed so [JellyfinLibrarySource]'s
         *  paging loop advances `StartIndex` by the page size the server
         *  actually saw, not the caller's raw (possibly oversized) request. */
        fun clampItemsPageSize(size: Int): Int = size.coerceIn(1, MAX_ITEMS_PAGE_SIZE)

        /** Jellyfin `PositionTicks` are 100-nanosecond units.
         *  Pinned as its own conversion function (rather than an
         *  inline `* 10_000L` at each of the three report call sites) so
         *  [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClientReportTest]
         *  has one function to pin the conversion against, mirroring
         *  [clampItemsPageSize]'s own "one named function per wire-shape
         *  detail" discipline. */
        fun positionMsToTicks(positionMs: Long): Long = positionMs * 10_000L

        private const val TAG = "JellyfinApiClient"
    }

    /** `GET /System/Info/Public` — UNAUTHENTICATED, callable pre-enroll. See
     *  [JellyfinAuthNegotiator.fingerprint] for the corroboration-only,
     *  never-a-hard-failure caller discipline. */
    suspend fun getSystemInfoPublic(identity: JellyfinDeviceIdentity): JellyfinSystemInfoPublic =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(endpoint("/System/Info/Public"))
                .header("Authorization", JellyfinAuthHeader.build(identity, token = null))
                .get()
                .build()
            val body = executeAndReadBody(request)
            val obj = parseJsonObject(body)
            JellyfinSystemInfoPublic(
                serverName = obj.optString("ServerName").takeIf { it.isNotEmpty() },
                version = obj.optString("Version").takeIf { it.isNotEmpty() },
                serverId = obj.optString("Id").takeIf { it.isNotEmpty() },
            )
        }

    /**
     * `POST /Users/AuthenticateByName` — body `{"Username","Pw"}`. Header
     * sent WITHOUT `Token=` (pre-auth).
     *
     * **The sole remaining suspend + internal-blocking PAIR on this class.**
     * [authenticateByNameBlocking] exists because
     * [com.voxmachinaaudio.player.network.credential.CredentialProvider.onAuthRejected]
     * is a PLAIN (non-`suspend`) interface method —
     * [JellyfinCredentialProvider]'s silent re-auth
     * must issue a real, synchronous `AuthenticateByName` call from inside
     * that non-suspend method, on the same calling thread (that provider's
     * own `onAuthRejected` override is the ONLY caller of the blocking core;
     * every other endpoint on this class has exactly one, `suspend`-only,
     * call surface). The blocking
     * core is the single source of truth for parsing/error-typing; the
     * suspend wrapper below adds nothing but the dispatcher hop.
     */
    suspend fun authenticateByName(
        identity: JellyfinDeviceIdentity,
        username: String,
        password: String,
    ): JellyfinAuthResult = withContext(Dispatchers.IO) { authenticateByNameBlocking(identity, username, password) }

    internal fun authenticateByNameBlocking(
        identity: JellyfinDeviceIdentity,
        username: String,
        password: String,
    ): JellyfinAuthResult {
        val payload = JSONObject().apply {
            put("Username", username)
            put("Pw", password)
        }
        val request = Request.Builder()
            .url(endpoint("/Users/AuthenticateByName"))
            .header("Authorization", JellyfinAuthHeader.build(identity, token = null))
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return parseAuthResult(executeAndReadBody(request))
    }

    /** `GET /QuickConnect/Enabled` — a bare JSON boolean body, not an
     *  envelope. ANY parse ambiguity is the caller's (
     *  [JellyfinAuthNegotiator.quickConnectAvailability]'s) concern to
     *  degrade on — this method itself throws typed on anything but a clean
     *  boolean body, never guesses. */
    suspend fun quickConnectEnabled(identity: JellyfinDeviceIdentity): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(endpoint("/QuickConnect/Enabled"))
            .header("Authorization", JellyfinAuthHeader.build(identity, token = null))
            .get()
            .build()
        val body = executeAndReadBody(request).trim()
        body.toBooleanStrictOrNull()
            ?: throw JellyfinApiException.MalformedEnvelope("QuickConnect/Enabled body was not a bare boolean: $body")
    }

    /** `GET /QuickConnect/Initiate`. */
    suspend fun quickConnectInitiate(identity: JellyfinDeviceIdentity): JellyfinQuickConnectInitiation =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(endpoint("/QuickConnect/Initiate"))
                .header("Authorization", JellyfinAuthHeader.build(identity, token = null))
                .get()
                .build()
            val obj = parseJsonObject(executeAndReadBody(request))
            // optStringOrNull so a JSON-null Code/Secret
            // throws rather than being kept as the literal string "null" and
            // later polled/authenticated against.
            val code = optStringOrNull(obj, "Code")
                ?: throw JellyfinApiException.MalformedEnvelope("QuickConnect/Initiate missing Code")
            val secret = optStringOrNull(obj, "Secret")
                ?: throw JellyfinApiException.MalformedEnvelope("QuickConnect/Initiate missing Secret")
            JellyfinQuickConnectInitiation(code = code, secret = secret)
        }

    /** ONE `GET /QuickConnect/Connect?secret=` poll — the caller
     *  ([JellyfinAuthNegotiator.pollQuickConnectOnce]) owns the bounded
     *  polling loop; this method issues exactly one HTTP call. */
    suspend fun quickConnectConnect(identity: JellyfinDeviceIdentity, secret: String): JellyfinQuickConnectPoll =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(endpoint("/QuickConnect/Connect", mapOf("secret" to secret)))
                .header("Authorization", JellyfinAuthHeader.build(identity, token = null))
                .get()
                .build()
            val obj = parseJsonObject(executeAndReadBody(request))
            // Lenient: absence of Authenticated reads as "not yet" rather than a
            // malformed-envelope refusal — a still-pending poll is the expected
            // steady state of this endpoint, not an error shape.
            JellyfinQuickConnectPoll(authenticated = obj.optBoolean("Authenticated", false))
        }

    /** `POST /Users/AuthenticateWithQuickConnect` — body `{"Secret"}`. */
    suspend fun authenticateWithQuickConnect(identity: JellyfinDeviceIdentity, secret: String): JellyfinAuthResult =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().apply { put("Secret", secret) }
            val request = Request.Builder()
                .url(endpoint("/Users/AuthenticateWithQuickConnect"))
                .header("Authorization", JellyfinAuthHeader.build(identity, token = null))
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            parseAuthResult(executeAndReadBody(request))
        }

    /**
     * Artist listing: `GET /Artists/AlbumArtists` when [albumArtistsOnly] (the artists credited on
     * an album), else `GET /Artists` (every credited artist, performers included). Both answer
     * the `/Items` envelope with a true `TotalRecordCount`, paged by `StartIndex`/`Limit`. A
     * non-null [searchTerm] narrows either listing to the artists whose name matches it; the
     * count is then the number of matches. [headers] is the caller's held
     * [com.voxmachinaaudio.player.network.credential.CredentialProvider.currentHeaders]
     * map  — this class never imports [JellyfinCredentialProvider]
     * itself, mirroring [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]'s
     * own "consult the credential surface, don't own it" posture.
     */
    suspend fun getArtists(
        headers: Map<String, String>,
        startIndex: Int = 0,
        limit: Int = MAX_ITEMS_PAGE_SIZE,
        albumArtistsOnly: Boolean = true,
        searchTerm: String? = null,
    ): JellyfinItemsPage = withContext(Dispatchers.IO) {
        val clamped = clampItemsPageSize(limit)
        val query = buildMap {
            put("StartIndex", startIndex.coerceAtLeast(0).toString())
            put("Limit", clamped.toString())
            searchTerm?.let { put("searchTerm", it) }
        }
        val path = if (albumArtistsOnly) "/Artists/AlbumArtists" else "/Artists"
        parseItemsPage(executeAndReadBody(itemsRequest(headers, query, path)))
    }

    /**
     * The album sweep — `GET /Items?IncludeItemTypes=MusicAlbum&Recursive=true&Fields=DateCreated`,
     * every album of the library, paged — or, when [artistId] is given, one artist's albums:
     * `AlbumArtistIds=` by default (the albums credited to the artist), `ArtistIds=` when
     * [asPerformer] (every album the artist appears on). [sortBy]/[sortOrder] are the caller's
     * [com.voxmachinaaudio.player.network.library.BrowseSort] mapping; `null` omits the param and
     * the server's own default (`SortName`) governs.
     *
     * `Recursive=true` is required for the artist scoping to reach albums that are not direct
     * children of the library root (the same wire requirement [searchItems] documents; the
     * cause, jellyfin#11276, is generic to `/Items` filtering). The scope is the album-CREDITED
     * artist, not any track-level guest performer, mirroring
     * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s artist page.
     *
     * `Fields=DateCreated` fills [JellyfinItem.dateCreated] on these album rows, which the
     * album-container mapping reads. `AlbumArtist` is not requested: it is not a member of
     * Jellyfin's `ItemFields` enum, and an invalid token risks the server rejecting the whole
     * comma-delimited `Fields=` value, silently dropping `DateCreated` with it. It is a
     * default-returned property of music items.
     */
    suspend fun getAlbums(
        headers: Map<String, String>,
        startIndex: Int = 0,
        limit: Int = MAX_ITEMS_PAGE_SIZE,
        artistId: String? = null,
        asPerformer: Boolean = false,
        sortBy: String? = null,
        sortOrder: String? = null,
    ): JellyfinItemsPage = withContext(Dispatchers.IO) {
        val clamped = clampItemsPageSize(limit)
        val query = buildMap {
            put("IncludeItemTypes", "MusicAlbum")
            artistId?.let { put(if (asPerformer) "ArtistIds" else "AlbumArtistIds", it) }
            put("Recursive", "true")
            put("Fields", "DateCreated")
            put("StartIndex", startIndex.coerceAtLeast(0).toString())
            put("Limit", clamped.toString())
            sortBy?.let { put("SortBy", it) }
            sortOrder?.let { put("SortOrder", it) }
        }
        parseItemsPage(executeAndReadBody(itemsRequest(headers, query)))
    }

    /**
     * Every track of the library — `GET /Items?IncludeItemTypes=Audio&Recursive=true&Fields=MediaSources,ProviderIds,DateCreated`
     * — or, when [artistId] is given, the tracks under that artist: `AlbumArtistIds=` by default,
     * `ArtistIds=` when [asPerformer]. Deliberately unsorted: the caller gathers the whole set and
     * orders it.
     */
    suspend fun getTracks(
        headers: Map<String, String>,
        startIndex: Int = 0,
        limit: Int = MAX_ITEMS_PAGE_SIZE,
        artistId: String? = null,
        asPerformer: Boolean = false,
    ): JellyfinItemsPage = withContext(Dispatchers.IO) {
        val clamped = clampItemsPageSize(limit)
        val query = buildMap {
            put("IncludeItemTypes", "Audio")
            artistId?.let { put(if (asPerformer) "ArtistIds" else "AlbumArtistIds", it) }
            put("Recursive", "true")
            put("Fields", TRACK_FIELDS)
            put("StartIndex", startIndex.coerceAtLeast(0).toString())
            put("Limit", clamped.toString())
        }
        parseItemsPage(executeAndReadBody(itemsRequest(headers, query)))
    }

    /**
     * The user's libraries — `GET /UserViews`, one row per library with its `CollectionType`
     * (`"music"` for a music library). Not paged: the server answers every view at once.
     * `includeHidden=true` is sent because the server otherwise drops the libraries the user hid from
     * My Media, a Home-screen display setting and not an access rule; a hidden music library still
     * holds music the other views list, so the folder tree must list it too.
     */
    suspend fun getUserViews(headers: Map<String, String>): JellyfinItemsPage = withContext(Dispatchers.IO) {
        parseItemsPage(executeAndReadBody(itemsRequest(headers, mapOf("includeHidden" to "true"), "/UserViews")))
    }

    /**
     * One physical folder's direct children — `GET /Items?ParentId=<parentId>&Recursive=false&IncludeItemTypes=<itemTypes>`
     * with the track fields, in the [FOLDER_SORT_BY] order. [parentId] is a library or a folder;
     * [itemTypes] is the comma-delimited type list the caller decodes the page by. `Recursive=false` is sent
     * explicitly: on 12.x a server that is given `IncludeItemTypes` otherwise lists a library parent
     * recursively. The page mixes folder rows (`Folder`, `MusicAlbum`, `MusicArtist`) and `Audio` rows.
     */
    suspend fun getFolderItems(
        headers: Map<String, String>,
        parentId: String,
        itemTypes: String,
        startIndex: Int = 0,
        limit: Int = MAX_ITEMS_PAGE_SIZE,
    ): JellyfinItemsPage = withContext(Dispatchers.IO) {
        val query = buildMap {
            put("ParentId", parentId)
            put("Recursive", "false")
            put("IncludeItemTypes", itemTypes)
            put("Fields", TRACK_FIELDS)
            put("SortBy", FOLDER_SORT_BY)
            put("SortOrder", "Ascending")
            put("StartIndex", startIndex.coerceAtLeast(0).toString())
            put("Limit", clampItemsPageSize(limit).toString())
        }
        parseItemsPage(executeAndReadBody(itemsRequest(headers, query)))
    }

    /**
     * Every track under one folder, at any depth — `GET /Items?ParentId=<parentId>&Recursive=true&IncludeItemTypes=Audio`
     * with the track fields, in the [FOLDER_SORT_BY] order: the server scopes the walk to the
     * folder's descendants, so one paged sweep gathers the whole subtree.
     */
    suspend fun getFolderTracks(
        headers: Map<String, String>,
        parentId: String,
        startIndex: Int = 0,
        limit: Int = MAX_ITEMS_PAGE_SIZE,
    ): JellyfinItemsPage = withContext(Dispatchers.IO) {
        val query = buildMap {
            put("ParentId", parentId)
            put("Recursive", "true")
            put("IncludeItemTypes", "Audio")
            put("Fields", TRACK_FIELDS)
            put("SortBy", FOLDER_SORT_BY)
            put("SortOrder", "Ascending")
            put("StartIndex", startIndex.coerceAtLeast(0).toString())
            put("Limit", clampItemsPageSize(limit).toString())
        }
        parseItemsPage(executeAndReadBody(itemsRequest(headers, query)))
    }

    /**
     * One album's tracks — `GET /Items?IncludeItemTypes=Audio&ParentId=<id>&Fields=MediaSources,ProviderIds,DateCreated`.
     * `Fields=MediaSources` is the BROWSE-TIME fetch of SOURCE-FILE
     * catalog truth ([JellyfinMediaSource.container]/[JellyfinMediaStream.bitDepth]/
     * [JellyfinMediaStream.sampleRate]) — the ONLY method on this class that
     * requests it, mirroring [JellyfinItem]'s own KDoc ("present only on Audio
     * item queries"). `Recursive` is NOT set here — an album's direct children
     * are exactly its tracks, so a flat `ParentId` scope is sufficient and
     * avoids pulling in any deeper hierarchy a future library layout might add.
     *
     * **`Fields=...,ProviderIds`.**
     * Without an explicit `ProviderIds` field request,
     * Jellyfin's `/Items` response omits the `ProviderIds` map entirely (same
     * opt-in-field discipline as `MediaSources`) — [parseItem] reads
     * `ProviderIds.MusicBrainzTrack` into [JellyfinItem.musicBrainzTrackId],
     * this client's sole MBID source for this lane.
     *
     * **`Fields=...,DateCreated`.** Same
     * opt-in-field discipline — [parseItem] reads `DateCreated` into
     * [JellyfinItem.dateCreated], the ISO-8601 "date added to library" this
     * lane's `RECENT` client-sort key needs.
     *
     * **`SortBy=ParentIndexNumber,IndexNumber` + `SortOrder=Ascending` (
     * Jellyfin's `/Items` default sort is `SortName`, alphabetical by
     * title, NOT disc/track order).** Without an explicit sort pin, a
     * multi-disc or normally-numbered album plays back in title-alphabetical
     * order rather than disc-then-track order — a silent, un-typed fidelity
     * defect (the audio itself is untouched, but the SEQUENCE the listener
     * hears is not the album's own authored order). `ParentIndexNumber`
     * (disc number) sorts before `IndexNumber` (track number within disc),
     * mirroring the natural listening order every other lane
     * ([com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
     * `getAlbum`, DLNA's server-supplied child ordering) already delivers by
     * construction.
     */
    suspend fun getTracksByAlbum(
        headers: Map<String, String>,
        albumId: String,
        startIndex: Int = 0,
        limit: Int = MAX_ITEMS_PAGE_SIZE,
    ): JellyfinItemsPage = withContext(Dispatchers.IO) {
        val clamped = clampItemsPageSize(limit)
        val query = mapOf(
            "IncludeItemTypes" to "Audio",
            "ParentId" to albumId,
            "Fields" to "MediaSources,ProviderIds,DateCreated",
            "SortBy" to "ParentIndexNumber,IndexNumber",
            "SortOrder" to "Ascending",
            "StartIndex" to startIndex.coerceAtLeast(0).toString(),
            "Limit" to clamped.toString(),
        )
        parseItemsPage(executeAndReadBody(itemsRequest(headers, query)))
    }

    /**
     * Search — `GET /Items?searchTerm=<query>&IncludeItemTypes=<itemType>&Recursive=true&Fields=...`
     * over one [itemType] (`Audio` or `MusicAlbum`) with [limit] sent as given, above the page
     * ceiling too. `Fields` follows [itemType]: the track fields for `Audio`, `DateCreated` for
     * `MusicAlbum`; album rows also ask for no images and no user data, which an album container
     * never reads.
     *
     * `Recursive=true` is mandatory (jellyfin#11276): without it Jellyfin answers HTTP 200 with
     * an unfiltered, non-matching result set rather than refusing or returning empty. It is
     * hardcoded `"true"` in the built query, never a caller-supplied parameter.
     *
     * Deliberately unsorted: unlike [getTracksByAlbum]'s `SortBy=ParentIndexNumber,IndexNumber`
     * pin, the request carries no `SortBy`/`SortOrder`; the result order is the server's own
     * relevance ranking, which this client has no authored-order truth to override.
     *
     * A 12.x server cuts a search's result set to three times the `Limit` it is asked and takes
     * `Limit` as the slice size too, so a caller that pages one search must send the same
     * `Limit` on every page.
     */
    suspend fun searchItems(
        headers: Map<String, String>,
        searchTerm: String,
        itemType: String,
        startIndex: Int,
        limit: Int,
    ): JellyfinItemsPage = withContext(Dispatchers.IO) {
        val query = buildMap {
            put("searchTerm", searchTerm)
            put("IncludeItemTypes", itemType)
            put("Recursive", "true")
            put("Fields", if (itemType == "Audio") TRACK_FIELDS else "DateCreated")
            if (itemType != "Audio") {
                put("EnableImages", "false")
                put("EnableUserData", "false")
            }
            put("StartIndex", startIndex.coerceAtLeast(0).toString())
            put("Limit", limit.coerceAtLeast(1).toString())
        }
        parseItemsPage(executeAndReadBody(itemsRequest(headers, query)))
    }

    /**
     * The total a search of [itemType] for [searchTerm] reports, read from one lean request at
     * `StartIndex = 3 x [limit]` (no `Fields`, no images, no user data). A 12.x server reports the
     * size of its cut result set, never more than three times [limit], and answers no rows at that
     * offset; a 10.11 server reports the true count and may answer rows, which are not read here.
     * Null when the answer carries no `TotalRecordCount`.
     */
    suspend fun searchTotal(
        headers: Map<String, String>,
        searchTerm: String,
        itemType: String,
        limit: Int,
    ): Int? = withContext(Dispatchers.IO) {
        val query = mapOf(
            "searchTerm" to searchTerm,
            "IncludeItemTypes" to itemType,
            "Recursive" to "true",
            "Fields" to "",
            "EnableImages" to "false",
            "EnableUserData" to "false",
            "StartIndex" to (SEARCH_SLICE_FACTOR * limit).toString(),
            "Limit" to limit.toString(),
        )
        val obj = parseJsonObject(executeAndReadBody(itemsRequest(headers, query)))
        if (obj.has("TotalRecordCount")) obj.optInt("TotalRecordCount") else null
    }

    /**
     * Playlist listing -- `GET /Items?IncludeItemTypes=Playlist&Recursive=true&Fields=MediaSources,ProviderIds,DateCreated`
     * Jellyfin's own
     * convention for listing playlist-type items is the SAME `/Items` endpoint
     * every other browse method on this class already uses, filtered by
     * `IncludeItemTypes=Playlist` -- this method routes through the SAME
     * [itemsRequest]/[parseItemsPage] machinery as [getArtists]/[getAlbums].
     *
     * **`Recursive=true`.**
     * Playlist-type items live in a virtual root of
     * Jellyfin's own library tree, not under any single parent a
     * non-recursive `/Items` call could target directly -- an unparented
     * `/Items?IncludeItemTypes=Playlist` request only surfaces every
     * playlist on the server when `Recursive=true` walks that virtual root.
     * **`Fields=MediaSources,ProviderIds,DateCreated`** (mirrors [getTracksByAlbum]'s own literal).
     * `Fields=MediaSources` is harmless-but-unused on a `Playlist`-typed row
     * (a playlist has no media source of its own); it is requested anyway so
     * this method's query shape is the SAME opt-in-field literal every other
     * `/Items` call on this class already sends, rather than inventing a
     * THIRD `Fields=` literal for one method.
     */
    suspend fun getPlaylists(
        headers: Map<String, String>,
        startIndex: Int = 0,
        limit: Int = MAX_ITEMS_PAGE_SIZE,
    ): JellyfinItemsPage = withContext(Dispatchers.IO) {
        val clamped = clampItemsPageSize(limit)
        val query = mapOf(
            "IncludeItemTypes" to "Playlist",
            "Recursive" to "true",
            "Fields" to "MediaSources,ProviderIds,DateCreated",
            "StartIndex" to startIndex.coerceAtLeast(0).toString(),
            "Limit" to clamped.toString(),
        )
        parseItemsPage(executeAndReadBody(itemsRequest(headers, query)))
    }

    /**
     * One playlist's tracks -- `GET /Playlists/{id}/Items?Fields=MediaSources,ProviderIds,DateCreated`
     * A DIFFERENT
     * path template from every other browse method on this class ([itemsRequest]
     * always builds against `/Items`) -- [playlistItemsRequest] is the sole
     * construction site for this one -- but the SAME response envelope shape
     * (`{"Items":[...],"TotalRecordCount":N}`), so [parseItemsPage] applies
     * unchanged.
     *
     * **Playlist-item `Id` shape (Jellyfin server source
     * `PlaylistsController.GetPlaylistItems`): `Id` is the underlying item.**
     * This client's [parseItem] reads only `Id` (unconditionally, the SAME
     * field every other `/Items` row uses) -- the underlying library item
     * id, exactly as every other browse method on this class reads it. The
     * server's `PlaylistItemId` is not read: on a live server it equals the item `Id`
     * (a song held twice carries the same value both times), so it cannot tell two
     * entries of one song apart. The page carries the envelope's echoed `StartIndex`
     * ([JellyfinItemsPage.startIndex]): the sweep ends partial when the echo differs from the
     * requested start (the server ignored the offset), and treats a page identical to the one
     * before it as real content when the echo matches (a playlist added to itself). Only a page
     * with no echo falls back to comparing item ids with the page before it.
     *
     * **`Recursive` is NOT set here** -- unlike [searchItems]/[getPlaylists], this
     * endpoint is already scoped to one playlist's own membership list, not a
     * library-wide filter; there is no recursion ambiguity for it to resolve.
     *
     * **Non-`Audio` row filter -- UNCONFIRMED from docs: a Jellyfin playlist MAY
     * mix item types** (community reports describe video/book-typed rows
     * coexisting in a playlist alongside audio ones; this client has no
     * live-server confirmation either way). [JellyfinLibrarySource.sweepItems]'s
     * own `validateShape` guard is STRICT all-same-`expectedType` --
     * `browsePlaylistTracks` requests `expectedType = "Audio"`, so a single
     * stray non-`Audio` row anywhere in a fetched page would fail the WHOLE
     * page as shape-drift (an [com.voxmachinaaudio.player.network.library.BrowsePageResult.PartialWithError]/
     * [com.voxmachinaaudio.player.network.library.BrowsePageResult.Error]),
     * refusing an otherwise-perfectly-playable playlist over one row this
     * lane was never going to play anyway. This method filters non-`Audio`
     * rows out BEFORE they ever reach that guard -- `validateShape` never
     * sees them, so it never has cause to refuse the page. Dropped rows have
     * no UI-visible channel (this lane's own browse methods carry no
     * per-row-skip signal analogous to [com.voxmachinaaudio.player.network.plex.PlexLibrarySource.toNetworkTrack]'s
     * own `Log.w`-per-refusal precedent for a structurally different case —
     * a missing playable Part, not an off-type catalog row); a dropped
     * non-Audio playlist row is therefore invisible to the listener by
     * design (it was never a track to begin with) and logged at DEBUG only,
     * for diagnostic visibility without inventing a new UI surface for a
     * cohort this client cannot yet confirm exists on a live server.
     *
     * **Pagination-termination caveat (Charter §I.1: no silent failure).**
     * This filter happens strictly AFTER [parseItemsPage] and does NOT
     * adjust [JellyfinItemsPage.totalRecordCount] (still the server's own
     * raw count, mixed-type inclusive) — but it DOES stamp
     * [JellyfinItemsPage.rawItemCount] with the pre-filter row count on the
     * returned copy, and [JellyfinLibrarySource.sweepItems]'s own
     * total/empty-page termination reads [JellyfinItemsPage.rawItemCount],
     * not the filtered `items.size` — a page that arrives raw-full but is
     * thinned by this filter no longer reads as a false short page and no
     * longer terminates the sweep one page early on a mixed-type playlist.
     */
    suspend fun getPlaylistItems(
        headers: Map<String, String>,
        playlistId: String,
        startIndex: Int = 0,
        limit: Int = MAX_ITEMS_PAGE_SIZE,
    ): JellyfinItemsPage = withContext(Dispatchers.IO) {
        val clamped = clampItemsPageSize(limit)
        val query = mapOf(
            "Fields" to "MediaSources,ProviderIds,DateCreated",
            "StartIndex" to startIndex.coerceAtLeast(0).toString(),
            "Limit" to clamped.toString(),
        )
        val page = parseItemsPage(executeAndReadBody(playlistItemsRequest(headers, playlistId, query)))
        val rawItemCount = page.items.size
        val audioOnly = page.items.filter { it.type == "Audio" }
        val droppedCount = rawItemCount - audioOnly.size
        if (droppedCount > 0) {
            Log.d(TAG, "getPlaylistItems: dropped $droppedCount non-Audio row(s) from playlist=$playlistId")
        }
        page.copy(items = audioOnly, rawItemCount = rawItemCount)
    }

    /** Credential-free base URL for [itemId]'s `static=true` stream endpoint
     *  — auth rides the `Authorization` header at open/seek/
     *  reconnect via [com.voxmachinaaudio.player.network.credential.CredentialProvider.currentHeaders],
     *  never the URL (the sole exception,
     *  [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]'s
     *  query-param auth, does not apply to this header-only lane). `static=true`
     *  is the streaming shape — no server-side
     *  transcode profile is applied for a static request. Mirrors
     *  [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient.buildDownloadUrl]'s
     *  own credential-free construction discipline.
     *
     *  **[mediaSourceId] .** When
     *  non-null, pinned onto the request as `MediaSourceId=` — the caller
     *  ([JellyfinLibrarySource]) threads the SAME [JellyfinMediaSource.id]
     *  the pre-open [com.voxmachinaaudio.player.network.library.Advertised.SourceFile]
     *  contradiction-refusal truth was computed from. Without this pin, a
     *  multi-source item (an "alternate version" library configuration) can
     *  have its advertised catalog truth ([JellyfinLibrarySource.toNetworkTrack]'s
     *  own [JellyfinItem.primaryMediaSource] selection) and its actually
     *  STREAMED bytes (whichever source Jellyfin's own server-side default
     *  selection picks, absent this parameter) diverge — the pre-open refusal
     *  seam would be judging one source while the byte-witness at open
     *  ([com.voxmachinaaudio.player.network.stream.NetworkInputStream.open]'s
     *  own Content-Length:0 typed refusal) inspects a DIFFERENT one. `null`
     *  (default) degrades to today's behaviour byte-identically  —
     *  every single-source item (the overwhelming common case) has nothing
     *  to disambiguate and this parameter is absent from its request. */
    fun buildStreamUrl(itemId: String, mediaSourceId: String? = null): String {
        val query = if (mediaSourceId != null) mapOf("static" to "true", "MediaSourceId" to mediaSourceId) else mapOf("static" to "true")
        return endpoint("/Audio/$itemId/stream", query)
    }

    /** Credential-free base URL for [itemId]'s primary image —
     *  `/Items/{id}/Images/Primary`. Mirrors [buildStreamUrl]'s credential-free
     *  construction discipline; callers ([JellyfinLibrarySource]) build this
     *  URL only when [JellyfinItem.hasImageTag] is true — no `Primary` image
     *  exists to request otherwise, and an unconditional build would 404 on
     *  every image-less item. */
    fun buildImageUrl(itemId: String): String = endpoint("/Items/$itemId/Images/Primary")

    /**
     * `POST /Sessions/Playing` — starts a Jellyfin server-side play session.
     * [playSessionId] is the caller's ([com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporter]'s)
     * minted-once correlator, threaded verbatim into every report call for
     * the same session  — this method neither mints nor persists
     * it. [playMethod] defaults to `"DirectPlay"` — the honest label for a
     * `static=true` stream: Jellyfin's `PlayMethod` vocabulary distinguishes
     * `DirectPlay` (the original file served with no server-side
     * manipulation at all) from `DirectStream` (the server performs a live
     * container remux even though the codec is retained) and `Transcode`;
     * [buildStreamUrl]'s `static=true` request never triggers even a remux,
     * so `DirectPlay` is the only value that does not overclaim server
     * behaviour this lane never asks for. [headers] carries the caller's
     * already-composed `Authorization: MediaBrowser ...` map,
     * mirroring every other authenticated method on this class.
     */
    suspend fun reportPlaying(
        headers: Map<String, String>,
        itemId: String,
        playSessionId: String,
        positionMs: Long,
        playMethod: String = "DirectPlay",
    ): Unit = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("ItemId", itemId)
            put("PlaySessionId", playSessionId)
            put("PositionTicks", positionMsToTicks(positionMs))
            put("CanSeek", true)
            put("PlayMethod", playMethod)
        }
        executeAndReadBody(sessionReportRequest(headers, "/Sessions/Playing", payload))
    }

    /**
     * `POST /Sessions/Playing/Progress` — a bounded-cadence heartbeat for an
     * already-started session. See [reportPlaying] for [playSessionId]/
     * [headers] discipline; cadence bounding is
     * [com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporter]'s
     * own responsibility  — this method issues exactly one HTTP call
     * per invocation, with no rate-limiting of its own.
     */
    suspend fun reportProgress(
        headers: Map<String, String>,
        itemId: String,
        playSessionId: String,
        positionMs: Long,
    ): Unit = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("ItemId", itemId)
            put("PlaySessionId", playSessionId)
            put("PositionTicks", positionMsToTicks(positionMs))
        }
        executeAndReadBody(sessionReportRequest(headers, "/Sessions/Playing/Progress", payload))
    }

    /**
     * `POST /Sessions/Playing/Stopped` — ends a session. [positionMs] is the
     * caller's final, never-fabricated position (see
     * [com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporter]'s
     * own last-known-position fallback; this method itself performs no
     * fallback, it sends exactly the value it is given).
     */
    suspend fun reportStopped(
        headers: Map<String, String>,
        itemId: String,
        playSessionId: String,
        positionMs: Long,
    ): Unit = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("ItemId", itemId)
            put("PlaySessionId", playSessionId)
            put("PositionTicks", positionMsToTicks(positionMs))
        }
        executeAndReadBody(sessionReportRequest(headers, "/Sessions/Playing/Stopped", payload))
    }

    /** Builds a `POST` request against one of the three `/Sessions/Playing...`
     *  endpoints, carrying [headers] verbatim (same discipline as
     *  [itemsRequest]) plus [payload] as the JSON body. Sole construction
     *  site for all three report methods above. */
    private fun sessionReportRequest(headers: Map<String, String>, path: String, payload: JSONObject): Request =
        Request.Builder()
            .url(endpoint(path))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

    /** Builds a `GET /Items` request carrying [headers] verbatim
     *  (the caller's already-composed `Authorization: MediaBrowser ...` map,
     *  this class never re-derives it) plus [query], against [path] (`/Items`, or an artist listing). Sole `/Items`-envelope request
     *  construction site — every browse/search method above routes through
     *  it. */
    private fun itemsRequest(headers: Map<String, String>, query: Map<String, String>, path: String = "/Items"): Request =
        Request.Builder()
            .url(endpoint(path, query))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()

    /** Builds a `GET /Playlists/{id}/Items` request -- [getPlaylistItems]'s
     *  own path template, distinct from [itemsRequest]'s `/Items` (see that
     *  method's own KDoc). Sole construction site for this path. */
    private fun playlistItemsRequest(headers: Map<String, String>, playlistId: String, query: Map<String, String>): Request =
        Request.Builder()
            .url(endpoint("/Playlists/$playlistId/Items", query))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()

    /**
     * Single `/Items` envelope-parsing choke point — `{"Items": [...],
     * "TotalRecordCount": N}`. Every field on [JellyfinItem]/[JellyfinMediaSource]/
     * [JellyfinMediaStream] is read via `opt*` accessors (package KDoc "Lenient
     * JSON parsing") — an item missing every field this client reads is still
     * parseable (empty-shaped, not a thrown [JellyfinApiException.MalformedEnvelope]);
     * only a body that is not valid JSON at all raises that exception, via
     * [parseJsonObject].
     */
    private fun parseItemsPage(body: String): JellyfinItemsPage {
        val obj = parseJsonObject(body)
        val itemsArray = obj.optJSONArray("Items") ?: JSONArray()
        val items = (0 until itemsArray.length()).mapNotNull { i ->
            itemsArray.optJSONObject(i)?.let(::parseItem)
        }
        val total = if (obj.has("TotalRecordCount")) obj.optInt("TotalRecordCount") else null
        val echoedStart = if (obj.has("StartIndex") && !obj.isNull("StartIndex")) obj.optInt("StartIndex") else null
        return JellyfinItemsPage(items = items, totalRecordCount = total, startIndex = echoedStart)
    }

    private fun parseItem(obj: JSONObject): JellyfinItem? {
        val id = obj.optString("Id").takeIf { it.isNotEmpty() } ?: return null
        val artistsArray = obj.optJSONArray("Artists")
        val artists = if (artistsArray != null) {
            (0 until artistsArray.length()).mapNotNull { artistsArray.optString(it).takeIf { s -> s.isNotEmpty() } }
        } else {
            emptyList()
        }
        val mediaSourcesArray = obj.optJSONArray("MediaSources")
        val mediaSources = if (mediaSourcesArray != null) {
            (0 until mediaSourcesArray.length()).mapNotNull { i ->
                mediaSourcesArray.optJSONObject(i)?.let(::parseMediaSource)
            }
        } else {
            emptyList()
        }
        val musicBrainzTrackId = obj.optJSONObject("ProviderIds")
            ?.optString("MusicBrainzTrack")
            ?.takeIf { it.isNotEmpty() }
        val dateCreated = obj.optString("DateCreated").takeIf { it.isNotEmpty() }
        return JellyfinItem(
            id = id,
            name = obj.optString("Name").takeIf { it.isNotEmpty() },
            type = obj.optString("Type").takeIf { it.isNotEmpty() },
            albumId = obj.optString("AlbumId").takeIf { it.isNotEmpty() },
            album = obj.optString("Album").takeIf { it.isNotEmpty() },
            albumArtist = obj.optString("AlbumArtist").takeIf { it.isNotEmpty() },
            artists = artists,
            indexNumber = if (obj.has("IndexNumber")) obj.optInt("IndexNumber") else null,
            parentIndexNumber = if (obj.has("ParentIndexNumber")) obj.optInt("ParentIndexNumber") else null,
            runTimeTicks = if (obj.has("RunTimeTicks")) obj.optLong("RunTimeTicks") else null,
            hasImageTag = (obj.optJSONObject("ImageTags")?.length() ?: 0) > 0,
            childCount = if (obj.has("ChildCount")) obj.optInt("ChildCount") else null,
            mediaSources = mediaSources,
            musicBrainzTrackId = musicBrainzTrackId,
            dateCreated = dateCreated,
            collectionType = obj.optString("CollectionType").takeIf { it.isNotEmpty() },
        )
    }

    private fun parseMediaSource(obj: JSONObject): JellyfinMediaSource {
        val streamsArray = obj.optJSONArray("MediaStreams")
        val streams = if (streamsArray != null) {
            (0 until streamsArray.length()).mapNotNull { i -> streamsArray.optJSONObject(i)?.let(::parseMediaStream) }
        } else {
            emptyList()
        }
        return JellyfinMediaSource(
            id = obj.optString("Id").takeIf { it.isNotEmpty() },
            container = obj.optString("Container").takeIf { it.isNotEmpty() },
            size = if (obj.has("Size")) obj.optLong("Size") else null,
            bitrate = if (obj.has("Bitrate")) obj.optInt("Bitrate") else null,
            path = obj.optString("Path").takeIf { it.isNotEmpty() },
            mediaStreams = streams,
        )
    }

    private fun parseMediaStream(obj: JSONObject): JellyfinMediaStream = JellyfinMediaStream(
        type = obj.optString("Type").takeIf { it.isNotEmpty() },
        codec = obj.optString("Codec").takeIf { it.isNotEmpty() },
        bitDepth = if (obj.has("BitDepth")) obj.optInt("BitDepth") else null,
        sampleRate = if (obj.has("SampleRate")) obj.optInt("SampleRate") else null,
    )

    /** Literal-string-prefixes [hostAuthority] — the sole construction site
     *  in this class, mirroring [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient.endpoint]'s
     *  own KDoc obligation. */
    private fun endpoint(path: String, query: Map<String, String> = emptyMap()): String {
        if (query.isEmpty()) return "$hostAuthority$path"
        val encoded = query.entries.joinToString("&") { (k, v) ->
            "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }
        return "$hostAuthority$path?$encoded"
    }

    private fun parseAuthResult(body: String): JellyfinAuthResult {
        val obj = parseJsonObject(body)
        // optStringOrNull so a JSON-null AccessToken /
        // User.Id throws rather than installing the literal string "null" as
        // the live session credential / identity anchor.
        val accessToken = optStringOrNull(obj, "AccessToken")
            ?: throw JellyfinApiException.MalformedEnvelope("auth response missing AccessToken")
        val userObj = obj.optJSONObject("User")
        val userId = userObj?.let { optStringOrNull(it, "Id") }
            ?: throw JellyfinApiException.MalformedEnvelope("auth response missing User.Id")
        val userName = userObj.optString("Name").takeIf { it.isNotEmpty() }
        val serverId = obj.optString("ServerId").takeIf { it.isNotEmpty() }
        return JellyfinAuthResult(accessToken = accessToken, userId = userId, serverId = serverId, userName = userName)
    }

    private fun parseJsonObject(body: String): JSONObject = try {
        JSONObject(body)
    } catch (e: JSONException) {
        throw JellyfinApiException.MalformedEnvelope("body is not a JSON object: ${e.message}")
    }

    /**
     * `null`-safe string read — returns `null` for an ABSENT key, a present
     * JSON-null value, AND an empty string alike. The file-local twin of the
     * Plex lane's `PlexHttpChokePoint.optStringOrNull` (this codebase keeps
     * per-lane parse plumbing — see [parseJsonObject]'s own privacy — rather
     * than a shared cross-lane JSON utility).
     *
     * [JSONObject.optString] returns the LITERAL
     * string `"null"` (`JSONObject.NULL.toString()`) for a present JSON-null
     * value — non-empty, so a bare `optString(k).takeIf { it.isNotEmpty() }`
     * keeps it and a caller's `?: throw` / null-check is defeated. The
     * credential reads in [parseAuthResult] (`AccessToken`, `User.Id`) and
     * [quickConnectInitiate] (`Code`, `Secret`) must reject a JSON-null as a
     * malformed envelope, never install or poll on the string `"null"`.
     * Presence is checked via [JSONObject.has]/[JSONObject.isNull] before the
     * string coercion; a genuine literal `"null"` value is preserved.
     */
    private fun optStringOrNull(obj: JSONObject, key: String): String? =
        if (obj.has(key) && !obj.isNull(key)) obj.optString(key).takeIf { it.isNotEmpty() } else null

    /**
     * Executes [request] and returns the response body as a String —
     * the ONE HTTP-issuing + status-typing choke point every method above
     * routes through. Non-2xx responses throw [JellyfinApiException.AuthRejected]
     * (401) or [JellyfinApiException.OpsFailure] (any other non-2xx);
     * a 2xx response's body is returned unparsed for the caller's own
     * shape-specific parse.
     */
    private fun executeAndReadBody(request: Request): String {
        val response: Response = try {
            client.newCall(request).execute()
        } catch (e: java.io.IOException) {
            // cause = e -- see JellyfinApiException's
            // own "cause threading" KDoc; this is the sole site that must
            // preserve it for TlsRefusalClassifier to ever find a
            // TlsTrustLadder refusal in this lane's cause chain.
            throw JellyfinApiException.OpsFailure(0, e.message, cause = e)
        }
        response.use {
            val bodyString = it.body.string()
            if (it.code == 401) throw JellyfinApiException.AuthRejected(it.code)
            // The raw HTTP response body is NOT folded into the
            // exception. A server error body can echo request material (a URL bearing a
            // token, a submitted field) and OpsFailure concatenates serverMessage into its
            // message, which reaches logcat / crash logs verbatim. The HTTP code is the
            // diagnostic that matters; the body is still read (for the success return) but
            // never carried into the thrown exception.
            if (!it.isSuccessful) throw JellyfinApiException.OpsFailure(it.code, serverMessage = null)
            return bodyString
        }
    }

    private fun String.toBooleanStrictOrNull(): Boolean? = when (this) {
        "true" -> true
        "false" -> false
        else -> runCatching { (JSONTokener(this).nextValue() as? Boolean) }.getOrNull()
    }
}
