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

package com.voxmachinaaudio.player.network.library

import com.voxmachinaaudio.player.network.content.BrowseOutcome
import com.voxmachinaaudio.player.network.content.BrowseResult
import com.voxmachinaaudio.player.network.content.ContentDirectoryBrowser
import com.voxmachinaaudio.player.network.content.DIDLItem
import com.voxmachinaaudio.player.network.content.DIDLResource
import com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource
import com.voxmachinaaudio.player.network.plex.PlexApiClient
import com.voxmachinaaudio.player.network.plex.PlexLibrarySource
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract pin for [LibrarySource] — Native Tongues G0 build (c).
 *
 * [NetworkLibrarySource] (DLNA/UPnP) is the first implementation of this
 * protocol-agnostic seam; a future native-lane server (Subsonic/Jellyfin/
 * Plex — G1+) implements the same interface. This test pins that:
 * 1. [NetworkLibrarySource] satisfies [LibrarySource] — held as the interface
 *    type, [serverId]/[friendlyName]/[browseTracks] all resolve correctly
 *    (no accidental shadowing/narrowing on the extraction).
 * 2. The interface's default `requestedPageSize` still applies when a
 *    consumer calls [LibrarySource.browseTracks] through the interface type
 *    without passing it explicitly (Kotlin's "default lives on the
 *    declaration, not the call-site type" rule — the property this PURE
 *    refactor depends on for NT-I5 byte-identical behaviour).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LibrarySourceContractTest {

    private class FakeContentDirectoryBrowser(
        private val browseImpl: suspend (
            controlUrl: String,
            containerId: String,
            startingIndex: Int,
            requestedCount: Int,
        ) -> BrowseOutcome,
    ) : ContentDirectoryBrowser {
        override suspend fun browse(
            controlUrl: String,
            containerId: String,
            startingIndex: Int,
            requestedCount: Int,
        ): BrowseOutcome = browseImpl(controlUrl, containerId, startingIndex, requestedCount)
    }

    @Test
    fun `NetworkLibrarySource held as LibrarySource exposes serverId and friendlyName unchanged`() {
        val source: LibrarySource = NetworkLibrarySource(
            serverId = "uuid-server",
            friendlyName = "Test Server",
            controlUrl = "http://server/ContentDirectory/control",
            contentDirectoryClient = FakeContentDirectoryBrowser { _, _, _, _ ->
                BrowseOutcome.Fault(faultString = "unused", faultCode = "s:Client")
            },
            scope = CoroutineScope(SupervisorJob()),
        )

        assertEquals("uuid-server", source.serverId)
        assertEquals("Test Server", source.friendlyName)
    }

    @Test
    fun `LibrarySource-typed browseTracks call with the default page size resolves the interface default`() = runTest {
        var requestedCount = -1
        val source: LibrarySource = NetworkLibrarySource(
            serverId = "uuid-server",
            friendlyName = "Test Server",
            controlUrl = "http://server/ContentDirectory/control",
            contentDirectoryClient = FakeContentDirectoryBrowser { _, _, _, count ->
                requestedCount = count
                BrowseOutcome.Success(
                    BrowseResult(
                        items = listOf(
                            DIDLItem(
                                id = "item1",
                                parentId = "0",
                                title = "Track",
                                artist = null,
                                album = null,
                                albumArtUri = null,
                                resources = listOf(
                                    DIDLResource(
                                        uri = "http://server/track.flac",
                                        protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
                                        durationMs = 1000L,
                                        sizeBytes = 1000L,
                                        sampleRateHz = 44100,
                                        bitDepth = 16,
                                        channelCount = 2,
                                        bitrateKbps = 900,
                                    ),
                                ),
                                allResourcesTranscoded = false,
                            ),
                        ),
                        containers = emptyList(),
                        totalMatches = 1,
                        numberReturned = 1,
                    ),
                )
            },
            scope = CoroutineScope(SupervisorJob()),
        )

        // No requestedPageSize argument — must resolve LibrarySource's declared default.
        val results = source.browseTracks(containerId = "0").toList()

        assertEquals(LibrarySource.DEFAULT_PAGE_SIZE, requestedCount)
        assertTrue(results.first() is BrowsePageResult.Page)
    }

    /**
     * TA1 (what tested): Calls [NetworkLibrarySource.sortCapabilities] with
     *   several containerId shapes (root `"0"`, an arbitrary object id, an
     *   empty string) and asserts every call returns [emptySet].
     * TA2 (user-observable): a DLNA/UPnP network folder NEVER shows a sort
     *   control — ContentDirectory:1 exposes no client-facing sort
     *   negotiation this lane can honor, so offering one would be a faked
     *   capability the server might silently ignore.
     * TA3 (semantics): Preserves Rite of the Mirrored Hand Gate 3's DLNA
     *   ruling verbatim — "sortCapabilities = emptySet() UNCONDITIONALLY" —
     *   the honesty-gate floor every other lane's own sortable subset is
     *   measured against.
     */
    @Test
    fun `NetworkLibrarySource sortCapabilities is unconditionally empty for every containerId`() {
        val source: LibrarySource = NetworkLibrarySource(
            serverId = "uuid-server",
            friendlyName = "Test Server",
            controlUrl = "http://server/ContentDirectory/control",
            contentDirectoryClient = FakeContentDirectoryBrowser { _, _, _, _ ->
                BrowseOutcome.Fault(faultString = "unused", faultCode = "s:Client")
            },
            scope = CoroutineScope(SupervisorJob()),
        )

        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities("0"))
        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities("object-id-42"))
        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities(""))
    }

    /**
     * TA1 (what tested): Calls [NetworkLibrarySource.clientSortCapabilities]
     *   with several containerId shapes (root `"0"`, an arbitrary object id,
     *   an empty string) and asserts every call returns the
     *   [TITLE]/[ARTIST]/[ALBUM] 3-key candidate set — Rite of the Ordered
     *   Hand, Gate 2, §4.1 F2.
     * TA2 (user-observable): a DLNA/UPnP network folder's CLIENT sort
     *   control offers Title/Artist/Album (once the accumulation is
     *   complete), but never "Album Artist" or "Recent" — DIDL-Lite carries
     *   no honest wire field for either.
     * TA3 (semantics): Preserves the §4.1 F2 WITHHOLD ruling at the client
     *   tier, unconditionally, mirroring [sortCapabilities]'s own
     *   unconditional posture (here non-empty rather than empty, since the
     *   client tier needs no server cooperation at all).
     */
    @Test
    fun `NetworkLibrarySource clientSortCapabilities is TITLE ARTIST ALBUM for every containerId`() {
        val source: LibrarySource = NetworkLibrarySource(
            serverId = "uuid-server",
            friendlyName = "Test Server",
            controlUrl = "http://server/ContentDirectory/control",
            contentDirectoryClient = FakeContentDirectoryBrowser { _, _, _, _ ->
                BrowseOutcome.Fault(faultString = "unused", faultCode = "s:Client")
            },
            scope = CoroutineScope(SupervisorJob()),
        )

        val expected = setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM)
        assertEquals(expected, source.clientSortCapabilities("0"))
        assertEquals(expected, source.clientSortCapabilities("object-id-42"))
        assertEquals(expected, source.clientSortCapabilities(""))
    }

    /**
     * TA1 (what tested): Asserts the [LibrarySource.clientSortCapabilities]
     *   interface DEFAULT (unoverridden) is [emptySet] — exercised via a
     *   minimal anonymous implementation that does not override it.
     * TA2 (user-observable): a future lane that forgets to declare its own
     *   client-tier candidates renders no client sort control at all, the
     *   same fail-closed posture as an unoverridden [sortCapabilities].
     * TA3 (semantics): Preserves the interface default named in
     *   [LibrarySource.clientSortCapabilities]'s own KDoc ("no client sort
     *   for this lane/container").
     */
    @Test
    fun `LibrarySource clientSortCapabilities interface default is emptySet`() {
        val minimalSource = object : LibrarySource {
            override val serverId: String = "minimal"
            override val friendlyName: String = "Minimal"
            override fun browseTracks(
                containerId: String,
                requestedPageSize: Int,
                sort: BrowseSort,
            ) = throw UnsupportedOperationException("unused")
            override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
            override fun supportsSearch(): Boolean = false
        }

        assertEquals(emptySet<BrowseSort>(), minimalSource.clientSortCapabilities("any-container"))
    }

    /**
     * TA1 (what tested): Asserts `supportsSearch()` is `false` for
     *   [NetworkLibrarySource] (DLNA/UPnP).
     * TA2 (user-observable): a DLNA/UPnP network folder NEVER shows a search
     *   field — ContentDirectory:1 exposes no client-facing `Search()` action
     *   this lane negotiates, so offering one would be a faked capability the
     *   server has no way to honor (Rite of the Mirrored Hand, Gate 5,
     *   ratified tension (a): honest-HIDE, not a greyed/disabled affordance).
     * TA3 (semantics): Preserves the Gate 5 honesty-gate floor every other
     *   lane's own `supportsSearch() == true` is measured against — mirrors
     *   [NetworkLibrarySource.sortCapabilities]'s own unconditional-empty
     *   posture pinned immediately above.
     */
    @Test
    fun `NetworkLibrarySource supportsSearch is unconditionally false`() {
        val source: LibrarySource = NetworkLibrarySource(
            serverId = "uuid-server",
            friendlyName = "Test Server",
            controlUrl = "http://server/ContentDirectory/control",
            contentDirectoryClient = FakeContentDirectoryBrowser { _, _, _, _ ->
                BrowseOutcome.Fault(faultString = "unused", faultCode = "s:Client")
            },
            scope = CoroutineScope(SupervisorJob()),
        )

        assertEquals(false, source.supportsSearch())
    }

    /**
     * TA1 (what tested): For every lane (DLNA/[NetworkLibrarySource],
     *   Subsonic, Jellyfin, Plex) and a representative sample of that lane's
     *   own containerId shapes (including each lane's own search
     *   containerId), asserts `sortCapabilities(id).intersect(clientSortCapabilities(id))`
     *   is [emptySet] — Ordered Hand G2 Veritas cure (Noosphericus P2a).
     * TA2 (user-observable): no container on any lane EVER offers the SAME
     *   [BrowseSort] key on both the server-delegated dropdown control and a
     *   silently-conflicting client re-sort — a listener never sees one
     *   sort tier fight the other over the same key.
     * TA3 (semantics): Pins [LibrarySource.clientSortCapabilities]'s own
     *   "never both tiers" partition invariant across every lane at once.
     *   NOTE on the search shape: Subsonic/Plex's own `sortCapabilities` is
     *   unconditionally `emptySet()` for ANY non-root/non-section id, so the
     *   disjointness check alone is VACUOUS at their search containerId — it
     *   would not catch a regression that re-added client-sort keys to
     *   Subsonic/Plex search. The block below the loop adds a concrete,
     *   non-vacuous assertion that Subsonic/Plex `clientSortCapabilities`
     *   is itself `emptySet()` at the search shape (relevance-bounded
     *   window / no total-match signal — Gate 2 Veritas cure), closing that
     *   gap. Jellyfin's search shape needs no such companion assertion: its
     *   server tier is `emptySet()` AND its client tier is non-empty at
     *   search, so the loop's disjointness check is already non-vacuous
     *   there (a regression widening Jellyfin's server tier at search would
     *   trip it directly) — this is the lane's own documented per-wire-truth
     *   exception.
     */
    @Test
    fun `sortCapabilities and clientSortCapabilities never overlap for any lane's containerId shapes`() {
        val dlna: LibrarySource = NetworkLibrarySource(
            serverId = "dlna-server",
            friendlyName = "DLNA Test Server",
            controlUrl = "http://server/ContentDirectory/control",
            contentDirectoryClient = FakeContentDirectoryBrowser { _, _, _, _ ->
                BrowseOutcome.Fault(faultString = "unused", faultCode = "s:Client")
            },
            scope = CoroutineScope(SupervisorJob()),
        )
        val subsonic: LibrarySource = SubsonicLibrarySource(
            SubsonicApiClient("http://localhost", OkHttpClient()),
            "subsonic-server",
            "Test Subsonic Server",
        )
        val jellyfin: LibrarySource = JellyfinLibrarySource(
            JellyfinApiClient("http://localhost", OkHttpClient()),
            "jellyfin-server",
            "Test Jellyfin Server",
        )
        val plex: LibrarySource = PlexLibrarySource(
            PlexApiClient("http://localhost", OkHttpClient()),
            "plex-server",
            "Test Plex Server",
        )

        val containerIdsByLane: Map<LibrarySource, List<String>> = mapOf(
            dlna to listOf("0", "object-id-42", "search:q"),
            subsonic to listOf(
                SubsonicLibrarySource.ROOT_CONTAINER_ID,
                SubsonicLibrarySource.ARTISTS_CONTAINER_ID,
                "${SubsonicLibrarySource.ARTIST_PREFIX}x",
                "${SubsonicLibrarySource.ALBUM_PREFIX}x",
                "${SubsonicLibrarySource.SEARCH_PREFIX}q",
            ),
            // Rewritten for the Jellyfin view selector: the four view roots, both artist-page shapes and a
            // search id from every view (the untagged "search:q" shape is no longer a Jellyfin search id).
            jellyfin to (
                listOf(
                    JellyfinLibrarySource.ROOT_CONTAINER_ID,
                    JellyfinLibrarySource.ALBUM_ARTISTS_CONTAINER_ID,
                    JellyfinLibrarySource.ARTISTS_CONTAINER_ID,
                    JellyfinLibrarySource.TRACKS_CONTAINER_ID,
                    "${JellyfinLibrarySource.ARTIST_PREFIX}x",
                    "${JellyfinLibrarySource.PERFORMER_PREFIX}x",
                    "${JellyfinLibrarySource.ALBUM_PREFIX}x",
                    JellyfinLibrarySource.PLAYLISTS_CONTAINER_ID,
                    "${JellyfinLibrarySource.PLAYLIST_PREFIX}x",
                ) + com.voxmachinaaudio.player.data.LibraryViewMode.entries.map { jellyfin.searchContainerId("q", it) }
                ),
            plex to listOf(
                PlexLibrarySource.ROOT_CONTAINER_ID,
                PlexLibrarySource.ALBUM_ARTISTS_CONTAINER_ID,
                PlexLibrarySource.TRACKS_CONTAINER_ID,
                "${PlexLibrarySource.ALBUMS_SECTION_PREFIX}x",
                "${PlexLibrarySource.ARTISTS_SECTION_PREFIX}x",
                "${PlexLibrarySource.TRACKS_SECTION_PREFIX}x",
                "${PlexLibrarySource.ARTIST_PREFIX}x",
                "${PlexLibrarySource.ALBUM_PREFIX}x",
                PlexLibrarySource.PLAYLISTS_CONTAINER_ID,
                "${PlexLibrarySource.PLAYLIST_PREFIX}x",
            ) + com.voxmachinaaudio.player.data.LibraryViewMode.entries.map { plex.searchContainerId("q", it) },
        )

        containerIdsByLane.forEach { (source, containerIds) ->
            containerIds.forEach { containerId ->
                val serverTier = source.sortCapabilities(containerId)
                val clientTier = source.clientSortCapabilities(containerId)
                assertTrue(
                    "lane=${source.javaClass.simpleName} containerId=$containerId -- expected " +
                        "sortCapabilities and clientSortCapabilities to never overlap, but both " +
                        "returned a non-empty intersection: server=$serverTier client=$clientTier",
                    serverTier.intersect(clientTier).isEmpty(),
                )
            }
        }

        assertTrue(
            "Subsonic search must withhold client-sort (relevance-bounded window, no total-match signal)",
            subsonic.clientSortCapabilities("${SubsonicLibrarySource.SEARCH_PREFIX}q").isEmpty(),
        )
        for (id in listOf(
            jellyfin.searchContainerId("q"),
            jellyfin.searchContainerId("q", com.voxmachinaaudio.player.data.LibraryViewMode.ALBUMS),
            "${JellyfinLibrarySource.ARTIST_PREFIX}x",
        )) {
            assertTrue("Jellyfin $id is client-tier, none server-tier", jellyfin.sortCapabilities(id).isEmpty() && jellyfin.clientSortCapabilities(id).isNotEmpty())
        }
        for (view in listOf(com.voxmachinaaudio.player.data.LibraryViewMode.ALBUMS, com.voxmachinaaudio.player.data.LibraryViewMode.ALBUM_ARTISTS, com.voxmachinaaudio.player.data.LibraryViewMode.TRACKS)) {
            val id = plex.searchContainerId("q", view)
            assertTrue("Plex $id is client-tier (paged to its true total), none server-tier", plex.sortCapabilities(id).isEmpty() && plex.clientSortCapabilities(id).isNotEmpty())
        }
    }
}
