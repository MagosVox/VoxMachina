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

import com.voxmachinaaudio.player.data.albumCollator
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.FolderTreeResult
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.FolderRow
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Song
import com.voxmachinaaudio.player.network.subsonic.FoldersServer
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import com.voxmachinaaudio.player.ui.screens.networkFileNameOrder
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Random

/**
 * Play folder on a Plex folder walks the whole subtree under it, and the queue the screen builds from
 * that walk equals the one the Subsonic Folders view builds for the same tree: a directory's own songs,
 * then its subfolders by collated name, depth first, ordered by file name with ties left in walk order.
 * A directory that does not read whole ends the walk with no track.
 */
class PlexFolderPlayOrderTest {

    private data class Item(val dirs: List<String>, val file: String) {
        val title: String get() = (dirs + file).joinToString("/")
    }

    private fun item(path: String): Item = path.split("/").let { Item(it.dropLast(1), it.last()) }

    private lateinit var h: PlexSourceHarness
    private lateinit var subsonicServer: FoldersServer
    private val subsonicId = "plex-play-order-subsonic"

    @Before
    fun setUp() {
        h = PlexSourceHarness()
        subsonicServer = FoldersServer()
    }

    @After
    fun tearDown() {
        h.stop()
        subsonicServer.stop()
    }

    private fun token(dirs: List<String>) = if (dirs.isEmpty()) "" else "/m/" + dirs.joinToString("/")

    /** Sets section 1's tree for [items], each directory's rows in [random]'s order. */
    private fun fillPlex(items: List<Item>, random: Random, shuffle: Boolean = true) {
        val dirsOf = items.flatMap { i -> (1..i.dirs.size).map { i.dirs.take(it) } }.distinct()
        h.fake.folderTree = mapOf(
            "1" to (listOf(emptyList<String>()) + dirsOf).associate { dirs ->
                val subs = dirsOf.filter { it.size == dirs.size + 1 && it.take(dirs.size) == dirs }
                    .map { FolderRow.Dir(token(it), it.last()) }
                val files = items.filter { it.dirs == dirs }
                    .map { FolderRow.File(Song(id = "p:" + it.title, title = it.title, file = "/m/" + it.title)) }
                token(dirs) to (subs + files).let { if (shuffle) it.shuffled(random) else it }
            },
        )
    }

    private fun fillSubsonic(items: List<Item>, random: Random) {
        fun id(dirs: List<String>) = if (dirs.isEmpty()) "root" else dirs.joinToString("/", prefix = "root/")
        val dirsOf = items.flatMap { i -> (1..i.dirs.size).map { i.dirs.take(it) } }.distinct()
        subsonicServer.realFolders()
        subsonicServer.directories = (listOf(emptyList<String>()) + dirsOf).associate { dirs ->
            val subs = dirsOf.filter { it.size == dirs.size + 1 && it.take(dirs.size) == dirs }
                .map { FoldersServer.Entry(id(it), it.last(), true, id(dirs)) }
            val files = items.filter { it.dirs == dirs }
                .map { FoldersServer.Entry("s:" + it.title, it.title, false, id(dirs), path = "Root/" + it.title) }
            id(dirs) to (subs + files).shuffled(random)
        }
    }

    private fun subsonicSource(): SubsonicLibrarySource {
        val host = subsonicServer.start()
        CredentialProviderRegistry.register(subsonicId, SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host))
        return SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), subsonicId, "Play Order Subsonic")
    }

    private fun queue(result: FolderTreeResult?): List<NetworkTrack> =
        (result as FolderTreeResult.Tracks).tracks.sortedWith(networkFileNameOrder(albumCollator()))

    private fun plexQueue(container: String = "sectionfolders:1"): List<String> =
        runBlocking { queue(h.source.folderTreeTracks(container) {}) }.map { it.title }

    private fun subsonicQueue(): List<String> = runBlocking { queue(subsonicSource().folderTreeTracks("dir:root") {}) }.map { it.title }

    private val small = listOf(
        "01.flac", "2.flac", "10.flac",
        "Beta 2/01.flac",
        "Beta 10/01.flac", "Beta 10/Deep/01.flac",
        "alpha/01.flac", "alpha/02.flac", "alpha/cd 1/01.flac",
        "Zeta/00.flac",
    ).map(::item)

    private val wide = (
        small.map { it.title } + listOf(
            "Intro.flac", "intro 2.flac",
            "alpha/CD 2/01.flac", "alpha/CD 2/02.flac", "alpha/cd 1/Deeper/01.flac", "alpha/cd 1/Deeper/Deepest/01.flac",
            "Zeta/Deep/01.flac", "Zeta/Deeper/01.flac", "Zeta/Deep/Down/01.flac", "Zeta/01.flac",
            "beta 1/01.flac", "beta 1/b.flac",
            "Etoile/01.flac", "\u00c9toile/01.flac", "Eta/01.flac", "\u00c9tude/01.flac",
            "Live/2020/01.flac", "Live/2019/01.flac", "Live/2019/Encore/01.flac", "Live/01.flac",
            "Z deep/a/b/c/01.flac", "Z deep/a/b/01.flac", "Z deep/a/01.flac",
        )
        ).distinct().map(::item)

    @Test
    fun `the Plex queue of the small tree is Subsonic's, whatever order the server lists in`() {
        fillSubsonic(small, Random(3))
        val subsonic = subsonicQueue()
        assertEquals(small.size, subsonic.size)
        for (seed in 1L..6L) {
            fillPlex(small, Random(seed))
            h.fake.maxPerAnswer = 3
            assertEquals("seed $seed", subsonic, plexQueue())
        }
    }

    @Test
    fun `the wide scrambled tree queues exactly as Subsonic queues it`() {
        fillSubsonic(wide, Random(11))
        val subsonic = subsonicQueue()
        assertEquals(wide.size, subsonic.size)
        for (seed in 1L..6L) {
            fillPlex(wide, Random(seed))
            h.fake.maxPerAnswer = 7
            assertEquals("seed $seed", subsonic, plexQueue())
        }
    }

    @Test
    fun `Play folder on a subfolder walks only that subtree`() {
        fillPlex(small, Random(1))
        assertEquals(
            listOf("alpha/01.flac", "alpha/cd 1/01.flac", "alpha/02.flac"),
            plexQueue("folder:1:parent=%2Fm%2Falpha"),
        )
    }

    @Test
    fun `progress counts the songs gathered after each directory`() = runBlocking<Unit> {
        fillPlex(small, Random(1), shuffle = false)
        val seen = mutableListOf<Int>()
        h.source.folderTreeTracks("sectionfolders:1") { seen += it }
        assertEquals(small.size, seen.last())
        assertEquals(seen.sorted(), seen)
    }

    @Test
    fun `a directory read that faults ends the walk as Failed with no track`() = runBlocking<Unit> {
        fillPlex(small, Random(1))
        h.fake.failWhen = { it.pathOnly().endsWith("/folder") && it.param("parent") == "/m/Beta 10" }

        val result = h.source.folderTreeTracks("sectionfolders:1") {}

        assertTrue("$result", result is FolderTreeResult.Failed)
    }

    @Test
    fun `a directory that comes up short of its declared total ends the walk as Failed, never as a smaller queue`() = runBlocking<Unit> {
        fillPlex(small, Random(1))
        h.fake.reportedTotal = { r, total -> if (r.param("parent") == "/m/alpha") total + 3 else total }

        val result = h.source.folderTreeTracks("sectionfolders:1") {}

        assertTrue("$result", result is FolderTreeResult.Failed)
    }

    @Test
    fun `a server that repeats a page ends the walk as Failed`() = runBlocking<Unit> {
        fillPlex(small, Random(1))
        h.fake.honorsStart = false
        h.fake.maxPerAnswer = 2

        assertTrue(h.source.folderTreeTracks("sectionfolders:1") {} is FolderTreeResult.Failed)
    }

    @Test
    fun `the Folders root, a view root and a missing credential give no tree or a named failure`() = runBlocking<Unit> {
        fillPlex(small, Random(1))
        assertNull(h.source.folderTreeTracks("folders") {})
        assertNull(h.source.folderTreeTracks("0") {})
        assertNull(h.source.folderTreeTracks("album:al1") {})
        CredentialProviderRegistry.resetForTest()
        assertTrue(h.source.folderTreeTracks("sectionfolders:1") {} is FolderTreeResult.Failed)
    }
}
