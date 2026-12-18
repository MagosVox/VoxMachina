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

import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import com.voxmachinaaudio.player.network.VoxNetworkModule
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * An album page lists its songs in disc, then track number (missing last), then title order, as the
 * local album page, whatever order the server sent and whatever sort the listener holds elsewhere.
 */
class SubsonicLibrarySourceAlbumOrderTest {

    private val serverId = "album-order-server"
    private var server = ArtistsServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        // Let any download probe finish before its server goes, so no call outlives this class.
        val deadline = System.nanoTime() + 5_000_000_000L
        while (VoxNetworkModule.probeClient.dispatcher.runningCallsCount() > 0 && System.nanoTime() < deadline) Thread.sleep(10)
        scope.cancel()
        CredentialProviderRegistry.resetForTest()
        server.stop()
    }

    private fun song(title: String, track: Int?, disc: Int?) =
        ArtistsServer.Song("s-$title", title, listOf("a1"), listOf("Artist"), album = "Box", track = track, disc = disc)

    private fun titlesOf(songs: List<ArtistsServer.Song>, sort: BrowseSort = BrowseSort.ServerDefault): List<String> = runBlocking {
        server.songs = songs
        val host = server.start()
        CredentialProviderRegistry.register(serverId, SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host))
        val source = SubsonicLibrarySource(
            SubsonicApiClient(host, OkHttpClient()), serverId, "Album Server",
            dossierDao = FakeServerEndpointDossierDao(), probeScope = scope,
        )
        source.browseTracks("album:al-Box", 500, sort).toList()
            .filterIsInstance<BrowsePageResult.Page>().flatMap { it.tracks }.map { it.title }
    }

    @Test
    fun `a multi-disc album lists disc one then disc two, each in track order`() {
        val titles = titlesOf(
            listOf(song("D2T2", 2, 2), song("D1T2", 2, 1), song("D2T1", 1, 2), song("D1T1", 1, 1)),
        )

        assertEquals(listOf("D1T1", "D1T2", "D2T1", "D2T2"), titles)
    }

    @Test
    fun `a song with no track number follows the numbered ones, by title`() {
        val titles = titlesOf(listOf(song("Zeta", null, 1), song("Second", 2, 1), song("alpha", null, 1), song("First", 1, 1)))

        assertEquals(listOf("First", "Second", "alpha", "Zeta"), titles)
    }

    @Test
    fun `a null, zero or negative disc counts as disc one`() {
        val titles = titlesOf(
            listOf(song("Disc2", 1, 2), song("NullDisc", 2, null), song("ZeroDisc", 1, 0), song("NegDisc", 3, -1)),
        )

        assertEquals(listOf("ZeroDisc", "NullDisc", "NegDisc", "Disc2"), titles)
    }

    @Test
    fun `equal disc and track fall to title order ignoring case`() {
        val titles = titlesOf(listOf(song("beta", 1, 1), song("Alpha", 1, 1), song("Gamma", 1, 1)))

        assertEquals(listOf("Alpha", "beta", "Gamma"), titles)
    }

    @Test
    fun `a sort held from elsewhere does not reorder an album page`() {
        // The held sort reaches the lane as the browse sort; every one leaves the album's own order.
        for (sort in listOf(BrowseSort.ServerDefault, BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)) {
            server.stop()
            server = ArtistsServer()
            assertEquals("sort $sort", listOf("D1T1", "D2T1"), titlesOf(listOf(song("D2T1", 1, 2), song("D1T1", 1, 1)), sort))
        }
    }

    @Test
    fun `an album page offers no sort at either tier`() {
        val host = server.start()
        CredentialProviderRegistry.register(serverId, SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host))
        val source = SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), serverId, "Album Server")

        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities("album:al-Box"))
        assertEquals(emptySet<BrowseSort>(), source.clientSortCapabilities("album:al-Box"))
    }
}
