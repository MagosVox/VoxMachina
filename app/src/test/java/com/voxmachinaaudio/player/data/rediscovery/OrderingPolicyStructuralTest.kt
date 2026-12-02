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

package com.voxmachinaaudio.player.data.rediscovery

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.rediscovery.rollups.AnchorAlbumDensityData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [OrderingPolicy.Structural] via [RediscoveryScoringEngine.scoreStructural].
 *
 * Rite of the Witnessed Wire G2 (2026-05-31) — §4.G2 contract.
 *
 * Test 1: structural path returns non-empty selected against a 30-song anchor-album fixture.
 * Test 2: ordering correctness — AnchorAlbumDensityDesc primary, TrackNumberAsc secondary.
 * Test 3: per-album cap (maxPerAlbum=10) applies even when one album has 15 tracks.
 * Test 4: minHitsFloor gate — fixture smaller than floor returns hidden=true.
 */
class OrderingPolicyStructuralTest {

    private val today = "2026-05-31"

    // No signals needed for the structural path — the engine skips scoring.
    private val noSignals: Map<RediscoverySignalId, RediscoverySignal> = emptyMap()

    private fun song(
        id: Long,
        albumId: Long,
        artist: String = "Artist$albumId",
        trackNumber: Int? = null,
    ) = SongEntity(
        id = id,
        title = "Track $id",
        artist = artist,
        album = "Album $albumId",
        albumId = albumId,
        durationMs = 240_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = true,
        canonicalLocation = "/music",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        genre = null,
        bpm = null,
        initialKey = null,
        composer = null,
        trackNumber = trackNumber,
    )

    /**
     * Build a [RediscoveryShelfRule] using [OrderingPolicy.Structural] for the standard
     * `from_same_shelf`-style configuration: AnchorAlbumDensityDesc + TrackNumberAsc,
     * maxPerArtist=3, maxPerAlbum=10, minHitsFloor=[minHitsFloor].
     */
    private fun structuralRule(
        anchorAlbumIds: Set<Long>,
        minHitsFloor: Int = 20,
    ): RediscoveryShelfRule = RediscoveryShelfRule(
        slug = AuguryShelfSlugs.FROM_SAME_SHELF,
        title = "from_same_shelf",
        priority = 35,
        outputKind = OutputKind.TRACKS,
        candidatePredicate = AlbumIdInSet(anchorAlbumIds),
        ordering = OrderingPolicy.Structural(
            orderBy = listOf(
                StructuralOrderKey.AnchorAlbumDensityDesc,
                StructuralOrderKey.TrackNumberAsc,
            ),
        ),
        guards = ShelfGuards(maxPerArtist = 3, maxPerAlbum = 10),
        cap = 100,
        minHitsFloor = minHitsFloor,
        refresh = Refresh.DAILY,
    )

    // ---- Test 1: non-empty selection against a 30-song 3-album fixture ----

    /**
     * scoreStructural returns non-empty selected for a fixture of 30 songs across 3 anchor
     * albums with anchor densities 5 / 3 / 2.
     *
     * Rite of the Witnessed Wire G2 §4.G2 — Test 1.
     */
    @Test
    fun `scoreStructural returns non-empty selection for standard 30-song fixture`() {
        val albumA = 10L // density 5
        val albumB = 20L // density 3
        val albumC = 30L // density 2

        val songs = buildFixture30(albumA, albumB, albumC)
        val anchorDensities = mapOf(albumA to 5, albumB to 3, albumC to 2)

        val rollups = Rollups(
            anchorAlbumDensity = AnchorAlbumDensityData(
                topAnchorAlbumCount = 5,
                anchorAlbumDensities = anchorDensities,
            ),
        )
        val ctx = RediscoveryContext(dayKey = today, chunk = null, rollups = rollups)
        val rule = structuralRule(anchorAlbumIds = setOf(albumA, albumB, albumC), minHitsFloor = 1)

        val engine = RediscoveryScoringEngine(
            signals = noSignals,
            fatigueProvider = { _, _, _ -> emptyList() },
        )
        val result = engine.score(rule, songs, ctx)

        assertFalse("Result must not be hidden with 30-song fixture (minHitsFloor=1)", result.hidden)
        assertTrue(
            "selected must be non-empty. Got ${result.selected.size}",
            result.selected.isNotEmpty(),
        )
    }

    // ---- Test 2: ordering correctness — density DESC, then trackNumber ASC ----

    /**
     * Within the selected set, songs from the densest anchor album (density 5) appear before
     * songs from the next-densest (density 3), which appear before density 2. Within each
     * album, trackNumber is ascending.
     *
     * Uses maxPerArtist=999 so artist cap does not interfere with order verification.
     * Rite of the Witnessed Wire G2 §4.G2 — Test 2.
     */
    @Test
    fun `scoreStructural orders by anchor density DESC then trackNumber ASC`() {
        val albumA = 10L // density 5, 10 tracks numbered 1..10
        val albumB = 20L // density 3, 10 tracks numbered 1..10
        val albumC = 30L // density 2, 10 tracks numbered 1..10

        // Each album: 10 songs with trackNumber 1..10, unique song ids, same artist per album.
        val songsA = (1..10).map { t ->
            song(id = 100L + t, albumId = albumA, artist = "ArtistA", trackNumber = t)
        }
        val songsB = (1..10).map { t ->
            song(id = 200L + t, albumId = albumB, artist = "ArtistB", trackNumber = t)
        }
        val songsC = (1..10).map { t ->
            song(id = 300L + t, albumId = albumC, artist = "ArtistC", trackNumber = t)
        }
        val allSongs = songsA + songsB + songsC

        val anchorDensities = mapOf(albumA to 5, albumB to 3, albumC to 2)
        val rollups = Rollups(
            anchorAlbumDensity = AnchorAlbumDensityData(
                topAnchorAlbumCount = 5,
                anchorAlbumDensities = anchorDensities,
            ),
        )
        val ctx = RediscoveryContext(dayKey = today, chunk = null, rollups = rollups)

        // Override maxPerArtist to 999 so the artist cap doesn't trim album A before we see
        // 5 tracks from it; per-album cap still 10 (covers all 10 tracks per album).
        val rule = RediscoveryShelfRule(
            slug = AuguryShelfSlugs.FROM_SAME_SHELF,
            title = "from_same_shelf",
            priority = 35,
            outputKind = OutputKind.TRACKS,
            candidatePredicate = AlbumIdInSet(setOf(albumA, albumB, albumC)),
            ordering = OrderingPolicy.Structural(
                orderBy = listOf(
                    StructuralOrderKey.AnchorAlbumDensityDesc,
                    StructuralOrderKey.TrackNumberAsc,
                ),
            ),
            guards = ShelfGuards(maxPerArtist = 999, maxPerAlbum = 10),
            cap = 100,
            minHitsFloor = 1,
            refresh = Refresh.DAILY,
        )

        val engine = RediscoveryScoringEngine(
            signals = noSignals,
            fatigueProvider = { _, _, _ -> emptyList() },
        )
        val result = engine.score(rule, allSongs, ctx)

        assertFalse("Result must not be hidden", result.hidden)
        assertEquals("Expected 30 selected (10 per album, no caps hit)", 30, result.selected.size)

        // First 10 must all be from albumA (density 5).
        val first10Albums = result.selected.take(10).map { it.song.albumId }
        assertTrue(
            "First 10 selected must be from albumA (density 5). Got: $first10Albums",
            first10Albums.all { it == albumA },
        )

        // Next 10 must all be from albumB (density 3).
        val next10Albums = result.selected.drop(10).take(10).map { it.song.albumId }
        assertTrue(
            "Next 10 selected must be from albumB (density 3). Got: $next10Albums",
            next10Albums.all { it == albumB },
        )

        // Last 10 must all be from albumC (density 2).
        val last10Albums = result.selected.drop(20).map { it.song.albumId }
        assertTrue(
            "Last 10 selected must be from albumC (density 2). Got: $last10Albums",
            last10Albums.all { it == albumC },
        )

        // Within each album block, trackNumber is ascending.
        val albumASelected = result.selected.filter { it.song.albumId == albumA }
        val albumATrackNumbers = albumASelected.map { it.song.trackNumber }
        assertEquals(
            "albumA tracks must be in trackNumber ASC order",
            albumATrackNumbers.sortedBy { it ?: Int.MAX_VALUE },
            albumATrackNumbers,
        )
    }

    // ---- Test 3: per-album cap of 10 applies even for a 15-track album ----

    /**
     * When one anchor album contributes 15 candidates, only 10 are selected (maxPerAlbum=10).
     *
     * Rite of the Witnessed Wire G2 §4.G2 — Test 3.
     */
    @Test
    fun `scoreStructural respects per-album cap of 10`() {
        val albumDense = 10L // 15 tracks — will be capped at 10
        val albumOther = 20L // 5 tracks — all selected

        val denseSongs = (1..15).map { t ->
            song(id = 100L + t, albumId = albumDense, artist = "ArtistDense", trackNumber = t)
        }
        val otherSongs = (1..5).map { t ->
            song(id = 200L + t, albumId = albumOther, artist = "ArtistOther", trackNumber = t)
        }
        val allSongs = denseSongs + otherSongs

        val anchorDensities = mapOf(albumDense to 10, albumOther to 5)
        val rollups = Rollups(
            anchorAlbumDensity = AnchorAlbumDensityData(
                topAnchorAlbumCount = 10,
                anchorAlbumDensities = anchorDensities,
            ),
        )
        val ctx = RediscoveryContext(dayKey = today, chunk = null, rollups = rollups)

        val rule = RediscoveryShelfRule(
            slug = AuguryShelfSlugs.FROM_SAME_SHELF,
            title = "from_same_shelf",
            priority = 35,
            outputKind = OutputKind.TRACKS,
            candidatePredicate = AlbumIdInSet(setOf(albumDense, albumOther)),
            ordering = OrderingPolicy.Structural(
                orderBy = listOf(
                    StructuralOrderKey.AnchorAlbumDensityDesc,
                    StructuralOrderKey.TrackNumberAsc,
                ),
            ),
            guards = ShelfGuards(maxPerArtist = 999, maxPerAlbum = 10),
            cap = 100,
            minHitsFloor = 1,
            refresh = Refresh.DAILY,
        )

        val engine = RediscoveryScoringEngine(
            signals = noSignals,
            fatigueProvider = { _, _, _ -> emptyList() },
        )
        val result = engine.score(rule, allSongs, ctx)

        val denseCount = result.selected.count { it.song.albumId == albumDense }
        assertEquals(
            "Dense album (15 tracks) must be capped at 10 by maxPerAlbum",
            10,
            denseCount,
        )
        val otherCount = result.selected.count { it.song.albumId == albumOther }
        assertEquals("Other album (5 tracks) all selected", 5, otherCount)
    }

    // ---- Test 4: minHitsFloor gate hides the card when fixture is too small ----

    /**
     * When the surviving selected count is below [minHitsFloor], the result is hidden.
     *
     * Fixture: 10 songs (all pass candidatePredicate and guards). Rule minHitsFloor=20.
     * Expected: hidden=true, selected non-empty but below floor.
     *
     * Rite of the Witnessed Wire G2 §4.G2 — Test 4.
     */
    @Test
    fun `scoreStructural hides card when selected count is below minHitsFloor`() {
        val albumA = 10L
        val smallSongs = (1..10).map { t ->
            song(id = 100L + t, albumId = albumA, artist = "ArtistA", trackNumber = t)
        }

        val anchorDensities = mapOf(albumA to 5)
        val rollups = Rollups(
            anchorAlbumDensity = AnchorAlbumDensityData(
                topAnchorAlbumCount = 5,
                anchorAlbumDensities = anchorDensities,
            ),
        )
        val ctx = RediscoveryContext(dayKey = today, chunk = null, rollups = rollups)

        // minHitsFloor=20, but fixture only has 10 candidates.
        val rule = structuralRule(anchorAlbumIds = setOf(albumA), minHitsFloor = 20)

        val engine = RediscoveryScoringEngine(
            signals = noSignals,
            fatigueProvider = { _, _, _ -> emptyList() },
        )
        val result = engine.score(rule, smallSongs, ctx)

        assertTrue(
            "Card must be hidden when selected (${result.selected.size}) < minHitsFloor (20)",
            result.hidden,
        )
        assertTrue(
            "hiddenReason must describe the structural floor check",
            result.hiddenReason?.contains("minHitsFloor") == true,
        )
    }

    // ---- helpers ----

    /**
     * Build a 30-song fixture: 10 songs each for [albumA], [albumB], [albumC].
     * Track numbers are 1..10 within each album. Each album uses a distinct artist name.
     */
    private fun buildFixture30(albumA: Long, albumB: Long, albumC: Long): List<SongEntity> {
        val songsA = (1..10).map { t ->
            song(id = 100L + t, albumId = albumA, artist = "ArtistA", trackNumber = t)
        }
        val songsB = (1..10).map { t ->
            song(id = 200L + t, albumId = albumB, artist = "ArtistB", trackNumber = t)
        }
        val songsC = (1..10).map { t ->
            song(id = 300L + t, albumId = albumC, artist = "ArtistC", trackNumber = t)
        }
        return songsA + songsB + songsC
    }
}
