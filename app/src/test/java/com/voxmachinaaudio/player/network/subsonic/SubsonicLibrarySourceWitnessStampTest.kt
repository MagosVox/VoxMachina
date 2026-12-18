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
 * Browse-time witness-stamp coverage for [SubsonicLibrarySource] — Rite of
 * the Abiding Name, Gate B ("The Three Witnesses"). `memory/proposed/
 * campaign_rite_of_the_abiding_name.md` §4 Gate B. Sibling of
 * [JellyfinLibrarySourceWitnessStampTest][com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySourceWitnessStampTest]
 * — same fixture-then-assert-stamp shape, one per lane's own wire fields.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubsonicLibrarySourceWitnessStampTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: SubsonicApiClient
    private lateinit var witnessDao: FakeNetworkTrackWitnessDao
    private val serverId = "witness-server-under-test"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        apiClient = SubsonicApiClient(hostAuthority, OkHttpClient())
        witnessDao = FakeNetworkTrackWitnessDao()
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, hostAuthority),
        )
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        server.shutdown()
    }

    @Test
    fun `MBID present -- stamps MBID_ANCHORED with native-seconds duration`() = runTest {
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{
                        "id":"s1","title":"Binary Psalm","album":"Litanies","artist":"Mechanicum",
                        "track":5,"duration":300,"suffix":"flac","contentType":"audio/flac",
                        "path":"Mechanicum/Litanies/05 Binary Psalm.flac",
                        "musicBrainzId":"11111111-2222-3333-4444-555555555555"
                    }]
                }}}""",
            ),
        )

        source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()

        val call = witnessDao.touchCalls.single()
        assertEquals(serverId, call.serverId)
        assertEquals(ServerLane.SUBSONIC, call.lane)
        assertEquals("s1", call.nativeId)
        assertEquals("Mechanicum", call.artist)
        assertEquals("Litanies", call.album)
        assertEquals("Binary Psalm", call.title)
        assertEquals(5, call.trackNumber)
        assertEquals(300, call.durationSec) // native seconds, no conversion
        assertEquals("11111111-2222-3333-4444-555555555555", call.mbid)
        assertEquals("05 Binary Psalm.flac", call.locatorBasename)
        assertEquals(WitnessTier.MBID_ANCHORED, call.witnessTier)
    }

    @Test
    fun `MBID absent, complete tuple -- stamps SERVER_METADATA`() = runTest {
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{
                        "id":"s1","title":"Binary Psalm","album":"Litanies","artist":"Mechanicum",
                        "duration":300,"suffix":"flac","contentType":"audio/flac"
                    }]
                }}}""",
            ),
        )

        source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()

        val call = witnessDao.touchCalls.single()
        assertNull(call.mbid)
        assertEquals(WitnessTier.SERVER_METADATA, call.witnessTier)
    }

    @Test
    fun `MBID absent, incomplete tuple, no path -- stamps LOCATOR_ONLY`() = runTest {
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Untagged","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )

        source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()

        val call = witnessDao.touchCalls.single()
        assertEquals(WitnessTier.LOCATOR_ONLY, call.witnessTier)
        assertNull(call.locatorBasename)
    }

    @Test
    fun `Rite of the Steadied Tongue ST-I4 -- re-browsing the same track upserts the SAME row, not a duplicate -- second call elided as byte-identical`() = runTest {
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        val body = """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","artist":"Mechanicum","album":"Litanies","duration":300}]
                }}}"""
        server.enqueue(MockResponse().setBody(body))
        server.enqueue(MockResponse().setBody(body))

        source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
        source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()

        // Superseded assertion (was "assertEquals(2, ...)") -- the second
        // browse is a byte-identical re-observation of a live, non-ghosted
        // row (same artist/album/title/trackNumber/durationSec/mbid/locator
        // fields, same resolved tier). Shape 2's idempotent-write elision
        // (NetworkTrackWitnessDao.upsertWitness KDoc "Idempotent-write
        // elision") skips the second call's write entirely, so touchCalls
        // holds only the first, write-reaching call. The no-duplicate guard
        // below -- this test's actual intent -- still holds regardless.
        assertEquals(1, witnessDao.touchCalls.size)
        assertEquals(1, witnessDao.allRows().size)
    }

    // ---- AN-7 dormancy regression -------------------------------------------

    @Test
    fun `AN-7 -- null witnessDao (default) never touches the store and browse output is unaffected`() = runTest {
        val withoutDao = SubsonicLibrarySource(apiClient, serverId, "Test Server")
        val body = """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","artist":"Mechanicum","album":"Litanies","duration":300,"suffix":"flac"}]
                }}}"""
        server.enqueue(MockResponse().setBody(body))
        val withoutResults = withoutDao.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()

        val withDao = SubsonicLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(MockResponse().setBody(body))
        val withResults = withDao.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()

        assertEquals(withoutResults, withResults)
        assertTrue((withoutResults.filterIsInstance<BrowsePageResult.Page>().single()).tracks.isNotEmpty())
        assertEquals(1, witnessDao.touchCalls.size) // only the WITH-dao source stamped
    }

    // ---- W-B3 stamp exception isolation --------------------------------

    @Test
    fun `W-B3 -- a throwing witnessDao does not disturb the browse output`() = runTest {
        val throwingDao = ThrowingNetworkTrackWitnessDao()
        val source = SubsonicLibrarySource(apiClient, serverId, "Test Server", witnessDao = throwingDao)
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","artist":"Mechanicum","album":"Litanies","duration":300,"suffix":"flac"}]
                }}}""",
            ),
        )

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()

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
