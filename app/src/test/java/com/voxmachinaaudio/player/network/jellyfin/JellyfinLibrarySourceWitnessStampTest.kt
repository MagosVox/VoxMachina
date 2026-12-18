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

import com.voxmachinaaudio.player.data.db.FakeNetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.data.db.WitnessTier
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Browse-time witness-stamp coverage for [JellyfinLibrarySource] — Rite of
 * the Abiding Name, Gate B ("The Three Witnesses"). `memory/proposed/
 * campaign_rite_of_the_abiding_name.md` §4 Gate B. Sibling of
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySourceWitnessStampTest]
 * — same fixture-then-assert-stamp shape. Exercises the durationSec
 * conversion site specifically (`RunTimeTicks / 10_000_000`, distinct from
 * [JellyfinItem.toNetworkTrack]'s own ms division).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JellyfinLibrarySourceWitnessStampTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: JellyfinApiClient
    private lateinit var witnessDao: FakeNetworkTrackWitnessDao
    private val serverId = "witness-jellyfin-server"
    private val identity = JellyfinDeviceIdentity(deviceModel = "Pixel", deviceId = "device-1", versionName = "1.0")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        apiClient = JellyfinApiClient(server.url("/").toString().removeSuffix("/"), OkHttpClient())
        witnessDao = FakeNetworkTrackWitnessDao()
        CredentialProviderRegistry.register(
            serverId,
            JellyfinCredentialProvider(apiClient, identity, JellyfinCredentialShape.TokenOnly, initialToken = "tok-1"),
        )
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        server.shutdown()
    }

    private fun audioJson(
        id: String = "t1",
        name: String = "Binary Psalm",
        album: String? = "Litanies",
        artist: String? = "Mechanicum",
        indexNumber: Int? = 5,
        runTimeTicks: Long? = 3_000_000_000L,
        path: String? = "Mechanicum/Litanies/05 Binary Psalm.flac",
        musicBrainzTrack: String? = null,
    ): String {
        val providerIds = if (musicBrainzTrack != null) ""","ProviderIds": {"MusicBrainzTrack": "$musicBrainzTrack"}""" else ""
        val albumField = album?.let { """"Album": "$it", """ } ?: ""
        val artistsField = if (artist != null) """"Artists": ["$artist"], """ else """"Artists": [], """
        val indexField = indexNumber?.let { """"IndexNumber": $it, """ } ?: ""
        val ticksField = runTimeTicks?.let { """"RunTimeTicks": $it, """ } ?: ""
        val pathField = path?.let { """"Path": "$it"""" } ?: """"Path": null"""
        return """
            {"Id": "$id", "Name": "$name", "Type": "Audio", $albumField$artistsField$indexField$ticksField
             "MediaSources": [{"Container": "flac", $pathField}]$providerIds}
        """.trimIndent()
    }

    @Test
    fun `MBID present -- stamps MBID_ANCHORED with ticks-derived duration seconds`() = runTest {
        val source = JellyfinLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(
            MockResponse().setBody(
                """{"Items": [${audioJson(musicBrainzTrack = "11111111-2222-3333-4444-555555555555")}], "TotalRecordCount": 1}""",
            ),
        )

        source.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()

        val call = witnessDao.touchCalls.single()
        assertEquals(serverId, call.serverId)
        assertEquals(ServerLane.JELLYFIN, call.lane)
        assertEquals("t1", call.nativeId)
        assertEquals("Mechanicum", call.artist)
        assertEquals("Litanies", call.album)
        assertEquals("Binary Psalm", call.title)
        assertEquals(5, call.trackNumber)
        assertEquals(300, call.durationSec) // 3_000_000_000 ticks / 10_000_000
        assertEquals("11111111-2222-3333-4444-555555555555", call.mbid)
        assertEquals("05 Binary Psalm.flac", call.locatorBasename)
        assertEquals(WitnessTier.MBID_ANCHORED, call.witnessTier)
    }

    @Test
    fun `MBID absent, complete tuple -- stamps SERVER_METADATA`() = runTest {
        val source = JellyfinLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(MockResponse().setBody("""{"Items": [${audioJson()}], "TotalRecordCount": 1}"""))

        source.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()

        val call = witnessDao.touchCalls.single()
        assertNull(call.mbid)
        assertEquals(WitnessTier.SERVER_METADATA, call.witnessTier)
    }

    @Test
    fun `MBID absent, incomplete tuple, no path -- stamps LOCATOR_ONLY`() = runTest {
        val source = JellyfinLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(
            MockResponse().setBody(
                """{"Items": [${audioJson(album = null, artist = null, runTimeTicks = null, path = null)}], "TotalRecordCount": 1}""",
            ),
        )

        source.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()

        val call = witnessDao.touchCalls.single()
        assertEquals(WitnessTier.LOCATOR_ONLY, call.witnessTier)
        assertNull(call.locatorBasename)
    }

    @Test
    fun `search branch also stamps -- the second Audio-yielding endpoint`() = runTest {
        val source = JellyfinLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        // The search first asks once for the size of the server's answer window, then sweeps it;
        // only the sweep's page is stamped.
        server.enqueue(MockResponse().setBody("""{"Items": [${audioJson()}], "TotalRecordCount": 1}"""))
        server.enqueue(MockResponse().setBody("""{"Items": [${audioJson()}], "TotalRecordCount": 1}"""))

        source.browseTracks(containerId = source.searchContainerId("psalm")).toList()

        assertEquals(1, witnessDao.touchCalls.size)
    }

    @Test
    fun `non-Audio branches (Album Artists root) never stamp`() = runTest {
        val source = JellyfinLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(
            MockResponse().setBody("""{"Items": [{"Id": "a1", "Name": "Mechanicum", "Type": "MusicArtist"}], "TotalRecordCount": 1}"""),
        )

        source.browseTracks(containerId = JellyfinLibrarySource.ALBUM_ARTISTS_CONTAINER_ID).toList()

        assertTrue(witnessDao.touchCalls.isEmpty())
    }

    // ---- AN-7 dormancy regression -------------------------------------------

    @Test
    fun `AN-7 -- null witnessDao (default) never touches the store and browse output is unaffected`() = runTest {
        val withoutDao = JellyfinLibrarySource(apiClient, serverId, "Test Server")
        val body = """{"Items": [${audioJson()}], "TotalRecordCount": 1}"""
        server.enqueue(MockResponse().setBody(body))
        val withoutResults = withoutDao.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()

        val withDao = JellyfinLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(MockResponse().setBody(body))
        val withResults = withDao.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()

        assertEquals(withoutResults, withResults)
        assertTrue((withoutResults.filterIsInstance<BrowsePageResult.Page>().single()).tracks.isNotEmpty())
        assertEquals(1, witnessDao.touchCalls.size) // only the WITH-dao source stamped
    }

    // ---- W-B3 stamp exception isolation --------------------------------

    @Test
    fun `W-B3 -- a throwing witnessDao does not disturb the browse output`() = runTest {
        val throwingDao = ThrowingNetworkTrackWitnessDao()
        val source = JellyfinLibrarySource(apiClient, serverId, "Test Server", witnessDao = throwingDao)
        server.enqueue(MockResponse().setBody("""{"Items": [${audioJson()}], "TotalRecordCount": 1}"""))

        val results = source.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()

        assertTrue((results.filterIsInstance<BrowsePageResult.Page>().single()).tracks.isNotEmpty())
        assertTrue(
            results.filterIsInstance<BrowsePageResult.Completed>().isNotEmpty() ||
                results.filterIsInstance<BrowsePageResult.PartialWithError>().isNotEmpty(),
        )
    }
}

/** [NetworkTrackWitnessDao] test double whose every method throws — W-B3 coverage. */
private class ThrowingNetworkTrackWitnessDao : com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao {
    override suspend fun touchExisting(
        serverId: String,
        nativeId: String,
        lane: ServerLane,
        artist: String?,
        album: String?,
        title: String?,
        trackNumber: Int?,
        durationSec: Int?,
        mbid: String?,
        locatorPath: String?,
        locatorBasename: String?,
        witnessTier: WitnessTier,
        atMs: Long,
    ): Int = throw RuntimeException("W-B3 injected failure")

    override suspend fun byServerAndNativeIds(serverId: String, nativeIds: List<String>): List<com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity> =
        throw RuntimeException("W-B3 injected failure")

    override suspend fun insertAll(entities: List<com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity>) =
        throw RuntimeException("W-B3 injected failure")

    override suspend fun updateAll(entities: List<com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity>) =
        throw RuntimeException("W-B3 injected failure")

    override suspend fun insertIfAbsent(entity: com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity) =
        throw RuntimeException("W-B3 injected failure")

    override suspend fun candidatesByMbid(serverId: String, mbid: String) =
        throw RuntimeException("W-B3 injected failure")

    override suspend fun candidatesByShadowTuple(
        serverId: String,
        artist: String?,
        album: String?,
        title: String?,
        trackNumber: Int?,
        durationSec: Int?,
    ) = throw RuntimeException("W-B3 injected failure")

    override suspend fun byServerAndNativeId(serverId: String, nativeId: String) =
        throw RuntimeException("W-B3 injected failure")

    override suspend fun deleteExplicit(rowId: Long) = throw RuntimeException("W-B3 injected failure")

    override suspend fun byRowId(rowId: Long) = throw RuntimeException("W-B3 injected failure")

    override suspend fun allForServer(serverId: String) = throw RuntimeException("W-B3 injected failure")
    override suspend fun allForServerPage(serverId: String, afterId: Long, limit: Int) = throw RuntimeException("W-B3 injected failure")

    override suspend fun setOrphanedSinceIfUnset(rowId: Long, atMs: Long) = throw RuntimeException("W-B3 injected failure")

    override suspend fun setGhost(rowId: Long, expectedOrphanedSinceMs: Long) = throw RuntimeException("W-B3 injected failure")

    override fun observeGhostCounts() = throw RuntimeException("W-B3 injected failure")

    override suspend fun reKeyServer(oldServerId: String, newServerId: String) = throw RuntimeException("W-B3 injected failure")
}
