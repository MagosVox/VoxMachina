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

import android.util.Log
import com.voxmachinaaudio.player.network.VoxNetworkModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder

/**
 * One page of a `/library/...` MediaContainer response — Plex's own wire
 * shape mixes `Directory` (artist/album, container-yielding) and `Track`
 * (leaf) rows inside the SAME `Metadata` array depending on which level of
 * the ID3-style tree the request targeted; [PlexLibrarySource] knows which
 * shape to expect from its own containerId branch (mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinItemsPage]'s own
 * single-list-plus-type-filter shape, adapted to Plex's two ROW shapes
 * rather than Jellyfin's one).
 */
data class PlexItemsPage(
    val directories: List<PlexDirectoryRef>,
    val tracks: List<PlexTrack>,
    val totalSize: Int?,
    /** The number of rows the response held, before any row without a `ratingKey` was dropped:
     *  the count a paging cursor advances by and a declared [totalSize] is measured against. */
    val rawCount: Int = directories.size + tracks.size,
    /** The `offset` the response echoed, or null when it carried none. */
    val offset: Int? = null,
    /** The response's `MediaContainer` `size` (the rows this response holds), or null when it carried none. */
    val size: Int? = null,
)

/** One page of a `/playlists` response.
 *  A dedicated shape rather than reusing [PlexItemsPage] because a playlist
 *  row is neither a [PlexDirectoryRef] nor a [PlexTrack] — see [PlexPlaylistRef]'s
 *  own KDoc for the field-name divergence (`leafCount`, not `childCount`). */
data class PlexPlaylistsPage(
    val playlists: List<PlexPlaylistRef>,
    val totalSize: Int?,
    /** See [PlexItemsPage.rawCount]. */
    val rawCount: Int = playlists.size,
    /** See [PlexItemsPage.offset]. */
    val offset: Int? = null,
    /** See [PlexItemsPage.size]. */
    val size: Int? = null,
)

/**
 * `GET /identity`'s parsed shape — real Plex API's own UNAUTHENTICATED
 * liveness/identity probe (works with zero `X-Plex-Token`).
 * [machineIdentifier] is the fingerprint this lane
 * persists as [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity.serverFingerprint]
 * (this value CAN change on server restore/reinstall/manual
 * identity reset; a quaked fingerprint fails exact-match corroboration by
 * design).
 */
data class PlexIdentity(val machineIdentifier: String?, val version: String?)

/**
 * Thin HTTP client for a RESOLVED Plex Media Server.
 * Idiom mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient]
 * — a thin class over an injected
 * [OkHttpClient], suspend methods, `MediaContainer`-envelope parsing via the
 * shared [PlexHttpChokePoint], typed [PlexApiException] errors, `opt*`
 * lenient JSON parsing throughout (Plex's own field-presence drift across
 * server versions is at least as wide as Jellyfin's — no field this class
 * reads is treated as load-bearing-required except where noted).
 *
 * **[hostAuthority] — literal-string-prefix discipline, identical obligation
 * to every sibling lane client's own KDoc.** Unlike Subsonic/Jellyfin (a
 * fixed, operator-configured single host), THIS class's [hostAuthority] is
 * the winning candidate URI [PlexAccountApiClient.getResources] resolved —
 * itself already a canonical, scheme+host+port string (Plex `connections[].uri`
 * is already fully-formed) — never decomposed/reassembled here either.
 *
 * **Credential carriage — HEADER ONLY (`X-Plex-Token`), never a URL
 * query parameter.** Every method below takes an already-composed [headers]
 * map (the caller's [PlexCredentialProvider.currentHeaders] — X-Plex-*
 * identity set PLUS `X-Plex-Token`) — mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient]'s own
 * "consult the credential surface, don't own it" posture exactly. Real Plex
 * Media Server ALSO accepts `X-Plex-Token` as a query parameter (and even
 * proxy-logs it there in practice) — this class deliberately never uses that
 * form; the no-credentials-in-URLs law outranks Plex's own convention.
 *
 * **[client] defaults to [VoxNetworkModule.httpClient]**, never a bare
 * argument-less [OkHttpClient] — mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient]'s own
 * discipline (this lane's own dormancy/egress-wall source-grep test is
 * an obligation, mirroring
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinEgressWallSourceGrepTest]).
 *
 * **Byte honesty.** [Advertised.SourceFile]
 * population happens at [PlexLibrarySource]'s own mapping site, sourced from
 * [PlexTrack.media]'s `Part.container`/`bitDepth`/`samplingRate` — SOURCE-FILE
 * catalog truth read from THIS class's browse/search responses, never from
 * [buildStreamUrl]'s own negotiated response. This class's job is only to
 * carry that catalog truth through; the byte-witness at stream open remains
 * the actual guarantee, per every sibling lane's own posture.
 */
class PlexApiClient(
    private val hostAuthority: String,
    private val client: OkHttpClient = VoxNetworkModule.httpClient,
) {

    companion object {
        /** Client-side page-size ceiling — mirrors
         *  [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient.MAX_ITEMS_PAGE_SIZE]'s
         *  own "clamp before the request leaves the client" discipline. */
        const val MAX_PAGE_SIZE: Int = 500

        /** See [MAX_PAGE_SIZE]. The size every request carries; [PlexLibrarySource]'s
         *  sweeps advance by the rows the server returned, not by this size. */
        fun clampPageSize(size: Int): Int = size.coerceIn(1, MAX_PAGE_SIZE)

        /** Plex `type` VALUES (query-param, numeric-string codes)
         *  naming the artist, album and track levels this lane lists —
         *  real Plex music-library vocabulary. Distinct from [ROW_TYPE_TRACK]
         *  (a response-row's own `type` FIELD, a different string
         *  vocabulary — see [fetchPage]'s own KDoc). */
        internal const val TYPE_ARTIST = "8"
        internal const val TYPE_ALBUM = "9"
        internal const val TYPE_TRACK = "10"

        /** The most rating keys one hydrating `/library/metadata/<ids>` request names. */
        internal const val HYDRATE_BATCH_SIZE: Int = 100

        /** A `Metadata[]` response row's own `type` field value naming a
         *  leaf track row — the string vocabulary Plex responses
         *  actually carry per-row, NOT [TYPE_TRACK]'s numeric REQUEST-param
         *  code. Every other row `type` value (`"artist"`, `"album"`, and
         *  any future container-shaped type this lane has not yet
         *  encountered) is treated as directory-shaped by [fetchPage]. */
        internal const val ROW_TYPE_TRACK = "track"

        /** [com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao.recordWitness]'s
         *  own `endpointClass` string for the enroll-time [getIdentity] probe
         *  — mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.ENDPOINT_CLASS_AUTH]'s
         *  naming convention, one per lane's own confirm/negotiate call. */
        const val ENDPOINT_CLASS_IDENTITY: String = "plex-identity"

        /** The `endpointClass` string for the
         *  plex.direct fallback ladder's own outcome row (dossier's
         *  `negotiatedScheme`-idiom precedent, per
         *  [com.voxmachinaaudio.player.data.db.ServerEndpointDossierEntity]'s
         *  own KDoc — no schema participation, an open-vocabulary column
         *  reused for a second lane concern). [PLEX_LADDER_RUNG_PLEX_DIRECT_HTTPS]/
         *  [PLEX_LADDER_RUNG_RAW_IP_HTTP]/[PLEX_LADDER_RUNG_DIRECT] are the three
         *  `negotiatedScheme` values ever written on this row. */
        const val ENDPOINT_CLASS_ADDRESS_LADDER: String = "plex-address-ladder"

        /** The submitted authority was `*.plex.direct` and the direct HTTPS
         *  confirm succeeded — the ladder's first rung, no fallback needed. */
        const val PLEX_LADDER_RUNG_PLEX_DIRECT_HTTPS: String = "PLEX_DIRECT_HTTPS"

        /** The direct rung failed on connectivity and a private-space raw-IP
         *  fallback candidate confirmed instead — the ladder's second rung. */
        const val PLEX_LADDER_RUNG_RAW_IP_HTTP: String = "RAW_IP_HTTP"

        /** The submitted authority was never `*.plex.direct` at all (an
         *  ordinary hostname, LAN mDNS name, or already a raw-IP address) —
         *  the ladder was never engaged; recorded for symmetry so every
         *  enrolled Plex row carries a ladder-outcome witness, not just the
         *  ones that needed the ladder. */
        const val PLEX_LADDER_RUNG_DIRECT: String = "DIRECT"

        private const val TAG = "PlexApiClient"
    }

    /**
     * `GET /identity` — UNAUTHENTICATED by real Plex API convention (works
     * pre-token).
     * [headers] carries only the X-Plex-*
     * IDENTITY set ([PlexIdentityHeaders.build], no `X-Plex-Token`) — mirrors
     * [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient.getSystemInfoPublic]'s
     * own pre-enroll-confirm/liveness-probe shape exactly. Used both as the
     * enroll-time confirm-before-persist probe (this call's own
     * [PlexIdentity.machineIdentifier] becomes the fingerprint) and as
     * [com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator]'s
     * per-server liveness probe — never unenrolls on failure, availability
     * only.
     */
    suspend fun getIdentity(headers: Map<String, String>): PlexIdentity = withContext(Dispatchers.IO) {
        val container = PlexHttpChokePoint.parseMediaContainer(
            PlexHttpChokePoint.executeAndReadBody(client, buildRequest(headers, "/identity")),
        )
        PlexIdentity(
            machineIdentifier = container.optString("machineIdentifier").takeIf { it.isNotEmpty() },
            version = container.optString("version").takeIf { it.isNotEmpty() },
        )
    }

    /** `GET /library/sections` — every library section this server exposes,
     *  filtered by the caller to `type == "artist"` (music libraries) —
     *  this method itself performs no filtering, it surfaces every section
     *  verbatim, mirroring every other lane's own "browse returns what the
     *  server says, filtering is the caller's job" posture. */
    suspend fun getSections(headers: Map<String, String>): List<PlexSection> = withContext(Dispatchers.IO) {
        val container = PlexHttpChokePoint.parseMediaContainer(
            PlexHttpChokePoint.executeAndReadBody(client, buildRequest(headers, "/library/sections")),
        )
        val array = container.optJSONArray("Directory") ?: org.json.JSONArray()
        (0 until array.length()).mapNotNull { i ->
            val obj = array.optJSONObject(i) ?: return@mapNotNull null
            val key = obj.optString("key").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            PlexSection(key = key, title = obj.optString("title"), type = obj.optString("type").takeIf { it.isNotEmpty() })
        }
    }

    /** `GET /library/sections/{sectionKey}/all?type=8` — the artist index
     *  for one music section. [sort] is Plex's own `sort=` value (null omits it). */
    suspend fun getArtists(
        headers: Map<String, String>,
        sectionKey: String,
        start: Int = 0,
        limit: Int = MAX_PAGE_SIZE,
        sort: String? = null,
    ): PlexItemsPage = getSectionItems(headers, sectionKey, TYPE_ARTIST, start, limit, sort = sort)

    /** `GET /library/sections/{sectionKey}/all?type=9` — every album of one music section,
     *  [sort] as for [getArtists]. */
    suspend fun getAlbums(
        headers: Map<String, String>,
        sectionKey: String,
        start: Int = 0,
        limit: Int = MAX_PAGE_SIZE,
        sort: String? = null,
    ): PlexItemsPage = getSectionItems(headers, sectionKey, TYPE_ALBUM, start, limit, sort = sort)

    /** `GET /library/sections/{sectionKey}/all?type=10&includeGuids=1` — every track of one music section. */
    suspend fun getTracks(
        headers: Map<String, String>,
        sectionKey: String,
        start: Int = 0,
        limit: Int = MAX_PAGE_SIZE,
        sort: String? = null,
    ): PlexItemsPage = getSectionItems(headers, sectionKey, TYPE_TRACK, start, limit, sort = sort)

    /**
     * `GET /library/sections/{sectionKey}/all?type=<type>&title=<query>` — the rows of [type]
     * ([TYPE_ARTIST], [TYPE_ALBUM] or [TYPE_TRACK]) in one music section whose title matches
     * [query], paged like the unfiltered listing, with its own `totalSize`. A track search also
     * sends `includeGuids=1`.
     */
    suspend fun searchSection(
        headers: Map<String, String>,
        sectionKey: String,
        type: String,
        query: String,
        start: Int = 0,
        limit: Int = MAX_PAGE_SIZE,
        sort: String? = null,
    ): PlexItemsPage = getSectionItems(headers, sectionKey, type, start, limit, sort = sort, title = query)

    /** The one `/library/sections/{sectionKey}/all` request behind every section listing and section search. */
    private suspend fun getSectionItems(
        headers: Map<String, String>,
        sectionKey: String,
        type: String,
        start: Int,
        limit: Int,
        sort: String? = null,
        title: String? = null,
    ): PlexItemsPage {
        val params = linkedMapOf("type" to type)
        if (sort != null) params["sort"] = sort
        if (title != null) params["title"] = title
        if (type == TYPE_TRACK) params["includeGuids"] = "1"
        return fetchPage(headers, "/library/sections/$sectionKey/all", params, start, limit)
    }

    /**
     * `GET /library/sections/{sectionKey}/folder[?<query>]` — one directory of a music section's file tree,
     * paged like the other listings; [query] is the query of a folder row's `key` exactly as the server gave it
     * (opaque, passed back untouched; null lists the section's top level). python-plexapi reads this call as a
     * list of `Folder` rows (each a `key` and a `title`, its `key` the next call) with the media items found
     * inside a folder beside them, and tells a folder from an item by the key's `/library/metadata` prefix; it
     * re-fetches an item by that key (`Folder.subfolders`, library.py). So here a row is an item when its key
     * starts with `/library/metadata` or its `type` is `track`, else a folder. A folder row has no `ratingKey`,
     * so [PlexDirectoryRef.ratingKey] carries its query, and a folder row whose key carries none is a
     * [PlexApiException.MalformedEnvelope]. An item row may be a stub (a key and a title, no `ratingKey`, no
     * `Media`): its id is the last segment of its key, and the stubs on the page are hydrated in batches of
     * [HYDRATE_BATCH_SIZE] by `GET /library/metadata/<id>,<id>,...` ([hydrateTracks]), all batches merged in
     * server order. A stub that hydrates to another kind of item is dropped like a typed non-track row; a stub
     * the server does not return, or returns as a track with no playable part, stays so the sweep stops on it. An item that has a
     * `type` other than `track` is counted in [PlexItemsPage.rawCount] and dropped. Rows are read from
     * `Directory`, `Metadata` and `Track` alike, since which of them holds a folder or an item is not documented.
     * It is [getFolderStubs] then [hydrateFolderStubs].
     */
    suspend fun getFolder(
        headers: Map<String, String>,
        sectionKey: String,
        query: String?,
        start: Int = 0,
        limit: Int = MAX_PAGE_SIZE,
    ): PlexItemsPage = hydrateFolderStubs(headers, getFolderStubs(headers, sectionKey, query, start, limit))

    /**
     * The `/folder` call of [getFolder] alone: the page as the response gave it, stub rows left as they arrived
     * and no `/library/metadata` call made, so every failure here is the `/folder` response's own.
     */
    suspend fun getFolderStubs(
        headers: Map<String, String>,
        sectionKey: String,
        query: String?,
        start: Int = 0,
        limit: Int = MAX_PAGE_SIZE,
    ): PlexItemsPage = withContext(Dispatchers.IO) {
        val clamped = clampPageSize(limit)
        val path = "/library/sections/$sectionKey/folder" + (query?.let { "?$it" } ?: "")
        val params = linkedMapOf(
            "X-Plex-Container-Start" to start.coerceAtLeast(0).toString(),
            "X-Plex-Container-Size" to clamped.toString(),
        )
        val container = PlexHttpChokePoint.parseMediaContainer(
            PlexHttpChokePoint.executeAndReadBody(client, buildRequest(pagedHeaders(headers, start, clamped), path, params)),
        )
        val rows = listOf("Directory", "Metadata", "Track").flatMap { name ->
            container.optJSONArray(name)?.let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it) } }.orEmpty()
        }
        val directories = mutableListOf<PlexDirectoryRef>()
        val tracks = mutableListOf<PlexTrack>()
        for (obj in rows) {
            val key = obj.optString("key")
            val type = obj.optString("type")
            if (type == ROW_TYPE_TRACK || key.startsWith("/library/metadata")) {
                if (type.isNotEmpty() && type != ROW_TYPE_TRACK) continue
                tracks.add(
                    parseTrack(obj, fallbackRatingKey = itemIdOfKey(key))
                        ?: throw PlexApiException.MalformedEnvelope("track row without an id"),
                )
            } else {
                val folderQuery = key.substringAfter('?', "").takeIf { it.isNotEmpty() }
                    ?: throw PlexApiException.MalformedEnvelope("folder row without a query")
                directories.add(PlexDirectoryRef(ratingKey = folderQuery, title = obj.optString("title"), childCount = null))
            }
        }
        PlexItemsPage(
            directories = directories,
            tracks = tracks,
            totalSize = if (container.has("totalSize")) container.optInt("totalSize") else null,
            rawCount = rows.size,
            offset = echoedOffset(container),
            size = echoedSize(container),
        )
    }

    /**
     * [page] with its stub tracks replaced by their whole rows ([hydrateTracks]). A stub the server returns as
     * another kind of item is dropped, as a typed non-track row is; one it does not return, or returns as a
     * track with no playable part, stays for the caller to stop on.
     */
    suspend fun hydrateFolderStubs(headers: Map<String, String>, page: PlexItemsPage): PlexItemsPage = withContext(Dispatchers.IO) {
        val stubIds = page.tracks.filter { it.media?.part?.key == null }.map { it.ratingKey }.distinct()
        if (stubIds.isEmpty()) return@withContext page
        val whole = hydrateTracks(headers, stubIds)
        page.copy(
            tracks = page.tracks.mapNotNull { if (it.media?.part?.key == null) (if (it.ratingKey in whole) whole[it.ratingKey] else it) else it },
        )
    }

    /**
     * The whole rows for [ids], by `ratingKey`: one `GET /library/metadata/<id>,<id>,...` per batch of
     * [HYDRATE_BATCH_SIZE] ids (python-plexapi builds the same comma list for a list of rating keys,
     * `PlexObject.fetchItems`, base.py), each asking for the batch's own size from the start so the server does
     * not cut it to a default page. A row of another type than `track` maps to null. Rows come back in
     * whatever order the server gives; the caller matches them by `ratingKey`, and an id missing from the map
     * was not returned.
     */
    private suspend fun hydrateTracks(headers: Map<String, String>, ids: List<String>): Map<String, PlexTrack?> {
        val whole = HashMap<String, PlexTrack?>()
        for (batch in ids.chunked(HYDRATE_BATCH_SIZE)) {
            val params = mapOf(
                "includeGuids" to "1",
                "X-Plex-Container-Start" to "0",
                "X-Plex-Container-Size" to batch.size.toString(),
            )
            val container = PlexHttpChokePoint.parseMediaContainer(
                PlexHttpChokePoint.executeAndReadBody(
                    client,
                    buildRequest(pagedHeaders(headers, 0, batch.size), "/library/metadata/${batch.joinToString(",")}", params),
                ),
            )
            val array = container.optJSONArray("Metadata") ?: continue
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("ratingKey").takeIf { it.isNotEmpty() } ?: continue
                val type = obj.optString("type")
                whole[id] = if (type.isEmpty() || type == ROW_TYPE_TRACK) parseTrack(obj) else null
            }
        }
        return whole
    }

    /** The item id in an item row's [key] (its last path segment), or null when there is none. */
    private fun itemIdOfKey(key: String): String? =
        key.substringBefore('?').trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() && it != "children" }

    /**
     * `GET /library/metadata/{ratingKey}/children` — Plex's OWN generic
     * parent→children traversal (real Plex API convention — the SAME
     * endpoint shape returns an artist's albums OR an album's tracks,
     * depending purely on what [ratingKey] identifies; this client makes no
     * type assumption of its own). [PlexLibrarySource] is the caller that
     * knows, from its own containerId branch, which row shape ([PlexItemsPage.directories]
     * vs [PlexItemsPage.tracks]) to expect back.
     *
     * **`includeGuids=1` (witness stamping) —
     * scope UNCONFIRMED against a live server.**
     * Requested unconditionally on every call, on the assumption it mirrors
     * Jellyfin's `Fields=` opt-in discipline (`Guid[]` absent from the
     * response entirely without it). Community documentation
     * scopes `includeGuids` to `/library/sections/{id}/all`
     * specifically, NOT `/library/metadata/{id}/children` — whether this
     * endpoint honors, ignores, or errors on the param when [ratingKey]
     * identifies an album (yielding tracks) is therefore UNVERIFIED. The
     * parse itself is already null-tolerant either way ([PlexTrack.mbidGuid]
     * stays `null` if `Guid[]` never arrives — a SERVER_METADATA/LOCATOR_ONLY
     * tier stamp rather than a crash), so no code change accompanies this
     * note. **Live-server confirmation of `includeGuids`'s actual scope on
     * this endpoint is outstanding.**
     */
    suspend fun getChildren(
        headers: Map<String, String>,
        ratingKey: String,
        start: Int = 0,
        limit: Int = MAX_PAGE_SIZE,
    ): PlexItemsPage = fetchPage(
        headers,
        "/library/metadata/$ratingKey/children",
        mapOf("includeGuids" to "1"),
        start,
        limit,
    )

    /**
     * `GET /playlists?playlistType=audio` — the server-wide audio-playlist
     * index. A
     * SEPARATE parse path from [fetchPage] (`Metadata[]` PARSED AS
     * [PlexPlaylistRef], never [PlexDirectoryRef] — see that type's own KDoc
     * for why: a playlist row's song count rides `leafCount`, a field
     * [PlexDirectoryRef] does not carry). Same `X-Plex-Container-Start`/
     * `X-Plex-Container-Size` paging convention as [fetchPage].
     *
     * **`includeGuids` scope UNCONFIRMED here either (mirrors [getChildren]'s
     * own caveat) — this method does not send it at all.** Unlike
     * [getChildren], a playlist-index row carries no track-level
     * MBID-anchoring `Guid[]` to request in the first place (a playlist is a
     * container, not a recording) — `includeGuids` is genuinely inapplicable
     * here, not merely omitted.
     */
    suspend fun getPlaylists(
        headers: Map<String, String>,
        start: Int = 0,
        limit: Int = MAX_PAGE_SIZE,
    ): PlexPlaylistsPage = withContext(Dispatchers.IO) {
        val clamped = clampPageSize(limit)
        val params = mapOf(
            "playlistType" to "audio",
            "X-Plex-Container-Start" to start.coerceAtLeast(0).toString(),
            "X-Plex-Container-Size" to clamped.toString(),
        )
        val container = PlexHttpChokePoint.parseMediaContainer(
            PlexHttpChokePoint.executeAndReadBody(client, buildRequest(pagedHeaders(headers, start, clamped), "/playlists", params)),
        )
        val totalSize = if (container.has("totalSize")) container.optInt("totalSize") else null
        val metadataArray = container.optJSONArray("Metadata") ?: org.json.JSONArray()
        val playlists = (0 until metadataArray.length()).mapNotNull { i ->
            metadataArray.optJSONObject(i)?.let(::parsePlaylistRef)
        }
        PlexPlaylistsPage(
            playlists = playlists,
            totalSize = totalSize,
            rawCount = metadataArray.length(),
            offset = echoedOffset(container),
            size = echoedSize(container),
        )
    }

    /**
     * `GET /playlists/{ratingKey}/items` — one playlist's own track listing,
     * in SERVER ENTRY ORDER.
     * Same `Metadata`-array response shape [fetchPage] already
     * parses for [getChildren]/[getArtists] — this method routes each row
     * through [parseTrack] (the SAME mapper every other track-yielding branch
     * uses), and carries each row's `playlistItemID` as [PlexTrack.playlistItemId] — the
     * playlist-membership row's own id, which keys a playlist's rows (a playlist may hold one
     * track twice, never one membership twice) and is never a track identity.
     *
     * **`includeGuids=1`** — same rationale as [getChildren];
     * this endpoint yields ordinary track rows, so the same MBID-anchoring
     * `Guid[]` opt-in applies.
     */
    suspend fun getPlaylistItems(
        headers: Map<String, String>,
        ratingKey: String,
        start: Int = 0,
        limit: Int = MAX_PAGE_SIZE,
    ): PlexItemsPage = withContext(Dispatchers.IO) {
        val clamped = clampPageSize(limit)
        val params = mapOf(
            "includeGuids" to "1",
            "X-Plex-Container-Start" to start.coerceAtLeast(0).toString(),
            "X-Plex-Container-Size" to clamped.toString(),
        )
        val container = PlexHttpChokePoint.parseMediaContainer(
            PlexHttpChokePoint.executeAndReadBody(client, buildRequest(pagedHeaders(headers, start, clamped), "/playlists/$ratingKey/items", params)),
        )
        val totalSize = if (container.has("totalSize")) container.optInt("totalSize") else null
        val metadataArray = container.optJSONArray("Metadata") ?: org.json.JSONArray()
        val tracks = (0 until metadataArray.length()).mapNotNull { i ->
            metadataArray.optJSONObject(i)?.let { obj ->
                parseTrack(obj)?.copy(playlistItemId = obj.optString("playlistItemID").takeIf { it.isNotEmpty() })
            }
        }
        PlexItemsPage(
            directories = emptyList(),
            tracks = tracks,
            totalSize = totalSize,
            rawCount = metadataArray.length(),
            offset = echoedOffset(container),
            size = echoedSize(container),
        )
    }

    private fun parsePlaylistRef(obj: JSONObject): PlexPlaylistRef? {
        val ratingKey = obj.optString("ratingKey").takeIf { it.isNotEmpty() } ?: return null
        return PlexPlaylistRef(
            ratingKey = ratingKey,
            title = obj.optString("title"),
            leafCount = if (obj.has("leafCount")) obj.optInt("leafCount") else null,
            addedAt = parsePlexAddedAt(obj),
        )
    }

    /**
     * Shared page-fetch core for [getSectionItems]/[getChildren] — same
     * `X-Plex-Container-Start`/`X-Plex-Container-Size` paging convention
     * (real Plex API) for both. A response's `Metadata` row count is its [PlexItemsPage.rawCount]
     * and its `offset`, when it carries one, its [PlexItemsPage.offset].
     *
     * **`Metadata` as PRIMARY, `Directory`/`Track` as legacy fallback.**
     * Modern PMS (v1.3+ "prettified" JSON,
     * returns a UNIFORM `Metadata[]` array for
     * `/library/sections/{id}/all` and `/library/metadata/{id}/children`
     * alike — reading only the legacy
     * `Directory`/`Track` keys, which a modern server never populates,
     * silently yielding an EMPTY page against any live PMS. Each `Metadata`
     * element carries its OWN `type` field (`"artist"`/`"album"`/`"track"`)
     * regardless of which endpoint produced it — [ROW_TYPE_TRACK] routes an
     * element to [PlexItemsPage.tracks]; every other type (an artist or
     * album row, both container-shaped) routes to [PlexItemsPage.directories].
     * The legacy `Directory`/`Track` KEY split (rather than a per-row `type`
     * field) is preserved as a fallback ONLY when `Metadata` is entirely
     * absent from the response — an old-PMS tolerance, not a shape
     * that has been device-witnessed, named so a future reader does not mistake
     * silence for confirmation.
     */
    private suspend fun fetchPage(
        headers: Map<String, String>,
        path: String,
        extraParams: Map<String, String>,
        start: Int,
        limit: Int,
    ): PlexItemsPage = withContext(Dispatchers.IO) {
        val clamped = clampPageSize(limit)
        val params = extraParams + mapOf(
            "X-Plex-Container-Start" to start.coerceAtLeast(0).toString(),
            "X-Plex-Container-Size" to clamped.toString(),
        )
        val container = PlexHttpChokePoint.parseMediaContainer(
            PlexHttpChokePoint.executeAndReadBody(client, buildRequest(pagedHeaders(headers, start, clamped), path, params)),
        )
        val totalSize = if (container.has("totalSize")) container.optInt("totalSize") else null

        val metadataArray = container.optJSONArray("Metadata")
        val rawCount: Int
        val (directories, tracks) = if (metadataArray != null) {
            rawCount = metadataArray.length()
            Log.d(TAG, "fetchPage: Metadata shape matched ($path)")
            val dirs = mutableListOf<PlexDirectoryRef>()
            val trks = mutableListOf<PlexTrack>()
            for (i in 0 until metadataArray.length()) {
                val obj = metadataArray.optJSONObject(i) ?: continue
                if (obj.optString("type") == ROW_TYPE_TRACK) {
                    parseTrack(obj)?.let { trks.add(it) }
                } else {
                    parseDirectory(obj)?.let { dirs.add(it) }
                }
            }
            dirs to trks
        } else {
            Log.d(TAG, "fetchPage: legacy Directory/Track shape matched ($path)")
            val dirArray = container.optJSONArray("Directory") ?: org.json.JSONArray()
            val trackArray = container.optJSONArray("Track") ?: org.json.JSONArray()
            rawCount = dirArray.length() + trackArray.length()
            val dirs = (0 until dirArray.length()).mapNotNull { i -> dirArray.optJSONObject(i)?.let(::parseDirectory) }
            val trks = (0 until trackArray.length()).mapNotNull { i -> trackArray.optJSONObject(i)?.let(::parseTrack) }
            dirs to trks
        }
        PlexItemsPage(
            directories = directories,
            tracks = tracks,
            totalSize = totalSize,
            rawCount = rawCount,
            offset = echoedOffset(container),
            size = echoedSize(container),
        )
    }

    /** The `size` a response carried, or null when it carries none. */
    private fun echoedSize(container: JSONObject): Int? = if (container.has("size")) container.optInt("size") else null

    /** The `offset` a response echoed, or null when it carries none. */
    private fun echoedOffset(container: JSONObject): Int? = if (container.has("offset")) container.optInt("offset") else null

    private fun parseDirectory(obj: JSONObject): PlexDirectoryRef? {
        val ratingKey = obj.optString("ratingKey").takeIf { it.isNotEmpty() } ?: return null
        return PlexDirectoryRef(
            ratingKey = ratingKey,
            title = obj.optString("title"),
            childCount = if (obj.has("childCount")) obj.optInt("childCount") else null,
            // Album-container
            // enrichment: for an ALBUM Directory row,
            // Plex's own hierarchy makes the row's PARENT the artist, so
            // `parentTitle` (not `grandparentTitle`, which is track-level)
            // carries the album-credited artist name. For a top-level
            // artist row (no parent of its own), `parentTitle` is genuinely
            // absent -- honest null, never fabricated. Verified against the
            // sibling PlexTrack.parseTrack shape (track parentTitle=album,
            // grandparentTitle=artist; one hierarchy level up for an album
            // row shifts parentTitle to artist).
            albumArtist = obj.optString("parentTitle").takeIf { it.isNotEmpty() },
            addedAt = parsePlexAddedAt(obj),
        )
    }

    private fun parseTrack(obj: JSONObject, fallbackRatingKey: String? = null): PlexTrack? {
        val ratingKey = obj.optString("ratingKey").takeIf { it.isNotEmpty() } ?: fallbackRatingKey ?: return null
        val mediaArray = obj.optJSONArray("Media")
        val media = mediaArray?.optJSONObject(0)?.let(::parseMedia)
        // Witness stamping: Guid[]
        // (array shape, requires includeGuids=1) is the MBID-anchoring
        // carrier -- an entry shaped "mbid://<recording-id>". The scalar
        // top-level "guid" field (plex://... / local://...) is a DIFFERENT,
        // locator-only field -- never conflated with the array.
        val guidArray = obj.optJSONArray("Guid")
        val mbidGuid = if (guidArray != null) {
            (0 until guidArray.length())
                .mapNotNull { i -> guidArray.optJSONObject(i)?.optString("id") }
                .firstOrNull { it.startsWith("mbid://") }
                ?.removePrefix("mbid://")
        } else {
            null
        }
        val locatorGuid = obj.optString("guid").takeIf { it.isNotEmpty() }
        // Truthful re-split:
        // a grandparentTitle-first
        // artist read collapses a compilation track's TRUE performer into
        // its ALBUM artist. originalTitle is Plex's own track-performer
        // OVERRIDE, populated only where it differs from the album artist —
        // so artist = originalTitle ?: grandparentTitle changes ONLY
        // compilation tracks (wrong -> right); a normal single-artist track
        // (originalTitle absent) still reads grandparentTitle, byte-identical
        // to a grandparentTitle-only read. grandparentTitle itself is threaded
        // separately as albumArtist, distinct from this re-split artist.
        val grandparentTitle = obj.optString("grandparentTitle").takeIf { it.isNotEmpty() }
        val originalTitle = obj.optString("originalTitle").takeIf { it.isNotEmpty() }
        return PlexTrack(
            ratingKey = ratingKey,
            title = obj.optString("title"),
            artist = originalTitle ?: grandparentTitle,
            album = obj.optString("parentTitle").takeIf { it.isNotEmpty() },
            parentRatingKey = obj.optString("parentRatingKey").takeIf { it.isNotEmpty() },
            index = if (obj.has("index")) obj.optInt("index") else null,
            parentIndex = if (obj.has("parentIndex")) obj.optInt("parentIndex") else null,
            durationMs = if (obj.has("duration")) obj.optLong("duration") else null,
            hasThumb = obj.optString("thumb").isNotEmpty(),
            media = media,
            mbidGuid = mbidGuid,
            locatorGuid = locatorGuid,
            albumArtist = grandparentTitle,
            addedAt = parsePlexAddedAt(obj),
        )
    }

    /**
     * Shared `addedAt` reader for [parseTrack]/[parseDirectory].
     *  `obj.optLong("addedAt")`
     * silently answers `0` when `addedAt` is PRESENT but non-numeric (a
     * malformed/unexpected wire shape) — indistinguishable from a genuine
     * epoch-zero timestamp and, downstream, a fabricated 1970 date. This
     * reads the raw value via [JSONObject.opt] instead and coerces ONLY a
     * genuine [Number] or a parseable numeric [String]; anything else
     * (absent, `JSONObject.NULL`, a non-numeric string, or any other JSON
     * shape) answers `null` — never a fabricated `0`.
     */
    private fun parsePlexAddedAt(obj: JSONObject): Long? = when (val raw = obj.opt("addedAt")) {
        is Number -> raw.toLong()
        is String -> raw.toLongOrNull()
        else -> null
    }

    private fun parseMedia(obj: JSONObject): PlexMedia {
        val partsArray = obj.optJSONArray("Part")
        val part = partsArray?.optJSONObject(0)?.let(::parsePart)
        return PlexMedia(
            bitDepth = if (obj.has("bitDepth")) obj.optInt("bitDepth") else null,
            samplingRate = if (obj.has("samplingRate")) obj.optInt("samplingRate") else null,
            part = part,
        )
    }

    private fun parsePart(obj: JSONObject): PlexPart = PlexPart(
        id = obj.optString("id").takeIf { it.isNotEmpty() },
        key = obj.optString("key").takeIf { it.isNotEmpty() },
        container = obj.optString("container").takeIf { it.isNotEmpty() },
        file = obj.optString("file").takeIf { it.isNotEmpty() },
    )

    /**
     * `GET :/timeline` — Plex's own playback-state report, the ONLY
     * playback-state mechanism this protocol has (there is no separate
     * "scrobble" endpoint family the way Subsonic/Jellyfin each have — see
     * [PlexTimelineReporter]/[com.voxmachinaaudio.player.audio.scrobble.plex.PlexScrobbleTarget]'s
     * own class KDocs for the shared-wire-call note this implies).
     * [state] is one of Plex's own three literal values: `"playing"`,
     * `"paused"`, `"stopped"`.
     *
     * `key` carries the
     * METADATA key `/library/metadata/{ratingKey}`, derived from [ratingKey]
     * itself — the contract real Plex clients (and `:/timeline`'s own server
     * implementation) actually read, per python-plexapi's own
     * `Playable.updateTimeline`. A caller-
     * supplied `partKey` (a `Part`-path byte locator, e.g.
     * `/library/parts/123/456/file.flac`) in this field would be a
     * different Plex object's own key, never what `:/timeline`'s `key`
     * param means. [PlexPart.key] is still: the
     * argument to [buildStreamUrl], never to this call.
     */
    suspend fun reportTimeline(
        headers: Map<String, String>,
        ratingKey: String,
        state: String,
        timeMs: Long,
        durationMs: Long,
    ): Unit = withContext(Dispatchers.IO) {
        val params = mapOf(
            "ratingKey" to ratingKey,
            "key" to "/library/metadata/$ratingKey",
            "state" to state,
            "time" to timeMs.toString(),
            "duration" to durationMs.toString(),
            "identifier" to "com.plexapp.plugins.library",
        )
        PlexHttpChokePoint.executeAndReadBody(client, buildRequest(headers, "/:/timeline", params))
    }

    /** Credential-free base URL for [partKey]'s bytes ([PlexPart.key],
     *  already a server-relative path per real Plex API, e.g.
     *  `/library/parts/123/456/file.flac`). `X-Plex-Token` rides the header
     *  at stream open (this lane is header-only,
     *  like Jellyfin), never this URL. */
    fun buildStreamUrl(partKey: String): String = "$hostAuthority$partKey"

    /** Credential-free base URL for a thumbnail path (Plex `thumb` field,
     *  already server-relative, e.g. `/library/metadata/123/thumb/456`). */
    fun buildArtUrl(thumbPath: String): String = "$hostAuthority$thumbPath"

    /** [headers] with the container start and size also sent as request headers, where Plex documents them (the query parameters carry them too). */
    private fun pagedHeaders(headers: Map<String, String>, start: Int, size: Int): Map<String, String> =
        headers + mapOf(
            "X-Plex-Container-Start" to start.coerceAtLeast(0).toString(),
            "X-Plex-Container-Size" to size.toString(),
        )

    private fun buildRequest(headers: Map<String, String>, path: String, params: Map<String, String> = emptyMap()): Request =
        Request.Builder()
            .url(endpoint(path, params))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .header("Accept", "application/json")
            .get()
            .build()

    /** Literal-string-prefixes [hostAuthority] — sole construction site,
     *  mirroring every sibling client's own KDoc obligation. */
    private fun endpoint(path: String, params: Map<String, String>): String {
        if (params.isEmpty()) return "$hostAuthority$path"
        val query = params.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        // A path that already carries a query (a folder's own, passed through as received) takes more with `&`.
        return "$hostAuthority$path${if ('?' in path) '&' else '?'}$query"
    }
}
