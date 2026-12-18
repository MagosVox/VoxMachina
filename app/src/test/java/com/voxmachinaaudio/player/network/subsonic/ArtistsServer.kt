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

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A mock Subsonic server shaped like a live OpenSubsonic library: `search3.view` answers artists
 * (with `roles`), songs (with `artists`, `albumArtists`, `albumId`, `album`) and pages both by
 * `artistOffset` / `songOffset`. A non-empty query matches artist names and over-fetches the songs of
 * other artists whose title or album also contains it. Performer-only artists carry no albums.
 */
internal class ArtistsServer : Dispatcher() {

    data class Artist(val id: String, val name: String, val roles: List<String>?, val albumCount: Int = 1)

    data class Song(val id: String, val title: String, val artistIds: List<String>?, val artistNames: List<String>, val album: String = "Album", val track: Int? = null, val disc: Int? = null)

    val server = MockWebServer()
    val requests = CopyOnWriteArrayList<RecordedRequest>()

    @Volatile var artists: List<Artist> = emptyList()
    @Volatile var songs: List<Song> = emptyList()

    /** False: the answer carries no `roles` key on any artist. */
    /** The `type` the response envelopes declare: "navidrome", "gonic", or null for none. */
    @Volatile var serverType: String? = "navidrome"

    @Volatile var sendsRoles: Boolean = true

    /** False: songs are sent without the `artists` array. */
    @Volatile var sendsSongArtists: Boolean = true

    /** The server ignores `artistOffset` and repeats the first page. */
    @Volatile var ignoresArtistOffset: Boolean = false

    /** When set, every search3 answers this fault instead. */
    @Volatile var fault: Fault? = null

    /** While set, the roles probe waits for [releaseProbe] before it answers. */
    @Volatile var holdsRoleProbe: Boolean = false
    val probeReached = java.util.concurrent.CountDownLatch(1)
    private val probeGate = java.util.concurrent.CountDownLatch(1)

    fun releaseProbe() = probeGate.countDown()

    enum class Fault { HTTP_500, AUTH_REJECTED }

    fun start(): String {
        server.dispatcher = this
        server.start()
        return server.url("/").toString().removeSuffix("/")
    }

    fun stop() {
        probeGate.countDown()
        server.shutdown()
    }

    fun search3Requests(): List<RecordedRequest> = requests.filter { it.path.orEmpty().contains("search3.view") }

    fun roleProbeRequests(): List<RecordedRequest> =
        search3Requests().filter { it.requestUrl?.queryParameter("artistCount") == "20" && it.requestUrl?.queryParameter("songCount") == "20" }

    fun artistSweepRequests(): List<RecordedRequest> =
        search3Requests().filter { (it.requestUrl?.queryParameter("artistCount")?.toIntOrNull() ?: 0) > 20 }

    fun songRequests(): List<RecordedRequest> =
        search3Requests().filter {
            it.requestUrl?.queryParameter("artistCount") == "0" && (it.requestUrl?.queryParameter("songCount")?.toIntOrNull() ?: 0) > 1
        }

    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        val path = request.path.orEmpty()
        if (path.contains("getAlbum.view")) {
            val id = request.requestUrl!!.queryParameter("id").orEmpty()
            val inAlbum = songs.filter { "al-${it.album}" == id }
            return ok(""""album":{"id":"$id","name":"${id.removePrefix("al-")}","songCount":${inAlbum.size},"song":[${inAlbum.joinToString(",") { songJson(it) }}]}""")
        }
        if (path.contains("getArtist.view")) {
            val id = request.requestUrl!!.queryParameter("id").orEmpty()
            val name = artists.firstOrNull { it.id == id }?.name.orEmpty()
            val albums = songs.filter { id in it.artistIds.orEmpty() }.map { it.album }.distinct()
            return ok(""""artist":{"id":"$id","name":"$name","albumCount":${albums.size},"album":[${albums.joinToString(",") { """{"id":"al-$it","name":"$it","songCount":1}""" }}]}""")
        }
        if (path.contains("getArtists.view")) {
            return ok(""""artists":{"index":[{"name":"A","artist":[${artists.joinToString(",") { artistJson(it) }}]}]}""")
        }
        if (!path.contains("search3.view")) return ok("")
        when (fault) {
            Fault.HTTP_500 -> return MockResponse().setResponseCode(500)
            Fault.AUTH_REJECTED -> return MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Wrong username or password"}}}""",
            )
            null -> Unit
        }
        val url = request.requestUrl!!
        if (holdsRoleProbe && url.queryParameter("artistCount") == "20" && url.queryParameter("songCount") == "20") {
            probeReached.countDown()
            probeGate.await(60, java.util.concurrent.TimeUnit.SECONDS)
        }
        val query = url.queryParameter("query").orEmpty().trim('"')
        val artistCount = url.queryParameter("artistCount")?.toIntOrNull() ?: 0
        val songCount = url.queryParameter("songCount")?.toIntOrNull() ?: 0
        val artistOffset = if (ignoresArtistOffset) 0 else url.queryParameter("artistOffset")?.toIntOrNull() ?: 0
        val songOffset = url.queryParameter("songOffset")?.toIntOrNull() ?: 0

        val matchedArtists = if (query.isEmpty()) artists else artists.filter { it.name.contains(query, ignoreCase = true) }
        val matchedSongs = if (query.isEmpty()) songs else songs.filter {
            it.title.contains(query, true) || it.album.contains(query, true) || it.artistNames.any { n -> n.contains(query, true) }
        }
        val artistPage = matchedArtists.drop(artistOffset).take(artistCount)
        val songPage = matchedSongs.drop(songOffset).take(songCount)
        val body = buildString {
            append("""{"artist":[""")
            append(artistPage.joinToString(",") { artistJson(it) })
            append("""],"song":[""")
            append(songPage.joinToString(",") { songJson(it) })
            append("]}")
        }
        return ok(""""searchResult3":$body""")
    }

    private fun artistJson(a: Artist): String {
        val roles = if (sendsRoles && a.roles != null) ""","roles":[${a.roles.joinToString(",") { "\"$it\"" }}]""" else ""
        return """{"id":"${a.id}","name":"${a.name}","albumCount":${a.albumCount}$roles}"""
    }

    private fun songJson(s: Song): String {
        val artistsJson = if (sendsSongArtists && s.artistIds != null) {
            ""","artists":[${s.artistIds.indices.joinToString(",") { """{"id":"${s.artistIds[it]}","name":"${s.artistNames.getOrElse(it) { "" }}"}""" }}]"""
        } else {
            ""
        }
        return """{"id":"${s.id}","title":"${s.title}","album":"${s.album}","albumId":"al-${s.album}","artist":"${s.artistNames.firstOrNull().orEmpty()}","duration":200,"isDir":false,"suffix":"flac"${s.track?.let { ""","track":$it""" } ?: ""}${s.disc?.let { ""","discNumber":$it""" } ?: ""}$artistsJson}"""
    }

    private fun ok(inner: String): MockResponse =
        MockResponse().setHeader("Content-Type", "application/json").setBody(
            """{"subsonic-response":{"status":"ok","version":"1.16.1"${serverType?.let { ""","type":"$it"""" } ?: ""}${if (inner.isEmpty()) "" else ",$inner"}}}""",
        )
}
