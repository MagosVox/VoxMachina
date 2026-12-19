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

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.ViewOffer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Plex source's view offers are fixed from construction: Albums, Album Artists and Tracks are live
 * at their own roots with no network work. The root decides, when it is browsed, whether the server has
 * one music section (the view directly) or several (one row per section), and the answers the screen
 * reads for that root follow what the root learned.
 */
class PlexLibrarySourceOffersTest {

    private lateinit var h: PlexSourceHarness
    private val fake get() = h.fake
    private val source get() = h.source
    private val three = listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)

    @Before
    fun setUp() {
        h = PlexSourceHarness()
        fake.musicFixture()
    }

    @After
    fun tearDown() = h.stop()

    private fun sectionAsks() = fake.requests.count { it.pathOnly() == "/library/sections" }

    @Test
    fun `the three views are live at their own roots from construction, and asking for the offers starts no network work`() {
        val offers = source.browseViews().value
        assertEquals(ViewOffer.Live("0"), offers[LibraryViewMode.ALBUMS])
        assertEquals(ViewOffer.Live("albumartists"), offers[LibraryViewMode.ALBUM_ARTISTS])
        assertEquals(ViewOffer.Live("tracks"), offers[LibraryViewMode.TRACKS])
        assertEquals(ViewOffer.Greyed(GreyedReason.NO_PERFORMER_ROLES), offers[LibraryViewMode.ARTISTS])
        assertTrue(offers[LibraryViewMode.FOLDERS] is ViewOffer.Greyed)
        println("PLEX-FOLDERS-OFFER: ${offers[LibraryViewMode.FOLDERS]}")
        assertTrue("no offer is being checked, so no host has anything to wait on", offers.values.none { it is ViewOffer.Checking })
        Thread.sleep(200)
        assertEquals("no section list was read", 0, fake.requests.size)
        assertEquals("the same offers on every call", offers, source.browseViews().value)
        assertEquals(0, fake.requests.size)
    }

    @Test
    fun `each view root browse reads the section list once, and nothing else reads it`() = runBlocking<Unit> {
        for (view in three) {
            fake.requests.clear()
            h.collect(h.root(view)).completed()
            assertEquals("$view: one read per root browse", 1, sectionAsks())
        }
        fake.requests.clear()
        h.collect(PlexLibrarySource.ALBUM_PREFIX + "al1").completed()
        assertEquals("an album page reads no section list", 0, sectionAsks())
    }

    @Test
    fun `one music section shows each view directly, with a movie section beside it never offered`() = runBlocking<Unit> {
        fake.sections = listOf(PlexLibraryServer.Section("1", "Music"), PlexLibraryServer.Section("9", "Films", "movie"))
        assertEquals(listOf("First", "Second", "Third"), h.collect("0").containers().filterNot { source.isPlaylistsContainer(it.id) }.map { it.title })
        assertEquals(4, h.collect("tracks").tracks().size)
        assertEquals(listOf("Zed Performer", "Alpha Band"), h.collect("albumartists").containers().filterNot { source.isPlaylistsContainer(it.id) }.map { it.title })
        assertEquals(ContainersHeader.ALBUMS, source.containersHeader("0"))
    }

    @Test
    fun `several music sections make each root list one row per section, and the answers for it follow`() = runBlocking<Unit> {
        fake.secondSection()
        val before = source.answersRevision().value
        assertEquals("one section assumed until a root says otherwise", ContainersHeader.ALBUMS, source.containersHeader("0"))
        assertEquals(setOf(BrowseSort.TITLE, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT), source.sortCapabilities("0"))

        for (view in three) {
            val root = h.root(view)
            val results = h.collect(root)
            assertEquals("$view: one row per music section", listOf("Music", "Live Sets"), results.containers().filterNot { source.isPlaylistsContainer(it.id) }.map { it.title })
            assertEquals("$view: the playlists row is pinned first", "Server Playlists", results.pageContainers().first().title)
            assertTrue("$view: no song", results.tracks().isEmpty())
            results.completed()
            assertEquals("$view: LIBRARIES header", ContainersHeader.LIBRARIES, source.containersHeader(root))
            assertEquals("$view: no server sort", emptySet<BrowseSort>(), source.sortCapabilities(root))
            assertEquals("$view: no phone sort", emptySet<BrowseSort>(), source.clientSortCapabilities(root))
            assertEquals("$view: not gathered", null, source.gatheredSort(root))
        }
        assertTrue("the revision changed once the root learned it", source.answersRevision().value > before)
        assertTrue("no listing was asked of any section", fake.requests.none { it.pathOnly().endsWith("/all") })
    }

    @Test
    fun `the answers return to the view's own when a later browse finds one section again`() = runBlocking<Unit> {
        fake.secondSection()
        h.collect("0").completed()
        assertEquals(ContainersHeader.LIBRARIES, source.containersHeader("0"))
        val severalRevision = source.answersRevision().value

        fake.sections = listOf(PlexLibraryServer.Section("1", "Music"))
        h.collect("0").completed()

        assertEquals(ContainersHeader.ALBUMS, source.containersHeader("0"))
        assertEquals(setOf(BrowseSort.TITLE, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT), source.sortCapabilities("0"))
        assertTrue(source.answersRevision().value > severalRevision)
    }

    @Test
    fun `a browse that finds one section leaves the revision alone`() = runBlocking<Unit> {
        val before = source.answersRevision().value
        h.collect("0").completed()
        h.collect("tracks").completed()
        assertEquals(before, source.answersRevision().value)
    }

    @Test
    fun `no music section completes each root empty with the playlists row, and the offers stay live`() = runBlocking<Unit> {
        fake.sections = listOf(PlexLibraryServer.Section("9", "Films", "movie"))
        val results = h.collect("0")
        assertEquals(listOf("Server Playlists"), results.containers().map { it.title })
        results.completed()
        assertEquals(ViewOffer.Live("0"), source.browseViews().value[LibraryViewMode.ALBUMS])
    }

    @Test
    fun `a fault reading the sections ends the root browse in an error and leaves the offers live, the next browse asking again`() = runBlocking<Unit> {
        fake.failWhen = { it.pathOnly() == "/library/sections" }
        val failed = h.collect("0")
        assertTrue(failed.oneTerminal() is BrowsePageResult.Error)
        assertEquals(ViewOffer.Live("0"), source.browseViews().value[LibraryViewMode.ALBUMS])
        assertNotEquals("a fault is no section answer", ContainersHeader.LIBRARIES, source.containersHeader("0"))

        fake.failWhen = null
        h.collect("0").completed()
        assertEquals(2, sectionAsks())
    }

    @Test
    fun `Folders and Artists are greyed from the first call, never checking`() {
        val first = source.browseViews().value
        assertEquals(ViewOffer.Greyed(GreyedReason.NO_PERFORMER_ROLES), first[LibraryViewMode.ARTISTS])
        assertTrue(first[LibraryViewMode.FOLDERS] is ViewOffer.Greyed)
    }

    @Test
    fun `a Jellyfin source never waits, whatever its offers`() {
        val jf = JellyfinLibrarySource(JellyfinApiClient("http://localhost:1", OkHttpClient()), "jf", "Jellyfin")
        assertTrue(jf.browseViews().value.values.none { it is ViewOffer.Checking })
    }
}
