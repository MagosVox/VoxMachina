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

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.ViewOffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Folders over a server that sends its ids as bare JSON numbers (Navidrome's music folder ids are).
 * Runs under Robolectric so the JSON reader is Android's own, which reads a number as its text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SubsonicLibrarySourceFoldersNumericIdsTest {

    private val serverId = "folders-numeric-server"
    private val server = FoldersServer().apply { numericIds = true }
    private val dao = FakeServerEndpointDossierDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
        CredentialProviderRegistry.resetForTest()
        server.stop()
    }

    private fun source(): SubsonicLibrarySource {
        val host = server.start()
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        return SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), serverId, "Numeric Server", dossierDao = dao, probeScope = scope)
    }

    private suspend fun SubsonicLibrarySource.collect(id: String) = browseTracks(id, 500, BrowseSort.ServerDefault).toList()

    private fun SubsonicLibrarySource.settledOffer(): ViewOffer {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (browseViews().value[LibraryViewMode.FOLDERS] == ViewOffer.Checking && System.nanoTime() < deadline) Thread.sleep(10)
        return browseViews().value[LibraryViewMode.FOLDERS]!!
    }

    @Test
    fun `numeric index ids that all are artist ids grey Folders`() = runBlocking {
        server.artists = listOf("11" to "Alpha", "12" to "Beta")
        server.indexEntries = mapOf("1" to server.artists)
        val source = source()

        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)

        assertEquals(ViewOffer.Greyed(GreyedReason.FOLDERS_REPEAT_ARTISTS), source.settledOffer())
    }

    @Test
    fun `a numeric index id absent from the artists makes Folders live`() = runBlocking {
        server.artists = listOf("11" to "Alpha", "12" to "Beta")
        server.indexEntries = mapOf("1" to listOf("11" to "Alpha", "901" to "Rock"))
        val source = source()

        source.collect(SubsonicLibrarySource.ROOT_CONTAINER_ID)

        assertEquals(ViewOffer.Live(SubsonicLibrarySource.FOLDERS_CONTAINER_ID), source.settledOffer())
    }

    @Test
    fun `numeric ids walk the root and a directory`() = runBlocking {
        server.indexEntries = mapOf("1" to listOf("101" to "Rock"))
        server.looseSongs = emptyMap()
        server.directories = mapOf(
            "101" to listOf(
                FoldersServer.Entry("102", "Band", true, "101"),
                FoldersServer.Entry("201", "Anthem", false, "101"),
            ),
        )
        val source = source()

        val root = source.collect(SubsonicLibrarySource.FOLDERS_CONTAINER_ID)
        assertEquals(listOf("playlists", "dir:101"), root.filterIsInstance<BrowsePageResult.Page>().flatMap { it.containers }.map { it.id })
        val rock = source.collect("dir:101")
        assertEquals(listOf("dir:102"), rock.filterIsInstance<BrowsePageResult.Page>().flatMap { it.containers }.map { it.id })
        assertEquals(listOf("Anthem"), rock.filterIsInstance<BrowsePageResult.Page>().flatMap { it.tracks }.map { it.title })
        assertTrue(rock.last() is BrowsePageResult.Completed)
    }

    @Test
    fun `numeric music folder ids open each folder's entries`() = runBlocking {
        server.manyFolders()
        val source = source()

        val root = source.collect(SubsonicLibrarySource.FOLDERS_CONTAINER_ID)
        assertEquals(listOf("playlists", "musicfolder:1", "musicfolder:2"), root.filterIsInstance<BrowsePageResult.Page>().flatMap { it.containers }.map { it.id })
        val second = source.collect("musicfolder:2")
        assertEquals(listOf("dir:pod"), second.filterIsInstance<BrowsePageResult.Page>().flatMap { it.containers }.map { it.id })
    }
}
