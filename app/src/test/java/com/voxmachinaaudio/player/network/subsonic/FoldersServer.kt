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
 * A mock Subsonic server that serves a folder tree: `getMusicFolders`, `getIndexes`,
 * `getMusicDirectory`, `getArtists` and `ping`, in Subsonic JSON envelopes, plus `download.view`.
 *
 * Two shapes. [navidrome] (the default): the index ids ARE the artist ids and a directory is an
 * artist whose children are albums, as Navidrome synthesises it. [realFolders]: path-style ids
 * (`rock`, `rock/band`) that no artist carries, with nested directories and loose index songs.
 * Tests set the fields before the first request; the dispatcher reads them live.
 */
internal class FoldersServer : Dispatcher() {

    data class MusicFolder(val id: String, val name: String)

    data class Entry(val id: String, val name: String, val isDir: Boolean, val parent: String = "", val isVideo: Boolean = false,
        val track: Int? = null, val discNumber: Int? = null, val path: String? = null, val created: String? = null,
    )

    val server = MockWebServer()
    val requests = CopyOnWriteArrayList<RecordedRequest>()

    @Volatile var serverType: String? = null

    /** Faulted answers: every listed call answers [fault]; the others answer normally. */
    @Volatile var fault: Fault? = null
    @Volatile var faultedCalls: Set<String> = setOf("getMusicFolders", "getIndexes", "getMusicDirectory")

    /** Ids written as bare JSON numbers wherever they are all digits (a server may do this). */
    @Volatile var numericIds: Boolean = false

    /** The same child sent twice in one directory (the first child of [duplicateIn]). */
    @Volatile var duplicateIn: String? = null

    @Volatile var downloadsEnabled: Boolean = true

    /** While set, the `getMusicDirectory` of this directory id waits for [releaseDirectory] before it answers. */
    @Volatile var holdsDirectory: String? = null
    val directoryReached = java.util.concurrent.CountDownLatch(1)
    private val directoryGate = java.util.concurrent.CountDownLatch(1)

    fun releaseDirectory() = directoryGate.countDown()

    @Volatile var musicFolders: List<MusicFolder> = listOf(MusicFolder("1", "Music"))

    /** Top-level index entries per music folder id (`indexes.index[].artist[]`). */
    @Volatile var indexEntries: Map<String, List<Pair<String, String>>> = emptyMap()

    /** Loose songs per music folder id (`indexes.child[]`). */
    @Volatile var looseSongs: Map<String, List<Entry>> = emptyMap()

    /** Directory children per directory id (`directory.child[]`). */
    @Volatile var directories: Map<String, List<Entry>> = emptyMap()

    /** The `getArtists` artist ids and names. */
    @Volatile var artists: List<Pair<String, String>> = emptyList()

    /** When set, the second and later `getArtists` answer this list (a library that changed between two reads). */
    @Volatile var artistsOnRefetch: List<Pair<String, String>>? = null

    /** When set, the second and later `getIndexes` answer these top-level entries (a library that changed between runs). */
    @Volatile var indexEntriesOnRerun: Map<String, List<Pair<String, String>>>? = null

    /** Shortcut entries per music folder id (`indexes.shortcut[]`). */
    @Volatile var shortcuts: Map<String, List<Pair<String, String>>> = emptyMap()

    /** True: a directory's child rows carry no `isDir` key at all (folders keep only id, parent and title). */
    @Volatile var omitsIsDir: Boolean = false

    enum class Fault { HTTP_500, AUTH_REJECTED }

    init {
        navidrome()
    }

    /** Index ids equal artist ids; directories are artist -> albums. */
    fun navidrome() {
        artists = listOf("ar-1" to "Alpha Band", "ar-2" to "Beta Choir", "ar-3" to "Gamma")
        indexEntries = mapOf("1" to artists)
        looseSongs = emptyMap()
        directories = mapOf(
            "ar-1" to listOf(Entry("al-1", "First Album", true, "ar-1")),
            "al-1" to listOf(Entry("t-1", "Opening", false, "al-1"), Entry("t-2", "Closing", false, "al-1")),
        )
    }

    /** Path-style ids absent from [artists]; nested directories; one loose song at the root. */
    fun realFolders() {
        artists = listOf("ar-1" to "Alpha Band", "ar-2" to "Beta Choir")
        indexEntries = mapOf("1" to listOf("rock" to "Rock", "jazz" to "Jazz"))
        looseSongs = mapOf("1" to listOf(Entry("loose-1", "Loose Song", false, "1")))
        directories = mapOf(
            "rock" to listOf(
                Entry("rock/band", "Band", true, "rock"),
                Entry("rock-t1", "Rock Anthem", false, "rock"),
                Entry("rock-t2", "Rock Ballad", false, "rock"),
            ),
            "rock/band" to listOf(
                Entry("band-t1", "Deep Cut", false, "rock/band"),
                Entry("rock/band/live", "Live", true, "rock/band"),
            ),
            "rock/band/live" to listOf(Entry("live-t1", "Encore", false, "rock/band/live")),
            "jazz" to listOf(Entry("jazz-t1", "Blue Hour", false, "jazz")),
        )
    }

    /** Two music folders, each with its own real tree. */
    fun manyFolders() {
        realFolders()
        musicFolders = listOf(MusicFolder("1", "Music"), MusicFolder("2", "Podcasts"))
        indexEntries = mapOf(
            "1" to listOf("rock" to "Rock", "jazz" to "Jazz"),
            "2" to listOf("pod" to "Pod"),
        )
        looseSongs = emptyMap()
        directories = directories + ("pod" to listOf(Entry("pod-t1", "Episode One", false, "pod")))
    }

    fun start(): String {
        server.dispatcher = this
        server.start()
        return server.url("/").toString().removeSuffix("/")
    }

    fun stop() {
        directoryGate.countDown()
        server.shutdown()
    }

    private fun calls(name: String): List<RecordedRequest> = requests.filter { it.path.orEmpty().contains("$name.view") }

    fun musicFolderRequests() = calls("getMusicFolders")
    fun indexesRequests() = calls("getIndexes")
    fun directoryRequests() = calls("getMusicDirectory")
    fun artistsRequests() = calls("getArtists")
    fun downloadRequests() = calls("download")

    /** The `musicFolderId` of each `getIndexes` that named one (the probe names none). */
    fun listedFolderIds(): List<String> = indexesRequests().mapNotNull { it.requestUrl!!.queryParameter("musicFolderId") }

    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        val path = request.path.orEmpty()
        val url = request.requestUrl!!
        val call = path.substringAfterLast('/').substringBefore('.').substringBefore('?')
        if (path.contains("download.view")) {
            return if (downloadsEnabled) {
                MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("bytes")
            } else {
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/xml").setBody(
                    """<subsonic-response status="failed" version="1.16.1"><error code="50" message="downloads are disabled"/></subsonic-response>""",
                )
            }
        }
        if (call in faultedCalls) {
            when (fault) {
                Fault.HTTP_500 -> return MockResponse().setResponseCode(500)
                Fault.AUTH_REJECTED -> return MockResponse().setBody(
                    """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Wrong username or password"}}}""",
                )
                null -> Unit
            }
        }
        return when (call) {
            "getMusicFolders" -> ok(""""musicFolders":{"musicFolder":[${musicFolders.joinToString(",") { """{"id":${id(it.id)},"name":"${it.name}"}""" }}]}""")
            "getIndexes" -> {
                // No musicFolderId: every music folder's entries, as a real server answers.
                val folderIds = url.queryParameter("musicFolderId")?.let { listOf(it) } ?: musicFolders.map { it.id }
                val entries = folderIds.flatMap { (indexEntriesOnRerun.takeIf { indexesRequests().size >= 2 } ?: indexEntries)[it].orEmpty() }
                val index = if (entries.isEmpty()) "" else """"index":[{"name":"A","artist":[${entries.joinToString(",") { """{"id":${id(it.first)},"name":"${it.second}"}""" }}]}],"""
                val shortcut = folderIds.flatMap { shortcuts[it].orEmpty() }
                val shortcutJson = if (shortcut.isEmpty()) "" else """"shortcut":[${shortcut.joinToString(",") { """{"id":${id(it.first)},"name":"${it.second}"}""" }}],"""
                val loose = folderIds.flatMap { looseSongs[it].orEmpty() }
                ok(""""indexes":{$index$shortcutJson"child":[${loose.joinToString(",") { child(it) }}]}""")
            }
            "getMusicDirectory" -> {
                val id = url.queryParameter("id").orEmpty()
                if (holdsDirectory == id) {
                    directoryReached.countDown()
                    directoryGate.await(60, java.util.concurrent.TimeUnit.SECONDS)
                }
                if (id !in directories) {
                    return MockResponse().setBody(
                        """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Directory not found"}}}""",
                    )
                }
                val children = directories[id].orEmpty().let { if (duplicateIn == id && it.isNotEmpty()) listOf(it.first()) + it else it }
                ok(""""directory":{"id":${id(id)},"name":"$id","child":[${children.joinToString(",") { child(it) }}]}""")
            }
            "getArtists" -> ok(""""artists":{"index":[{"name":"A","artist":[${(artistsOnRefetch.takeIf { artistsRequests().size >= 2 } ?: artists).joinToString(",") { """{"id":${id(it.first)},"name":"${it.second}","albumCount":1}""" }}]}]}""")
            else -> ok("")
        }
    }

    private fun id(raw: String): String = if (numericIds && raw.isNotEmpty() && raw.all { it.isDigit() }) raw else "\"$raw\""

    private fun child(e: Entry): String =
        if (e.isDir) {
            val isDir = if (omitsIsDir) "" else ""","isDir":true"""
            """{"id":${id(e.id)},"parent":${id(e.parent)}$isDir,"title":"${e.name}"}"""
        } else {
            val isDir = if (omitsIsDir) "" else ""","isDir":false"""
            val video = if (e.isVideo) ""","isVideo":true""" else ""
            val extra = listOfNotNull(
                e.track?.let { """"track":$it""" },
                e.discNumber?.let { """"discNumber":$it""" },
                e.path?.let { """"path":"$it"""" },
                e.created?.let { """"created":"$it"""" },
            ).joinToString("") { ",$it" }
            """{"id":${id(e.id)},"parent":${id(e.parent)}$isDir,"title":"${e.name}","album":"Album","artist":"Artist","duration":200,"suffix":"flac","contentType":"audio/flac"$video$extra}"""
        }

    private fun ok(inner: String): MockResponse =
        MockResponse().setHeader("Content-Type", "application/json").setBody(
            """{"subsonic-response":{"status":"ok","version":"1.16.1"${serverType?.let { ""","type":"$it"""" } ?: ""}${if (inner.isEmpty()) "" else ",$inner"}}}""",
        )
}
