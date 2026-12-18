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

import com.voxmachinaaudio.player.data.albumCollator
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Dir
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Leaf
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Node
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Song
import com.voxmachinaaudio.player.network.library.FolderTreeResult
import com.voxmachinaaudio.player.network.library.NetworkTrack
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Random

/**
 * The queue Play folder builds on a Jellyfin folder equals the one the Subsonic Folders view builds
 * for the same tree. Subsonic walks one directory at a time: a directory's own songs, then its
 * subfolders by collated name, depth first (`SubsonicLibrarySource.folderTreeTracks`); the screen then
 * orders the whole tree by file name with a stable sort (`networkFileNameOrder`), so songs sharing a
 * file name stay in walk order. Jellyfin answers one recursive listing in the server's order, which is
 * scrambled here, and rebuilds the walk from each song's path.
 */
class JellyfinFolderPlayOrderTest {

    /** One song of the tree under test: its directory names below the played folder, and its file name. */
    private data class Item(val dirs: List<String>, val file: String) {
        /** The title both lanes give the song, so a queue reads as relative paths. */
        val title: String get() = (dirs + file).joinToString("/")
    }

    private fun item(path: String): Item = path.split("/").let { Item(it.dropLast(1), it.last()) }

    private lateinit var h: JellyfinSourceHarness
    private lateinit var subsonicServer: FoldersServer
    private val subsonicId = "play-order-subsonic"

    @Before
    fun setUp() {
        h = JellyfinSourceHarness()
        subsonicServer = FoldersServer()
    }

    @After
    fun tearDown() {
        h.stop()
        subsonicServer.stop()
    }

    // ---- the two servers, filled from one tree ------------------------------------------------

    /** The server's own separator and root, in front of each song's directories and file name. */
    private enum class PathStyle(val root: String, val separator: String) {
        POSIX("/srv/music/Root", "/"),
        WINDOWS("D:\\Music\\Root", "\\"),
        MIXED("C:/Music\\Root", "/"),
    }

    private fun serverPath(item: Item, style: PathStyle): String =
        style.root + item.dirs.joinToString("") { style.separator + it } + style.separator + item.file

    private fun jellyfinSong(item: Item, style: PathStyle): Song =
        Song(id = "j:" + item.title, title = item.title, path = serverPath(item, style))

    /** Sets the Jellyfin tree for [items] under `folder:f-root`, each folder's entries in [random]'s order. */
    private fun fillJellyfin(items: List<Item>, style: PathStyle, random: Random, noPath: List<Song> = emptyList(), shuffle: Boolean = true) {
        fun id(dirs: List<String>) = if (dirs.isEmpty()) "f-root" else "d:" + dirs.joinToString("/")
        val dirsOf = items.flatMap { i -> (1..i.dirs.size).map { i.dirs.take(it) } }.distinct()
        val tree = HashMap<String, List<Node>>()
        for (dirs in listOf(emptyList<String>()) + dirsOf) {
            val subs = dirsOf.filter { it.size == dirs.size + 1 && it.take(dirs.size) == dirs }.map { Dir(id(it), it.last()) }
            val files = items.filter { it.dirs == dirs }.map { Leaf(jellyfinSong(it, style)) }
            val extra = if (dirs.isEmpty()) noPath.map { Leaf(it) } else emptyList()
            tree[id(dirs)] = (subs + files + extra).let { if (shuffle) it.shuffled(random) else it }
        }
        h.fake.views = listOf(JellyfinLibraryServer.View("lib", "Music", "music"))
        h.fake.tree = tree
    }

    /** Sets the Subsonic directories for [items] under `dir:root`, each directory's entries in [random]'s order. */
    private fun fillSubsonic(items: List<Item>, random: Random, shuffle: Boolean = true) {
        fun id(dirs: List<String>) = if (dirs.isEmpty()) "root" else dirs.joinToString("/", prefix = "root/")
        val dirsOf = items.flatMap { i -> (1..i.dirs.size).map { i.dirs.take(it) } }.distinct()
        subsonicServer.realFolders()
        subsonicServer.directories = (listOf(emptyList<String>()) + dirsOf).associate { dirs ->
            val subs = dirsOf.filter { it.size == dirs.size + 1 && it.take(dirs.size) == dirs }
                .map { FoldersServer.Entry(id(it), it.last(), true, id(dirs)) }
            val files = items.filter { it.dirs == dirs }
                .map { FoldersServer.Entry("s:" + it.title, it.title, false, id(dirs), path = "Root/" + it.title) }
            id(dirs) to (subs + files).let { if (shuffle) it.shuffled(random) else it }
        }
    }

    private fun subsonicSource(): SubsonicLibrarySource {
        val host = subsonicServer.start()
        CredentialProviderRegistry.register(subsonicId, SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host))
        return SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), subsonicId, "Play Order Subsonic")
    }

    // ---- the queue each lane builds -------------------------------------------------------------

    /** What the screen does with a gathered tree for Play folder. */
    private fun queue(result: FolderTreeResult?): List<NetworkTrack> =
        (result as FolderTreeResult.Tracks).tracks.sortedWith(networkFileNameOrder(albumCollator()))

    private fun jellyfinQueue(): List<String> = runBlocking { queue(h.source.folderTreeTracks("folder:f-root") {}) }.map { it.title }

    private fun subsonicQueue(): List<String> = runBlocking { queue(subsonicSource().folderTreeTracks("dir:root") {}) }.map { it.title }

    // ---- the trees ----------------------------------------------------------------------------

    private val small = listOf(
        "01.flac", "2.flac", "10.flac",
        "Beta 2/01.flac",
        "Beta 10/01.flac", "Beta 10/Deep/01.flac",
        "alpha/01.flac", "alpha/02.flac", "alpha/cd 1/01.flac",
        "Zeta/00.flac",
    ).map(::item)

    /**
     * The small tree in play order. Walk order is the root's own songs, then `alpha`, `Beta 10`,
     * `Beta 2` and `Zeta` (collated names, so `Beta 10` sorts before `Beta 2`, each folder's own songs
     * before its subfolders); the stable file-name sort then leaves every `01.flac` where the walk
     * put it. `02.flac`, `10.flac` and `2.flac` collate by characters, not by number.
     */
    private val smallQueue = listOf(
        "Zeta/00.flac",
        "01.flac", "alpha/01.flac", "alpha/cd 1/01.flac", "Beta 10/01.flac", "Beta 10/Deep/01.flac", "Beta 2/01.flac",
        "alpha/02.flac", "10.flac", "2.flac",
    )

    /** A wider tree: many `01.flac`, nesting to depth four, a folder with files and subfolders, case and number names. */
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

    // ---- tests ----------------------------------------------------------------------------------

    @Test
    fun `the small tree queues in file-name order, ties in walk order, whatever the server's order or path style`() {
        for (style in PathStyle.values()) {
            for (seed in 1L..6L) {
                fillJellyfin(small, style, Random(seed))
                h.fake.maxPerAnswer = 3
                assertEquals("$style seed $seed", smallQueue, jellyfinQueue())
            }
        }
    }

    @Test
    fun `Subsonic queues the small tree in the same order, so the expected list is Subsonic's rule`() {
        fillSubsonic(small, Random(3))
        assertEquals(smallQueue, subsonicQueue())
    }

    @Test
    fun `the wide scrambled tree queues exactly as Subsonic queues it, in every path style`() {
        fillSubsonic(wide, Random(11))
        val subsonic = subsonicQueue()
        assertEquals(wide.size, subsonic.size)
        for (style in PathStyle.values()) {
            for (seed in 1L..6L) {
                fillJellyfin(wide, style, Random(seed))
                h.fake.maxPerAnswer = 7
                assertEquals("$style seed $seed", subsonic, jellyfinQueue())
            }
        }
    }

    @Test
    fun `folders whose names differ only in case are walked whole, in the server's order, as Subsonic walks them`() {
        // The collator ignores case, so these folders tie; Subsonic keeps the server's listing order for a tie.
        val tied = listOf("disc/01.flac", "disc/x/01.flac", "Disc/01.flac", "Disc/x/01.flac", "02.flac").map(::item)
        fillSubsonic(tied, Random(5), shuffle = false)
        fillJellyfin(tied, PathStyle.POSIX, Random(5), shuffle = false)

        assertEquals(subsonicQueue(), jellyfinQueue())
    }

    @Test
    fun `songs the server gave no path follow the pathed ones in a tie, and are keyed by their title`() {
        val pathed = listOf("01.flac", "alpha/01.flac").map(::item)
        val bare = listOf(Song("j:bare-a", "01.flac"), Song("j:bare-b", "00 bare"))
        for (seed in 1L..6L) {
            fillJellyfin(pathed, PathStyle.POSIX, Random(seed), noPath = bare)
            assertEquals("seed $seed", listOf("00 bare", "01.flac", "alpha/01.flac", "01.flac"), jellyfinQueue())
            val tracks = (runBlocking { h.source.folderTreeTracks("folder:f-root") {} } as FolderTreeResult.Tracks).tracks
            assertTrue("pathed songs come first in the gathered order", tracks.takeLast(2).all { it.id.startsWith("j:bare") })
        }
    }

    @Test
    fun `the tree's songs are the same set whatever order the server sent, each once, which Shuffle queues`() {
        fillJellyfin(wide, PathStyle.WINDOWS, Random(9))
        h.fake.maxPerAnswer = 10

        val tracks = (runBlocking { h.source.folderTreeTracks("folder:f-root") {} } as FolderTreeResult.Tracks).tracks

        assertEquals(wide.size, tracks.size)
        assertEquals(wide.map { it.title }.toSet(), tracks.map { it.title }.toSet())
        assertEquals(jellyfinQueue().toSet(), tracks.shuffled().map { it.title }.toSet())
    }
}
