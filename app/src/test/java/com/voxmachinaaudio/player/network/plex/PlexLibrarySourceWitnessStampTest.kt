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

import com.voxmachinaaudio.player.data.db.FakeNetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity
import com.voxmachinaaudio.player.data.db.ServerGhostCount
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.data.db.WitnessTier
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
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
 * Browse-time witness-stamp coverage for [PlexLibrarySource] — W-B6 (Gate B
 * Veritas P1 Scrutator, sibling-parity). Mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySourceWitnessStampTest]/
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySourceWitnessStampTest]'s
 * own fixture-then-assert-stamp shape exactly, adapted to this lane's own
 * `Metadata[]`-primary track shape (W-B2) and `mbidGuid`/`locatorGuid` split
 * ([PlexLibrarySource] class KDoc "G3 witness stamping" — [PlexTrack.mbidGuid]
 * is the ONLY mbid-evidence source; [PlexTrack.locatorGuid] is never threaded
 * as witness evidence at all, only [PlexPart.key] is, as `locatorPath`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlexLibrarySourceWitnessStampTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: PlexApiClient
    private lateinit var witnessDao: FakeNetworkTrackWitnessDao
    private val serverId = "witness-plex-server"
    private val identity = PlexClientIdentity("device-id", "Pixel", "14", "1.0")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        // a sweep asks past a page that declares no total; the empty page it is then answered ends it
        (server.dispatcher as okhttp3.mockwebserver.QueueDispatcher).setFailFast(MockResponse().setBody("""{"MediaContainer":{"Metadata":[]}}"""))
        apiClient = PlexApiClient(server.url("/").toString().removeSuffix("/"), OkHttpClient())
        witnessDao = FakeNetworkTrackWitnessDao()
        CredentialProviderRegistry.register(
            serverId,
            PlexCredentialProvider(PlexAccountApiClient(), identity, PlexCredentialShape.Opaque("tok-1")),
        )
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        server.shutdown()
    }

    /** `Metadata[]`-primary track row (W-B2) — the shape a modern PMS
     *  actually returns from `/library/metadata/{id}/children`. */
    private fun trackJson(
        ratingKey: String = "t1",
        title: String = "Binary Psalm",
        album: String? = "Litanies",
        artist: String? = "Mechanicum",
        index: Int? = 5,
        durationMs: Long? = 300_000L,
        partKey: String? = "/library/parts/9/05 Binary Psalm.flac",
        mbid: String? = null,
    ): String {
        val albumField = album?.let { """"parentTitle": "$it", """ } ?: ""
        val artistField = artist?.let { """"grandparentTitle": "$it", """ } ?: ""
        val indexField = index?.let { """"index": $it, """ } ?: ""
        val durationField = durationMs?.let { """"duration": $it, """ } ?: ""
        val guidField = mbid?.let { ""","Guid": [{"id": "mbid://$it"}]""" } ?: ""
        val mediaField = if (partKey != null) {
            """"Media": [{"Part": [{"key": "$partKey", "container": "flac"}]}]"""
        } else {
            """"Media": []"""
        }
        return """
            {"type": "track", "ratingKey": "$ratingKey", "title": "$title", $albumField$artistField$indexField$durationField
             $mediaField$guidField}
        """.trimIndent()
    }

    @Test
    fun `MBID present -- stamps MBID_ANCHORED, ms-derived duration seconds`() = runTest {
        val source = PlexLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[${trackJson(mbid = "11111111-2222-3333-4444-555555555555")}]}}""",
            ),
        )

        source.browseTracks(containerId = "${PlexLibrarySource.ALBUM_PREFIX}al1").toList()

        val call = witnessDao.touchCalls.single()
        assertEquals(serverId, call.serverId)
        assertEquals(ServerLane.PLEX, call.lane)
        assertEquals("t1", call.nativeId)
        assertEquals("Mechanicum", call.artist)
        assertEquals("Litanies", call.album)
        assertEquals("Binary Psalm", call.title)
        assertEquals(5, call.trackNumber)
        assertEquals(300, call.durationSec) // 300_000ms / 1000
        assertEquals("11111111-2222-3333-4444-555555555555", call.mbid)
        assertEquals("05 Binary Psalm.flac", call.locatorBasename)
        assertEquals(WitnessTier.MBID_ANCHORED, call.witnessTier)
    }

    @Test
    fun `MBID absent, complete tuple -- stamps SERVER_METADATA`() = runTest {
        val source = PlexLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"Metadata":[${trackJson()}]}}"""))

        source.browseTracks(containerId = "${PlexLibrarySource.ALBUM_PREFIX}al1").toList()

        val call = witnessDao.touchCalls.single()
        assertNull(call.mbid)
        assertEquals(WitnessTier.SERVER_METADATA, call.witnessTier)
    }

    @Test
    fun `MBID absent, incomplete tuple -- stamps LOCATOR_ONLY (locatorPath still present, a Part is required to survive the pre-open refusal)`() = runTest {
        val source = PlexLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[${trackJson(album = null, artist = null, durationMs = null)}]}}""",
            ),
        )

        source.browseTracks(containerId = "${PlexLibrarySource.ALBUM_PREFIX}al1").toList()

        val call = witnessDao.touchCalls.single()
        assertEquals(WitnessTier.LOCATOR_ONLY, call.witnessTier)
        // Unlike the Jellyfin/Subsonic siblings, a Plex track whose Part is
        // absent OR whose Part carries no key never reaches the stamp site at
        // all (W-B10, Scrutator re-verify) -- toNetworkTrack's own
        // part?.key == null pre-open refusal is now the SOLE refusal-owner
        // stampWitnesses' own survivor list is filtered through (see
        // PlexLibrarySource.stampWitnesses's own KDoc), so a locatorPath IS
        // always present whenever stampWitnesses ever runs for this lane. See
        // the dedicated `Part present but key null` counterexample test below
        // for the case W-B10 actually cured (that shape used to slip past a
        // laxer, independently-maintained `media?.part == null` guard here).
        assertEquals("05 Binary Psalm.flac", call.locatorBasename)
    }

    @Test
    fun `search branch also stamps -- the second track-yielding endpoint`() = runTest {
        val source = PlexLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"Directory":[{"key":"1","title":"Music","type":"artist"}]}}"""))
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":1,"Metadata":[${trackJson()}]}}"""))

        source.browseTracks(containerId = source.searchContainerId("psalm")).toList()

        assertEquals(1, witnessDao.touchCalls.size)
    }

    @Test
    fun `non-track branches (section index) never stamp`() = runTest {
        val source = PlexLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Directory":[{"key":"1","title":"Music","type":"artist"}]}}""",
            ),
        )

        source.browseTracks(containerId = PlexLibrarySource.ROOT_CONTAINER_ID).toList()

        assertTrue(witnessDao.touchCalls.isEmpty())
    }

    @Test
    fun `a track refused for having no direct-playable Part is never stamped either`() = runTest {
        val source = PlexLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[${trackJson(partKey = null)}]}}""",
            ),
        )

        val results = source.browseTracks(containerId = "${PlexLibrarySource.ALBUM_PREFIX}al1").toList()

        assertTrue((results.filterIsInstance<BrowsePageResult.Page>().single()).tracks.isEmpty())
        assertTrue(witnessDao.touchCalls.isEmpty())
    }

    @Test
    fun `W-B10 counterexample -- a Part element present but with no key is refused AND not stamped`() = runTest {
        // The exact shape W-B10 cured: PlexPart.key is nullable, so a
        // structurally-permitted PMS response CAN present a "Media"/"Part"
        // element that carries no "key" field at all. Before the cure,
        // toNetworkTrack's own part?.key == null refusal dropped this track
        // from the emitted page, but stampWitnesses' own laxer
        // media?.part == null guard did NOT -- it still called
        // stampNetworkTracks with locatorPath = null, a witness row for a
        // track with no stream URI. This test pins BOTH halves: refused from
        // the page, AND zero stamp evidence.
        val source = PlexLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"track","ratingKey":"t1","title":"Binary Psalm","grandparentTitle":"Mechanicum",
                     "parentTitle":"Litanies","index":5,"duration":300000,
                     "Media":[{"Part":[{"container":"flac"}]}]}
                ]}}""",
            ),
        )

        val results = source.browseTracks(containerId = "${PlexLibrarySource.ALBUM_PREFIX}al1").toList()

        assertTrue(
            "a Part with no key must be refused, never emitted",
            (results.filterIsInstance<BrowsePageResult.Page>().single()).tracks.isEmpty(),
        )
        assertTrue(
            "a refused track must never reach the witness store either -- the W-B10 seam",
            witnessDao.touchCalls.isEmpty(),
        )
    }

    // ---- NT-I5 dormancy regression ------------------------------------------

    @Test
    fun `null witnessDao (default) never touches the store and browse output is unaffected`() = runTest {
        val withoutDao = PlexLibrarySource(apiClient, serverId, "Test Server")
        val body = """{"MediaContainer":{"Metadata":[${trackJson()}]}}"""
        server.enqueue(MockResponse().setBody(body))
        val withoutResults = withoutDao.browseTracks(containerId = "${PlexLibrarySource.ALBUM_PREFIX}al1").toList()

        val withDao = PlexLibrarySource(apiClient, serverId, "Test Server", witnessDao = witnessDao)
        server.enqueue(MockResponse().setBody(body))
        val withResults = withDao.browseTracks(containerId = "${PlexLibrarySource.ALBUM_PREFIX}al1").toList()

        assertEquals(withoutResults, withResults)
        assertTrue((withoutResults.filterIsInstance<BrowsePageResult.Page>().single()).tracks.isNotEmpty())
        assertEquals(1, witnessDao.touchCalls.size) // only the WITH-dao source stamped
    }

    // ---- W-B6/W-B3-parity stamp exception isolation -------------------------

    @Test
    fun `a throwing witnessDao does not disturb the browse output`() = runTest {
        val throwingDao = ThrowingNetworkTrackWitnessDao()
        val source = PlexLibrarySource(apiClient, serverId, "Test Server", witnessDao = throwingDao)
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"Metadata":[${trackJson()}]}}"""))

        val results = source.browseTracks(containerId = "${PlexLibrarySource.ALBUM_PREFIX}al1").toList()

        assertTrue((results.filterIsInstance<BrowsePageResult.Page>().single()).tracks.isNotEmpty())
        assertTrue(
            results.filterIsInstance<BrowsePageResult.Completed>().isNotEmpty() ||
                results.filterIsInstance<BrowsePageResult.PartialWithError>().isNotEmpty(),
        )
    }
}

/** [NetworkTrackWitnessDao] test double whose every method throws — mirrors
 *  [com.voxmachinaaudio.player.network.jellyfin.ThrowingNetworkTrackWitnessDao]'s
 *  own shape (that class is `private` to its own file, so this lane keeps its
 *  own copy rather than reaching across a file boundary for a `private` type). */
private class ThrowingNetworkTrackWitnessDao : NetworkTrackWitnessDao {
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
    ): Int = throw RuntimeException("W-B6 injected failure")

    override suspend fun byServerAndNativeIds(serverId: String, nativeIds: List<String>): List<com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity> =
        throw RuntimeException("W-B3 injected failure")

    override suspend fun insertAll(entities: List<com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity>) =
        throw RuntimeException("W-B3 injected failure")

    override suspend fun updateAll(entities: List<com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity>) =
        throw RuntimeException("W-B3 injected failure")

    override suspend fun insertIfAbsent(entity: NetworkTrackWitnessEntity) =
        throw RuntimeException("W-B6 injected failure")

    override suspend fun candidatesByMbid(serverId: String, mbid: String) =
        throw RuntimeException("W-B6 injected failure")

    override suspend fun candidatesByShadowTuple(
        serverId: String,
        artist: String?,
        album: String?,
        title: String?,
        trackNumber: Int?,
        durationSec: Int?,
    ) = throw RuntimeException("W-B6 injected failure")

    override suspend fun byServerAndNativeId(serverId: String, nativeId: String) =
        throw RuntimeException("W-B6 injected failure")

    override suspend fun deleteExplicit(rowId: Long) = throw RuntimeException("W-B6 injected failure")

    override suspend fun byRowId(rowId: Long) = throw RuntimeException("W-B6 injected failure")

    override suspend fun allForServer(serverId: String) = throw RuntimeException("W-B6 injected failure")
    override suspend fun allForServerPage(serverId: String, afterId: Long, limit: Int) = throw RuntimeException("W-B6 injected failure")

    override suspend fun setOrphanedSinceIfUnset(rowId: Long, atMs: Long) = throw RuntimeException("W-B6 injected failure")

    override suspend fun setGhost(rowId: Long, expectedOrphanedSinceMs: Long) = throw RuntimeException("W-B6 injected failure")

    override fun observeGhostCounts(): Flow<List<ServerGhostCount>> = throw RuntimeException("W-B6 injected failure")

    override suspend fun reKeyServer(oldServerId: String, newServerId: String) = throw RuntimeException("W-B6 injected failure")
}
