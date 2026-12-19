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

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A mock Jellyfin server whose music library is held in memory and answered by path and query,
 * the way the real `/Items`, `/Artists`, `/Artists/AlbumArtists` and `/Playlists/{id}/Items`
 * endpoints answer: `IncludeItemTypes`, `AlbumArtistIds`, `ArtistIds`, `ParentId`, `searchTerm`,
 * `StartIndex` and `Limit` are honoured (and `StartIndex` is echoed in the envelope); `SortBy` is not (rows come in library order), and the
 * `Fields` list is ignored (every field is always sent). A `searchTerm` answer follows
 * [searchVersion]. Tests set the fields below before the first request; the dispatcher reads
 * them live.
 *
 * Songs are held as a count and a function of position so a 100,000-song library costs nothing
 * until a page is asked for.
 */
internal class JellyfinLibraryServer : Dispatcher() {

    data class Artist(val id: String, val name: String, val isAlbumArtist: Boolean = true)

    data class Album(
        val id: String,
        val name: String,
        val albumArtistIds: List<String>,
        val artistIds: List<String> = albumArtistIds,
        val albumArtist: String? = null,
    )

    data class Song(
        val id: String,
        val title: String,
        val albumId: String = "al-x",
        val album: String = "Litanies",
        val artistIds: List<String> = emptyList(),
        val albumArtistIds: List<String> = emptyList(),
        val artist: String = "Mechanicum",
        val disc: Int? = null,
        val track: Int? = null,
        val path: String? = null,
        /** The album artist the row carries; null sends none. */
        val albumArtist: String? = artist,
        val container: String = "flac",
        val bitDepth: Int? = 16,
        val sampleRate: Int? = 44100,
        val mbid: String? = null,
        /** An ISO-8601 `DateCreated`, or null for none. */
        val dateCreated: String? = null,
        /** A primary image tag, or null for a row with no image. */
        val imageTag: String? = null,
        val mediaSourceId: String? = null,
    )

    /** One `/UserViews` row: a library with the `CollectionType` it declares (null sends none). */
    data class View(val id: String, val name: String, val collectionType: String?)

    /** An entry of a folder: a sub-folder (any container type) or a song. */
    sealed interface Node {
        val id: String
    }

    data class Dir(override val id: String, val name: String, val type: String = "Folder") : Node

    data class Leaf(val song: Song) : Node {
        override val id: String get() = song.id
    }

    /** How a `searchTerm` answer on `/Items` is shaped, by the server release that gives it. */
    enum class SearchVersion {
        /** An uncapped filter: the total is the true match count, and every offset is served. */
        V10_11,

        /**
         * A relevance slice: at most 3 x `Limit` matches are held, the total is the size of that
         * slice (`min(matches, 3 x Limit)`) before `StartIndex` and `Limit` are applied, and an
         * offset past the slice answers no rows and the same capped total.
         */
        V12,
    }

    val server = MockWebServer()

    @Volatile var artists: List<Artist> = emptyList()
    @Volatile var albums: List<Album> = emptyList()
    @Volatile var songTotal: Int = 0
    @Volatile var songAt: (Int) -> Song = { Song("s$it", "Song %06d".format(it)) }
    /** Playlist id to name; a playlist's songs are [playlistSongs] by id. */
    @Volatile var playlists: List<Pair<String, String>> = emptyList()
    @Volatile var playlistSongs: Map<String, List<Song>> = emptyMap()

    /** The libraries `/UserViews` lists, in order. */
    @Volatile var views: List<View> = emptyList()

    /** Libraries the user hid from My Media: `/UserViews` lists them only when the request carries `includeHidden=true`. */
    @Volatile var hiddenViews: List<View> = emptyList()

    /**
     * The folder tree: a folder or library id to its entries, in the order the server sends them.
     * A `ParentId` found here is answered from the tree (the requested `IncludeItemTypes` list
     * filters the entries, `Recursive=true` walks the whole subtree, anything else lists children).
     */
    @Volatile var tree: Map<String, List<Node>> = emptyMap()

    /** True: a tree listing sends its entries whatever `IncludeItemTypes` names, as a server that does not recognise a type does. */
    @Volatile var ignoresIncludeItemTypes: Boolean = false

    fun setSongs(songs: List<Song>) {
        songTotal = songs.size
        songAt = { songs[it] }
    }

    /** The most rows one answer holds, whatever the request asks. */
    @Volatile var maxPerAnswer: Int = Int.MAX_VALUE

    /**
     * The largest `Limit` the server honours: a larger ask is served as if it were this. A 12.x
     * search slice is cut at three times the honoured limit, so a clamped server also cuts sooner.
     */
    @Volatile var maxHonoredLimit: Int = Int.MAX_VALUE

    /** The `TotalRecordCount` an answer carries, given its request and the total the server would report; the library growing between requests. */
    @Volatile var reportedTotal: ((request: RecordedRequest, total: Int) -> Int)? = null

    /** False: the answers omit the `StartIndex` echo a real server puts in the envelope. */
    @Volatile var echoesStartIndex: Boolean = true

    /** The shape of a `searchTerm` answer on `/Items`. */
    @Volatile var searchVersion: SearchVersion = SearchVersion.V10_11

    /** False: the answers carry no `TotalRecordCount`. */
    @Volatile var declaresTotal: Boolean = true

    /** False: the server ignores `StartIndex` and always answers from the first row. */
    @Volatile var honorsStartIndex: Boolean = true

    /** The offset a page is really served from, given the request's `StartIndex` and its item type; the library moving between pages. */
    @Volatile var servedFrom: ((type: String, startIndex: Int) -> Int)? = null

    /** A request this holds, once recorded, until [release] is called (or 30 seconds pass). */
    @Volatile var holdWhen: ((RecordedRequest) -> Boolean)? = null
    @Volatile private var gate = CountDownLatch(1)
    @Volatile var holding = 0
        private set

    /** Lets every held request, and every later one, through. */
    fun release() = gate.countDown()

    /** The request this answers with HTTP 500. */
    @Volatile var failWhen: ((RecordedRequest) -> Boolean)? = null

    /** The request this answers with 200 and a body that is not JSON. */
    @Volatile var garbageWhen: ((RecordedRequest) -> Boolean)? = null

    val requests = CopyOnWriteArrayList<RecordedRequest>()

    /** The number of rows each answered request was given, in the order answered. */
    val answered = CopyOnWriteArrayList<Pair<RecordedRequest, Int>>()

    fun start(): String {
        server.dispatcher = this
        server.start()
        return server.url("/").toString().removeSuffix("/")
    }

    fun stop() = server.shutdown()

    // ---- recorded requests, by what they asked for ----------------------------------------

    fun RecordedRequest.param(name: String): String? = requestUrl!!.queryParameter(name)
    fun RecordedRequest.startIndex(): Int = param("StartIndex")?.toIntOrNull() ?: 0
    fun RecordedRequest.limit(): Int = param("Limit")?.toIntOrNull() ?: Int.MAX_VALUE
    private fun RecordedRequest.honoredLimit(): Int = minOf(limit(), maxHonoredLimit)
    private fun RecordedRequest.pathOnly(): String = requestUrl!!.encodedPath

    fun itemsRequests(type: String): List<RecordedRequest> =
        requests.filter { it.pathOnly() == "/Items" && it.param("IncludeItemTypes") == type }

    /** Every request that carries a `searchTerm` together with `Ids`, which 12.x answers wrongly. */
    fun searchesWithIds(): List<RecordedRequest> =
        requests.filter { it.param("searchTerm") != null && it.param("Ids") != null }

    fun artistRequests(): List<RecordedRequest> = requests.filter { it.pathOnly() == "/Artists" }
    fun albumArtistRequests(): List<RecordedRequest> = requests.filter { it.pathOnly() == "/Artists/AlbumArtists" }

    /** The `StartIndex` of each request in [list], in the order asked. */
    fun starts(list: List<RecordedRequest>): List<Int> = list.map { it.startIndex() }

    // ---- the dispatcher ------------------------------------------------------------------

    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        if (holdWhen?.invoke(request) == true) {
            holding++
            gate.await(30, TimeUnit.SECONDS)
        }
        if (failWhen?.invoke(request) == true) return MockResponse().setResponseCode(500)
        if (garbageWhen?.invoke(request) == true) return MockResponse().setBody("{\"MediaContainer\": [not json")
        val path = request.pathOnly()
        return when {
            path == "/UserViews" -> userViews(request)
            path == "/Items" -> items(request)
            path == "/Artists/AlbumArtists" -> artistRows(request, albumArtistsOnly = true)
            path == "/Artists" -> artistRows(request, albumArtistsOnly = false)
            path.startsWith("/Playlists/") && path.endsWith("/Items") -> playlistItems(request, path.removePrefix("/Playlists/").removeSuffix("/Items"))
            else -> MockResponse().setResponseCode(404)
        }
    }

    private fun items(request: RecordedRequest): MockResponse {
        val type = request.param("IncludeItemTypes")
        val term = request.param("searchTerm")
        val albumArtistId = request.param("AlbumArtistIds")
        val artistId = request.param("ArtistIds")
        val parent = request.param("ParentId")
        if (parent != null && tree.containsKey(parent)) return treeItems(request, parent)
        val filtered = albumArtistId != null || artistId != null || parent != null || term != null
        return when (type) {
            "Audio" -> {
                if (!filtered) {
                    page(request, type, songTotal, { songJson(songAt(it)) })
                } else {
                    val rows = (0 until songTotal).asSequence().map(songAt).filter { s ->
                        (albumArtistId == null || albumArtistId in s.albumArtistIds) &&
                            (artistId == null || artistId in s.artistIds) &&
                            (parent == null || parent == s.albumId) &&
                            (term == null || s.title.contains(term, ignoreCase = true))
                    }.toList()
                    windowed(request, type, rows.size, term != null) { songJson(rows[it]) }
                }
            }
            "MusicAlbum" -> {
                val rows = albums.filter { a ->
                    (albumArtistId == null || albumArtistId in a.albumArtistIds) &&
                        (artistId == null || artistId in a.artistIds) &&
                        (term == null || a.name.contains(term, ignoreCase = true))
                }
                windowed(request, type, rows.size, term != null) { albumJson(rows[it]) }
            }
            "MusicArtist" -> {
                val rows = artists.filter { term == null || it.name.contains(term, ignoreCase = true) }
                windowed(request, type, rows.size, term != null) { artistJson(rows[it]) }
            }
            "Playlist" -> page(request, type, playlists.size, { playlistJson(playlists[it]) })
            else -> MockResponse().setResponseCode(400)
        }
    }

    private fun userViews(request: RecordedRequest): MockResponse {
        val shown = if (request.param("includeHidden") == "true") views + hiddenViews else views
        return page(request, "View", shown.size, { viewJson(shown[it]) })
    }

    /** The entries under [parent] that the request's `IncludeItemTypes` names; the whole subtree, pre-order, when `Recursive=true`. */
    private fun treeItems(request: RecordedRequest, parent: String): MockResponse {
        val types = request.param("IncludeItemTypes")?.split(",")?.toSet()
        fun Node.typeName() = if (this is Leaf) "Audio" else (this as Dir).type
        fun walk(id: String): List<Node> = tree[id].orEmpty().flatMap { listOf(it) + walk(it.id) }
        val pool = if (request.param("Recursive") == "true") walk(parent) else tree[parent].orEmpty()
        val rows = pool.filter { types == null || ignoresIncludeItemTypes || it.typeName() in types }
        return page(request, "Tree", rows.size, { nodeJson(rows[it]) })
    }

    private fun artistRows(request: RecordedRequest, albumArtistsOnly: Boolean): MockResponse {
        val term = request.param("searchTerm")
        val rows = artists.filter { (!albumArtistsOnly || it.isAlbumArtist) && (term == null || it.name.contains(term, ignoreCase = true)) }
        return page(request, "MusicArtist", rows.size, { artistJson(rows[it]) })
    }

    /** A playlist's entries as the real server sends them: `PlaylistItemId` is the item's own `Id`, so a song held twice carries the same one twice. */
    private fun playlistItems(request: RecordedRequest, playlistId: String): MockResponse {
        val rows = playlistSongs[playlistId].orEmpty()
        return page(request, "Audio", rows.size, { songJson(rows[it]).dropLast(1) + ""","PlaylistItemId":"${rows[it].id}"}""" })
    }

    /** A search answer under [searchVersion]: on 12.x a relevance slice of at most 3 x the asked limit, reported as the total. */
    private fun windowed(request: RecordedRequest, type: String, matches: Int, isSearch: Boolean, json: (Int) -> String): MockResponse {
        val visible = if (isSearch && searchVersion == SearchVersion.V12) {
            minOf(matches.toLong(), 3L * request.honoredLimit()).toInt()
        } else {
            matches
        }
        return page(request, type, visible, json)
    }

    private fun page(request: RecordedRequest, type: String, total: Int, json: (Int) -> String): MockResponse {
        // answered is filled below, once the window is known
        val requested = if (honorsStartIndex) request.startIndex() else 0
        val from = (servedFrom?.invoke(type, requested) ?: requested).coerceIn(0, total)
        val to = minOf(total.toLong(), from.toLong() + minOf(request.honoredLimit(), maxPerAnswer)).toInt()
        val reported = reportedTotal?.invoke(request, total) ?: total
        answered += request to (to - from)
        val rows = (from until to).joinToString(",") { json(it) }
        val totalField = if (declaresTotal) ""","TotalRecordCount":$reported""" else ""
        // a server that ignores the offset says so by echoing the offset it used
        val echoField = if (echoesStartIndex) ""","StartIndex":$requested""" else ""
        return MockResponse().setBody("""{"Items":[$rows]$totalField$echoField}""")
    }

    // ---- row shapes -----------------------------------------------------------------------

    fun viewJson(v: View): String {
        val type = v.collectionType?.let { ""","CollectionType":"$it"""" } ?: ""
        return """{"Id":"${v.id}","Name":"${v.name}","Type":"CollectionFolder","IsFolder":true$type}"""
    }

    fun nodeJson(n: Node): String = when (n) {
        is Dir -> """{"Id":"${n.id}","Name":"${n.name}","Type":"${n.type}","IsFolder":true}"""
        is Leaf -> songJson(n.song).dropLast(1) + ""","IsFolder":false}"""
    }

    fun artistJson(a: Artist) = """{"Id":"${a.id}","Name":"${a.name}","Type":"MusicArtist"}"""

    fun albumJson(a: Album) =
        """{"Id":"${a.id}","Name":"${a.name}","Type":"MusicAlbum","AlbumArtist":"${a.albumArtist ?: ""}","ChildCount":3}"""

    fun playlistJson(p: Pair<String, String>) = """{"Id":"${p.first}","Name":"${p.second}","Type":"Playlist","ChildCount":2}"""

    fun songJson(s: Song): String {
        val disc = s.disc?.let { ""","ParentIndexNumber":$it""" } ?: ""
        val track = s.track?.let { ""","IndexNumber":$it""" } ?: ""
        val path = s.path?.let { ""","Path":"${it.replace("\\", "\\\\")}"""" } ?: ""
        val albumArtist = s.albumArtist?.let { ""","AlbumArtist":"$it"""" } ?: ""
        val bitDepth = s.bitDepth?.let { ""","BitDepth":$it""" } ?: ""
        val sampleRate = s.sampleRate?.let { ""","SampleRate":$it""" } ?: ""
        val mbid = s.mbid?.let { ""","ProviderIds":{"MusicBrainzTrack":"$it"}""" } ?: ""
        val image = s.imageTag?.let { ""","ImageTags":{"Primary":"$it"}""" } ?: ""
        val sourceId = s.mediaSourceId?.let { ""","Id":"$it"""" } ?: ""
        val created = s.dateCreated?.let { ""","DateCreated":"$it"""" } ?: ""
        return """{"Id":"${s.id}","Name":"${s.title}","Type":"Audio","AlbumId":"${s.albumId}","Album":"${s.album}"$albumArtist,"Artists":["${s.artist}"],"RunTimeTicks":2400000000$disc$track$mbid$created$image,"MediaSources":[{"Container":"${s.container}"$sourceId$path,"MediaStreams":[{"Type":"Audio","Codec":"${s.container}"$bitDepth$sampleRate}]}]}"""
    }
}
