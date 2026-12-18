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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-function tests for the client-side sort math introduced by Rite of
 * the Ordered Hand, Gate 2 (`NetworkBrowseSort.kt`) — [availableClientSortKeys],
 * [sortNetworkTracks], [sortNetworkContainers]. No Compose/ViewModel
 * involved; these are the honesty-critical functions the screen's own
 * `ContentDirectoryBrowseSortGateSourceGrepTest` grep-pins reference by name.
 */
class NetworkBrowseSortTest {

    // -------------------------------------------------------------------------
    // Fixtures
    // -------------------------------------------------------------------------

    private fun track(
        id: String,
        title: String,
        artist: String? = null,
        album: String? = null,
        albumArtist: String? = null,
        dateAddedEpochMs: Long? = null,
        trackNumber: Int? = null,
        discNumber: Int? = null,
        fileName: String? = null,
    ): NetworkTrack = NetworkTrack(
        serverId = "server-1",
        id = id,
        uri = "http://server/$id.flac",
        title = title,
        artist = artist,
        album = album,
        albumArtUri = null,
        durationMs = 200_000L,
        advertised = Advertised.Didl(protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0", allResourcesTranscoded = false),
        albumArtist = albumArtist,
        dateAddedEpochMs = dateAddedEpochMs,
        trackNumber = trackNumber,
        discNumber = discNumber,
        fileName = fileName,
    )

    private fun container(
        id: String,
        title: String,
        albumArtist: String? = null,
        dateAddedEpochMs: Long? = null,
    ): NetworkContainer = NetworkContainer(
        id = id,
        title = title,
        childCount = null,
        albumArtist = albumArtist,
        dateAddedEpochMs = dateAddedEpochMs,
    )

    // -------------------------------------------------------------------------
    // sortNetworkTracks
    // -------------------------------------------------------------------------

    /**
     * TA1: ServerDefault returns the input list unchanged (identity, same
     * instance-equal order, not merely equal contents).
     * TA2: a listener who has not chosen a sort key sees exactly the
     * as-loaded/server order, never a silently-applied reorder.
     * TA3: preserves the dormancy contract mirrored from [BrowseSort]'s own
     * ServerDefault member KDoc, applied to the client tier.
     */
    @Test
    fun `sortNetworkTracks ServerDefault is identity`() {
        val tracks = listOf(track("3", "C"), track("1", "A"), track("2", "B"))
        assertEquals(tracks, sortNetworkTracks(tracks, BrowseSort.ServerDefault))
    }

    /**
     * TA1: TITLE orders case/accent-insensitively via the SECONDARY-strength
     * Collator, mirroring [buildLibraryItems]'s own idiom.
     * TA2: a listener sorting by Title sees a natural alphabetical order
     * regardless of case ("Ärger" sorts near "Arger", not after every
     * lowercase entry by raw codepoint).
     * TA3: preserves the Collator.SECONDARY idiom this rite mirrors from the
     * local canon.
     */
    @Test
    fun `sortNetworkTracks TITLE orders case-insensitively via Collator`() {
        val tracks = listOf(track("1", "banana"), track("2", "Apple"), track("3", "cherry"))
        val sorted = sortNetworkTracks(tracks, BrowseSort.TITLE)
        assertEquals(listOf("Apple", "banana", "cherry"), sorted.map { it.title })
    }

    /**
     * TA1: ARTIST orders by [NetworkTrack.artist] with a null-artist track
     * sorted LAST, then by title as tiebreak among equal/null artists.
     * TA2: a track with no artist metadata never masquerades as
     * alphabetically first — it always falls to the end of an Artist sort.
     * TA3: preserves the total/stable/nulls-last comparator contract this
     * rite specifies for every field-based client sort key.
     */
    @Test
    fun `sortNetworkTracks ARTIST sorts nulls last with title tiebreak`() {
        val tracks = listOf(
            track("1", "Zed", artist = null),
            track("2", "Bee", artist = "Beta"),
            track("3", "Aye", artist = "Alpha"),
            track("4", "Cee", artist = "Alpha"),
        )
        val sorted = sortNetworkTracks(tracks, BrowseSort.ARTIST)
        assertEquals(listOf("3", "4", "2", "1"), sorted.map { it.id })
    }

    /**
     * TA1: ALBUM orders by [NetworkTrack.album] with nulls last, title
     * tiebreak among equal albums.
     * TA2: a track with no album tag falls to the end of an Album sort
     * rather than sorting before every named album.
     * TA3: mirrors the ARTIST nulls-last contract for the ALBUM field.
     */
    @Test
    fun `sortNetworkTracks ALBUM sorts nulls last with title tiebreak`() {
        val tracks = listOf(
            track("1", "Zed", album = null),
            track("2", "Bee", album = "Gamma"),
            track("3", "Aye", album = "Alpha"),
        )
        val sorted = sortNetworkTracks(tracks, BrowseSort.ALBUM)
        assertEquals(listOf("3", "2", "1"), sorted.map { it.id })
    }

    /**
     * TA1: ALBUM_ARTIST orders by [NetworkTrack.albumArtist] with nulls
     * last, title tiebreak among equal album-artists.
     * TA2: a track lacking the album-artist enrichment (Ordered Hand G1)
     * falls to the end of an Album Artist sort rather than being mistaken
     * for an intentionally-blank leading entry.
     * TA3: mirrors the ARTIST/ALBUM nulls-last contract for the enriched
     * ALBUM_ARTIST field.
     */
    @Test
    fun `sortNetworkTracks ALBUM_ARTIST sorts nulls last with title tiebreak`() {
        val tracks = listOf(
            track("1", "Zed", albumArtist = null),
            track("2", "Bee", albumArtist = "Various"),
            track("3", "Aye", albumArtist = "Beatles"),
        )
        val sorted = sortNetworkTracks(tracks, BrowseSort.ALBUM_ARTIST)
        assertEquals(listOf("3", "2", "1"), sorted.map { it.id })
    }

    /**
     * TA1: RECENT orders by [NetworkTrack.dateAddedEpochMs] DESCENDING
     * (newest first), with a null date sorted LAST (never masquerading as
     * newest), title tiebreak among equal/null dates.
     * TA2: a listener sorting by Recent sees the truly newest-added track
     * first; a track whose "date added" the lane could never populate
     * never appears to have just been added.
     * TA3: preserves the Ordered Hand G2 brief's explicit "nulls last means
     * a missing date never masquerades as newest" ruling.
     */
    @Test
    fun `sortNetworkTracks RECENT orders newest-first with nulls last`() {
        val tracks = listOf(
            track("1", "Zed", dateAddedEpochMs = null),
            track("2", "Bee", dateAddedEpochMs = 1_000L),
            track("3", "Aye", dateAddedEpochMs = 3_000L),
            track("4", "Cee", dateAddedEpochMs = 2_000L),
        )
        val sorted = sortNetworkTracks(tracks, BrowseSort.RECENT)
        assertEquals(listOf("3", "4", "2", "1"), sorted.map { it.id })
    }

    // -------------------------------------------------------------------------
    // sortNetworkContainers
    // -------------------------------------------------------------------------

    /** ServerDefault is identity for containers, mirroring the track case. */
    @Test
    fun `sortNetworkContainers ServerDefault is identity`() {
        val containers = listOf(container("3", "C"), container("1", "A"), container("2", "B"))
        assertEquals(containers, sortNetworkContainers(containers, BrowseSort.ServerDefault))
    }

    /**
     * TA1: TITLE and ALBUM both order by [NetworkContainer.title] — a
     * container's album name IS its title, so the two keys are the same
     * ordering at this type's granularity.
     * TA2: a listener choosing either "Title" or "Album" on a container
     * list (e.g. an artist's albums) sees the identical, correct
     * alphabetical order.
     * TA3: preserves the collapse this rite's brief specifies for
     * [NetworkContainer]'s narrower field set.
     */
    @Test
    fun `sortNetworkContainers TITLE and ALBUM both order by title`() {
        val containers = listOf(container("1", "banana"), container("2", "Apple"), container("3", "cherry"))
        assertEquals(listOf("Apple", "banana", "cherry"), sortNetworkContainers(containers, BrowseSort.TITLE).map { it.title })
        assertEquals(listOf("Apple", "banana", "cherry"), sortNetworkContainers(containers, BrowseSort.ALBUM).map { it.title })
    }

    /**
     * TA1: ARTIST and ALBUM_ARTIST both order by [NetworkContainer.albumArtist]
     * with nulls last, title tiebreak.
     * TA2: a listener choosing either "Artist" or "Album Artist" on a
     * container list sees the identical, correct grouping — a container
     * lacking the enrichment falls to the end.
     * TA3: preserves the collapse this rite's brief specifies for
     * [NetworkContainer]'s narrower field set.
     */
    @Test
    fun `sortNetworkContainers ARTIST and ALBUM_ARTIST both order by albumArtist nulls last`() {
        val containers = listOf(
            container("1", "Zed", albumArtist = null),
            container("2", "Bee", albumArtist = "Various"),
            container("3", "Aye", albumArtist = "Beatles"),
        )
        assertEquals(listOf("3", "2", "1"), sortNetworkContainers(containers, BrowseSort.ARTIST).map { it.id })
        assertEquals(listOf("3", "2", "1"), sortNetworkContainers(containers, BrowseSort.ALBUM_ARTIST).map { it.id })
    }

    /**
     * TA1: RECENT orders by [NetworkContainer.dateAddedEpochMs] descending
     * with nulls last, title tiebreak.
     * TA2: mirrors the track-level RECENT contract for container listings
     * (e.g. an artist's albums by date added).
     * TA3: preserves the newest-first/nulls-last contract at the container
     * granularity.
     */
    @Test
    fun `sortNetworkContainers RECENT orders newest-first with nulls last`() {
        val containers = listOf(
            container("1", "Zed", dateAddedEpochMs = null),
            container("2", "Bee", dateAddedEpochMs = 1_000L),
            container("3", "Aye", dateAddedEpochMs = 3_000L),
        )
        assertEquals(listOf("3", "2", "1"), sortNetworkContainers(containers, BrowseSort.RECENT).map { it.id })
    }

    // -------------------------------------------------------------------------
    // availableClientSortKeys
    // -------------------------------------------------------------------------

    /**
     * TA1: TITLE is kept whenever the candidate set names it, regardless of
     * loaded data — [NetworkTrack.title]/[NetworkContainer.title] are
     * non-null by contract.
     * TA2: the sort control always offers "Title" for any client-sortable
     * container that names it in its candidate set.
     * TA3: preserves the "TITLE always kept" rule this rite's brief states
     * explicitly.
     */
    @Test
    fun `availableClientSortKeys always keeps TITLE when candidate`() {
        val keys = availableClientSortKeys(
            candidate = setOf(BrowseSort.TITLE),
            tracks = emptyList(),
            containers = emptyList(),
        )
        assertEquals(setOf(BrowseSort.TITLE), keys)
    }

    /**
     * TA1: ARTIST/ALBUM are pruned from the candidate set when the loaded
     * tracks list is empty (a container-only listing) — no track carries a
     * non-null artist/album to reorder by.
     * TA2: browsing a container-only list (e.g. an artist index) never
     * offers "Artist" or "Album" sort options that would produce no
     * observable reordering.
     * TA3: preserves the actual-data prune this rite's brief requires for
     * these two track-distinct fields.
     */
    @Test
    fun `availableClientSortKeys prunes ARTIST and ALBUM when no tracks loaded`() {
        val keys = availableClientSortKeys(
            candidate = setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM),
            tracks = emptyList(),
            containers = listOf(container("1", "Artist One")),
        )
        assertEquals(setOf(BrowseSort.TITLE), keys)
    }

    /**
     * TA1: ALBUM_ARTIST/RECENT are pruned when absent from every loaded
     * track and container, kept when present on either type.
     * TA2: a legacy Subsonic server that never populates album-artist
     * offers no "Album Artist" sort option; a server that does populate it
     * (on tracks OR containers) offers it.
     * TA3: preserves the caller-side actual-data prune this rite's brief
     * requires for the two enriched keys, on either candidate type.
     */
    @Test
    fun `availableClientSortKeys prunes ALBUM_ARTIST and RECENT by actual presence on either type`() {
        val candidate = setOf(BrowseSort.TITLE, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)

        val prunedBoth = availableClientSortKeys(
            candidate = candidate,
            tracks = listOf(track("1", "T")),
            containers = emptyList(),
        )
        assertEquals(setOf(BrowseSort.TITLE), prunedBoth)

        val keptViaTrack = availableClientSortKeys(
            candidate = candidate,
            tracks = listOf(track("1", "T", albumArtist = "AA", dateAddedEpochMs = 1L)),
            containers = emptyList(),
        )
        assertEquals(setOf(BrowseSort.TITLE, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT), keptViaTrack)

        val keptViaContainer = availableClientSortKeys(
            candidate = candidate,
            tracks = emptyList(),
            containers = listOf(container("1", "C", albumArtist = "AA", dateAddedEpochMs = 1L)),
        )
        assertEquals(setOf(BrowseSort.TITLE, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT), keptViaContainer)
    }

    /**
     * TA1: the returned set follows [BrowseSort]'s own declaration order
     * regardless of insertion order of the loaded evidence, and never
     * contains [BrowseSort.ServerDefault] even if the caller mistakenly
     * includes it in the candidate set.
     * TA2: the dropdown always presents keys in the same stable order
     * (TITLE, ARTIST, ALBUM, ALBUM_ARTIST, RECENT), and ServerDefault never
     * appears twice (once as the dropdown's own prepended entry, once again
     * from this function).
     * TA3: preserves the enum-order + no-ServerDefault contract this rite's
     * brief states explicitly.
     */
    @Test
    fun `availableClientSortKeys preserves enum order and never includes ServerDefault`() {
        val fullTrack = track("1", "T", artist = "A", album = "Al", albumArtist = "AA", dateAddedEpochMs = 1L)
        val keys = availableClientSortKeys(
            candidate = setOf(
                BrowseSort.ServerDefault,
                BrowseSort.RECENT,
                BrowseSort.ALBUM_ARTIST,
                BrowseSort.ALBUM,
                BrowseSort.ARTIST,
                BrowseSort.TITLE,
            ),
            tracks = listOf(fullTrack),
            containers = emptyList(),
        )
        assertEquals(
            listOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT),
            keys.toList(),
        )
        assertFalse(keys.contains(BrowseSort.ServerDefault))
    }

    /** An empty candidate set (no client sort declared) always yields empty, regardless of loaded evidence. */
    @Test
    fun `availableClientSortKeys is empty when candidate is empty`() {
        val keys = availableClientSortKeys(
            candidate = emptySet(),
            tracks = listOf(track("1", "T", artist = "A", album = "Al", albumArtist = "AA", dateAddedEpochMs = 1L)),
            containers = emptyList(),
        )
        assertTrue(keys.isEmpty())
    }

    // -------------------------------------------------------------------------
    // gatedClientSortKeys — Rite of the Ordered Hand, Gate 2 Veritas cure
    // (Logis P0-core + Scrutator/Logis P2 convergent). The INV-OH-2
    // completeness gate, extracted from ContentDirectoryBrowseScreen's own
    // inline expression into this pure, JVM-testable function.
    // -------------------------------------------------------------------------

    /**
     * TA1: `isComplete = false` yields [emptySet] even with a rich candidate
     *   set and fully-populated tracks/containers.
     * TA2: a listener browsing a still-loading container sees no client
     *   sort control at all, regardless of how much data has streamed in so
     *   far.
     * TA3: preserves INV-OH-2 — the completeness gate is unconditional on
     *   `isComplete`, independent of `hasPartialResults`.
     */
    @Test
    fun `gatedClientSortKeys is empty when isComplete is false, even with rich data`() {
        val richTrack = track("1", "T", artist = "A", album = "Al", albumArtist = "AA", dateAddedEpochMs = 1L)
        val keys = gatedClientSortKeys(
            isComplete = false,
            hasPartialResults = false,
            candidate = setOf(BrowseSort.TITLE, BrowseSort.ARTIST),
            tracks = listOf(richTrack),
            containers = emptyList(),
        )
        assertTrue(keys.isEmpty())
    }

    /**
     * TA1: `isComplete = true` but `hasPartialResults = true` yields
     *   [emptySet] — the gate refuses a partial-with-error accumulation even
     *   though the accumulation itself reports "complete."
     * TA2: a listener whose browse ended in a partial-results warning banner
     *   never sees a client sort control silently reordering the truncated
     *   set it actually received.
     * TA3: preserves INV-OH-2's `!hasPartialResults` half of the gate.
     */
    @Test
    fun `gatedClientSortKeys is empty when hasPartialResults is true`() {
        val keys = gatedClientSortKeys(
            isComplete = true,
            hasPartialResults = true,
            candidate = setOf(BrowseSort.TITLE),
            tracks = listOf(track("1", "T")),
            containers = emptyList(),
        )
        assertTrue(keys.isEmpty())
    }

    /**
     * TA1: `isComplete = true && !hasPartialResults` delegates to
     *   [availableClientSortKeys] with the same arguments, producing the
     *   identical result.
     * TA2: a listener browsing a fully-and-cleanly-accumulated container
     *   sees the client sort control offering exactly the actual-data-pruned
     *   candidate set.
     * TA3: preserves the pass-through contract — [gatedClientSortKeys] adds
     *   no additional pruning of its own beyond the completeness gate.
     */
    @Test
    fun `gatedClientSortKeys delegates to availableClientSortKeys when complete and not partial`() {
        val fullTrack = track("1", "T", artist = "A", album = "Al", albumArtist = "AA", dateAddedEpochMs = 1L)
        val candidate = setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)
        val expected = availableClientSortKeys(candidate, listOf(fullTrack), emptyList())
        val actual = gatedClientSortKeys(
            isComplete = true,
            hasPartialResults = false,
            candidate = candidate,
            tracks = listOf(fullTrack),
            containers = emptyList(),
        )
        assertEquals(expected, actual)
    }

    // -------------------------------------------------------------------------
    // shouldShowSortChip — Rite of the Ordered Hand, Gate 2 Veritas cure.
    // -------------------------------------------------------------------------

    /**
     * TA1: both empty sets yields `false`.
     * TA2: a container with no server-honorable and no client-honorable sort
     *   shows no sort chip at all.
     * TA3: preserves the "neither tier offers anything" floor.
     */
    @Test
    fun `shouldShowSortChip is false when both server and client capability sets are empty`() {
        assertFalse(shouldShowSortChip(emptySet(), emptySet()))
    }

    /**
     * TA1: a non-empty [serverCaps] with empty [clientKeys] yields `true`.
     * TA2: a server-tier-sortable container (e.g. a Subsonic root album
     *   sweep) shows the sort chip.
     * TA3: preserves the union contract's server-tier arm.
     */
    @Test
    fun `shouldShowSortChip is true when serverCaps is non-empty`() {
        assertTrue(shouldShowSortChip(setOf(BrowseSort.TITLE), emptySet()))
    }

    /**
     * TA1: an empty [serverCaps] with non-empty [clientKeys] yields `true`.
     * TA2: a client-tier-sortable container (e.g. an album's own track
     *   listing) shows the sort chip.
     * TA3: preserves the union contract's client-tier arm.
     */
    @Test
    fun `shouldShowSortChip is true when clientKeys is non-empty`() {
        assertTrue(shouldShowSortChip(emptySet(), setOf(BrowseSort.TITLE)))
    }

    // -------------------------------------------------------------------------
    // pinFirst — Named Garland G1 cure wave 4 (Scrutator P1). Cures NG-I7 at
    // the root of a lane (e.g. Plex) whose clientSortCapabilities is the full
    // set: the synthetic "Server Playlists" folder must stay FIRST on every
    // sort key, not just ServerDefault.
    // -------------------------------------------------------------------------

    private val isPlaylistsFolder: (NetworkContainer) -> Boolean = { it.id == "playlists" }

    /**
     * TA1: for EVERY [BrowseSort] value, a list with the playlists folder
     *   (id `"playlists"`, title `"Server Playlists"`) placed LAST among
     *   three ordinary sections yields the folder FIRST, followed by the
     *   remaining three sorted by that key.
     * TA2: a listener who taps ANY sort chip at a root that mixes the
     *   synthetic playlists folder in with ordinary rows (e.g. Plex, whose
     *   root offers the full sort-key set) still sees the folder pinned at
     *   the top, exactly as at ServerDefault — never buried alphabetically
     *   among real sections.
     * TA3: campaign doc NG-I7 ("the synthetic folder is emitted first on
     *   every root sort key"); cures the Plex-specific regression that
     *   surfaces only because Plex's root offers the full client-sortable
     *   key set (Ordered Hand G2, `PlexLibrarySourceSortTest.kt:153`).
     */
    @Test
    fun `pinFirst keeps the playlists folder first on every sort key`() {
        val folder = container("playlists", "Server Playlists")
        val aardvark = container("aardvark", "Aardvark")
        val music = container("music", "Music")
        val zebra = container("zebra", "Zebra")
        val input = listOf(aardvark, music, zebra, folder)

        for (mode in BrowseSort.entries) {
            val result = pinFirst(input, isPlaylistsFolder, mode)
            assertEquals("mode=$mode: folder must be first", folder, result.first())
            assertEquals(
                "mode=$mode: remainder must match sortNetworkContainers over the non-pinned rows",
                sortNetworkContainers(listOf(aardvark, music, zebra), mode),
                result.drop(1),
            )
        }
    }

    /**
     * TA1: [BrowseSort.ServerDefault] leaves the non-pinned rows' relative
     *   order UNTOUCHED — [pinFirst] is a strict no-op versus the original
     *   list whenever the pinned row was already first (§4.2's own
     *   prepend-only emission discipline).
     * TA2: a listener who has not chosen a sort key sees the exact
     *   as-loaded/server order, with the playlists folder exactly where the
     *   lane itself already placed it (first) — [pinFirst] introduces no
     *   reordering of its own at ServerDefault.
     * TA3: campaign doc NG-I7; mirrors [sortNetworkContainers]'s own
     *   ServerDefault-is-identity contract.
     */
    @Test
    fun `pinFirst is a no-op at ServerDefault when the folder already leads`() {
        val folder = container("playlists", "Server Playlists")
        val aardvark = container("aardvark", "Aardvark")
        val music = container("music", "Music")
        val zebra = container("zebra", "Zebra")
        val input = listOf(folder, aardvark, music, zebra)

        assertEquals(input, pinFirst(input, isPlaylistsFolder, BrowseSort.ServerDefault))
    }

    /**
     * TA1: a [containers] list with no row [isPinned] answers `true` for is
     *   byte-identical to calling [sortNetworkContainers] directly, for
     *   every [BrowseSort] value.
     * TA2: a lane whose [supportsPlaylists] is `false` (DLNA) — or any
     *   ordinary non-root container with no playlists folder present at all
     *   — sees IDENTICAL sort behavior to before this cure; [pinFirst]
     *   changes nothing when there is nothing to pin.
     * TA3: campaign doc NG-I7; [pinFirst]'s own KDoc "byte-identical to
     *   calling sortNetworkContainers directly" claim.
     */
    @Test
    fun `pinFirst with nothing pinned is identical to sortNetworkContainers alone`() {
        val aardvark = container("aardvark", "Aardvark")
        val music = container("music", "Music")
        val zebra = container("zebra", "Zebra")
        val input = listOf(zebra, aardvark, music)

        for (mode in BrowseSort.entries) {
            assertEquals(
                "mode=$mode",
                sortNetworkContainers(input, mode),
                pinFirst(input, isPlaylistsFolder, mode),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Track number, file name, and the disc-aware album order
    // -------------------------------------------------------------------------

    private val allKeys = setOf(BrowseSort.TITLE, BrowseSort.TRACK, BrowseSort.FILENAME)

    @Test
    fun `Track and File name are offered when a loaded track carries the field, and only then`() {
        val bare = listOf(track("1", "A"), track("2", "B"))
        assertEquals(setOf(BrowseSort.TITLE), availableClientSortKeys(allKeys, bare, emptyList()))
        assertEquals(setOf(BrowseSort.TITLE, BrowseSort.TRACK), availableClientSortKeys(allKeys, bare + track("3", "C", trackNumber = 1), emptyList()))
        assertEquals(setOf(BrowseSort.TITLE, BrowseSort.FILENAME), availableClientSortKeys(allKeys, bare + track("3", "C", fileName = "c.flac"), emptyList()))
        // A disc number alone is not a track order.
        assertEquals(setOf(BrowseSort.TITLE), availableClientSortKeys(allKeys, bare + track("3", "C", discNumber = 2), emptyList()))
    }

    @Test
    fun `the gate withholds Track and File name over a partial listing`() {
        val tracks = listOf(track("1", "A", trackNumber = 1, fileName = "a.flac"))
        assertEquals(emptySet<BrowseSort>(), gatedClientSortKeys(false, false, allKeys, tracks, emptyList()))
        assertEquals(emptySet<BrowseSort>(), gatedClientSortKeys(true, true, allKeys, tracks, emptyList()))
        assertEquals(allKeys, gatedClientSortKeys(true, false, allKeys, tracks, emptyList()))
    }

    private fun ids(tracks: List<NetworkTrack>) = tracks.map { it.id }

    @Test
    fun `Track orders disc then track then title across a multi-disc listing`() {
        val tracks = listOf(
            track("d2t2", "Z", trackNumber = 2, discNumber = 2),
            track("d1t2", "Y", trackNumber = 2, discNumber = 1),
            track("d2t1", "X", trackNumber = 1, discNumber = 2),
            track("d1t1", "W", trackNumber = 1, discNumber = 1),
        )
        assertEquals(listOf("d1t1", "d1t2", "d2t1", "d2t2"), ids(sortNetworkTracks(tracks, BrowseSort.TRACK)))
    }

    @Test
    fun `Track counts a null, zero or negative disc as disc one`() {
        val tracks = listOf(
            track("disc2", "A", trackNumber = 1, discNumber = 2),
            track("null", "B", trackNumber = 2, discNumber = null),
            track("zero", "C", trackNumber = 1, discNumber = 0),
            track("neg", "D", trackNumber = 3, discNumber = -1),
        )
        assertEquals(listOf("zero", "null", "neg", "disc2"), ids(sortNetworkTracks(tracks, BrowseSort.TRACK)))
    }

    @Test
    fun `Track puts a track with no number after the numbered ones, by title, and ties fall to title ignoring case`() {
        val tracks = listOf(
            track("zeta", "Zeta"),
            track("two", "Two", trackNumber = 2),
            track("alpha", "alpha"),
            track("one-b", "beta", trackNumber = 1),
            track("one-a", "Alpha", trackNumber = 1),
        )
        assertEquals(listOf("one-a", "one-b", "two", "alpha", "zeta"), ids(sortNetworkTracks(tracks, BrowseSort.TRACK)))
    }

    @Test
    fun `File name orders case-insensitively, a track with no file name among the file names by its title`() {
        // Behaviour change: a track with no file name used to sort after every named one; it now
        // takes its title as its key, in the same order as the file names.
        val tracks = listOf(
            track("c", "T3", fileName = "charlie.flac"),
            track("none-z", "Zulu"),
            track("b", "T2", fileName = "Bravo.flac"),
            track("none-b", "bravo-title"),
            track("a", "T1", fileName = "alpha.flac"),
            track("none-a", "Alpha"),
        )
        assertEquals(listOf("none-a", "a", "b", "none-b", "c", "none-z"), ids(sortNetworkTracks(tracks, BrowseSort.FILENAME)))
    }

    @Test
    fun `File name ties keep the incoming order, the order a folder walk delivers them in`() {
        val tracks = listOf(track("2", "Beta", fileName = "same.flac"), track("1", "Alpha", fileName = "SAME.flac"))
        // Behaviour change: no title tiebreak any more; equal keys (case aside) stay as they came.
        assertEquals(listOf("2", "1"), ids(sortNetworkTracks(tracks, BrowseSort.FILENAME)))
    }

    @Test
    fun `Album orders album then disc then track then title when disc and track are present`() {
        val tracks = listOf(
            track("b-d1t1", "Q", album = "Beta", trackNumber = 1, discNumber = 1),
            track("a-d2t1", "R", album = "Alpha", trackNumber = 1, discNumber = 2),
            track("a-d1t2", "S", album = "Alpha", trackNumber = 2, discNumber = 1),
            track("a-d1t1", "T", album = "Alpha", trackNumber = 1, discNumber = 1),
            track("a-d1-none", "A", album = "Alpha", discNumber = 1),
        )
        assertEquals(
            listOf("a-d1t1", "a-d1t2", "a-d1-none", "a-d2t1", "b-d1t1"),
            ids(sortNetworkTracks(tracks, BrowseSort.ALBUM)),
        )
    }

    @Test
    fun `Album keeps album then title when no track carries a disc or track number`() {
        val tracks = listOf(
            track("b2", "Zed", album = "Beta"),
            track("a2", "beta", album = "Alpha"),
            track("b1", "Able", album = "Beta"),
            track("a1", "Alpha", album = "Alpha"),
            track("none", "Nothing"),
        )
        assertEquals(listOf("a1", "a2", "b1", "b2", "none"), ids(sortNetworkTracks(tracks, BrowseSort.ALBUM)))
    }

    @Test
    fun `Track and File name leave containers in title order`() {
        val containers = listOf(container("2", "Beta"), container("1", "alpha"))
        for (mode in listOf(BrowseSort.TRACK, BrowseSort.FILENAME)) {
            assertEquals(listOf("1", "2"), sortNetworkContainers(containers, mode).map { it.id })
        }
    }

    // -------------------------------------------------------------------------
    // OLDEST
    // -------------------------------------------------------------------------

    @Test
    fun `sortNetworkTracks OLDEST orders oldest first, a track with no date reading as the oldest, ties keeping their order`() {
        val tracks = listOf(
            track("new", "Zed", dateAddedEpochMs = 3_000L),
            track("tie-1", "Yak", dateAddedEpochMs = 2_000L),
            track("none", "Xi", dateAddedEpochMs = null),
            track("old", "Wu", dateAddedEpochMs = 1_000L),
            track("tie-2", "Aye", dateAddedEpochMs = 2_000L),
        )
        assertEquals(listOf("none", "old", "tie-1", "tie-2", "new"), ids(sortNetworkTracks(tracks, BrowseSort.OLDEST)))
    }

    @Test
    fun `sortNetworkContainers OLDEST orders by title like the other track-only orders`() {
        val containers = listOf(container("1", "Zed", dateAddedEpochMs = 1L), container("2", "Alpha", dateAddedEpochMs = 9L))
        assertEquals(listOf("2", "1"), sortNetworkContainers(containers, BrowseSort.OLDEST).map { it.id })
    }

    @Test
    fun `availableClientSortKeys keeps OLDEST on the same presence test as RECENT`() {
        val candidate = setOf(BrowseSort.TITLE, BrowseSort.RECENT, BrowseSort.OLDEST)
        assertEquals(setOf(BrowseSort.TITLE), availableClientSortKeys(candidate, listOf(track("1", "T")), emptyList()))
        assertEquals(candidate, availableClientSortKeys(candidate, listOf(track("1", "T", dateAddedEpochMs = 1L)), emptyList()))
        assertEquals(candidate, availableClientSortKeys(candidate, emptyList(), listOf(container("1", "C", dateAddedEpochMs = 1L))))
    }
}
