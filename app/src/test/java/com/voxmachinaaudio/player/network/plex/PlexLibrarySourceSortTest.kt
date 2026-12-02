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

import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowseSort
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [BrowseSort] mapping + [PlexLibrarySource.sortCapabilities] — Rite of the
 * Mirrored Hand, Gate 3 ("HONEST SORT"). Idiom mirrors
 * [PlexLibrarySourceTest]'s own MockWebServer round-trip discipline.
 */
class PlexLibrarySourceSortTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: PlexApiClient
    private val serverId = "server-1"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        apiClient = PlexApiClient(hostAuthority, OkHttpClient())
        CredentialProviderRegistry.register(
            serverId,
            PlexCredentialProvider(PlexAccountApiClient(), PlexClientIdentity("d", "n", "v", "1"), PlexCredentialShape.Opaque("tok")),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        CredentialProviderRegistry.resetForTest()
    }

    private fun source() = PlexLibrarySource(apiClient, serverId, "My Plex")

    private fun emptyMetadataResponse(): MockResponse =
        MockResponse().setBody("""{"MediaContainer":{"Metadata":[]}}""")

    /**
     * TA1 (what tested): For each (`BrowseSort`, expected `sort=` value or
     *   absence) pair, enqueues an empty section-artist-index response,
     *   collects `browseTracks("${SECTION_PREFIX}1", sort = ...)`, and
     *   asserts the recorded request's query string carries — or, for
     *   [BrowseSort.ServerDefault], omits — the expected `sort=` value.
     * TA2 (user-observable): choosing a sort option on a Plex music
     *   section's artist index actually re-queries the server with the
     *   matching native `sort=` value.
     * TA3 (semantics): Preserves the ratified mapping table (`toPlexSort`) —
     *   [BrowseSort.ServerDefault] omits the param entirely (C-Q2/C-Q3
     *   dormancy), every other value pins its own `sort=` string.
     */
    @Test
    fun `browseTracks section artist index maps every BrowseSort to the ratified sort value`() = runBlocking {
        val expected = mapOf<BrowseSort, String?>(
            BrowseSort.ServerDefault to null,
            BrowseSort.TITLE to "titleSort",
            BrowseSort.ARTIST to "artist.titleSort",
            BrowseSort.ALBUM_ARTIST to "artist.titleSort",
            BrowseSort.ALBUM to "album.titleSort",
            BrowseSort.RECENT to "addedAt:desc",
        )
        expected.forEach { (sort, expectedSortValue) ->
            server.enqueue(emptyMetadataResponse())
            source().browseTracks(containerId = "${PlexLibrarySource.SECTION_PREFIX}1", sort = sort).toList()
            val recorded = server.takeRequest()
            if (expectedSortValue == null) {
                assertTrue("sort=$sort must omit the sort= param entirely", recorded.path!!.contains("sort=").not())
            } else {
                assertTrue(
                    "sort=$sort must map to sort=$expectedSortValue",
                    recorded.path!!.contains("sort=$expectedSortValue") ||
                        recorded.path!!.contains("sort=${expectedSortValue.replace(":", "%3A")}"),
                )
            }
        }
    }

    /**
     * TA1 (what tested): Asserts `sortCapabilities` returns the tightened
     *   distinct-orderings 4-key set (TITLE/ALBUM/ALBUM_ARTIST/RECENT — Gate 3
     *   cure wave: ARTIST is dropped because it collapses to the same
     *   `artist.titleSort` ordering as ALBUM_ARTIST at this scope) for a
     *   `SECTION_PREFIX`-shaped containerId, and [emptySet] for
     *   [PlexLibrarySource.ROOT_CONTAINER_ID], an `ARTIST_PREFIX`-shaped, an
     *   `ALBUM_PREFIX`-shaped, and a `SEARCH_PREFIX`-shaped containerId.
     * TA2 (user-observable): the sort control appears ONLY on a Plex music
     *   section's own artist index, offering only the ORDERINGS that
     *   actually differ from one another — the section sweep, an artist's
     *   albums, an album's tracks, and search results all show no sort
     *   control, because `/children` and `/hubs/search` do not reliably
     *   honor `sort=`.
     * TA3 (semantics): Preserves the honesty-gate contract and the ratified
     *   "ONLY the section artist index" scoping, and now also never offers a
     *   REDUNDANT key that produces no observable reordering.
     */
    @Test
    fun `sortCapabilities is the tightened distinct-orderings set only for the section artist index, empty elsewhere`() {
        val expected = setOf(BrowseSort.TITLE, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)
        assertEquals(expected, source().sortCapabilities("${PlexLibrarySource.SECTION_PREFIX}1"))
        assertEquals(emptySet<BrowseSort>(), source().sortCapabilities(PlexLibrarySource.ROOT_CONTAINER_ID))
        assertEquals(emptySet<BrowseSort>(), source().sortCapabilities("${PlexLibrarySource.ARTIST_PREFIX}artist-1"))
        assertEquals(emptySet<BrowseSort>(), source().sortCapabilities("${PlexLibrarySource.ALBUM_PREFIX}album-1"))
        assertEquals(emptySet<BrowseSort>(), source().sortCapabilities("${PlexLibrarySource.SEARCH_PREFIX}query"))
    }

    /**
     * TA1 (what tested): Asserts `clientSortCapabilities` returns [emptySet]
     *   for a `SECTION_PREFIX`-shaped containerId (already server-tier
     *   above), and the full native 5-key candidate set for
     *   [PlexLibrarySource.ROOT_CONTAINER_ID], an `ARTIST_PREFIX`-shaped, an
     *   `ALBUM_PREFIX`-shaped, and a `SEARCH_PREFIX`-shaped containerId —
     *   Rite of the Ordered Hand, Gate 2: the exact COMPLEMENT of
     *   `sortCapabilities` above.
     * TA2 (user-observable): the client sort control appears on the root
     *   section list, an artist's albums, an album's tracks, and search
     *   results — every container the SERVER tier withholds — while a
     *   section's own artist index continues to show ONLY the server-tier
     *   control (never both).
     * TA3 (semantics): Preserves the two-tier partition contract
     *   ([LibrarySource.clientSortCapabilities]'s own KDoc).
     */
    @Test
    fun `clientSortCapabilities is the full candidate set for every non-section container, empty at section`() {
        val fullCandidate = setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)
        assertEquals(fullCandidate, source().clientSortCapabilities(PlexLibrarySource.ROOT_CONTAINER_ID))
        assertEquals(emptySet<BrowseSort>(), source().clientSortCapabilities("${PlexLibrarySource.SECTION_PREFIX}1"))
        assertEquals(fullCandidate, source().clientSortCapabilities("${PlexLibrarySource.ARTIST_PREFIX}artist-1"))
        assertEquals(fullCandidate, source().clientSortCapabilities("${PlexLibrarySource.ALBUM_PREFIX}album-1"))
    }

    /**
     * TA1 (what tested): Asserts `clientSortCapabilities("search:<query>")`
     *   returns [emptySet] — Ordered Hand G2 Veritas cure (Noosphericus P1),
     *   overriding what would otherwise be the non-section "full candidate"
     *   branch above.
     * TA2 (user-observable): a Plex search result never shows a client sort
     *   control either — `/hubs/search` returns a relevance-bounded window
     *   with `totalSize` hardcoded `null`; client-sorting it could silently
     *   hide a top-sorting match ranked below the window.
     * TA3 (semantics): Preserves the fidelity-truth floor — a container not
     *   being section-scoped is necessary but not sufficient for client
     *   sortability; a search container is withheld on BOTH tiers now.
     */
    @Test
    fun `clientSortCapabilities is empty for a search containerId`() {
        assertEquals(emptySet<BrowseSort>(), source().clientSortCapabilities("${PlexLibrarySource.SEARCH_PREFIX}query"))
    }

    /**
     * TA1 (what tested): Asserts `supportsSearch()` is unconditionally `true`.
     * TA2 (user-observable): the network browse search field renders for
     *   every Plex server — `/hubs/search` is already this class's own
     *   [PlexLibrarySource.browseSearch] branch.
     * TA3 (semantics): Preserves the Rite of the Mirrored Hand, Gate 5
     *   capability honesty gate for this lane.
     */
    @Test
    fun `supportsSearch is unconditionally true`() {
        assertEquals(true, source().supportsSearch())
    }
}
