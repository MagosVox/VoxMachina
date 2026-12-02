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

package com.voxmachinaaudio.player.data.rediscovery.vibe

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.rediscovery.Chunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [VibeScoring.matchAgainstSong] math (§6.1.A, §13 call 16).
 *
 * Covers:
 *  - Confidence multiplier with all dims present → confidence = 1.0
 *  - Confidence multiplier with partial dims present → proportional penalty
 *  - minDimensionFloor rejection
 *  - Rescaling: present-dim weights normalise to sum=1.0 within P
 */
class VibeMatchScoreTest {

    // Synthetic vibe: axisWeights=(genre=0.5, bpm=0.3, key=0.2), minDimensionFloor=1
    private val syntheticVibe = Vibe(
        slug = "test_vibe",
        kind = VibeKind.ICONIC,
        chunks = setOf(Chunk.EVENING),
        detect = VibeDetector { 1.0 },
        axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
        minDimensionFloor = 1,
        bpmRange = 80..100,
        keyCluster = KeyCluster.DarkMinor,
        genreTokens = setOf("Jazz"),
        priority = 50,
    )

    /** Baseline song — all three dims present with perfect dimension matches. */
    private val fullMatchSong = buildSong(genre = "Jazz", bpm = 90, initialKey = "Am")

    /**
     * All three weighted dims present → confidence = 1.0 → returned score equals base.
     *
     * base = Σ rescaledWeight[d] × dimensionMatch[d]
     *   genre: weight=0.5/1.0=0.5 × 1.0 = 0.5 (Jazz matches Jazz)
     *   bpm:   weight=0.3/1.0=0.3 × 1.0 = 0.3 (90 in 80..100)
     *   key:   weight=0.2/1.0=0.2 × 1.0 = 0.2 (Am = Camelot 8A in DarkMinor)
     * base = 1.0
     * confidence = (0.5+0.3+0.2)/(0.5+0.3+0.2) = 1.0
     * result = 1.0 × 1.0 = 1.0
     */
    @Test
    fun `all dims present confidence multiplier is 1 0`() {
        val score = VibeScoring.matchAgainstSong(fullMatchSong, syntheticVibe)
        assertEquals(1.0, score, DELTA)
    }

    /**
     * Only genre present (bpm and initialKey null) → confidence = 0.5/(0.5+0.3+0.2) = 0.5.
     *
     * base = 1.0 (genre is the only present dim; rescaledWeight = 0.5/0.5 = 1.0; match = 1.0)
     * confidence = 0.5 / 1.0 = 0.5
     * result = 1.0 × 0.5 = 0.5
     */
    @Test
    fun `only genre dim present yields confidence 0 5`() {
        val song = buildSong(genre = "Jazz", bpm = null, initialKey = null)
        val score = VibeScoring.matchAgainstSong(song, syntheticVibe)
        assertEquals(0.5, score, DELTA)
    }

    /**
     * Only bpm present → confidence = 0.3/(0.5+0.3+0.2) = 0.3.
     *
     * base = 1.0 (bpm in range, only dim)
     * confidence = 0.3
     * result = 0.3
     */
    @Test
    fun `only bpm dim present yields confidence 0 3`() {
        val song = buildSong(genre = null, bpm = 90, initialKey = null)
        val score = VibeScoring.matchAgainstSong(song, syntheticVibe)
        assertEquals(0.3, score, DELTA)
    }

    /**
     * Only key present → confidence = 0.2/(0.5+0.3+0.2) = 0.2.
     *
     * base = 1.0 (Am in DarkMinor, only dim)
     * confidence = 0.2
     * result = 0.2
     */
    @Test
    fun `only key dim present yields confidence 0 2`() {
        val song = buildSong(genre = null, bpm = null, initialKey = "Am")
        val score = VibeScoring.matchAgainstSong(song, syntheticVibe)
        assertEquals(0.2, score, DELTA)
    }

    /**
     * minDimensionFloor=2 rejection — song with only one weighted dim present → 0.0.
     *
     * The vibe declares minDimensionFloor=2; only one dim (genre) is present.
     * |P ∩ W| = 1 < 2 → return 0.0 per §6.1.A step 3.
     */
    @Test
    fun `minDimensionFloor 2 rejects song with only one present dim`() {
        val vibeWithFloor2 = syntheticVibe.copy(minDimensionFloor = 2)
        val song = buildSong(genre = "Jazz", bpm = null, initialKey = null)
        val score = VibeScoring.matchAgainstSong(song, vibeWithFloor2)
        assertEquals(0.0, score, DELTA)
    }

    /**
     * minDimensionFloor=2 passes when two dims are present.
     */
    @Test
    fun `minDimensionFloor 2 passes when two dims present`() {
        val vibeWithFloor2 = syntheticVibe.copy(minDimensionFloor = 2)
        val song = buildSong(genre = "Jazz", bpm = 90, initialKey = null)
        val score = VibeScoring.matchAgainstSong(song, vibeWithFloor2)
        assertTrue(score > 0.0)
    }

    /**
     * Rescaling: genre + bpm present (no key), weights normalise within P.
     *
     * P = {genre, bpm}; W = {genre, bpm, key}
     * totalWeight = 0.5 + 0.3 = 0.8
     * rescaledWeights: genre=0.5/0.8=0.625, bpm=0.3/0.8=0.375
     * base = 0.625×1.0 + 0.375×1.0 = 1.0
     * confidence = (0.5+0.3) / (0.5+0.3+0.2) = 0.8
     * result = 1.0 × 0.8 = 0.8
     */
    @Test
    fun `rescaling with genre and bpm present no key`() {
        val song = buildSong(genre = "Jazz", bpm = 90, initialKey = null)
        val score = VibeScoring.matchAgainstSong(song, syntheticVibe)
        assertEquals(0.8, score, DELTA)
    }

    /**
     * Rescaling sum check: rescaled weights for present dims must sum to 1.0.
     * Verified indirectly via base=1.0 when all present dims match perfectly.
     */
    @Test
    fun `rescaled weights sum to 1 0 for present dims`() {
        // Any combination of perfect matches returns base=1.0 (before confidence).
        // With only genre+bpm present: base = rescaled_genre×1.0 + rescaled_bpm×1.0
        // If rescaled weights sum to 1.0, base = 1.0.
        val song = buildSong(genre = "Jazz", bpm = 90, initialKey = null)
        val score = VibeScoring.matchAgainstSong(song, syntheticVibe)
        // base = 1.0, confidence = 0.8 → score = 0.8 exactly confirms rescaling
        assertEquals(0.8, score, DELTA)
    }

    /**
     * Partial BPM match — linear falloff at 10 BPM outside range.
     *
     * range = 80..100. BPM = 110. Gap = 10. Falloff = 10/20 = 0.5.
     * dimensionMatch[bpm] = 1.0 - 10/20 = 0.5.
     * With only bpm present: base = 0.5, confidence = 0.3, result = 0.5×0.3 = 0.15.
     */
    @Test
    fun `bpm falloff at 10 BPM outside range`() {
        val song = buildSong(genre = null, bpm = 110, initialKey = null)
        val score = VibeScoring.matchAgainstSong(song, syntheticVibe)
        // bpm match = 0.5, confidence = 0.3
        assertEquals(0.15, score, DELTA)
    }

    /**
     * BPM exactly 20 outside range → score = 0.0 for that dim.
     */
    @Test
    fun `bpm 20 BPM outside range yields zero bpm contribution`() {
        val song = buildSong(genre = null, bpm = 120, initialKey = null)
        val score = VibeScoring.matchAgainstSong(song, syntheticVibe)
        assertEquals(0.0, score, DELTA)
    }

    /**
     * Neighbouring key cluster awards 0.5 for key dimension (§6.1.A).
     * vibe targets DarkMinor ({8A,9A,10A,11A}).
     * "A" maps to Camelot 8B → BrightMajor ({8B,9B,10B,11B}).
     * BrightMajor is declared as a neighbour of DarkMinor in [KeyCluster.neighboursOf].
     * → key dimensionMatch = 0.5 (neighbour score).
     */
    @Test
    fun `neighbouring key cluster awards 0 5 for key dim`() {
        // "A" = Camelot 8B = BrightMajor — a declared neighbour of DarkMinor
        val song = buildSong(genre = null, bpm = null, initialKey = "A")
        val score = VibeScoring.matchAgainstSong(song, syntheticVibe)
        // key match = 0.5 (neighbour), only key present
        // base = 0.5, confidence = 0.2
        // result = 0.5 × 0.2 = 0.10
        assertEquals(0.10, score, DELTA)
    }

    /**
     * No matching dims at all → 0.0.
     */
    @Test
    fun `song with all null dims returns 0 0`() {
        val song = buildSong(genre = null, bpm = null, initialKey = null)
        val score = VibeScoring.matchAgainstSong(song, syntheticVibe)
        assertEquals(0.0, score, DELTA)
    }

    // ---- Helpers ----

    private fun buildSong(genre: String?, bpm: Int?, initialKey: String?): SongEntity =
        SongEntity(
            id = 1L,
            title = "Test",
            artist = "Artist",
            album = "Album",
            albumId = 1L,
            durationMs = 180000L,
            uri = "content://test/1",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = true,
            canonicalLocation = "/test/",
            dateAdded = 0L,
            bitDepth = null,
            sampleRate = null,
            genre = genre,
            bpm = bpm,
            initialKey = initialKey,
        )

    private companion object {
        const val DELTA = 0.001
    }
}
