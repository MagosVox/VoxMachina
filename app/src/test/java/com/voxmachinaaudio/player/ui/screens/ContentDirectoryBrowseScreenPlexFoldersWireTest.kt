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

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.FolderRow.Dir
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.FolderRow.File
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Song
import com.voxmachinaaudio.player.network.plex.PlexSourceHarness
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The real server-browse screen over the real Plex source and a mock file tree, through the Folders
 * chip: Checking, then Live; a folder, a subfolder, Play folder queueing the subtree in file-name
 * order; and the chip greyed in place, with its reason, when the server's `/folder` is refused or faults.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenPlexFoldersWireTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val dao = FakeServerEndpointDossierDao()
    private val h = PlexSourceHarness(serverId = "plex-folders-wire", dossier = dao)
    private val fake get() = h.fake
    private val played = mutableListOf<List<String>>()
    private val tapped = mutableListOf<String>()

    @After
    fun tearDown() = h.stop()

    private fun song(name: String, dir: String, title: String) =
        Song(id = "id-$title", title = title, file = "$dir/$name", partKey = "/library/parts/$name/1/file.flac")

    private fun tree() {
        fake.folderTree = mapOf(
            "1" to mapOf(
                "" to listOf(Dir("/m/Rock", "Rock"), File(song("zz.flac", "/m", "Loose Song"))),
                "/m/Rock" to listOf(
                    Dir("/m/Rock/Live", "Live"),
                    File(song("charlie.flac", "/m/Rock", "Zulu Title")),
                    File(song("Bravo.flac", "/m/Rock", "Alpha Title")),
                ),
                "/m/Rock/Live" to listOf(
                    File(song("echo.flac", "/m/Rock/Live", "Echo Title")),
                    File(song("alpha.flac", "/m/Rock/Live", "Mike Title")),
                ),
            ),
        )
    }

    private fun show() {
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = h.source,
                rootContainerId = "0",
                onBack = {},
                onNetworkTrackTap = { track, _, _, _ -> tapped += track.title },
                onPlayTracks = { _, all: List<NetworkTrack>, _ -> played += all.map { it.title } },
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

    private fun foldersOffer() = h.source.browseViews().value[LibraryViewMode.FOLDERS]

    @Test
    fun `the Folders chip is checking, then live, and opens the root, a folder and its subfolder`() {
        tree()
        assertEquals(ViewOffer.Checking, foldersOffer())
        show()
        waitFor("Folders to turn live") { foldersOffer() is ViewOffer.Live }

        rule.onNodeWithText("Folders").performClick()
        waitFor("the folders root") { shown("Rock") }
        rule.onNodeWithText("Server Playlists").assertIsDisplayed()
        rule.onNodeWithText("Loose Song", substring = true).assertIsDisplayed()
        rule.onAllNodesWithContentDescription("Play folder").assertCountEquals(0)

        rule.onNodeWithText("Rock").performClick()
        waitFor("the folder") { shown("Live") && shown("Alpha Title", merged = true) }
        waitFor("Play folder enabled") { runCatching { rule.onNodeWithContentDescription("Play folder").assertIsEnabled() }.isSuccess }

        rule.onNodeWithText("Live").performClick()
        waitFor("the subfolder") { shown("Echo Title", merged = true) }
        assertEquals("/m/Rock/Live", fake.folderRequests().last().requestUrl!!.queryParameter("parent"))
        assertTrue("no track was tapped", tapped.isEmpty())
    }

    private fun shown(text: String, merged: Boolean) =
        if (merged) rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() else shown(text)

    @Test
    fun `Play folder queues the subtree by file name, subfolder songs among their parents`() {
        tree()
        show()
        waitFor("Folders to turn live") { foldersOffer() is ViewOffer.Live }
        rule.onNodeWithText("Folders").performClick()
        waitFor("the folders root") { shown("Rock") }
        rule.onNodeWithText("Rock").performClick()
        waitFor("the folder") { shown("Alpha Title", merged = true) }
        waitFor("Play folder enabled") { runCatching { rule.onNodeWithContentDescription("Play folder").assertIsEnabled() }.isSuccess }

        rule.onNodeWithContentDescription("Play folder").performClick()
        waitFor("Play folder to start") { played.size == 1 }

        // File names, case-insensitive across the tree: alpha, Bravo, charlie, echo.
        assertEquals(listOf("Mike Title", "Alpha Title", "Zulu Title", "Echo Title"), played[0])
        rule.onNodeWithContentDescription("Shuffle folder").performClick()
        waitFor("Shuffle folder to start") { played.size == 2 }
        assertEquals(played[0].sorted(), played[1].sorted())
        assertTrue("no navigation, no tap", tapped.isEmpty())
    }

    @Test
    fun `a fault on the folder listing greys the Folders chip in place and says nothing of folders`() {
        tree()
        fake.folderStatus = 500
        show()
        waitFor("Folders greyed") { foldersOffer() == ViewOffer.Greyed(com.voxmachinaaudio.player.network.library.GreyedReason.UNANSWERED) }

        rule.onNodeWithText("Folders").performClick()
        rule.waitForIdle()

        rule.onAllNodesWithText("FOLDERS").assertCountEquals(0)
        assertTrue("a greyed chip never reports a pick", tapped.isEmpty())
    }

    private fun refusedGreyChip(status: Int) {
        fake.folderStatus = status
        tree()
        show()
        waitFor("Folders greyed after $status") { foldersOffer() is ViewOffer.Greyed }

        rule.onNodeWithText("Folders").performClick()
        waitFor("the reason after $status") { shown("This server does not list its folders") }
        rule.onAllNodesWithText("FOLDERS").assertCountEquals(0)
        assertTrue(dao.recordedCalls.any { it.rangeSupported == false })
    }

    @Test
    fun `a 403 on the folder listing greys the Folders chip, and its popup reads that the server does not list its folders`() = refusedGreyChip(403)

    @Test
    fun `a 404 on the folder listing greys the Folders chip, and its popup reads that the server does not list its folders`() = refusedGreyChip(404)
}
