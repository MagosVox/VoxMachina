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



package com.voxmachinaaudio.player.ui.screens

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performScrollToNode
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.network.subsonic.FoldersServer
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The real server-browse screen over the real Subsonic source and a mock folder tree, through the
 * Folders view: the chip, the root, a folder, a directory with folders and tracks mixed, and a track
 * row; never a search bar; and the chip greyed in place on a server whose folders repeat Artists.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenFoldersWireTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val serverId = "folders-wire-server"
    private val server = FoldersServer()
    private val dao = FakeServerEndpointDossierDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tapped = mutableListOf<String>()
    private val played = mutableListOf<List<String>>()

    @After
    fun tearDown() {
        scope.cancel()
        CredentialProviderRegistry.resetForTest()
        server.stop()
    }

    private fun newSource(): SubsonicLibrarySource {
        val host = server.start()
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        return SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), serverId, "Wire Server", dossierDao = dao, probeScope = scope)
    }

    private fun show(source: SubsonicLibrarySource, sort: BrowseSort = BrowseSort.ServerDefault) {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = "0",
                onBack = {},
                onNetworkTrackTap = { track, _, _, _ -> tapped += track.title },
                onPlayTracks = { _, all: List<NetworkTrack>, _ -> played += all.map { it.title } },
                initialSortMode = sort,
                initialViewMode = LibraryViewMode.ALBUMS,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
            )
        }
        rule.waitForIdle()
    }

    private fun waitFor(what: String, seconds: Long = 25, done: () -> Boolean) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            rule.waitForIdle()
            Thread.sleep(20)
        }
        rule.waitForIdle()
        assertTrue("timed out waiting for $what", done())
    }

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun SubsonicLibrarySource.foldersOffer() = browseViews().value[LibraryViewMode.FOLDERS]

    @Test
    fun `the Folders chip leads to the root, a folder, a directory of folders and tracks, and a track row, with no search bar`() {
        server.realFolders()
        val source = newSource()
        show(source)
        waitFor("the folders check to light Folders up") { source.foldersOffer() is ViewOffer.Live }
        assertTrue("the Albums view carries a search bar", rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty())

        rule.onNodeWithText("Folders").performClick()
        waitFor("the folders root to list") { shown("Rock") }

        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onNodeWithText("FOLDERS").assertIsDisplayed()
        assertTrue(
            "the Playlists row sits above the FOLDERS header",
            rule.onNodeWithText("Server Playlists").fetchSemanticsNode().boundsInRoot.top <
                rule.onNodeWithText("FOLDERS").fetchSemanticsNode().boundsInRoot.top,
        )
        rule.onNodeWithText("Jazz").assertIsDisplayed()
        rule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        rule.onAllNodesWithText("Search").assertCountEquals(0)

        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory to list folders and tracks mixed") { shown("Rock Anthem") }
        rule.onNodeWithText("Band").assertIsDisplayed()
        rule.onNodeWithText("Rock Ballad").assertIsDisplayed()
        rule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        assertEquals("rock", server.directoryRequests().last().requestUrl!!.queryParameter("id"))

        rule.onNodeWithText("Band").performClick()
        waitFor("the nested directory") { shown("Deep Cut") }
        rule.onNodeWithText("Deep Cut").performClick()
        waitFor("the track tap") { tapped.isNotEmpty() }
        assertEquals(listOf("Deep Cut"), tapped)
    }

    @Test
    fun `several music folders show one row per folder on the root`() {
        server.manyFolders()
        val source = newSource()
        show(source)
        waitFor("Folders to turn live") { source.foldersOffer() is ViewOffer.Live }

        rule.onNodeWithText("Folders").performClick()
        waitFor("the music folder rows") { shown("Music") && shown("Podcasts") }
        rule.onAllNodesWithText("Rock").assertCountEquals(0)

        rule.onNodeWithText("Podcasts").performClick()
        waitFor("the folder's entries") { shown("Pod") }
        rule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
    }

    @Test
    fun `on a server whose folders repeat Artists the chip greys in place, states why, and never navigates`() {
        val source = newSource()
        show(source)
        waitFor("the folders check to grey Folders") { source.foldersOffer() is ViewOffer.Greyed }

        rule.onNodeWithText("Folders").performClick()
        waitFor("the reason") { shown("This server's folders repeat Artists and Albums") }

        assertTrue("no folders root was opened", server.musicFolderRequests().size <= 1 && server.directoryRequests().isEmpty())
        rule.onAllNodesWithText("FOLDERS").assertCountEquals(0)
    }
    private fun openFolders(source: SubsonicLibrarySource, waitForText: String) {
        waitFor("Folders to turn live") { source.foldersOffer() is ViewOffer.Live }
        rule.onNodeWithText("Folders").performClick()
        waitFor("the folders root") { shown(waitForText) }
    }

    /** The rock tree as Play folder queues it: the server sent no path, so every track orders by its title. */
    private val rockTree = listOf("Deep Cut", "Encore", "Rock Anthem", "Rock Ballad")

    @Test
    fun `Play folder and Shuffle folder start the whole tree under a directory, enabled once it is whole, and never navigate`() {
        server.realFolders()
        server.holdsDirectory = "rock"
        val source = newSource()
        show(source)
        openFolders(source, "Rock")

        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory request to reach the server") { server.directoryReached.count == 0L }
        rule.onAllNodesWithContentDescription("Play folder").assertCountEquals(0)
        server.releaseDirectory()
        waitFor("the directory's tracks") { shown("Rock Anthem") }

        rule.onNodeWithText("2 tracks").assertIsDisplayed()
        rule.onNodeWithContentDescription("Play folder").assertIsEnabled()
        rule.onNodeWithContentDescription("Shuffle folder").assertIsEnabled()

        rule.onNodeWithContentDescription("Play folder").performClick()
        waitFor("Play folder to start") { played.size == 1 }
        assertEquals("the whole subtree in file-name order", rockTree, played[0])
        rule.onNodeWithContentDescription("Shuffle folder").performClick()
        waitFor("Shuffle folder to start") { played.size == 2 }
        assertEquals(rockTree.sorted(), played[1].sorted())
        assertTrue("no track tap, no navigation", tapped.isEmpty())
        rule.onNodeWithText("Rock Anthem").assertIsDisplayed()
        rule.onNodeWithText("Band").assertIsDisplayed()
    }

    @Test
    fun `the Folders root offers no Play folder, even with a loose song`() {
        server.realFolders()
        val source = newSource()
        show(source)
        openFolders(source, "Rock")

        rule.onAllNodesWithContentDescription("Play folder").assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Shuffle folder").assertCountEquals(0)
    }

    @Test
    fun `a directory of only subfolders offers Play folder over its tree`() {
        server.realFolders()
        server.directories = server.directories + ("rock" to listOf(FoldersServer.Entry("rock/band", "Band", true, "rock")))
        val source = newSource()
        show(source)
        openFolders(source, "Rock")

        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory") { shown("Band") }
        rule.onNodeWithContentDescription("Play folder").assertIsEnabled()
        rule.onNodeWithContentDescription("Play folder").performClick()

        waitFor("Play folder to start") { played.size == 1 }
        assertEquals(listOf("Deep Cut", "Encore"), played[0])
    }

    @Test
    fun `a directory with nothing in it offers no Play folder`() {
        server.realFolders()
        server.directories = server.directories + ("rock" to emptyList())
        val source = newSource()
        show(source)
        openFolders(source, "Rock")

        rule.onNodeWithText("Rock").performClick()
        waitFor("the empty directory") { server.directoryRequests().isNotEmpty() }
        rule.waitForIdle()

        rule.onAllNodesWithContentDescription("Play folder").assertCountEquals(0)
    }

    @Test
    fun `while the tree is gathered the label counts and both buttons are disabled, then it plays without navigating`() {
        server.realFolders()
        val source = newSource()
        show(source)
        openFolders(source, "Rock")
        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory's tracks") { shown("Rock Anthem") }

        server.holdsDirectory = "rock/band"
        rule.onNodeWithContentDescription("Play folder").performClick()
        waitFor("the gather to reach the subfolder") { server.directoryReached.count == 0L }
        waitFor("the gathering label") { shown("Gathering tracks: 2") }
        rule.onNodeWithContentDescription("Play folder").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Shuffle folder").assertIsNotEnabled()
        assertTrue("nothing plays before the gather ends", played.isEmpty())

        server.releaseDirectory()
        waitFor("Play folder to start") { played.size == 1 }
        assertEquals(rockTree, played[0])
        waitFor("the label to return") { shown("2 tracks") }
        rule.onNodeWithContentDescription("Play folder").assertIsEnabled()
        assertTrue(tapped.isEmpty())
    }

    @Test
    fun `leaving the folder while it gathers cancels the gather and plays nothing`() {
        server.realFolders()
        val source = newSource()
        show(source)
        openFolders(source, "Rock")
        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory's tracks") { shown("Rock Anthem") }

        server.holdsDirectory = "rock/band"
        rule.onNodeWithContentDescription("Play folder").performClick()
        waitFor("the gather to reach the subfolder") { server.directoryReached.count == 0L }
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("the root again") { shown("Jazz") }

        server.releaseDirectory()
        Thread.sleep(700)
        rule.waitForIdle()
        assertTrue("a cancelled gather plays nothing: $played", played.isEmpty())
    }

    @Test
    fun `a fault in the gather plays nothing and shows its cause under the row`() {
        server.realFolders()
        val source = newSource()
        show(source)
        openFolders(source, "Rock")
        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory's tracks") { shown("Rock Anthem") }
        server.directories = server.directories - "rock/band"
        val cause = (kotlinx.coroutines.runBlocking { source.folderTreeTracks("dir:rock") {} }
            as com.voxmachinaaudio.player.network.library.FolderTreeResult.Failed).cause

        rule.onNodeWithContentDescription("Play folder").performClick()

        waitFor("the cause line") { shown(cause) }
        assertTrue(played.isEmpty())
        rule.onNodeWithContentDescription("Play folder").assertIsEnabled()
        rule.onNodeWithText("Rock Anthem").assertIsDisplayed()
    }

    @Test
    fun `a tree with no tracks says so under the row, politely, and plays nothing`() {
        server.realFolders()
        server.directories = server.directories + ("rock" to listOf(FoldersServer.Entry("rock/band", "Band", true, "rock"))) + ("rock/band" to emptyList())
        val source = newSource()
        show(source)
        openFolders(source, "Rock")
        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory") { shown("Band") }

        rule.onNodeWithContentDescription("Play folder").performClick()

        waitFor("the notice") { shown("No tracks in this folder") }
        rule.onNode(
            hasText("No tracks in this folder") and
                androidx.compose.ui.test.SemanticsMatcher.expectValue(
                    androidx.compose.ui.semantics.SemanticsProperties.LiveRegion,
                    androidx.compose.ui.semantics.LiveRegionMode.Polite,
                ),
        ).assertExists()
        assertTrue(played.isEmpty())
        rule.onNodeWithContentDescription("Play folder").assertIsEnabled()
    }

    @Test
    fun `Play folder queues the whole nested tree in file-name order, whatever the titles, depth or sort shown, and Shuffle queues the same set`() {
        server.realFolders()
        server.directories = mapOf(
            "rock" to listOf(
                FoldersServer.Entry("rock/b", "Bravo", true, "rock"),
                FoldersServer.Entry("rock/a", "Alpha", true, "rock"),
                FoldersServer.Entry("r1", "Zulu Title", false, "rock", path = "rock/charlie.flac"),
                FoldersServer.Entry("r2", "Alpha Title", false, "rock", path = "rock/Bravo.flac"),
            ),
            "rock/a" to listOf(
                FoldersServer.Entry("a1", "Mike Title", false, "rock/a", path = "rock/a/alpha.flac"),
                FoldersServer.Entry("a2", "Echo Title", false, "rock/a", path = "rock/a/echo.flac"),
            ),
            "rock/b" to listOf(FoldersServer.Entry("b1", "Yankee Title", false, "rock/b", path = "rock/b/Delta.flac")),
        )
        val source = newSource()
        show(source)
        openFolders(source, "Rock")
        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory") { shown("Alpha") && shown("Bravo") && shown("Alpha Title") }

        rule.onNodeWithContentDescription("Play folder").performClick()
        waitFor("Play folder to start") { played.size == 1 }
        // Leaf file names, case-insensitive and across directories: alpha, Bravo, charlie, Delta, echo.
        assertEquals(
            listOf("Mike Title", "Alpha Title", "Zulu Title", "Yankee Title", "Echo Title"),
            played[0],
        )

        rule.onNodeWithContentDescription("Shuffle folder").performClick()
        waitFor("Shuffle folder to start") { played.size == 2 }
        assertEquals(played[0].sorted(), played[1].sorted())
        assertEquals("no track is dropped or doubled", 5, played[1].size)
    }

    @Test
    fun `Play folder orders a track the server gave no path for by its title, among the file names`() {
        server.realFolders()
        server.directories = mapOf(
            "rock" to listOf(
                FoldersServer.Entry("r1", "Charlie", false, "rock", path = "rock/delta.flac"),
                FoldersServer.Entry("r2", "Echo", false, "rock", path = "rock/bravo.flac"),
                FoldersServer.Entry("r3", "Alpha", false, "rock"),
            ),
        )
        val source = newSource()
        show(source)
        openFolders(source, "Rock")
        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory") { shown("Charlie") }

        rule.onNodeWithContentDescription("Play folder").performClick()
        waitFor("Play folder to start") { played.size == 1 }

        // Keys: Alpha (title), bravo.flac, delta.flac.
        assertEquals(listOf("Alpha", "Echo", "Charlie"), played[0])
    }

    private val viewSortCalls = mutableListOf<BrowseSort>()
    private val folderSortCalls = mutableListOf<BrowseSort>()

    private fun showSorted(source: SubsonicLibrarySource, viewSort: BrowseSort, folderSort: BrowseSort = BrowseSort.TITLE) {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = "0",
                onBack = {},
                onNetworkTrackTap = { track, _, _, _ -> tapped += track.title },
                onPlayTracks = { _, all: List<NetworkTrack>, _ -> played += all.map { it.title } },
                initialSortMode = viewSort,
                onSortModeChange = { viewSortCalls += it },
                initialFolderSortMode = folderSort,
                onFolderSortModeChange = { folderSortCalls += it },
                initialViewMode = LibraryViewMode.ALBUMS,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
            )
        }
        rule.waitForIdle()
    }

    private fun top(text: String) = rule.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top

    @Test
    fun `a folder reads its own sort, Title by default, whatever sort the views hold`() {
        server.realFolders()
        server.directories = server.directories + ("rock" to listOf(
            FoldersServer.Entry("t-z", "Zulu", false, "rock"),
            FoldersServer.Entry("t-a", "Alpha", false, "rock"),
            FoldersServer.Entry("t-m", "Mike", false, "rock"),
        ))
        val source = newSource()
        showSorted(source, viewSort = BrowseSort.ARTIST)
        openFolders(source, "Rock")
        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory's tracks") { shown("Zulu") }

        assertTrue("the chip reads Title", shown("Title"))
        rule.onAllNodesWithText("Default").assertCountEquals(0)
        assertTrue("Alpha above Mike above Zulu", top("Alpha") < top("Mike") && top("Mike") < top("Zulu"))
        rule.onNodeWithContentDescription("Play folder").performClick()
        waitFor("Play folder to start") { played.size == 1 }
        assertEquals("Play folder orders by file name; with no path, by title", listOf("Alpha", "Mike", "Zulu"), played[0])
    }

    @Test
    fun `a stored folder sort the songs cannot honor falls back to Title for order and chip, never Default`() {
        server.realFolders()
        // No song here carries a track number or a date, so Track and Oldest are pruned.
        server.directories = server.directories + ("rock" to listOf(
            FoldersServer.Entry("t-z", "Zulu", false, "rock"),
            FoldersServer.Entry("t-a", "Alpha", false, "rock"),
            FoldersServer.Entry("t-m", "Mike", false, "rock"),
        ))
        val source = newSource()
        showSorted(source, viewSort = BrowseSort.ServerDefault, folderSort = BrowseSort.TRACK)
        openFolders(source, "Rock")
        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory's tracks") { shown("Zulu") }

        assertTrue("the chip reads Title", shown("Title"))
        rule.onAllNodesWithText("Default").assertCountEquals(0)
        rule.onAllNodesWithText("Track").assertCountEquals(0)
        assertTrue("Alpha above Mike above Zulu", top("Alpha") < top("Mike") && top("Mike") < top("Zulu"))
    }

    @Test
    fun `subfolders always list in name order`() {
        server.realFolders()
        server.directories = server.directories + ("rock" to listOf(
            FoldersServer.Entry("rock/z", "Zed", true, "rock"),
            FoldersServer.Entry("rock/a", "Alpha", true, "rock"),
            FoldersServer.Entry("rock/m", "Mid", true, "rock"),
        ))
        val source = newSource()
        showSorted(source, viewSort = BrowseSort.ServerDefault, folderSort = BrowseSort.ALBUM)
        openFolders(source, "Rock")
        rule.onNodeWithText("Rock").performClick()
        waitFor("the subfolders") { shown("Zed") && shown("Alpha") && shown("Mid") }

        assertTrue(top("Alpha") < top("Mid") && top("Mid") < top("Zed"))
    }

    @Test
    fun `a choice made in a folder is the folder's, never the views'`() {
        server.realFolders()
        val source = newSource()
        showSorted(source, viewSort = BrowseSort.ServerDefault)
        openFolders(source, "Rock")
        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory's tracks") { shown("Rock Anthem") }

        rule.onNodeWithContentDescription("Sort options").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("Default").assertCountEquals(0)
        rule.onAllNodesWithText("Album").onLast().performClick()
        rule.waitForIdle()

        assertEquals(listOf(BrowseSort.ALBUM), folderSortCalls)
        assertTrue("the views' sort was not touched: $viewSortCalls", viewSortCalls.isEmpty())
        assertTrue("the chip now reads Album", shown("Album"))

        // Switching to a view shows that view's own sort, not the folder's.
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("the folders root") { shown("Jazz") }
        rule.onNodeWithText("Albums").performClick()
        waitFor("the Albums view") { shown("Default") }
        rule.onAllNodesWithText("Album").assertCountEquals(0)
        assertTrue("still untouched: $viewSortCalls", viewSortCalls.isEmpty())
    }

    @Test
    fun `a choice made on the views leaves a folder's sort alone`() {
        server.realFolders()
        val source = newSource()
        showSorted(source, viewSort = BrowseSort.ServerDefault, folderSort = BrowseSort.ALBUM)
        waitFor("Folders to turn live") { source.foldersOffer() is ViewOffer.Live }

        rule.onNodeWithContentDescription("Sort options").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("Recent").onLast().performClick()
        rule.waitForIdle()
        assertTrue("the views' sort was chosen: $viewSortCalls", viewSortCalls.isNotEmpty())
        assertTrue("the folder's sort was not touched: $folderSortCalls", folderSortCalls.isEmpty())

        rule.onNodeWithText("Folders").performClick()
        waitFor("the folders root") { shown("Rock") }
        rule.onNodeWithText("Rock").performClick()
        waitFor("the directory") { shown("Rock Anthem") }
        assertTrue("the folder still reads its own Album", shown("Album"))
        rule.onAllNodesWithText("Title").assertCountEquals(0)
    }

    @Test
    fun `a drill opens the directory at its top and Back opens the parent at its top`() {
        server.realFolders()
        val dirs = (0 until 60).map { "d%02d".format(it) }
        server.indexEntries = mapOf("1" to dirs.map { it to "Dir ${it.removePrefix("d")}" })
        server.looseSongs = emptyMap()
        server.shortcuts = emptyMap()
        server.directories = mapOf(
            "d55" to (0 until 60).map { FoldersServer.Entry("t%02d".format(it), "Song %02d".format(it), false, "d55") },
        )
        val theList = androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.CollectionInfo)
        val source = newSource()
        show(source)
        openFolders(source, "Dir 00")

        rule.onNode(theList).performScrollToNode(hasText("Dir 55"))
        waitFor("Dir 55 on screen") { shown("Dir 55") }
        rule.onNodeWithText("Dir 55").performClick()
        waitFor("the directory at its top") { shown("Song 00") }

        rule.onNode(theList).performScrollToNode(hasText("Song 59"))
        waitFor("the last song on screen") { shown("Song 59") }
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("the parent at its top") { shown("Dir 00") }
        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
    }
}
