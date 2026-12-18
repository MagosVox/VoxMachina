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
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * A [PlexLibrarySource] over a [PlexLibraryServer], with its credential registered. Roots, rows
 * and search ids are always taken from what the source itself offers and emits (its view offers,
 * its rows, its search id), never spelled out here.
 */
internal class PlexSourceHarness(
    val serverId: String = "plex-views-server",
    witnessDao: NetworkTrackWitnessDao? = null,
    http: OkHttpClient = OkHttpClient(),
    val dossier: FakeServerEndpointDossierDao? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val fake = PlexLibraryServer()
    val source: PlexLibrarySource
    private val http: OkHttpClient

    init {
        val host = fake.start()
        this.http = http
        val client = PlexApiClient(host, http)
        source = PlexLibrarySource(client, serverId, "Test Plex Server", witnessDao = witnessDao, dossierDao = dossier, probeScope = scope)
        CredentialProviderRegistry.register(
            serverId,
            PlexCredentialProvider(PlexAccountApiClient(), PlexClientIdentity("device-1", "Pixel", "14", "1.0"), PlexCredentialShape.Opaque("tok-1")),
        )
    }

    /** Stops the server; fails when a hub search, an `allLeaves` or an `artist.id` request was made. */
    fun stop() {
        try {
            fake.release()
            assertTrue("a forbidden request was made: ${fake.forbiddenRequests().map { it.path }}", fake.forbiddenRequests().isEmpty())
        } finally {
            scope.cancel()
            CredentialProviderRegistry.resetForTest()
            fake.stop()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    /** The offers; they are live from construction. */
    fun settledOffers(): Map<LibraryViewMode, ViewOffer> = source.browseViews().value

    /** The root container id this source offers for [view] once its offers settle; fails if the view is not live. */
    fun root(view: LibraryViewMode): String =
        (settledOffers()[view] as? ViewOffer.Live)?.rootContainerId
            ?: error("$view is not live: ${source.browseViews().value[view]}")

    suspend fun collect(
        containerId: String,
        pageSize: Int = 500,
        sort: BrowseSort = BrowseSort.ServerDefault,
    ): List<BrowsePageResult> = source.browseTracks(containerId, pageSize, sort).toList()

    /** The id of the row titled [title] on the listing [containerId]. */
    suspend fun rowId(containerId: String, title: String, pageSize: Int = 500): String =
        collect(containerId, pageSize).containers().firstOrNull { it.title == title }?.id
            ?: error("no row titled $title on $containerId")
}

/** Every container row the flow emitted, in order, from its pages only. */
internal fun List<BrowsePageResult>.pageContainers(): List<NetworkContainer> =
    filterIsInstance<BrowsePageResult.Page>().flatMap { it.containers }

/** Every track the flow emitted, in order, from its pages only. */
internal fun List<BrowsePageResult>.pageTracks(): List<NetworkTrack> =
    filterIsInstance<BrowsePageResult.Page>().flatMap { it.tracks }

/** The container rows a collector holding this flow would end with: the pages, replaced by a partial result if one ends the flow. */
internal fun List<BrowsePageResult>.containers(): List<NetworkContainer> =
    (last() as? BrowsePageResult.PartialWithError)?.containers ?: pageContainers()

/** The tracks a collector holding this flow would end with. */
internal fun List<BrowsePageResult>.tracks(): List<NetworkTrack> =
    (last() as? BrowsePageResult.PartialWithError)?.tracks ?: pageTracks()

/** Asserts the flow has exactly one terminal result and that it is the last element; returns it. */
internal fun List<BrowsePageResult>.oneTerminal(): BrowsePageResult {
    val terminals = filter { it !is BrowsePageResult.Page }
    assertEquals("exactly one terminal in $this", 1, terminals.size)
    assertTrue("the terminal is last", last() === terminals.single())
    return terminals.single()
}

internal fun List<BrowsePageResult>.completed(): BrowsePageResult.Completed = oneTerminal() as BrowsePageResult.Completed

internal fun List<BrowsePageResult>.partial(): BrowsePageResult.PartialWithError = oneTerminal() as BrowsePageResult.PartialWithError

/** Two artists, three albums and four songs in section 1, and one audio playlist. */
internal fun PlexLibraryServer.musicFixture() {
    val lib = library
    lib.artists = listOf(
        PlexLibraryServer.Artist("ar1", "Zed Performer"),
        PlexLibraryServer.Artist("ar3", "Alpha Band"),
    )
    lib.albums = listOf(
        PlexLibraryServer.Album("al1", "First", "ar1", "Zed Performer"),
        PlexLibraryServer.Album("al2", "Second", "ar1", "Zed Performer"),
        PlexLibraryServer.Album("al3", "Third", "ar3", "Alpha Band"),
    )
    lib.setSongs(
        listOf(
            PlexLibraryServer.Song("s1", "Opening", albumId = "al1", album = "First", artistId = "ar1", artist = "Zed Performer", disc = 1, track = 1),
            PlexLibraryServer.Song("s2", "Closing", albumId = "al1", album = "First", artistId = "ar1", artist = "Zed Performer", disc = 1, track = 2),
            PlexLibraryServer.Song("s3", "Other", albumId = "al2", album = "Second", artistId = "ar1", artist = "Zed Performer", disc = 1, track = 1),
            PlexLibraryServer.Song("s4", "Third Song", albumId = "al3", album = "Third", artistId = "ar3", artist = "Alpha Band", disc = 1, track = 1),
        ),
    )
    playlists = listOf("p1" to "Evening")
}

/** A second music section holding one artist, one album and two songs, beside section 1 of [musicFixture]. */
internal fun PlexLibraryServer.secondSection() {
    sections = listOf(
        PlexLibraryServer.Section("1", "Music"),
        PlexLibraryServer.Section("2", "Live Sets", "artist"),
        PlexLibraryServer.Section("9", "Films", "movie"),
    )
    val live = PlexLibraryServer.Library(
        artists = listOf(PlexLibraryServer.Artist("ar9", "Gig Band")),
        albums = listOf(PlexLibraryServer.Album("al9", "Gigs", "ar9", "Gig Band")),
    )
    live.setSongs(
        listOf(
            PlexLibraryServer.Song("g1", "Encore", albumId = "al9", album = "Gigs", artistId = "ar9", artist = "Gig Band", disc = 1, track = 1),
            PlexLibraryServer.Song("g2", "Soundcheck", albumId = "al9", album = "Gigs", artistId = "ar9", artist = "Gig Band", disc = 1, track = 2),
        ),
    )
    libraries = libraries + ("2" to live)
}

/** Waits (real time) until [what] holds, for the checks that settle off the caller's thread. */
internal fun awaitTrue(what: String, seconds: Long = 15, done: () -> Boolean) {
    val deadline = System.nanoTime() + seconds * 1_000_000_000L
    while (!done() && System.nanoTime() < deadline) Thread.sleep(20)
    assertTrue("timed out waiting for $what", done())
}
