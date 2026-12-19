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

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A mock Plex Media Server whose music libraries are held in memory and answered by path and
 * query in the shape Plex documents: a `MediaContainer` carrying `size`, `offset` and (optionally)
 * `totalSize`, and `Metadata` rows carrying `ratingKey`, `type`, `title`, `index`, `parentIndex`,
 * `parentTitle`, `grandparentTitle`, `addedAt` and `Media[0].Part[0].file`/`key`.
 *
 * Served: `/library/sections`, `/library/sections/{key}/all` (`type=8|9|10`, `title=` a contains
 * filter, container start and size read from the query or the headers), `/library/metadata/{id}/children`
 * (an artist's albums, an album's tracks), `/playlists` and `/playlists/{id}/items`. Anything else
 * answers 404, so a request outside that set is visible in [requests] and fails the caller.
 *
 * Songs are held as a count and a function of position so a 100,000-song section costs nothing
 * until a page is asked for. A page past the end answers an empty `Metadata`, as Plex does.
 * Tests set the fields below before the first request; the dispatcher reads them live.
 */
internal class PlexLibraryServer : Dispatcher() {

    data class Section(val key: String, val title: String, val type: String = "artist")

    data class Artist(val id: String, val name: String, val addedAt: Long? = 1_700_000_000L)

    data class Album(
        val id: String,
        val title: String,
        val artistId: String,
        val artist: String? = null,
        val addedAt: Long? = 1_700_000_000L,
    )

    data class Song(
        val id: String,
        val title: String,
        val albumId: String = "al-x",
        val album: String = "Litanies",
        val artistId: String = "ar-x",
        val artist: String = "Mechanicum",
        /** `parentIndex`: the disc; null sends none. */
        val disc: Int? = null,
        /** `index`: the track number; null sends none. */
        val track: Int? = null,
        /** `Part.file`, the file's path on the server; null sends none. */
        val file: String? = "/music/Mechanicum/Litanies/$id.flac",
        /** `Part.key`, the server-relative stream path; null sends no Part key. */
        val partKey: String? = "/library/parts/$id/1/file.flac",
        val container: String = "flac",
        val bitDepth: Int? = 16,
        val samplingRate: Int? = 44100,
        val addedAt: Long? = 1_700_000_000L,
        val mbid: String? = null,
    )

    /** What one music section holds: its artists, its albums and its songs (a count and a function of position). */
    class Library(
        var artists: List<Artist> = emptyList(),
        var albums: List<Album> = emptyList(),
        var songTotal: Int = 0,
        var songAt: (Int) -> Song = { Song("s$it", "Song %06d".format(it)) },
    ) {
        fun setSongs(songs: List<Song>) {
            songTotal = songs.size
            songAt = { songs[it] }
        }
    }

    /** One row of a directory in a section's file tree: a subfolder (its `parent` [token] and name) or a song. */
    sealed interface FolderRow {
        /** A subfolder; [token] is what its `parent` query value decodes to, [query] the row key's whole query when it is not just that. */
        data class Dir(val token: String, val title: String, val query: String? = null) : FolderRow
        data class File(val song: Song) : FolderRow

        /** A song row as the folder listing may give it: a key and a title only, no `ratingKey` and no `Media`. */
        data class Stub(val id: String, val title: String) : FolderRow
    }

    val server = MockWebServer()

    /** Section key to its file tree: the rows of a directory by its `parent` token (the empty string is the top level). */
    @Volatile var folderTree: Map<String, Map<String, List<FolderRow>>> = emptyMap()

    /** The status `/folder` answers with instead of a listing (a refusal, a fault); null answers the tree. */
    @Volatile var folderStatus: Int? = null

    /** The status `/folder` answers with in one section, ahead of [folderStatus]. */
    @Volatile var folderStatusBySection: Map<String, Int> = emptyMap()

    /** The whole track rows `/library/metadata/<id>,<id>,...` answers from, by id; an id not here is left out, and the rows come back in reverse order of the ids asked. */
    @Volatile var hydration: Map<String, Song> = emptyMap()

    /** Ids in [hydration] that answer as an album row, not a track. */
    @Volatile var hydratesAsAlbum: Set<String> = emptySet()

    /** The sections `/library/sections` lists, in order (a non-music one is listed too). */
    @Volatile var sections: List<Section> = listOf(Section("1", "Music"))

    /** Section key to what that section holds. */
    @Volatile var libraries: Map<String, Library> = mapOf("1" to Library())

    /** The one section's library, for tests with a single music section. */
    val library: Library get() = libraries.getValue("1")

    /** Playlist id to name; a playlist's songs are [playlistSongs] by id. */
    @Volatile var playlists: List<Pair<String, String>> = emptyList()
    @Volatile var playlistSongs: Map<String, List<Song>> = emptyMap()

    /** The most rows one answer holds, whatever the request asks. */
    @Volatile var maxPerAnswer: Int = Int.MAX_VALUE

    /** False: the envelope carries no `totalSize`. */
    @Volatile var declaresTotal: Boolean = true

    /** False: the envelope carries no `offset` either (an old server's bare container). */
    @Volatile var echoesOffset: Boolean = true

    /** True: an empty page carries no `totalSize`, though earlier pages declared one. */
    @Volatile var omitsTotalOnEmptyPage: Boolean = false

    /** The `playlistItemID` of a playlist's entry at a position; the default is unique per position. */
    @Volatile var playlistItemIdAt: (playlistId: String, position: Int) -> String = { id, pos -> "pi-$id-$pos" }

    /** False: the server ignores the container start and always answers from the first row. */
    @Volatile var honorsStart: Boolean = true

    /** The `totalSize` an answer carries, given its request and the total the server would report; the library growing between requests. */
    @Volatile var reportedTotal: ((request: RecordedRequest, total: Int) -> Int)? = null

    /** The offset a page is really served from, given the request path and its start; the library moving between pages. */
    @Volatile var servedFrom: ((path: String, start: Int) -> Int)? = null

    /** The HTTP status the stub hydration call (`/library/metadata/<ids>`) answers with; null answers the rows. */
    @Volatile var hydrationStatus: Int? = null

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

    /** Every `/library/sections/{key}/all` request for [type] (`8`, `9` or `10`), in [section] or any when null. */
    fun allRequests(type: String, section: String? = null): List<RecordedRequest> =
        requests.filter {
            val p = it.pathOnly()
            p.startsWith("/library/sections/") && p.endsWith("/all") && it.param("type") == type &&
                (section == null || p == "/library/sections/$section/all")
        }

    fun childrenRequests(): List<RecordedRequest> = requests.filter { it.pathOnly().endsWith("/children") }

    /** Every request this server must never be asked: the hub search, the artist leaves shortcut, or the artist-scoped filter. */
    fun forbiddenRequests(): List<RecordedRequest> = requests.filter {
        val p = it.pathOnly()
        p.startsWith("/hubs") || p.endsWith("/allLeaves") || it.param("artist.id") != null
    }

    fun starts(list: List<RecordedRequest>): List<Int> = list.map { it.startOffset() }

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
            path == "/library/sections" -> sectionList()
            path.startsWith("/library/sections/") && path.endsWith("/all") ->
                all(request, path.removePrefix("/library/sections/").removeSuffix("/all"))
            path.startsWith("/library/metadata/") && path.endsWith("/children") ->
                children(request, path.removePrefix("/library/metadata/").removeSuffix("/children"))
            path.startsWith("/library/sections/") && path.endsWith("/folder") ->
                folder(request, path.removePrefix("/library/sections/").removeSuffix("/folder"))
            path.startsWith("/library/metadata/") && !path.endsWith("/children") && hydrationStatus != null ->
                MockResponse().setResponseCode(hydrationStatus!!)
            path.startsWith("/library/metadata/") && !path.endsWith("/children") -> {
                val ids = path.removePrefix("/library/metadata/").split(",")
                val rows = ids.mapNotNull { hydration[it] }.reversed().joinToString(",") {
                    if (it.id in hydratesAsAlbum) """{"ratingKey":"${it.id}","type":"album","title":"${it.title.js()}"}""" else songJson(it)
                }
                MockResponse().setBody("""{"MediaContainer":{"size":${rows.length},"Metadata":[$rows]}}""")
            }
            path == "/playlists" -> page(request, playlists.size) { playlistJson(playlists[it]) }
            path.startsWith("/playlists/") && path.endsWith("/items") -> {
                val rows = playlistSongs[path.removePrefix("/playlists/").removeSuffix("/items")].orEmpty()
                val id = path.removePrefix("/playlists/").removeSuffix("/items")
                page(request, rows.size) { songJson(rows[it]).dropLast(1) + ""","playlistItemID":"${playlistItemIdAt(id, it)}"}""" }
            }
            else -> MockResponse().setResponseCode(404)
        }
    }

    fun folderRequests(): List<RecordedRequest> = requests.filter { it.pathOnly().endsWith("/folder") }

    fun hydrationRequests(): List<RecordedRequest> = requests.filter { it.pathOnly().startsWith("/library/metadata/") && !it.pathOnly().endsWith("/children") }

    /** One directory of a section's file tree, python-plexapi's shape: folder rows are `Directory` rows with a `key` and a `title` and no `ratingKey`; songs are `Metadata` track rows. */
    private fun folder(request: RecordedRequest, key: String): MockResponse {
        (folderStatusBySection[key] ?: folderStatus)?.let { return MockResponse().setResponseCode(it) }
        val rows = folderTree[key]?.get(request.param("parent") ?: "").orEmpty()
        val total = rows.size
        val requested = if (honorsStart) request.startOffset() else 0
        val from = (servedFrom?.invoke(request.pathOnly(), requested) ?: requested).coerceIn(0, total)
        val to = minOf(total.toLong(), from.toLong() + minOf(request.pageSize(), maxPerAnswer)).toInt()
        val reported = reportedTotal?.invoke(request, total) ?: total
        answered += request to (to - from)
        val slice = rows.subList(from, to)
        val dirs = slice.filterIsInstance<FolderRow.Dir>().joinToString(",") {
            val query = it.query ?: ("parent=" + java.net.URLEncoder.encode(it.token, "UTF-8"))
            """{"key":"/library/sections/$key/folder?$query","title":"${it.title.js()}"}"""
        }
        val files = slice.filter { it !is FolderRow.Dir }.joinToString(",") {
            when (it) {
                is FolderRow.File -> songJson(it.song)
                is FolderRow.Stub -> """{"key":"/library/metadata/${it.id}","title":"${it.title.js()}"}"""
                is FolderRow.Dir -> error("unreachable")
            }
        }
        val totalField = if (declaresTotal && !(omitsTotalOnEmptyPage && to == from)) ""","totalSize":$reported""" else ""
        val offsetField = if (echoesOffset) ""","offset":$requested""" else ""
        return MockResponse().setBody("""{"MediaContainer":{"size":${to - from}$offsetField$totalField,"Directory":[$dirs],"Metadata":[$files]}}""")
    }

    private fun sectionList(): MockResponse {
        val rows = sections.joinToString(",") { """{"key":"${it.key}","title":"${it.title}","type":"${it.type}"}""" }
        return MockResponse().setBody("""{"MediaContainer":{"size":${sections.size},"Directory":[$rows]}}""")
    }

    private fun all(request: RecordedRequest, key: String): MockResponse {
        val lib = libraries[key] ?: return MockResponse().setResponseCode(404)
        val term = request.param("title")
        return when (request.param("type")) {
            "8" -> {
                val rows = lib.artists.filter { term == null || it.name.contains(term, ignoreCase = true) }
                page(request, rows.size) { artistJson(rows[it]) }
            }
            "9" -> {
                val rows = lib.albums.filter { term == null || it.title.contains(term, ignoreCase = true) }
                page(request, rows.size) { albumJson(rows[it]) }
            }
            "10" -> {
                if (term == null) {
                    page(request, lib.songTotal) { songJson(lib.songAt(it)) }
                } else {
                    val rows = (0 until lib.songTotal).asSequence().map(lib.songAt)
                        .filter { it.title.contains(term, ignoreCase = true) }.toList()
                    page(request, rows.size) { songJson(rows[it]) }
                }
            }
            else -> MockResponse().setResponseCode(400)
        }
    }

    /** An artist's albums, or an album's tracks, by the id's kind. */
    private fun children(request: RecordedRequest, id: String): MockResponse {
        val libs = libraries.values
        val albums = libs.flatMap { it.albums }.filter { it.artistId == id }
        if (libs.any { lib -> lib.artists.any { it.id == id } }) {
            return page(request, albums.size) { albumJson(albums[it]) }
        }
        val songs = libs.flatMap { lib -> (0 until lib.songTotal).asSequence().map(lib.songAt).filter { it.albumId == id }.toList() }
        return page(request, songs.size) { songJson(songs[it]) }
    }

    private fun page(request: RecordedRequest, total: Int, json: (Int) -> String): MockResponse {
        val requested = if (honorsStart) request.startOffset() else 0
        val from = (servedFrom?.invoke(request.pathOnly(), requested) ?: requested).coerceIn(0, total)
        val to = minOf(total.toLong(), from.toLong() + minOf(request.pageSize(), maxPerAnswer)).toInt()
        val reported = reportedTotal?.invoke(request, total) ?: total
        answered += request to (to - from)
        val rows = (from until to).joinToString(",") { json(it) }
        val totalField = if (declaresTotal && !(omitsTotalOnEmptyPage && to == from)) ""","totalSize":$reported""" else ""
        val offsetField = if (echoesOffset) ""","offset":$requested""" else ""
        return MockResponse().setBody("""{"MediaContainer":{"size":${to - from}$offsetField$totalField,"Metadata":[$rows]}}""")
    }

    // ---- row shapes -----------------------------------------------------------------------

    private fun String.js() = replace("\\", "\\\\").replace("\"", "\\\"")

    fun artistJson(a: Artist): String {
        val added = a.addedAt?.let { ""","addedAt":$it""" } ?: ""
        return """{"ratingKey":"${a.id}","type":"artist","title":"${a.name.js()}"$added}"""
    }

    fun albumJson(a: Album): String {
        val parent = a.artist?.let { ""","parentTitle":"${it.js()}"""" } ?: ""
        val added = a.addedAt?.let { ""","addedAt":$it""" } ?: ""
        return """{"ratingKey":"${a.id}","type":"album","title":"${a.title.js()}","parentRatingKey":"${a.artistId}"$parent,"childCount":3$added}"""
    }

    fun playlistJson(p: Pair<String, String>) =
        """{"ratingKey":"${p.first}","type":"playlist","title":"${p.second.js()}","playlistType":"audio","leafCount":2,"addedAt":1700000000}"""

    fun songJson(s: Song): String {
        val disc = s.disc?.let { ""","parentIndex":$it""" } ?: ""
        val track = s.track?.let { ""","index":$it""" } ?: ""
        val added = s.addedAt?.let { ""","addedAt":$it""" } ?: ""
        val bitDepth = s.bitDepth?.let { ""","bitDepth":$it""" } ?: ""
        val rate = s.samplingRate?.let { ""","samplingRate":$it""" } ?: ""
        val guid = s.mbid?.let { ""","Guid":[{"id":"mbid://$it"}]""" } ?: ""
        val file = s.file?.let { ""","file":"${it.js()}"""" } ?: ""
        val key = s.partKey?.let { ""","key":"${it.js()}"""" } ?: ""
        return """{"ratingKey":"${s.id}","type":"track","title":"${s.title.js()}","parentTitle":"${s.album.js()}","parentRatingKey":"${s.albumId}","grandparentTitle":"${s.artist.js()}","grandparentRatingKey":"${s.artistId}"$disc$track,"duration":240000$added,"thumb":"/library/metadata/${s.id}/thumb/1"$guid,"Media":[{"id":"m${s.id}","container":"${s.container}"$bitDepth$rate,"Part":[{"id":"p${s.id}","container":"${s.container}"$key$file}]}]}"""
    }
}

internal fun RecordedRequest.param(name: String): String? = requestUrl!!.queryParameter(name)

internal fun RecordedRequest.pathOnly(): String = requestUrl!!.encodedPath

/** The container start the request asked for, from the query or the header. */
internal fun RecordedRequest.startOffset(): Int =
    (param("X-Plex-Container-Start") ?: getHeader("X-Plex-Container-Start"))?.toIntOrNull() ?: 0

/** The container size the request asked for, from the query or the header. */
internal fun RecordedRequest.pageSize(): Int =
    (param("X-Plex-Container-Size") ?: getHeader("X-Plex-Container-Size"))?.toIntOrNull() ?: Int.MAX_VALUE
