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


package com.voxmachinaaudio.player.ui.viewmodel

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.FolderTreeResult
import com.voxmachinaaudio.player.network.subsonic.FoldersServer
import com.voxmachinaaudio.player.network.subsonic.PagedSongsServer
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Time of a 10,000-song Tracks sweep and of a 10,000-song folder-tree walk when the network
 * track witness rows are written to a real in-memory Room database. A JVM/Robolectric desktop
 * measurement, not a phone figure. The figures are printed to the test output; the
 * assertions are the song counts and the number of witness rows written.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TracksSweepWitnessWriteBenchTest {

    private val serverId = "bench-server"
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        CredentialProviderRegistry.resetForTest()
        Dispatchers.resetMain()
    }

    private fun sweep(host: String, witnessDao: NetworkTrackWitnessDao?, songCount: Int): Long {
        CredentialProviderRegistry.register(
            serverId, SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        val dossier = FakeServerEndpointDossierDao()
        runBlocking {
            dossier.recordWitness(
                serverId = serverId, lane = ServerLane.SUBSONIC, endpointClass = "subsonic-search3-paged",
                serverVersionOrBuild = null, rangeSupported = true,
                attestationSource = AttestationSource.LIVE_PROBE, attestedAtMs = 1L,
            )
        }
        val http = OkHttpClient()
        val source = SubsonicLibrarySource(
            SubsonicApiClient(host, http), serverId, "Bench", dossierDao = dossier, witnessDao = witnessDao,
        )
        val start = System.nanoTime()
        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, SubsonicLibrarySource.TRACKS_CONTAINER_ID)
        val state = runBlocking {
            withTimeout(300_000) { vm.browseState.first { it.isComplete || it.error != null || it.hasPartialResults } }
        }
        val millis = (System.nanoTime() - start) / 1_000_000
        assertEquals(songCount, state.tracks.size)
        assertTrue("sweep ended complete: error=${state.error}", state.isComplete)
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        return millis
    }

    private fun report(label: String, millis: Long, songs: Int) =
        println("WITNESS-BENCH (JVM/Robolectric desktop, not a phone) $label: $millis ms, %.3f ms/song".format(millis.toDouble() / songs))

    private fun witnessRows(): Int = runBlocking { db.networkTrackWitnessDao().allForServer(serverId).size }

    @Test
    fun `a 10000-song sweep with and without the real witness DAO writes one witness row per song`() {
        val songCount = 10_000
        val songs = PagedSongsServer(
            total = songCount,
            titleOf = { "Track %06d - Movement in the Key of %d, Live at the Hall".format(it, it % 24) },
            artistOf = { "Artist Number %04d and Company".format(it % 2_000) },
            albumOf = { "Album Title %05d (Deluxe Edition)".format(it / 12) },
        )
        val host = songs.start()
        val witnessDao = db.networkTrackWitnessDao()
        try {
            val noDao1 = sweep(host, null, songCount)
            report("(b1) sweep, no witness DAO (first, cold JIT)", noDao1, songCount)
            val withDao = sweep(host, witnessDao, songCount)
            report("(a) sweep, real witness DAO, empty table", withDao, songCount)
            assertEquals("one witness row per swept song", songCount, witnessRows())
            val revisit = sweep(host, witnessDao, songCount)
            report("(c) second sweep, real witness DAO, table already populated", revisit, songCount)
            assertEquals("a revisit adds no row", songCount, witnessRows())
            val noDao2 = sweep(host, null, songCount)
            report("(b2) sweep, no witness DAO (last, warm JIT)", noDao2, songCount)
        } finally {
            songs.stop()
        }
    }

    @Test
    fun `a 10000-song folder tree walk with the real witness DAO`() {
        val dirs = 500
        val perDir = 20
        val server = FoldersServer()
        server.indexEntries = mapOf("1" to (0 until dirs).map { "d$it" to "Dir $it" })
        server.looseSongs = emptyMap()
        server.directories = (0 until dirs).associate { d ->
            "d$d" to (0 until perDir).map { FoldersServer.Entry("t$d-$it", "Song $d-$it", false, "d$d") }
        }
        val host = server.start()
        CredentialProviderRegistry.register(
            serverId, SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
        val http = OkHttpClient()
        try {
            val witnessDao = db.networkTrackWitnessDao()
            fun walk(dao: NetworkTrackWitnessDao?): Long {
                val source = SubsonicLibrarySource(SubsonicApiClient(host, http), serverId, "Bench", witnessDao = dao)
                val start = System.nanoTime()
                val result = runBlocking {
                    source.folderTreeTracks("${SubsonicLibrarySource.MUSIC_FOLDER_PREFIX}1") { }
                }
                val millis = (System.nanoTime() - start) / 1_000_000
                assertEquals(dirs * perDir, (result as FolderTreeResult.Tracks).tracks.size)
                return millis
            }
            report("(d0) folderTreeTracks 10k, no DAO", walk(null), dirs * perDir)
            report("(d1) folderTreeTracks 10k, real DAO, empty table", walk(witnessDao), dirs * perDir)
            assertEquals("one witness row per walked song", dirs * perDir, witnessRows())
            report("(d2) folderTreeTracks 10k, real DAO, populated", walk(witnessDao), dirs * perDir)
            assertEquals("a second walk adds no row", dirs * perDir, witnessRows())
            report("(d0b) folderTreeTracks 10k, no DAO (warm)", walk(null), dirs * perDir)
        } finally {
            http.dispatcher.executorService.shutdown()
            server.stop()
        }
    }
}
